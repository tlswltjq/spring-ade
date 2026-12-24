package com.ade.preflight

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

// container에서 연결해 볼 곳. 기본값이 실제로 확인하는 것이다.
class ProbeTargets(
    // proxy가 허용해야 하는 주소.
    val allowed: String = "https://api.anthropic.com",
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
    fun run(image: String): List<Finding> {
        // 지난번 점검이 도중에 끊겼으면 남아 있다. 서버가 쓰는 tasks와 git에는 만들지 않는다.
        val parent: Path = root.resolve("preflight")
        FileSystemUtils.deleteRecursively(parent)
        val id = "preflight-${UUID.randomUUID()}"
        val directory: Path = Files.createDirectories(parent.resolve(id))
        try {
            val workspace: Workspace = workspace(directory)
            val command: List<String> = listOf("bash", "-c", SCRIPT, "preflight", targets.allowed, "$databasePort", targets.direct) + targets.denied
            val values: Map<String, String> = containers.start(TaskAttempt(AttemptId(id), TaskId(id), 1, Instant.EPOCH), workspace, image, command).use { read(it) }
            return ProbeResult(image, values, workspace.directory).findings()
        } catch (e: IllegalStateException) {
            return listOf(fail("$image 로 container를 띄우지 못했습니다: ${e.message}", PREPARE))
        } finally {
            try {
                FileSystemUtils.deleteRecursively(parent)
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
        // 인자는 허용할 주소, 이 컴퓨터의 DB port, proxy 없이 연결해 볼 곳, 막아야 하는 주소들이다. 한 줄에 "이름=값" 하나를 적는다.
        private val SCRIPT = $$"""
            code() { curl -s -o /dev/null -m 20 -w '%{http_connect}' "$1"; }
            open() { timeout 3 bash -c "</dev/tcp/$1/$2" 2>/dev/null; }
            allowed=$1 port=$2 direct=$3; shift 3
            echo "claude=$(claude --version 2>/dev/null)"
            echo "from container" > created.txt
            echo "git=$(git status --porcelain 2>&1 | head -1)"
            f=.ade-preflight-$$
            touch ~/.gradle/caches/$f ~/.gradle/wrapper/$f 2>/dev/null && rm ~/.gradle/caches/$f ~/.gradle/wrapper/$f && echo cache=ok
            echo "allowed=$(code "$allowed")"
            denied=; for url in "$@"; do denied+="$(code "$url") "; done; echo "denied=$denied"
            open $direct && echo direct=open || echo direct=closed
            host=closed; for name in host.docker.internal gateway.docker.internal 172.17.0.1; do open $name $port && host=$name:$port; done; echo "host=$host"
            [ -e /var/run/docker.sock ] && echo socket=exists || echo socket=none
        """.trimIndent()
    }
}

// container가 적은 값과 작업 공간에 남긴 파일을 풀이한다. 적지 않은 값은 확인하지 못한 것이므로 통과로 보지 않는다.
class ProbeResult(
    private val image: String,
    private val values: Map<String, String>,
    private val directory: Path,
) {
    fun findings(): List<Finding> = listOfNotNull(
        if (values["claude"].isNullOrBlank()) fail("image ${image}에 Claude Code가 없습니다.", "ade-agent를 FROM으로 하는 image를 만듭니다.") else ok("image $image: Claude Code ${values["claude"]}"),
        files(),
        volumes(),
        allowed(),
        isolation(),
    )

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
        else fail("container가 Gradle의 volume에 쓸 수 없습니다.", "docker volume ls로 ade.container.gradle-volume의 이름(기본은 ade-gradle)으로 시작하는 volume을 찾아 지웁니다. 받은 의존성만 들어 있습니다.")

    private fun allowed(): Finding = when (val code: String = values["allowed"].orEmpty()) {
        "200" -> ok("agent가 모델 API에 연결할 수 있습니다.")
        "403" -> fail("proxy가 모델 API를 막고 있습니다.", "docker/proxy/allowed-hosts.txt를 되돌리고 docker compose -f docker/compose.yml restart proxy를 실행합니다.")
        NO_ANSWER -> fail("proxy가 답하지 않습니다.", "ade.container의 proxy-host와 proxy-port를 확인하고 docker logs ade-proxy를 봅니다.")
        else -> fail("agent가 모델 API에 연결하지 못했습니다(proxy의 응답: $code).", "이 컴퓨터의 인터넷 연결을 확인하고 docker logs ade-proxy를 봅니다. 회사의 network라면 밖으로 나가는 연결이 막혀 있을 수 있습니다.")
    }

    // 하나라도 열려 있으면 agent를 띄우면 안 된다.
    private fun isolation(): Finding {
        val denied: List<String> = values["denied"].orEmpty().split(" ")
        val open: List<String> = listOfNotNull(
            // proxy가 막지 않았지만 그 주소에 닿지 못했으면 403이 아니라 503이다.
            "허용하지 않은 주소(proxy의 응답: ${values["denied"]})".takeIf { denied.any { it != "403" && it != NO_ANSWER } },
            "proxy를 거치지 않는 인터넷".takeIf { values["direct"] != "closed" },
            "이 컴퓨터의 DB(${values["host"]})".takeIf { values["host"] != "closed" },
            "Docker socket".takeIf { values["socket"] != "none" },
        )
        return when {
            open.isNotEmpty() -> fail(
                "agent의 container가 격리되지 않습니다. 열려 있는 것: ${open.joinToString()}",
                "작업을 맡기지 말고, docker compose -f docker/compose.yml down 뒤에 up -d --wait로 network를 다시 만듭니다. 그래도 같으면 이 Docker에서는 실행하지 않습니다.",
            )
            NO_ANSWER in denied -> fail("proxy가 답하지 않아, 허용하지 않은 주소를 막는지 확인하지 못했습니다.", "docker logs ade-proxy를 보고 다시 실행합니다.")
            else -> ok("허용한 주소 말고는 연결되지 않습니다.")
        }
    }

    companion object {
        // proxy에 연결하지 못했을 때 curl이 적는 값.
        private const val NO_ANSWER = "000"
    }
}
