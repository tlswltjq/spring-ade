package com.ade.preflight

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import com.ade.domain.AttemptId
import com.ade.domain.CancelSignal
import com.ade.domain.TargetRepositories
import com.ade.domain.TargetRepository
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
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

// image, network, proxy가 준비됐는지 보고, 서버가 agent를 띄우는 것과 같은 코드로 container를 띄워 격리와 파일 권한을 확인한다.
// Docker Desktop처럼 테스트하지 않은 환경에서도 다르면 여기서 드러난다. 인증 정보는 넣지 않는다.
class DockerCheck(
    private val settings: Settings,
    // 테스트가 바꾼다.
    private val probeUrls: ProbeUrls = ProbeUrls(),
) {
    // proxy가 허용해야 하는 주소와 막아야 하는 주소들.
    class ProbeUrls(val allowed: String = "https://api.anthropic.com", val denied: List<String> = listOf("https://example.com", "https://1.1.1.1"))

    private val properties: AdeProperties = settings.properties
    private val docker = CommandLine("docker", Duration.ofSeconds(30))
    private val images: Set<String> = settings.repositories.map { it.image ?: properties.container.image }.toSet().ifEmpty { setOf(properties.container.image) }

    fun run(): List<Finding> {
        val root: Path = properties.workspace?.root?.toAbsolutePath()?.normalize()
            ?: return listOf(skipped("작업 폴더(ade.workspace.root)가 없습니다."))
        try {
            // docker 명령을 이 폴더에서 실행한다.
            Files.createDirectories(root)
        } catch (e: IOException) {
            return listOf(skipped("작업 폴더를 만들 수 없습니다: $root"))
        }
        val engine: List<Finding> = engine(root)
        if (engine.any { it.level == Level.FAIL }) return engine
        val containers = DockerAgentContainers(AdeConfiguration().containerSettings(properties), repositories(), WorkspaceRoot(root))
        val problems: List<Finding> = containers.environmentProblems().map { fail(it, PREPARE) }
        if (problems.isNotEmpty()) return engine + problems
        return engine + images.flatMap { probe(root, containers, it) }
    }

    private fun repositories() = TargetRepositories(images.mapIndexed { index, image -> TargetRepository("preflight/$index", "main", image, checks = emptyList()) })

    private fun engine(root: Path): List<Finding> {
        // 서버의 버전, 운영체제, memory. client만 있고 연결되지 않으면 실패한다.
        val (version: String, os: String, memory: String) = try {
            docker.run(root, "version", "--format", "{{.Server.Version}} {{.Server.Os}}").trim().split(" ") + docker.run(root, "info", "--format", "{{.MemTotal}}").trim()
        } catch (e: IOException) {
            return listOf(fail("docker 명령을 찾지 못했습니다.", INSTALL))
        } catch (e: IllegalStateException) {
            val denied: Boolean = e.message.orEmpty().contains("permission denied", ignoreCase = true)
            return listOf(
                if (denied) fail("Docker를 쓸 권한이 없습니다.", "sudo usermod -aG docker \$USER를 실행하고 다시 로그인합니다. WSL이면 wsl --shutdown 뒤에 다시 엽니다.")
                else fail("Docker가 실행 중이 아닙니다.", INSTALL),
            )
        }
        val major: Int = version.substringBefore('.').toIntOrNull() ?: 0
        return listOfNotNull(
            when {
                os != "linux" -> fail("Docker가 $os container를 쓰고 있습니다.", "Docker Desktop의 메뉴에서 Switch to Linux containers를 누릅니다.")
                major < ENGINE -> fail("Docker $version 은 agent의 network를 격리하지 못합니다.", "Docker $ENGINE 이상으로 올립니다. Docker Desktop이면 최신 버전으로 업데이트합니다.")
                else -> ok("Docker $version")
            },
            memory(memory.toLongOrNull() ?: 0),
        )
    }

    private fun memory(total: Long): Finding? {
        val (amount: String, unit: String) = Regex("(\\d+)([bkmgBKMG]?)").matchEntire(properties.container.memory)?.destructured
            ?: return fail("ade.container.memory를 읽지 못했습니다: ${properties.container.memory}", "4g처럼 적습니다.")
        val each: Long = amount.toLong() shl when (unit.lowercase()) { "k" -> 10; "m" -> 20; "g" -> 30; else -> 0 }
        val needed: Long = each * properties.worker.concurrency
        if (total >= needed) return null
        return warn(
            "Docker가 쓸 수 있는 memory(${total shr 20}MB)가 agent의 상한(${needed shr 20}MB)보다 작습니다. 큰 빌드가 도중에 죽을 수 있습니다.",
            "ade.container.memory를 줄이거나, WSL이면 Windows의 .wslconfig에서 memory를 늘립니다.",
        )
    }

    private fun probe(root: Path, containers: DockerAgentContainers, image: String): List<Finding> {
        val id = "preflight-${UUID.randomUUID()}"
        // 서버가 남은 작업을 찾는 tasks와 git에는 만들지 않는다.
        val directory: Path = Files.createDirectories(root.resolve("preflight").resolve(id))
        try {
            val workspace: Workspace = workspace(directory)
            val attempt = TaskAttempt(AttemptId(id), TaskId(id), 1, Instant.EPOCH)
            val values: Map<String, String> = containers.start(attempt, workspace, image, listOf("bash", "-c", SCRIPT, "preflight", probeUrls.allowed, databasePort()) + probeUrls.denied)
                .use { read(it) }
            return Probe(image, values, workspace).findings()
        } catch (e: IllegalStateException) {
            return listOf(fail("$image 로 container를 띄우지 못했습니다: ${e.message}", PREPARE))
        } finally {
            try {
                FileSystemUtils.deleteRecursively(directory)
            } catch (e: IOException) {
                // 지우지 못한 것은 Probe가 파일 권한의 문제로 알린다.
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

    // container에서 이 컴퓨터의 DB로 연결되지 않는지도 본다.
    private fun databasePort(): String =
        Regex("jdbc:mysql://[^/:]+:(\\d+)").find(settings.environment.getProperty("spring.datasource.url").orEmpty())?.groupValues?.get(1) ?: "3306"

    // container 안에서 본 것을 풀이한다.
    private class Probe(private val image: String, private val values: Map<String, String>, private val workspace: Workspace) {
        fun findings(): List<Finding> = listOfNotNull(
            if (values["claude"].isNullOrBlank()) fail("image ${image}에 Claude Code가 없습니다.", "ade-agent를 FROM으로 하는 image를 만듭니다.") else ok("image $image: Claude Code ${values["claude"]}"),
            files(),
            volumes(),
            allowed(),
            isolation(),
        )

        private fun files(): Finding {
            val created: Path = workspace.directory.resolve("created.txt")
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
            else -> fail("agent가 모델 API에 연결하지 못했습니다(proxy의 응답: $code).", "이 컴퓨터의 인터넷 연결을 확인하고 docker logs ade-proxy를 봅니다. 회사의 network라면 밖으로 나가는 연결이 막혀 있을 수 있습니다.")
        }

        // 하나라도 열려 있으면 agent를 띄우면 안 된다.
        private fun isolation(): Finding {
            val open: List<String> = listOfNotNull(
                "허용하지 않은 주소(proxy의 응답: ${values["denied"]})".takeIf { values["denied"].orEmpty().split(" ").any { it != "403" } },
                "proxy를 거치지 않는 인터넷".takeIf { values["direct"] != "closed" },
                "이 컴퓨터의 DB(${values["host"]})".takeIf { values["host"] != "closed" },
                "Docker socket".takeIf { values["socket"] != "none" },
            )
            return if (open.isEmpty()) ok("허용한 주소 말고는 연결되지 않습니다.")
            else fail("agent의 container가 격리되지 않습니다. 열려 있는 것: ${open.joinToString()}", "작업을 맡기지 말고, docker compose -f docker/compose.yml down 뒤에 up -d --wait로 network를 다시 만듭니다. 그래도 같으면 이 Docker에서는 실행하지 않습니다.")
        }
    }

    companion object {
        private const val ENGINE = 28
        private const val INSTALL = "Docker Desktop을 켭니다. WSL이면 Docker Desktop의 Settings > Resources > WSL integration에서 이 배포판을 켭니다. Linux면 sudo systemctl start docker입니다."
        private const val PREPARE = "docker compose -f docker/compose.yml build agent\ndocker compose -f docker/compose.yml up -d --wait\n따로 만든 image를 쓰면 그 image도 다시 만듭니다."

        // 인자는 허용할 주소, 이 컴퓨터의 DB port, 막아야 하는 주소들이다. 한 줄에 "이름=값" 하나를 적는다.
        private val SCRIPT = """
            code() { curl -s -o /dev/null -m 20 -w '%{http_connect}' "$1"; }
            open() { timeout 3 bash -c "</dev/tcp/$1/$2" 2>/dev/null; }
            allowed=$1 port=$2; shift 2
            echo "claude=$(claude --version 2>/dev/null)"
            echo "from container" > created.txt
            echo "git=$(git status --porcelain 2>&1 | head -1)"
            f=.ade-preflight-$$
            touch ~/.gradle/caches/${'$'}f ~/.gradle/wrapper/${'$'}f 2>/dev/null && rm ~/.gradle/caches/${'$'}f ~/.gradle/wrapper/${'$'}f && echo cache=ok
            echo "allowed=$(code "${'$'}allowed")"
            denied=; for url in "$@"; do denied+="$(code "${'$'}url") "; done; echo "denied=${'$'}denied"
            open 1.1.1.1 443 && echo direct=open || echo direct=closed
            host=closed; for name in host.docker.internal gateway.docker.internal 172.17.0.1; do open ${'$'}name ${'$'}port && host=${'$'}name:${'$'}port; done; echo "host=${'$'}host"
            [ -e /var/run/docker.sock ] && echo socket=exists || echo socket=none
        """.trimIndent()
    }
}
