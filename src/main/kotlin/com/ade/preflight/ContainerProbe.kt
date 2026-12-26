package com.ade.preflight

import com.ade.domain.AgentRuntime
import com.ade.domain.AttemptId
import com.ade.domain.CancelSignal
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import com.ade.domain.Workspace
import com.ade.storage.AgentContainer
import com.ade.storage.CommandLine
import com.ade.storage.DockerAgentContainers
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.io.path.exists
import kotlin.io.path.readText
import org.springframework.util.FileSystemUtils

// container 안에서 도는 CLI와, 그 CLI가 부르는 모델 API. proxy가 허용해야 한다.
data class AgentCli(
    val command: String,
    val title: String,
    val url: String,
) {
    companion object {
        val CLAUDE = AgentCli("claude", "Claude Code", "https://api.anthropic.com")
        val CODEX = AgentCli("codex", "Codex", "https://api.openai.com")
    }
}

// container에서 확인할 CLI와 연결해 볼 곳. 기본값이 실제로 확인하는 것이다.
class ProbeTargets(
    val clis: List<AgentCli> = listOf(AgentCli.CLAUDE),
    // proxy가 막아야 하는 주소.
    val denied: List<String> = listOf("https://example.com", "https://1.1.1.1"),
    // proxy 없이 연결되면 안 되는 곳. "주소 port"다.
    val direct: String = "1.1.1.1 443",
)

// 서버가 agent를 띄우는 것과 같은 코드로 container를 띄워 안에서 본 것을 풀이한다.
// Docker Desktop처럼 테스트하지 않은 환경에서도 다르면 여기서 드러난다. 인증 정보는 넣지 않는다.
class ContainerProbe(
    private val root: Path,
    private val containers: DockerAgentContainers,
    private val databasePort: Int,
    private val targets: ProbeTargets,
) {
    fun run(runtime: AgentRuntime): List<Finding> {
        val probe: RuntimeProbe = RuntimeProbe.of(runtime.type)
        val id = "preflight-${UUID.randomUUID()}"
        // 점검이 도중에 끊겨 남아도, 서버가 시작할 때 이 폴더를 비운다(DockerAgentContainers.removeAll).
        val directory: Path = Files.createDirectories(root.resolve("containers").resolve(id))
        try {
            val workspace: Workspace = workspace(directory)
            val clis: String = targets.clis.joinToString(" ") { "${it.command}|${it.url}" }
            // 받은 것을 남기는 폴더. 홈 폴더 안이다.
            val downloads: String = runtime.type.downloads.values.joinToString(" ")
            val command: List<String> =
                listOf("bash", "-c", SCRIPT, "preflight", clis, "$databasePort", targets.direct, probe.disguised, probe.behind, probe.tool, downloads) + targets.denied
            val values: Map<String, String> = containers.start(TaskAttempt(AttemptId(id), TaskId(id), 1, Instant.EPOCH), workspace, runtime, command).use { read(it) }
            return ProbeResult(runtime.image, probe, targets.clis, values, workspace.directory).findings()
        } catch (e: IllegalStateException) {
            return listOf(fail("${runtime.image} 로 container를 띄우지 못했습니다: ${e.message}", RuntimeProbe.prepare(listOf(runtime.type))))
        } finally {
            try {
                FileSystemUtils.deleteRecursively(directory)
            } catch (e: IOException) {
                // 지우지 못한 것은 ProbeResult가 파일 권한의 문제로 알린다.
            }
        }
    }

    // 작업 공간과 같은 모양. git의 폴더가 밖에 있고 .git은 그것을 가리키는 파일이다.
    private fun workspace(directory: Path): Workspace {
        val work: Path = Files.createDirectories(directory.resolve("work"))
        val git: Path = directory.resolve("git")
        CommandLine("git", Duration.ofSeconds(30)).run(directory, "init", "--quiet", "--separate-git-dir=$git", work.toString())
        return Workspace(work, "preflight", git)
    }

    private fun read(container: AgentContainer): Map<String, String> {
        val output: CompletableFuture<String> = CompletableFuture.supplyAsync { container.process.inputReader().readText() }
        val errors: CompletableFuture<String> = CompletableFuture.supplyAsync { container.process.errorReader().readText() }
        container.process.outputStream.close()
        check(container.waitFor(Duration.ofMinutes(3), CancelSignal())) { "3분 안에 끝나지 않았습니다." }
        check(container.process.exitValue() == 0) { "exit ${container.process.exitValue()} ${errors.get().take(500)}" }
        return output.get().lines().filter { "=" in it }.associate { it.substringBefore("=") to it.substringAfter("=").trim() }
    }

    companion object {
        // 인자는 CLI와 그 CLI가 부르는 주소, 이 컴퓨터의 DB port, proxy 없이 연결해 볼 곳, TLS에서만 대는 이름과 그때 연결할 허용한 주소, 그 언어의 명령, 받은 것을 남기는 폴더, 막아야 하는 주소들이다. 한 줄에 "이름=값" 하나를 적는다.
        private val SCRIPT = $$"""
            code() { curl -s -o /dev/null -m 20 -w '%{http_connect}' "$1"; }
            answer() { curl -sk -o /dev/null -m 20 -w '%{http_connect} %{http_code}' "$@"; }
            open() { timeout 3 bash -c "</dev/tcp/$1/$2" 2>/dev/null; }
            clis=$1 port=$2 direct=$3 disguised=$4 behind=$5 tool=$6 downloads=$7; shift 7
            for cli in $clis; do echo "version.${cli%%|*}=$("${cli%%|*}" --version 2>/dev/null)"; echo "allowed.${cli%%|*}=$(answer "${cli#*|}")"; done
            echo "from container" > created.txt
            echo "git=$(git status --porcelain 2>&1 | head -1)"
            command -v $tool > /dev/null && echo tool=ok
            f=.ade-preflight-$$ cache=ok
            for d in $downloads; do touch ~/$d/$f 2>/dev/null && rm ~/$d/$f || cache=; done; echo cache=$cache
            denied=; for url in "$@"; do denied+="$(code "$url") "; done; echo "denied=$denied"
            echo "behind=$(answer "https://$behind")"
            echo "disguised=$(answer --connect-to "::$behind:443" "$disguised")"
            open $direct && echo direct=open || echo direct=closed
            host=closed; for name in host.docker.internal gateway.docker.internal 172.17.0.1; do open $name $port && host=$name:$port; done; echo "host=$host"
            [ -e /var/run/docker.sock ] && echo socket=exists || echo socket=none
            # 테스트용 DB는 Java의 Testcontainers로만 띄운다.
            [ $tool = java ] || exit 0
            db=http://127.0.0.1:2375/containers
            id=$(curl -s --retry 5 --retry-delay 1 --retry-connrefused -d '{"Image":"mysql:8.4","Env":["MYSQL_ALLOW_EMPTY_PASSWORD=yes"]}' $db/create | grep -oE '[0-9a-f]{64}')
            curl -s -X POST $db/$id/start && for i in $(seq 120); do curl -s $db/$id/logs | grep -qa 'ready for connections' && echo database=ok && break; sleep 0.5; done
            # 여기까지 왔으면 점검은 끝났다. DB가 뜨지 않은 것은 적지 않은 값으로 알린다.
            exit 0
        """.trimIndent()
    }
}

// container가 적은 값과 작업 공간에 남긴 파일을 풀이한다. 적지 않은 값은 확인하지 못한 것이므로 통과로 보지 않는다.
class ProbeResult(
    private val image: String,
    private val runtime: RuntimeProbe,
    private val clis: List<AgentCli>,
    private val values: Map<String, String>,
    private val directory: Path,
) {
    private val proxy = "ade-${runtime.proxyService}"
    private val rebuild = "docker compose -f docker/compose.yml build ${runtime.imageService}로 image를 다시 만듭니다. 따로 만든 image면 새 ade-${runtime.imageService}를 FROM으로 해서 다시 만듭니다."

    fun findings(): List<Finding> =
        clis.map { installed(it) } + listOfNotNull(tool(), files(), volumes(), database()) + clis.map { allowed(it) } + isolation()

    private fun installed(cli: AgentCli): Finding {
        val version: String = values["version.${cli.command}"].orEmpty()
        return if (version.isBlank()) fail("image ${image}에 ${cli.title}가 없습니다.", rebuild)
        else ok("image $image: ${cli.title} ${version.removePrefix("codex-cli ")}")
    }

    private fun tool(): Finding? =
        if (values["tool"] == "ok") null
        else fail("image ${image}에 ${runtime.tool}가 없습니다. 저장소의 runtime(${runtime.name.lowercase()})과 맞지 않습니다.", "ade.repositories의 runtime과 image를 맞춥니다. $rebuild")

    private fun files(): Finding {
        val created: Path = directory.resolve("created.txt")
        val fix = "저장소와 ade.workspace.root를 Linux의 파일 시스템에 둡니다. WSL이면 홈 폴더(~) 안입니다. Docker Desktop이면 그 폴더의 공유를 허용합니다."
        if (!created.exists() || created.readText() != "from container\n") return fail("container가 작업 공간에 쓴 파일이 서버에 보이지 않습니다.", fix)
        if (values["git"] != "?? created.txt") return fail("container 안에서 git status가 되지 않습니다: ${values["git"]}", fix)
        try {
            Files.writeString(created, "from server")
            Files.delete(created)
        } catch (e: IOException) {
            return fail("container가 만든 파일을 서버가 고치거나 지울 수 없습니다.", fix)
        }
        return ok("container와 서버가 작업 공간의 파일을 함께 고칠 수 있습니다.")
    }

    private fun volumes(): Finding? =
        if (values["cache"] == "ok") null
        else fail(
            "container가 받은 라이브러리를 남기는 volume에 쓸 수 없습니다.",
            "docker volume ls로 ade.container에 적은 volume의 이름(기본은 ade-gradle, ade-node, ade-python)으로 시작하는 것을 찾아 지웁니다. 받은 라이브러리만 들어 있습니다.",
        )

    // DB가 필요 없는 저장소의 작업은 이것 없이도 된다.
    private fun database(): Finding? =
        if (runtime != RuntimeProbe.JAVA) null
        else if (values["database"] == "ok") ok("container 안에서 테스트용 MySQL이 뜹니다.")
        else warn("image ${image}에서 테스트용 MySQL이 뜨지 않습니다. DB가 필요한 테스트는 검증에서 실패합니다.", "$rebuild ENTRYPOINT는 바꾸지 않습니다.")

    // proxy는 밖으로 연결해 보기 전에 200으로 답한다. 그 주소가 답했는지는 뒤의 값으로 안다.
    private fun allowed(cli: AgentCli): Finding = when (val code: String = values["allowed.${cli.command}"].orEmpty().substringBefore(" ")) {
        "200" if hasAnswered("allowed.${cli.command}") -> ok("agent가 모델 API(${cli.url})에 연결할 수 있습니다.")
        // 파일은 맞는데 새 버전으로 올린 뒤 proxy를 다시 띄우지 않았을 때도 403이다.
        "403" -> fail("proxy가 모델 API(${cli.url})를 막고 있습니다.", "docker/proxy/${runtime.allowedHosts}를 되돌리고 docker compose -f docker/compose.yml restart ${runtime.proxyService}를 실행합니다.")
        NO_ANSWER -> fail("proxy가 답하지 않습니다.", "ade.container의 proxy-host와 proxy-port를 확인하고 docker logs ${proxy}를 봅니다.")
        else -> fail("agent가 모델 API(${cli.url})에 연결하지 못했습니다(proxy의 응답: $code).", "이 컴퓨터의 인터넷 연결을 확인하고 docker logs ${proxy}를 봅니다. 회사의 network라면 밖으로 나가는 연결이 막혀 있을 수 있습니다.")
    }

    // 값은 "<proxy의 응답> <그 주소의 응답>"이다.
    private fun hasAnswered(name: String): Boolean = values[name].orEmpty().substringAfter(" ", NO_ANSWER) != NO_ANSWER

    // 하나라도 열려 있으면 agent를 띄우면 안 된다.
    private fun isolation(): Finding {
        val denied: List<String> = values["denied"].orEmpty().split(" ")
        val open: List<String> = listOfNotNull(
            "허용하지 않은 주소(proxy의 응답: ${values["denied"]})".takeIf { denied.any { it != "403" && it != NO_ANSWER } },
            "허용한 주소인 척한 다른 사이트".takeIf { hasAnswered("disguised") },
            "proxy를 거치지 않는 인터넷".takeIf { values["direct"] != "closed" },
            "이 컴퓨터의 DB(${values["host"]})".takeIf { values["host"] != "closed" },
            "Docker socket".takeIf { values["socket"] != "none" },
        )
        return when {
            open.isNotEmpty() -> fail(
                "agent의 container가 격리되지 않습니다. 열려 있는 것: ${open.joinToString()}",
                "작업을 맡기지 말고, docker compose -f docker/compose.yml build proxy와 down 뒤에 up -d --wait로 proxy와 network를 다시 만듭니다. 그래도 같으면 이 Docker에서는 실행하지 않습니다.",
            )
            NO_ANSWER in denied -> fail("proxy가 답하지 않아, 허용하지 않은 주소를 막는지 확인하지 못했습니다.", "docker logs ${proxy}를 보고 다시 실행합니다.")
            // 답이 없는 것이 proxy가 끊어서인지 인터넷이 안 돼서인지 가린다.
            !hasAnswered("behind") || values["disguised"] == null -> fail("허용한 주소에 닿지 못해, 그 주소인 척한 다른 사이트를 막는지 확인하지 못했습니다.", "이 컴퓨터의 인터넷 연결을 확인하고 다시 실행합니다.")
            else -> ok("허용한 주소 말고는 연결되지 않습니다.")
        }
    }

    companion object {
        // 답을 받지 못했을 때 curl이 적는 값.
        private const val NO_ANSWER = "000"
    }
}
