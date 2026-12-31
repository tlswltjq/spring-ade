package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.ContainerSettings
import com.ade.domain.TaskPreparationException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory

// agent의 container를 띄우는 곳. 저장소가 적은 것(setup, allowed-hosts)에 따라 다르다.
class ContainerPlace(
    val imageId: String,
    val network: String,
    // container의 이름이다.
    val proxyHost: String,
    val proxyPort: Int,
    // 받은 것을 남기는 volume의 이름의 앞부분.
    val volume: String,
)

// 저장소가 적은 것을 설치하고, 그 저장소에 허용한 주소로만 이어 주는 proxy를 띄운다. 적지 않은 저장소는 docker/compose.yml의 것을 쓴다.
// 설치는 agent의 container에서 하지 않는다. 거기에는 root 권한과 밖으로 나가는 길이 없고, agent가 바꿔 둔 도구를 다음 작업과 검증이 쓰게 된다.
class DockerEnvironments(
    private val settings: ContainerSettings,
    private val docker: CommandLine,
    // docker 명령을 실행하는 폴더.
    private val root: Path,
    private val serverId: String,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val slowDocker = CommandLine("docker", Duration.ofMinutes(10))
    // image의 이름마다 하나다. 같은 것을 두 작업이 함께 설치하지 않고, 다른 것을 설치하는 작업은 기다리지 않는다.
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    // 없는 것을 만든다. 기다리는 중에 취소를 받았으면 null이다.
    fun prepare(runtime: AgentRuntime, cancel: CancelSignal): ContainerPlace? {
        val base: String = docker.inspect(root, "image", runtime.image, "{{.Id}}").getOrThrow()
        val image: String = if (runtime.setup == null) base else installOnce(base, runtime.setup, cancel) ?: return null
        val volume: String = settings.gradleVolume + if (runtime.isShared) "" else "-${hash(runtime.toString())}"
        if (runtime.allowedHosts == null) return ContainerPlace(image, settings.network, settings.proxyHost, settings.proxyPort, volume)
        startProxy(runtime.allowedHosts)
        return ContainerPlace(image, networkOf(runtime.allowedHosts), proxyOf(runtime.allowedHosts), PROXY_PORT, volume)
    }

    private fun installOnce(base: String, setup: String, cancel: CancelSignal): String? {
        val lock: ReentrantLock = locks.computeIfAbsent(tagOf(base, setup)) { ReentrantLock() }
        while (!lock.tryLock(1, TimeUnit.SECONDS)) if (cancel.isReceived) return null
        try {
            return findImage(tagOf(base, setup)) ?: install(base, setup, cancel)
        } finally {
            lock.unlock()
        }
    }

    // 설정에서 빠졌거나 바탕이 되는 image가 바뀐 것을 지운다. 지우지 못해도 다음에 켤 때 다시 한다. 받은 라이브러리(volume)는 두고 간다.
    // references는 지우면 안 되는 실행 환경이다. 지우는 사이에 새로 쓰려는 일이 생길 수 있어, 하나를 지울 때마다 만드는 쪽(prepare)과 같은 것을 잠그고 다시 읽는다.
    // 쓰려는 일은 DB에 먼저 적고 prepare를 부른다. 지우기 전에 적었으면 여기서 보이고, 지운 뒤면 prepare가 다시 만든다.
    fun removeUnused(references: () -> Set<AgentRuntime>) {
        fun hosts(): List<Set<String>> = references().mapNotNull { it.allowedHosts }
        remove("ps", "{{.ID}} {{.Names}}", PROXY_LABEL, isUsed = { name -> hosts().any { proxyOf(it) == name } }, "rm", "--force") { _, action -> synchronized(this, action) }
        remove("network ls", "{{.ID}} {{.Name}}", PROXY_LABEL, isUsed = { name -> hosts().any { networkOf(it) == name } }, "network", "rm") { _, action -> synchronized(this, action) }
        remove("image ls", "{{.ID}} {{.Repository}}:{{.Tag}}", SERVER_LABEL, isUsed = { it in tagsOf(references()) }, "image", "rm") { tag, action ->
            val lock: ReentrantLock = locks.computeIfAbsent(tag) { ReentrantLock() }
            lock.lockInterruptibly()
            try {
                action()
            } finally {
                lock.unlock()
            }
        }
    }

    private fun tagsOf(runtimes: Set<AgentRuntime>): Set<String> = runtimes.mapNotNull { runtime ->
        runtime.setup?.let { setup -> docker.inspect(root, "image", runtime.image, "{{.Id}}").getOrNull()?.let { tagOf(it, setup) } }
    }.toSet()

    private fun remove(list: String, format: String, label: String, isUsed: (String) -> Boolean, vararg command: String, locking: (String, () -> Unit) -> Unit) {
        val all: Array<String> = if (list == "ps") arrayOf("--all") else emptyArray()
        docker.run(root, *list.split(" ").toTypedArray(), *all, "--filter", "label=$label=$serverId", "--format", format).lines()
            .filter { it.isNotBlank() }
            .forEach { found ->
                val name: String = found.substringAfter(" ")
                locking(name) { if (!isUsed(name)) remove(found, *command) }
            }
    }

    private fun remove(found: String, vararg command: String) {
        try {
            slowDocker.run(root, *command, found.substringBefore(" "))
            log.info("쓰지 않는 실행 환경을 지웠다: {}", found)
        } catch (e: IllegalStateException) {
            log.warn("쓰지 않는 실행 환경을 지우지 못했다: {}, {}", found, e.message)
        }
    }

    private fun findImage(tag: String): String? = docker.inspect(root, "image", tag, "{{.Id}}").getOrNull()

    // container를 하나 띄워 root로 설치하고, 끝난 container를 image로 남긴다. 저장소의 코드와 token은 넣지 않는다.
    private fun install(base: String, setup: String, cancel: CancelSignal): String? {
        val name = "ade-setup-${UUID.randomUUID()}"
        log.info("저장소의 실행 환경을 설치한다: {}", setup)
        val files: Path = Files.createDirectories(root.resolve("containers").resolve(name))
        val output: Path = files.resolve("output.txt")
        val process: Process = ProcessBuilder(
            "docker", "run", "--name", name, "--init", "--sig-proxy=false", "--label", "$SERVER_LABEL=$serverId", "--log-driver", "none",
            "--memory", settings.memory, "--pids-limit", "4096", "--user", "0:0", "--entrypoint", "/opt/setup/run.sh", base, setup,
        ).directory(root.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        // 서버가 멈추거나 취소를 받아도 닫으면서 지운다.
        AgentContainer(name, base, process, docker, files, startupFiles = emptyList(), onRemoved = {}).use { container ->
            process.outputStream.close()
            val finished: Boolean = container.waitFor(SETUP_LIMIT, cancel)
            if (!finished && cancel.isReceived) return null
            val problem: String? = if (!finished) "${SETUP_LIMIT.toMinutes()}분 안에 끝나지 않았습니다" else process.exitValue().takeIf { it != 0 }?.let { "exit $it" }
            if (problem != null) throw SetupFailedException(problem, String(Files.readAllBytes(output), Charsets.UTF_8).trim().takeLast(MAX_OUTPUT_LENGTH))
            return commit(name, base, tagOf(base, setup))
        }
    }

    // 설치하느라 바꿔 띄운 것(명령, 사용자)은 바탕의 것으로 되돌린다.
    private fun commit(container: String, base: String, tag: String): String {
        val (entrypoint: String, command: String, user: String) =
            docker.inspect(root, "image", base, "{{json .Config.Entrypoint}}\n{{json .Config.Cmd}}\n{{.Config.User}}.").getOrThrow().lines()
        val changes: List<String> = listOf("ENTRYPOINT ${orEmpty(entrypoint)}", "CMD ${orEmpty(command)}", "USER ${user.removeSuffix(".").ifEmpty { "root" }}")
        slowDocker.run(root, "commit", *changes.flatMap { listOf("--change", it) }.toTypedArray(), container, tag)
        return checkNotNull(findImage(tag)) { "설치한 것을 남기지 못했다: $tag" }
    }

    private fun orEmpty(json: String): String = if (json == "null") "[]" else json

    // 이미 돌고 있으면 그대로 둔다. proxy의 image를 새로 만들었으면 다시 띄운다. 서버와 preflight가 함께 띄우지 않게 파일도 잠근다.
    @Synchronized
    private fun startProxy(hosts: Set<String>) {
        FileChannel.open(root.resolve("proxies.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { file ->
            file.lock()
            startLocked(hosts)
        }
    }

    private fun startLocked(hosts: Set<String>) {
        val network: String = networkOf(hosts)
        val proxy: String = proxyOf(hosts)
        if (docker.inspect(root, "network", network, "{{.Id}}").isFailure) {
            docker.run(root, "network", "create", "--internal", "--opt", "$GATEWAY_MODE=isolated", "--label", "$PROXY_LABEL=$serverId", network)
        }
        // image와 밖으로 나가는 network는 docker/compose.yml의 proxy와 같은 것을 쓴다.
        val shared: List<String> = docker.inspect(root, "container", settings.proxyHost, "{{.Config.Image}}{{range \$name, \$_ := .NetworkSettings.Networks}} {{\$name}}{{end}}").getOrThrow().split(" ")
        // 다시 만들면 전의 image는 지워질 수 있어, 돌고 있는 container의 id가 아니라 이름으로 찾는다.
        val image: String = docker.inspect(root, "image", shared.first(), "{{.Id}}").getOrThrow()
        val outside: String = checkNotNull(shared.drop(1).find { it != settings.network }) { "${settings.proxyHost}가 밖으로 나가는 network에 연결되어 있지 않다" }
        val isRunning: Boolean = docker.inspect(root, "container", proxy, "{{.State.Running}} {{.Image}}").getOrNull() == "true $image"
        if (!isRunning || docker.networkProblems(root, network, proxy).isNotEmpty()) {
            // 없으면 아무 일도 없다.
            docker.run(root, "rm", "--force", proxy)
            docker.run(
                root, "run", "--detach", "--name", proxy, "--restart", "unless-stopped", "--cap-drop", "ALL", "--label", "$PROXY_LABEL=$serverId",
                "--network", outside, "--env", "ADE_EXTRA_ALLOWED_HOSTS=${hosts.sorted().joinToString(" ")}", image,
            )
            docker.run(root, "network", "connect", network, proxy)
            val problems: List<String> = docker.networkProblems(root, network, proxy)
            check(problems.isEmpty()) { problems.joinToString() }
        }
        waitUntilHealthy(proxy)
    }

    private fun waitUntilHealthy(proxy: String) {
        repeat(HEALTH_CHECKS) {
            if (docker.inspect(root, "container", proxy, "{{.State.Health.Status}}").getOrThrow() == "healthy") return
            Thread.sleep(HEALTH_DELAY)
        }
        error("${proxy}가 준비되지 않았다. docker logs ${proxy}를 본다")
    }

    // 이름마다 이 서버의 id도 넣는다. 한 컴퓨터의 다른 서버가 같은 것을 적어도, 저마다 만들고 지운다.
    private fun tagOf(base: String, setup: String): String = "ade-setup:${hash("$serverId\n$base\n$setup")}"

    private fun networkOf(hosts: Set<String>): String = "${settings.network}-${hashOf(hosts)}"

    private fun proxyOf(hosts: Set<String>): String = "${settings.proxyHost}-${hashOf(hosts)}"

    private fun hashOf(hosts: Set<String>): String = hash("$serverId\n${hosts.sorted().joinToString()}")

    private fun hash(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray())).take(12)

    companion object {
        // docker/proxy/squid.conf가 듣는 port.
        private const val PROXY_PORT = 3128
        private const val PROXY_LABEL = "ade.proxy"
        private const val MAX_OUTPUT_LENGTH = 2000
        private const val HEALTH_CHECKS = 60
        private val HEALTH_DELAY: Duration = Duration.ofMillis(500)
        private val SETUP_LIMIT: Duration = Duration.ofMinutes(30)
    }
}

// 저장소의 설치 명령이 실패했다. 출력에는 서버의 설정에 적은 것이 섞일 수 있어, 이슈에 보이는 실패 이유에는 넣지 않는다.
class SetupFailedException(problem: String, output: String) : TaskPreparationException(
    "저장소의 실행 환경을 설치하지 못했습니다(ade.repositories나 ade.setup-profiles의 setup): $problem. 명령의 출력은 서버의 로그에 있습니다.",
    "저장소의 실행 환경을 설치하지 못했습니다(ade.repositories나 ade.setup-profiles의 setup): $problem\n$output",
)

const val SERVER_LABEL = "ade.server"
private const val GATEWAY_MODE = "com.docker.network.bridge.gateway_mode_ipv4"

fun CommandLine.inspect(directory: Path, type: String, name: String, format: String): Result<String> = try {
    Result.success(run(directory, type, "inspect", name, "--format", format).trim())
} catch (e: IllegalStateException) {
    Result.failure(e)
}

// network가 밖으로 열려 있거나 거기에 proxy가 없으면 그 이유들이다.
fun CommandLine.networkProblems(directory: Path, network: String, proxy: String): List<String> =
    inspect(directory, "network", network, "{{.Internal}} {{index .Options \"$GATEWAY_MODE\"}}{{range .Containers}} {{.Name}}{{end}}").fold(
        onSuccess = { found ->
            listOfNotNull(
                "network ${network}가 밖으로 열려 있다: $found".takeIf { !found.startsWith("true isolated") },
                "${proxy}가 network ${network}에서 돌고 있지 않다".takeIf { proxy !in found.split(" ") },
            )
        },
        onFailure = { listOf("network ${network}를 찾지 못했다: ${it.message}") },
    )
