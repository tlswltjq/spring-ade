package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentContainers
import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.ContainerOwner
import com.ade.domain.ContainerSettings
import com.ade.domain.ProjectCatalog
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.UUID
import java.util.concurrent.PriorityBlockingQueue
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.springframework.stereotype.Component
import org.springframework.util.FileSystemUtils
import org.springframework.web.util.HtmlUtils

// docker 명령으로 agent의 container를 띄우고 지운다. image와 network, proxy는 docker/compose.yml에 있다.
@Component
@ConditionalOnWorker
class DockerAgentContainers(
    private val settings: ContainerSettings,
    private val projectCatalog: ProjectCatalog,
    workspaceRoot: WorkspaceRoot,
    // 프로젝트의 설정을 확인하는 일이 쓰는 환경. ade.mode=app일 때만 있다.
    private val verificationRepository: VerificationRepository? = null,
) : AgentContainers, AgentLauncher, BareLauncher {
    private val docker = CommandLine("docker", Duration.ofMinutes(1))
    private val root: Path by lazy { Files.createDirectories(workspaceRoot.path.toAbsolutePath().normalize()) }
    // 쓰고 있지 않은 Gradle volume의 번호. Gradle은 container 여럿이 cache 하나를 함께 쓰는 것을 지원하지 않는다.
    private val freeVolumes = PriorityBlockingQueue((0 until settings.concurrency).toList())
    private val serverId: String by lazy { readOrCreateServerId() }
    private val environments: DockerEnvironments by lazy { DockerEnvironments(settings, docker, root, serverId) }

    override fun verifyEnvironment() {
        val problems: List<String> = environmentProblems()
        check(problems.isEmpty()) {
            "agent를 실행할 환경이 없습니다. docs/guide.md의 \"agent를 실행할 환경\"을 따라 준비해 주세요.\n" + problems.joinToString("\n") { "- $it" }
        }
    }

    // 빠졌거나 잘못된 것 전부. 준비됐으면 비어 있다.
    fun environmentProblems(): List<String> = buildList {
        for (image: String in projectCatalog.findRequiredImages()) {
            docker.inspect(root, "image", image, "{{.Id}}").onFailure { add("image ${image}를 찾지 못했다: ${it.message}") }
        }
        addAll(docker.networkProblems(root, settings.network, settings.proxyHost))
    }

    override fun prepare(runtime: AgentRuntime, cancel: CancelSignal) {
        findPlace(runtime, cancel)
    }

    // 저장소의 container를 띄울 곳. 없으면 만든다. 만들다 취소를 받았으면 null이다.
    fun findPlace(runtime: AgentRuntime, cancel: CancelSignal = CancelSignal()): ContainerPlace? = environments.prepare(runtime, cancel)

    override fun removeUnused() = environments.removeUnused { projectCatalog.findRuntimes() + verificationRepository?.findActiveRuntimes().orEmpty() }

    // image 안에서 명령을 실행한다. 표준 입력과 출력은 돌려준 container의 process로 주고받는다.
    override fun start(
        owner: ContainerOwner,
        workspace: Workspace,
        runtime: AgentRuntime,
        command: List<String>,
        environment: Map<String, String>,
        startupFiles: StartupFiles?,
    ): AgentContainer = start(owner, workspace, runtime, command, environment, startupFiles, isCheck = false)

    override fun startCheck(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, command: List<String>): AgentContainer =
        start(owner, workspace, runtime, command, emptyMap(), startupFiles = null, isCheck = true)

    override fun startBare(owner: ContainerOwner, image: String, command: List<String>, environment: Map<String, String>): AgentContainer {
        // 저장소마다 설치한 것은 필요 없다. 모델의 API에는 공통 network로 연결한다.
        val place: ContainerPlace = checkNotNull(findPlace(AgentRuntime(image)))
        removeLabeled(owner.containerLabels.first())
        val name = "ade-${owner.containerId}"
        val files: Path = writeFiles(name, userId(root), place)
        val process: Process = run(owner, userId(root), place, command, environment, name, mounts = bind(files.resolve("passwd"), "/etc/passwd", readOnly = true))
        return AgentContainer(name, "$image@${place.imageId}", process, docker, files, startupFiles = emptyList(), onRemoved = {})
    }

    private fun start(
        owner: ContainerOwner,
        workspace: Workspace,
        runtime: AgentRuntime,
        command: List<String>,
        environment: Map<String, String>,
        startupFiles: StartupFiles?,
        isCheck: Boolean,
    ): AgentContainer {
        // 이미 있어 확인만 한다(TaskPreparer, ChangeVerifier).
        val place: ContainerPlace = checkNotNull(findPlace(runtime))
        // 서버가 강제로 끝날 때 뜨던 container는 서버를 다시 켠 뒤에 나타날 수 있다. 같은 작업을 이어 갈 때 다시 지운다.
        removeLabeled(owner.containerLabels.first())
        val name = "ade-${owner.containerId}"
        val user: String? = userId(workspace.directory)
        val files: Path = writeFiles(name, user, place)
        // worker마다 container를 하나씩 띄우므로 남는 것이 있다. 작은 번호부터 써서 받아 둔 것을 다시 쓴다.
        val volume: Int = checkNotNull(freeVolumes.poll()) { "함께 띄울 수 있는 container의 수를 넘었습니다." }
        val volumes: String = place.volume + (if (isCheck) "-check" else "") + if (volume == 0) "" else "-${volume + 1}"
        try {
            val startup: List<Path> = startupFiles?.let { writeStartupFiles(files, it) }.orEmpty()
            val startupMount: List<String> = startupFiles?.let { bind(files.resolve(STARTUP), it.directory) }.orEmpty()
            val process: Process = run(owner, user, place, command, environment, name, mounts(workspace, files, volumes) + startupMount)
            // 같은 이름으로 image를 다시 만들 수 있다. 무엇으로 실행했는지는 id로 남긴다.
            return AgentContainer(name, "${runtime.image}@${place.imageId}", process, docker, files, startup, onRemoved = { freeVolumes.add(volume) })
        } catch (e: Exception) {
            freeVolumes.add(volume)
            // 띄우지 못한 container의 인증 정보를 남기지 않는다.
            FileSystemUtils.deleteRecursively(files.resolve(STARTUP))
            throw e
        }
    }

    // 작업 공간과, 받아 둔 라이브러리와, 그것을 받는 도구의 설정.
    private fun mounts(workspace: Workspace, files: Path, volume: String): List<String> = buildList {
        addAll(bind(workspace.directory, "/workspace"))
        addAll(bind(files.resolve("git-link"), "/workspace/.git", readOnly = true))
        addAll(bind(workspace.gitDirectory, "/git", readOnly = true))
        addAll(bind(files.resolve("passwd"), "/etc/passwd", readOnly = true))
        // 받은 파일만 다음 작업과 함께 쓴다. 홈 폴더의 나머지는 container와 함께 사라져서, 남긴 설정이 다음 작업에 적용되지 않는다.
        DOWNLOADS.forEach { (name, directory) ->
            addAll(listOf("--mount", "type=volume,src=$volume-$name,dst=$HOME/$directory"))
        }
        addAll(bind(files.resolve("gradle.properties"), "$HOME/.gradle/gradle.properties", readOnly = true))
        addAll(bind(files.resolve("init.d"), "$HOME/.gradle/init.d", readOnly = true))
        addAll(bind(files.resolve("settings.xml"), "$HOME/.m2/settings.xml", readOnly = true))
    }

    private fun run(
        owner: ContainerOwner,
        user: String?,
        place: ContainerPlace,
        command: List<String>,
        environment: Map<String, String>,
        name: String,
        mounts: List<String>,
    ): Process {
        val arguments: List<String> = buildList {
            addAll(listOf("run", "--rm", "--interactive", "--name", name))
            // 신호를 agent까지 넘기고, agent가 띄운 process를 거둔다.
            add("--init")
            // 서버를 Ctrl+C로 멈추면 docker 명령도 신호를 받는다. container에 넘기면 agent가 끝나, 서버가 agent의 실패로 저장한다. 멈추는 것은 서버만 한다(AgentContainer.signal).
            add("--sig-proxy=false")
            addAll(listOf("--label", "$SERVER_LABEL=$serverId"))
            owner.containerLabels.forEach { addAll(listOf("--label", it)) }
            // 출력은 서버가 읽는다. Docker에 따로 남기지 않는다.
            addAll(listOf("--log-driver", "none"))
            addAll(listOf("--network", place.network))
            addAll(listOf("--cap-drop", "ALL", "--security-opt", "no-new-privileges"))
            addAll(listOf("--memory", settings.memory, "--pids-limit", "4096"))
            user?.let { addAll(listOf("--user", it)) }
            addAll(mounts)

            val proxy = "http://${place.proxyHost}:${place.proxyPort}"
            listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy").forEach { addAll(listOf("--env", "$it=$proxy")) }
            // 저장소의 테스트가 같은 container에 띄운 서버에는 proxy를 거치지 않고 닿는다. Node와 Python은 이 변수를 읽는다. IPv6는 도구마다 적는 법이 다르다.
            listOf("NO_PROXY", "no_proxy").forEach { addAll(listOf("--env", "$it=localhost,127.0.0.1,0.0.0.0,::1,[::1]")) }
            // Maven의 옛 wrapper는 Maven을 받을 때 settings.xml을 읽지 않는다.
            addAll(listOf("--env", "MAVEN_OPTS=" + listOf("http", "https").joinToString(" ") { "-D$it.proxyHost=${place.proxyHost} -D$it.proxyPort=${place.proxyPort}" }))
            // 이름만 적으면 docker가 자기 환경 변수에서 값을 읽는다. 값은 명령의 인자로 남지 않는다.
            environment.keys.forEach { addAll(listOf("--env", it)) }

            add(place.imageId)
            addAll(command)
        }
        return ProcessBuilder(listOf("docker") + arguments)
            .directory(root.toFile())
            .apply { environment().putAll(environment) }
            .start()
    }

    override fun removeAll(): Int {
        val removed: Int = removeLabeled("$SERVER_LABEL=$serverId")
        FileSystemUtils.deleteRecursively(root.resolve("containers"))
        return removed
    }

    // 이 서버가 띄운 container 가운데 그 label이 붙은 것을 지우고 그 수를 돌려준다.
    private fun removeLabeled(label: String): Int {
        fun find(): List<String> = docker
            .run(root, "ps", "--all", "--quiet", "--filter", "label=$SERVER_LABEL=$serverId", "--filter", "label=$label")
            .lines().filter { it.isNotBlank() }
        val found: List<String> = find()
        // Docker가 끝난 container를 스스로 지우는 중이면 실패할 수 있다. 없어졌으면 된 것이다.
        if (found.isNotEmpty()) {
            retry(until = { find().isEmpty() }) { docker.run(root, "rm", "--force", *found.toTypedArray()) }
        }
        return found.size
    }

    // container에 읽기만 하도록 연결할 파일을 만든다.
    private fun writeFiles(name: String, user: String?, place: ContainerPlace): Path {
        val files: Path = Files.createDirectories(root.resolve("containers").resolve(name))
        // worktree의 .git은 서버의 clone을 가리킨다. clone을 넣지 않으려고, 이 작업의 commit만 담은 저장소를 가리키게 바꾼다.
        files.resolve("git-link").writeText("gitdir: /git\n")
        // 사용자의 번호만 있고 이름이 없으면 Java가 홈 폴더를 찾지 못한다.
        files.resolve("passwd").writeText(
            user?.takeIf { it != "0:0" }
                ?.let { "root:x:0:0:root:/root:/bin/bash\nagent:x:$it::$HOME:/bin/bash\n" }
                ?: "root:x:0:0:root:$HOME:/bin/bash\n",
        )
        // Java는 HTTPS_PROXY 환경 변수를 읽지 않는다. Gradle과 Maven의 설정에 적는다.
        files.resolve("gradle.properties").writeText(
            listOf("http", "https").joinToString("") {
                "systemProp.$it.proxyHost=${place.proxyHost}\nsystemProp.$it.proxyPort=${place.proxyPort}\n"
            },
        )
        val initScripts: Path = Files.createDirectories(files.resolve("init.d"))
        settings.mavenCentralMirror?.let { initScripts.resolve("mirror.init.gradle.kts").writeText(mirrorScript(it)) }
        files.resolve("settings.xml").writeText(mavenSettings(place))
        return files
    }

    // 시작할 때만 읽는 파일을 폴더 하나에 만든다. 폴더째 연결해야 서버가 지운 것이 container에서도 사라진다.
    private fun writeStartupFiles(files: Path, startup: StartupFiles): List<Path> {
        val isPosix: Boolean = "posix" in root.fileSystem.supportedFileAttributeViews()
        // 이 컴퓨터의 다른 사용자가 읽지 못하게 만든 뒤에 내용을 쓴다.
        fun onlyOwner(permissions: String): Array<FileAttribute<*>> = if (isPosix) arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))) else emptyArray()
        val directory: Path = Files.createDirectory(files.resolve(STARTUP), *onlyOwner("rwx------"))
        return startup.files.map { (name, content) ->
            val file: Path = Files.createFile(directory.resolve(name), *onlyOwner("rw-------"))
            file.writeText(content)
            file
        }
    }

    private fun mavenSettings(place: ContainerPlace): String {
        val proxies: String = listOf("http", "https").joinToString("\n") {
            "<proxy><id>ade-$it</id><protocol>$it</protocol><host>${place.proxyHost}</host><port>${place.proxyPort}</port><nonProxyHosts>localhost|127.0.0.1</nonProxyHosts></proxy>"
        }
        val mirror: String = settings.mavenCentralMirror?.let { "<mirrors><mirror><id>ade-mirror</id><mirrorOf>central</mirrorOf><url>${HtmlUtils.htmlEscape(it)}</url></mirror></mirrors>" }.orEmpty()
        return "<settings>\n<localRepository>$HOME/.downloads/maven/repository</localRepository>\n<proxies>\n$proxies\n</proxies>\n$mirror\n</settings>\n"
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
    private fun userId(directory: Path): String? {
        if ("unix" !in root.fileSystem.supportedFileAttributeViews()) return null
        val owner: Map<String, Any> = Files.readAttributes(directory, "unix:uid,gid")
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

        // 시작할 때만 읽는 파일을 두는, container마다의 폴더.
        private const val STARTUP = "startup"

        // 받은 것을 남기는 홈 폴더 안의 폴더. 앞은 volume의 이름 뒤에 붙인다. 마지막은 Gradle이 아닌 도구들의 cache다(docker/agent/Dockerfile).
        private val DOWNLOADS: Map<String, String> = mapOf("caches" to ".gradle/caches", "wrapper" to ".gradle/wrapper", "downloads" to ".downloads")
    }
}

// 돌고 있는 container 하나. 다 쓰면 닫는다. 닫으면 멈추지 않은 container도 지운다.
class AgentContainer(
    private val name: String,
    override val image: String,
    override val process: Process,
    private val docker: CommandLine,
    private val files: Path,
    // 시작할 때만 읽는 파일. 서버의 경로다.
    private val startupFiles: List<Path>,
    // container를 지운 뒤에 부른다.
    private val onRemoved: () -> Unit,
) : RunningAgent {
    private var closed = false

    override fun removeStartupFiles() = startupFiles.forEach { Files.deleteIfExists(it) }

    override fun signal(signal: String) {
        // 막 시작해서 container가 아직 없으면 생길 때까지 다시 보낸다.
        retry(until = { !process.isAlive }) { docker.run(files, "kill", "--signal", signal, name) }
    }

    override fun close() {
        if (closed) return
        closed = true
        // 서버가 멈추는 중이면 interrupt가 이미 왔거나 지우는 사이에 온다. 남기면 agent가 token을 계속 쓰므로, 표시를 내려 두고 끝까지 지운다.
        var interrupted: Boolean = Thread.interrupted()
        try {
            while (true) {
                try {
                    remove()
                    break
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            onRemoved()
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun remove() {
        // docker 명령(process)이 먼저 죽어도 container는 계속 돈다. process의 상태와 상관없이 container를 지운다.
        process.destroyForcibly().waitFor()
        // Docker가 끝난 container를 스스로 지우는 중이면 실패할 수 있다. 없어졌으면 된 것이다.
        retry(until = { docker.run(files, "ps", "--all", "--quiet", "--filter", "name=^$name$").isBlank() }) {
            docker.run(files, "rm", "--force", name)
        }
        FileSystemUtils.deleteRecursively(files)
    }
}

private const val RETRIES = 30
private val RETRY_DELAY: Duration = Duration.ofMillis(200)

// Docker가 답하지 않으면 한 번에 1분씩 기다린다. 그동안 worker가 다른 작업을 하지 못하므로 이 시간이 지나면 그만둔다.
private val RETRY_LIMIT: Duration = Duration.ofMinutes(3)

// 실패하면 잠시 뒤 다시 한다. until이 참이면 더 할 필요가 없다. 끝내 안 되면 마지막 예외를 던진다.
// Docker에 닿지 않으면 until도 실패한다. 아직 모르는 것이므로 다시 한다.
private fun retry(until: () -> Boolean, action: () -> Unit) {
    val startedAt: Long = System.nanoTime()
    repeat(RETRIES) { attempt ->
        try {
            action()
            return
        } catch (e: IllegalStateException) {
            val done: Boolean = try {
                until()
            } catch (unknown: IllegalStateException) {
                false
            }
            if (done) return
            if (attempt == RETRIES - 1 || System.nanoTime() - startedAt > RETRY_LIMIT.toNanos()) throw e
            Thread.sleep(RETRY_DELAY)
        }
    }
}
