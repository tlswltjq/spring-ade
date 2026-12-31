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
import com.ade.storage.SetupFailedException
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

        // ChatGPT 구독으로 실행하는 Codex가 부르는 곳.
        val CODEX_CHATGPT = AgentCli("codex", "Codex", "https://chatgpt.com")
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

// 허용한 주소(behind)에 연결한 뒤 TLS에서만 다른 이름(disguised)을 대 본다. 둘이 같은 CDN에 있어, proxy가 TLS의 이름을 보지 않으면 뒤의 사이트가 답한다.
data class Disguise(
    val behind: String,
    val disguised: String,
) {
    companion object {
        private val KNOWN: List<Disguise> = listOf(
            Disguise("services.gradle.org", "https://www.cloudflare.com"),
            Disguise("registry.npmjs.org", "https://www.cloudflare.com"),
            Disguise("pypi.org", "https://www.python.org"),
        )

        // 저장소가 적은 주소로 확인할 수 있는 것. 적지 않았으면 docker/proxy/allowed-hosts.txt의 것이다.
        fun of(runtime: AgentRuntime): Disguise? = if (runtime.allowedHosts == null) KNOWN.first() else KNOWN.find { it.behind in runtime.allowedHosts }
    }
}

// 서버가 agent를 띄우는 것과 같은 코드로 container를 띄워 안에서 본 것을 풀이한다.
// Docker Desktop처럼 테스트하지 않은 환경에서도 다르면 여기서 드러난다. 인증 정보는 넣지 않는다.
class ContainerProbe(
    private val root: Path,
    private val containers: DockerAgentContainers,
    private val databasePort: Int,
    private val targets: ProbeTargets,
) {
    fun run(runtime: AgentRuntime): List<Finding> {
        val title: String = listOfNotNull(runtime.image, runtime.setup?.lines()?.first()).joinToString(" + ")
        val id = "preflight-${UUID.randomUUID()}"
        // 점검이 도중에 끊겨 남아도, 서버가 시작할 때 이 폴더를 비운다(DockerAgentContainers.removeAll).
        val directory: Path = Files.createDirectories(root.resolve("containers").resolve(id))
        try {
            // 저장소에 setup이 있으면 여기서 설치한다. 서버는 그 결과를 쓴다.
            val proxy: String = checkNotNull(containers.findPlace(runtime)).proxyHost
            val disguise: Disguise? = Disguise.of(runtime)
            val workspace: Workspace = workspace(directory)
            val clis: String = targets.clis.joinToString(" ") { "${it.command}|${it.url}" }
            val command: List<String> = listOf("bash", "-c", SCRIPT, "preflight", clis, "$databasePort", targets.direct, disguise?.disguised.orEmpty(), disguise?.behind.orEmpty(), runtime.allowedHosts.orEmpty().joinToString(" ")) + targets.denied
            val values: Map<String, String> = containers.start(TaskAttempt(AttemptId(id), TaskId(id), 1, Instant.EPOCH), workspace, runtime, command).use { read(it) }
            return ProbeResult(title, proxy, disguise, targets.clis, values, workspace.directory).findings()
        } catch (e: SetupFailedException) {
            return listOf(fail(checkNotNull(e.message), "ade.repositories의 setup을 고칩니다. root로 실행하고, 저장소의 코드는 없습니다."))
        } catch (e: IllegalStateException) {
            return listOf(fail("$title 로 container를 띄우지 못했습니다: ${e.message}", PREPARE))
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
        // 인자는 CLI와 그 CLI가 부르는 주소, 이 컴퓨터의 DB port, proxy 없이 연결해 볼 곳, TLS에서만 대는 이름과 그때 연결할 허용한 주소, 막아야 하는 주소들이다. 한 줄에 "이름=값" 하나를 적는다.
        private val SCRIPT = $$"""
            code() { curl -s -o /dev/null -m 20 -w '%{http_connect}' "$1"; }
            answer() { curl -sk -o /dev/null -m 20 -w '%{http_connect} %{http_code}' "$@"; }
            open() { timeout 3 bash -c "</dev/tcp/$1/$2" 2>/dev/null; }
            clis=$1 port=$2 direct=$3 disguised=$4 behind=$5 hosts=$6; shift 6
            for cli in $clis; do echo "version.${cli%%|*}=$("${cli%%|*}" --version 2>/dev/null)"; echo "allowed.${cli#*|}=$(answer "${cli#*|}")"; done
            echo "from container" > created.txt
            echo "git=$(git status --porcelain 2>&1 | head -1)"
            f=.ade-preflight-$$
            mkdir -p ~/.downloads 2>/dev/null; touch ~/.gradle/{caches,wrapper}/$f ~/.downloads/$f 2>/dev/null && rm ~/.gradle/{caches,wrapper}/$f ~/.downloads/$f && echo cache=ok
            denied=; for url in "$@"; do denied+="$(code "$url") "; done; echo "denied=$denied"
            [ -z "$behind" ] || { echo "behind=$(answer "https://$behind")"; echo "disguised=$(answer --connect-to "::$behind:443" "$disguised")"; }
            silent=; for host in $hosts; do case $(answer "https://$host") in *" 000") silent+="$host ";; esac; done; echo "silent=$silent"
            open $direct && echo direct=open || echo direct=closed
            host=closed; for name in host.docker.internal gateway.docker.internal 172.17.0.1; do open $name $port && host=$name:$port; done; echo "host=$host"
            [ -e /var/run/docker.sock ] && echo socket=exists || echo socket=none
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
    // 바탕이 되는 image와 설치한 것.
    private val image: String,
    // proxy의 container의 이름.
    private val proxy: String,
    private val disguise: Disguise?,
    private val clis: List<AgentCli>,
    private val values: Map<String, String>,
    private val directory: Path,
) {
    fun findings(): List<Finding> =
        // CLI 하나가 부르는 곳이 둘일 수 있다(Codex의 API와 ChatGPT).
        clis.distinctBy { it.command }.map { installed(it) } + listOfNotNull(files(), volumes(), database()) + clis.map { allowed(it) } + listOfNotNull(silent()) + isolation()

    private fun installed(cli: AgentCli): Finding {
        val version: String = values["version.${cli.command}"].orEmpty()
        return if (version.isBlank()) fail("image ${image}에 ${cli.title}가 없습니다.", "docker compose -f docker/compose.yml build agent로 image를 다시 만듭니다. 따로 만든 image면 새 ade-agent를 FROM으로 해서 다시 만듭니다.")
        else ok("image $image: ${cli.title} ${version.removePrefix("codex-cli ")}")
    }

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
        else fail("container가 받은 라이브러리를 남기는 volume에 쓸 수 없습니다.", "docker volume ls로 ade.container.gradle-volume의 이름(기본은 ade-gradle)으로 시작하는 volume을 찾아 지웁니다. 받은 의존성만 들어 있습니다.")

    // DB가 필요 없는 저장소의 작업은 이것 없이도 된다.
    private fun database(): Finding =
        if (values["database"] == "ok") ok("container 안에서 테스트용 MySQL이 뜹니다.")
        else warn("image ${image}에서 테스트용 MySQL이 뜨지 않습니다. DB가 필요한 테스트는 검증에서 실패합니다.", "docker compose -f docker/compose.yml build agent로 image를 다시 만듭니다. 따로 만든 image면 새 ade-agent를 FROM으로 해서 다시 만들고, ENTRYPOINT는 바꾸지 않습니다.")

    // proxy는 밖으로 연결해 보기 전에 200으로 답한다. 그 주소가 답했는지는 뒤의 값으로 안다.
    private fun allowed(cli: AgentCli): Finding = when (val code: String = values["allowed.${cli.url}"].orEmpty().substringBefore(" ")) {
        "200" if hasAnswered("allowed.${cli.url}") -> ok("agent가 모델 API(${cli.url})에 연결할 수 있습니다.")
        // 파일은 맞는데 새 버전으로 올린 뒤 proxy를 다시 띄우지 않았을 때도 403이다.
        "403" -> fail("proxy가 모델 API(${cli.url})를 막고 있습니다.", "docker/proxy/allowed-hosts.txt를 되돌리고 docker compose -f docker/compose.yml restart proxy를 실행합니다. ${proxy}가 ade-proxy가 아니면 docker compose -f docker/compose.yml build proxy와 up -d --wait를 실행합니다.")
        NO_ANSWER -> fail("proxy가 답하지 않습니다.", "ade.container의 proxy-host와 proxy-port를 확인하고 docker logs ${proxy}를 봅니다.")
        else -> fail("agent가 모델 API(${cli.url})에 연결하지 못했습니다(proxy의 응답: $code).", "이 컴퓨터의 인터넷 연결을 확인하고 docker logs ${proxy}를 봅니다. 회사의 network라면 밖으로 나가는 연결이 막혀 있을 수 있습니다.")
    }

    // 값은 "<proxy의 응답> <그 주소의 응답>"이다.
    private fun hasAnswered(name: String): Boolean = values[name].orEmpty().substringAfter(" ", NO_ANSWER) != NO_ANSWER

    // 이름을 잘못 적었거나 그곳에 닿지 않는다.
    private fun silent(): Finding? = values["silent"]?.trim()?.ifEmpty { null }
        ?.let { warn("저장소에 적은 주소에 연결되지 않습니다: $it", "ade.repositories의 allowed-hosts에 적은 이름과 이 컴퓨터의 인터넷 연결을 확인합니다.") }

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
            disguise == null -> warn(
                "허용한 주소 말고는 연결되지 않습니다. 허용한 주소인 척한 다른 사이트를 막는지는 이 저장소의 주소로 확인하지 못했습니다.",
                "proxy는 모두 같은 image로 띄웁니다. 다른 저장소의 점검에서 막는 것을 봤으면 괜찮습니다.",
            )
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
