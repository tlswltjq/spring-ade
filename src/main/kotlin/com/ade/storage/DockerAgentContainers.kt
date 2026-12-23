package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentContainers
import com.ade.domain.ContainerSettings
import com.ade.domain.TaskAttempt
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils

// docker 명령으로 agent의 container를 띄우고 지운다. image와 network, proxy는 docker/compose.yml에 있다.
@Component
@ConditionalOnWorker
class DockerAgentContainers(
    private val settings: ContainerSettings,
    workspaceRoot: WorkspaceRoot,
) : AgentContainers {
    private val docker = CommandLine("docker", Duration.ofMinutes(1))
    private val root: Path by lazy { Files.createDirectories(workspaceRoot.path.toAbsolutePath().normalize()) }
    private val serverId: String by lazy { readOrCreateServerId() }

    override fun verifyEnvironment() {
        try {
            docker.run(root, "image", "inspect", settings.image)
            val network: String = docker.run(
                root, "network", "inspect", settings.network,
                "--format", "{{.Internal}} {{index .Options \"$GATEWAY_MODE\"}}",
            )
            check(network.trim() == "true isolated") { "network ${settings.network}가 밖으로 열려 있다: $network" }
        } catch (e: IllegalStateException) {
            throw IllegalStateException("agent를 실행할 환경이 없습니다. README의 \"agent를 실행할 환경\"을 따라 준비해 주세요.", e)
        }
    }

    // image 안에서 명령을 실행한다. 표준 입력과 출력은 돌려준 container의 process로 주고받는다.
    fun start(attempt: TaskAttempt, workspace: Workspace, command: List<String>): AgentContainer {
        val name = "ade-${attempt.id.value}"
        val files: Path = writeFiles(name, workspace)
        val arguments: List<String> = buildList {
            addAll(listOf("run", "--rm", "--interactive", "--name", name))
            // 신호를 agent까지 넘기고, agent가 띄운 process를 거둔다.
            add("--init")
            addAll(listOf("--label", "$SERVER_LABEL=$serverId"))
            addAll(listOf("--label", "ade.task=${attempt.taskId.value}", "--label", "ade.attempt=${attempt.id.value}"))
            // 출력은 서버가 읽는다. Docker에 따로 남기지 않는다.
            addAll(listOf("--log-driver", "none"))
            addAll(listOf("--network", settings.network))
            addAll(listOf("--cap-drop", "ALL", "--security-opt", "no-new-privileges"))
            addAll(listOf("--memory", settings.memory, "--pids-limit", "4096"))
            userId()?.let { addAll(listOf("--user", it)) }

            addAll(bind(workspace.directory, "/workspace"))
            addAll(bind(files.resolve("git-link"), "/workspace/.git", readOnly = true))
            addAll(bind(workspace.gitDirectory, "/git", readOnly = true))
            addAll(bind(files.resolve("passwd"), "/etc/passwd", readOnly = true))
            addAll(listOf("--mount", "type=volume,src=${settings.loginVolume},dst=$HOME/.claude"))
            addAll(listOf("--mount", "type=volume,src=${settings.gradleVolume},dst=$HOME/.gradle"))
            // 앞선 작업이 volume에 남긴 설정이 다음 작업에 적용되지 않게 서버가 만든 것으로 가린다.
            addAll(bind(files.resolve("claude-settings.json"), "$HOME/.claude/settings.json", readOnly = true))
            addAll(bind(files.resolve("CLAUDE.md"), "$HOME/.claude/CLAUDE.md", readOnly = true))
            addAll(bind(files.resolve("gradle.properties"), "$HOME/.gradle/gradle.properties", readOnly = true))
            addAll(bind(files.resolve("init.d"), "$HOME/.gradle/init.d", readOnly = true))

            val proxy = "http://${settings.proxyHost}:${settings.proxyPort}"
            listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy").forEach { addAll(listOf("--env", "$it=$proxy")) }
            listOf("NO_PROXY", "no_proxy").forEach { addAll(listOf("--env", "$it=localhost,127.0.0.1")) }

            add(settings.image)
            addAll(command)
        }
        val process: Process = ProcessBuilder(listOf("docker") + arguments).directory(root.toFile()).start()
        return AgentContainer(name, process, docker, files)
    }

    override fun removeAll(): Int {
        val ids: List<String> = docker.run(root, "ps", "--all", "--quiet", "--filter", "label=$SERVER_LABEL=$serverId")
            .lines().filter { it.isNotBlank() }
        if (ids.isNotEmpty()) {
            docker.run(root, "rm", "--force", *ids.toTypedArray())
        }
        FileSystemUtils.deleteRecursively(root.resolve("containers"))
        return ids.size
    }

    // container에 읽기만 하도록 연결할 파일을 만든다.
    private fun writeFiles(name: String, workspace: Workspace): Path {
        val files: Path = Files.createDirectories(root.resolve("containers").resolve(name))
        // worktree의 .git은 서버의 clone을 가리킨다. clone을 넣지 않으려고, 이 작업의 commit만 담은 저장소를 가리키게 바꾼다.
        files.resolve("git-link").writeText("gitdir: /git\n")
        // 사용자의 번호만 있고 이름이 없으면 Java가 홈 폴더를 찾지 못한다.
        files.resolve("passwd").writeText(
            userId()?.takeIf { it != "0:0" }
                ?.let { "root:x:0:0:root:/root:/bin/bash\nagent:x:$it::$HOME:/bin/bash\n" }
                ?: "root:x:0:0:root:$HOME:/bin/bash\n",
        )
        files.resolve("claude-settings.json").writeText("{}\n")
        files.resolve("CLAUDE.md").writeText("")
        // Java는 HTTPS_PROXY 환경 변수를 읽지 않는다.
        files.resolve("gradle.properties").writeText(
            listOf("http", "https").joinToString("") {
                "systemProp.$it.proxyHost=${settings.proxyHost}\nsystemProp.$it.proxyPort=${settings.proxyPort}\n"
            },
        )
        val initScripts: Path = Files.createDirectories(files.resolve("init.d"))
        settings.mavenCentralMirror?.let { initScripts.resolve("mirror.init.gradle.kts").writeText(mirrorScript(it)) }
        return files
    }

    // 저장소를 더하지 않고 Maven Central의 주소만 바꾼다. 프로젝트가 저장소를 더하지 못하게 막아 두어도 된다.
    private fun mirrorScript(mirror: String): String =
        """
        fun RepositoryHandler.useMirror() = all {
            if (this is MavenArtifactRepository && url.host in setOf("repo.maven.apache.org", "repo1.maven.org")) {
                setUrl("$mirror")
            }
        }
        beforeSettings {
            pluginManagement.repositories.useMirror()
            dependencyResolutionManagement.repositories.useMirror()
        }
        allprojects {
            buildscript.repositories.useMirror()
            repositories.useMirror()
        }
        """.trimIndent() + "\n"

    // 작업 공간의 주인과 같은 사용자로 실행해야 파일을 고칠 수 있고, 만든 파일을 서버가 지울 수 있다.
    // Windows에는 번호가 없다. Docker Desktop이 권한을 맞춰 주므로 image의 사용자를 그대로 쓴다.
    private fun userId(): String? {
        if ("unix" !in root.fileSystem.supportedFileAttributeViews()) return null
        val owner: Map<String, Any> = Files.readAttributes(root, "unix:uid,gid")
        return "${owner["uid"]}:${owner["gid"]}"
    }

    private fun bind(source: Path, target: String, readOnly: Boolean = false): List<String> =
        listOf("--mount", "type=bind,src=$source,dst=$target" + if (readOnly) ",readonly" else "")

    // 서버를 다시 켜도 같은 값이어야 지난번의 container를 알아본다. 작업 공간 폴더마다 하나다.
    private fun readOrCreateServerId(): String {
        val file: Path = root.resolve("server-id")
        if (!file.exists()) {
            file.writeText(UUID.randomUUID().toString())
        }
        return file.readText()
    }

    companion object {
        private const val HOME = "/home/agent"
        private const val SERVER_LABEL = "ade.server"
        private const val GATEWAY_MODE = "com.docker.network.bridge.gateway_mode_ipv4"
    }
}

// 돌고 있는 container 하나. 다 쓰면 닫는다. 닫으면 멈추지 않은 container도 지운다.
class AgentContainer(
    private val name: String,
    val process: Process,
    private val docker: CommandLine,
    private val files: Path,
) : AutoCloseable {
    // 신호를 container 안의 명령에 보낸다. 예: INT, TERM. 이미 끝났으면 아무것도 하지 않는다.
    fun signal(signal: String) {
        if (process.isAlive) {
            runCatchingFinished { docker.run(files, "kill", "--signal", signal, name) }
        }
    }

    override fun close() {
        if (process.isAlive) {
            runCatchingFinished { docker.run(files, "rm", "--force", name) }
            process.destroy()
        }
        FileSystemUtils.deleteRecursively(files)
    }

    // 확인한 직후에 끝난 container면 docker가 실패한다. 아직 살아 있을 때만 문제다.
    private fun runCatchingFinished(action: () -> Unit) {
        try {
            action()
        } catch (e: IllegalStateException) {
            if (process.isAlive) throw e
        }
    }
}
