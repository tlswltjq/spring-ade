package com.ade.preflight

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import com.ade.domain.AgentRuntime
import com.ade.domain.ResourceType
import com.ade.domain.LocalProjectCatalog
import com.ade.domain.TargetRepository
import com.ade.domain.WorkspaceRoot
import com.ade.storage.CommandLine
import com.ade.storage.DockerAgentContainers
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

// Docker의 버전과 image, network, proxy가 준비됐는지 보고, 준비됐으면 container를 띄워 격리를 확인한다(ContainerProbe).
class DockerCheck(
    private val settings: Settings,
    // 테스트가 바꾼다.
    private val targets: ProbeTargets = ProbeTargets(clis = clis(settings.properties.resources)),
) {
    private val properties: AdeProperties = settings.properties
    private val docker = CommandLine("docker", Duration.ofSeconds(30))
    // 저장소가 없으면 docker/compose.yml의 것만 본다.
    private val runtimes: Set<AgentRuntime> = settings.repositories.map { AdeConfiguration().runtimeOf(it, properties.container) }.toSet().ifEmpty { setOf(AgentRuntime(properties.container.image)) }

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
        if (engine.any { it.level == Level.FAIL }) return engine + skipped("image, network, 격리는 Docker가 준비된 뒤에 확인합니다.")
        val containers = DockerAgentContainers(AdeConfiguration().containerSettings(properties), repositories(), WorkspaceRoot(root))
        val problems: List<Finding> = containers.environmentProblems().map { fail(it, PREPARE) }
        if (problems.isNotEmpty()) return engine + problems + skipped("격리는 위의 것이 준비된 뒤에 확인합니다.")
        val probe = ContainerProbe(root, containers, databasePort(), targets)
        return engine + runtimes.flatMap { probe.run(it) }
    }

    private fun repositories() = LocalProjectCatalog(runtimes.mapIndexed { index, runtime -> TargetRepository("preflight/$index", "main", runtime, checks = emptyList()) })

    private fun engine(root: Path): List<Finding> {
        // client만 있고 server에 연결되지 않으면 실패한다.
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
            memory(memory.toLongOrNull()),
        )
    }

    private fun memory(total: Long?): Finding? {
        val each: Long? = bytes(properties.container.memory)
        // 읽지 못한 값은 docker가 판단한다. 틀렸으면 아래에서 container가 뜨지 않는다.
        if (total == null || each == null || total >= each * properties.worker.concurrency) return null
        return warn(
            "Docker가 쓸 수 있는 memory(${total shr 20}MB)가 agent의 상한(${(each * properties.worker.concurrency) shr 20}MB)보다 작습니다. 큰 빌드가 도중에 죽을 수 있습니다.",
            "ade.container.memory를 줄이거나, WSL이면 Windows의 .wslconfig에서 memory를 늘립니다.",
        )
    }

    // container에서 이 컴퓨터의 DB로 연결되지 않는지도 본다.
    private fun databasePort(): Int =
        Regex("jdbc:mysql://[^/:]+:(\\d+)").find(settings.environment.getProperty("spring.datasource.url").orEmpty())?.groupValues?.get(1)?.toInt() ?: 3306

    companion object {
        private const val ENGINE = 28
        private const val INSTALL = "Docker Desktop을 켭니다. WSL이면 Docker Desktop의 Settings > Resources > WSL integration에서 이 배포판을 켭니다. Linux면 sudo systemctl start docker입니다."

        // 적어 둔 자원으로 돌릴 수 있는 CLI. 적은 자원이 없으면 Claude Code를 본다.
        fun clis(resources: List<AdeProperties.Resource>): List<AgentCli> =
            resources.map {
                when (it.type) {
                    ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.ANTHROPIC_API_KEY -> AgentCli.CLAUDE
                    ResourceType.CODEX_SUBSCRIPTION -> AgentCli.CODEX_CHATGPT
                    ResourceType.OPENAI_API_KEY -> AgentCli.CODEX
                }
            }.distinct().ifEmpty { listOf(AgentCli.CLAUDE) }

        // docker run --memory가 받는 값. 예: 4g, 1.5g, 6gb, 512m
        fun bytes(memory: String): Long? {
            val (amount: String, unit: String) = Regex("(\\d+(?:\\.\\d+)?) ?([bkmg]?)i?b?").matchEntire(memory.lowercase())?.destructured ?: return null
            return (amount.toDouble() * (1L shl when (unit) { "k" -> 10; "m" -> 20; "g" -> 30; else -> 0 })).toLong()
        }
    }
}

const val PREPARE = "docker compose -f docker/compose.yml build agent proxy\ndocker compose -f docker/compose.yml up -d --wait\n따로 만든 image를 쓰면 그 image도 다시 만듭니다."
