package com.ade.storage

import com.ade.domain.AgentResource
import com.ade.domain.CodexLoginSettings
import com.ade.domain.RotatingSecrets
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.exists
import kotlin.io.path.readText
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 서버에서 `codex login`으로 만든 ChatGPT 로그인. 자원마다 폴더가 하나이고, 그 안의 auth.json에 token이 있다.
// Codex CLI가 정한 형식이고 ADE는 읽기만 한다: https://learn.chatgpt.com/docs/auth/ci-cd-auth
// 갱신 token은 이 폴더 밖으로 나가지 않는다. agent의 container에는 접근 token만 든 사본을 넘기고(CodexLogin.forAgent),
// 갱신은 저장소와 prompt가 없는 container에서 Codex CLI가 한다(CodexLoginRefresher).
@Component
class CodexLogins(
    // 자원의 이름과 로그인 폴더.
    private val directories: Map<String, Path>,
    private val refresher: CodexLoginRefresher,
    private val clock: Clock,
    private val jsonMapper: JsonMapper = JsonMapper(),
) : RotatingSecrets {
    @Autowired
    constructor(settings: CodexLoginSettings, clock: Clock, jsonMapper: JsonMapper) :
        this(settings.directories, DockerCodexLoginRefresher(settings.image, jsonMapper = jsonMapper), clock, jsonMapper)

    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 같은 폴더를 둘이 함께 갱신하면 갱신 token이 어긋난다.
    private val lock = ReentrantLock()

    // 저장하거나 보여 줄 글에서 가릴 token. 갱신하기 전의 것도 만료될 때까지는 쓸 수 있어 지우지 않는다.
    // 서버가 켜질 때와 실행하기 전마다 읽은 것이다. 새 값이 생겼을 때만 목록을 바꾼다.
    @Volatile
    private var secrets: List<String> = emptyList()

    init {
        directories.values.forEach { directory ->
            try {
                read(directory)
            } catch (e: CodexLoginException) {
                // 아직 로그인하지 않았다. 실행할 때 알린다.
            }
        }
    }

    override fun find(): List<String> = secrets

    // 그 자원의 로그인. 없거나 읽지 못하면 CodexLoginException이다. 갱신하지 않는다.
    fun find(name: String): CodexLogin = read(directoryOf(name))

    // 그 자원으로 한 번 실행할 때 agent의 container에 넣을 auth.json의 내용. 접근 token이 실행하는 동안 만료될 것 같으면 먼저 갱신한다.
    // 로그인이 없거나 갱신하지 못해 쓸 수 없으면 CodexLoginException이다.
    fun prepare(resource: AgentResource, timeLimit: Duration): String = lock.withLock {
        val directory: Path = directoryOf(resource.name)
        val found: CodexLogin = read(directory)
        if (found.lastsUntil(clock.instant() + timeLimit + MARGIN)) return found.forAgent(jsonMapper)
        try {
            refresher.refresh(directory)
        } catch (e: IllegalStateException) {
            // 접근 token이 아직 남아 있으면 그것으로 실행한다. 다음에 다시 갱신한다.
            log.warn("Codex의 로그인을 갱신하지 못했다: resource={}, {}", resource.name, withoutSecrets(e.message.orEmpty()))
        }
        val refreshed: CodexLogin = read(directory)
        // 만료를 읽을 수 없는 token은 갱신됐는지 알 수 없다. 그대로 쓰고, 거절되면 실행이 실패로 끝난다.
        if (refreshed.expiresAt != null && !refreshed.lastsUntil(clock.instant() + MIN_LEFT)) {
            throw CodexLoginException("ChatGPT 로그인이 만료됐고 갱신하지 못했습니다. $LOGIN_AGAIN")
        }
        refreshed.forAgent(jsonMapper)
    }

    private fun directoryOf(name: String): Path = directories[name] ?: throw CodexLoginException("자원 ${name}의 로그인 폴더(login-directory)가 설정에 없습니다.")

    private fun read(directory: Path): CodexLogin {
        val file: Path = directory.resolve(FILE)
        if (!file.exists()) throw CodexLoginException("ChatGPT 로그인이 없습니다. $LOGIN_AGAIN")
        val root: JsonNode = try {
            jsonMapper.readTree(file.readText())
        } catch (e: IOException) {
            throw CodexLoginException("로그인 파일($file)을 읽을 수 없습니다. 서버를 실행한 사용자가 읽을 수 있는지 확인해 주세요.")
        } catch (e: JacksonException) {
            throw CodexLoginException("로그인 파일($file)이 Codex가 쓴 모양이 아닙니다. $LOGIN_AGAIN")
        }
        val login: CodexLogin = CodexLogin.from(root, jsonMapper)
            // API key로 로그인한 파일에는 token이 없다.
            ?: throw CodexLoginException("로그인 파일($file)이 ChatGPT로 로그인한 것이 아닙니다. $LOGIN_AGAIN")
        remember(login)
        return login
    }

    // 로그에 적을 글. Codex가 돌려준 오류에 token이 섞였을 수 있다. 아는 token과 JWT처럼 생긴 것을 가린다.
    private fun withoutSecrets(text: String): String = secrets.fold(text) { masked, secret -> masked.replace(secret, "***") }.replace(JWT, "***")

    private fun remember(login: CodexLogin) {
        val found: List<String> = login.secrets.filter { it !in secrets }
        if (found.isNotEmpty()) synchronized(this) { secrets = (secrets + found).distinct() }
    }

    companion object {
        const val FILE = "auth.json"

        // 사람이 서버에서 하는 일. deploy/ade와 docs/guide.md에 방법이 있다.
        const val LOGIN_AGAIN = "서버에서 Codex에 다시 로그인해 주세요(sudo ade codex-login, docs/guide.md의 \"ChatGPT 구독으로 Codex 실행하기\")."

        // 제한 시간이 끝난 뒤에도 정리하는 동안 요청이 나갈 수 있다.
        private val MARGIN: Duration = Duration.ofMinutes(5)

        // 갱신한 뒤에도 이만큼 남지 않았으면 시작하지 않는다.
        private val MIN_LEFT: Duration = Duration.ofMinutes(2)

        // 점으로 나뉜 세 부분의 JWT.
        private val JWT = Regex("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
    }
}

// auth.json 하나에서 읽은 것.
class CodexLogin(
    private val authMode: String?,
    private val idToken: String?,
    private val accessToken: String,
    private val refreshToken: String?,
    private val accountId: String?,
    private val lastRefresh: String?,
    // 접근 token이 만료되는 시각. token이 JWT가 아니라 읽지 못했으면 없다.
    val expiresAt: Instant?,
) {
    // 접근 token이 그때까지 쓸 수 있는 것이 확실한지.
    fun lastsUntil(time: Instant): Boolean = expiresAt != null && expiresAt >= time

    // 글에 섞이면 가릴 것. JWT의 첫 부분(서명 방식)은 모든 token이 같아서 뺀다.
    val secrets: List<String>
        get() = listOfNotNull(idToken, accessToken, refreshToken).filter { it.isNotBlank() }.map { if (isJwt(it)) it.substringAfter('.') else it }

    // agent의 container에 넣을 사본. 갱신 token이 없어, 새 접근 token을 받을 수 없다.
    // 아는 값만 옮긴다. Codex가 뒤에 더한 값이 무엇인지 모르고 넘기지 않는다.
    fun forAgent(jsonMapper: JsonMapper): String = jsonMapper.writeValueAsString(
        mapOf(
            "auth_mode" to (authMode ?: CHATGPT),
            // ChatGPT로 로그인한 파일에 API key가 함께 남아 있을 수 있다.
            "OPENAI_API_KEY" to null,
            "tokens" to mapOf("id_token" to idToken, "access_token" to accessToken, "refresh_token" to "", "account_id" to accountId),
            "last_refresh" to lastRefresh,
        ),
    )

    companion object {
        private const val CHATGPT = "chatgpt"

        // ChatGPT로 로그인한 것이 아니면 null이다.
        fun from(root: JsonNode, jsonMapper: JsonMapper): CodexLogin? {
            val tokens: JsonNode = root.path("tokens")
            val accessToken: String = tokens.text("access_token")?.ifBlank { null } ?: return null
            val mode: String? = root.text("auth_mode")
            if (mode != null && mode != CHATGPT) return null
            return CodexLogin(mode, tokens.text("id_token"), accessToken, tokens.text("refresh_token"), tokens.text("account_id"), root.text("last_refresh"), expiryOf(accessToken, jsonMapper))
        }

        private fun isJwt(token: String): Boolean = token.startsWith("eyJ") && token.count { it == '.' } == 2

        // JWT의 가운데 부분에 만료 시각(exp, 초)이 있다. 서명은 확인하지 않는다. 언제 갱신할지만 정한다.
        private fun expiryOf(token: String, jsonMapper: JsonMapper): Instant? {
            if (!isJwt(token)) return null
            return try {
                val claims: JsonNode = jsonMapper.readTree(Base64.getUrlDecoder().decode(token.split('.')[1]))
                claims.path("exp").takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()?.takeIf { it in 0..MAX_EPOCH_SECOND }?.let { Instant.ofEpochSecond(it) }
            } catch (e: IllegalArgumentException) {
                null
            } catch (e: JacksonException) {
                null
            }
        }

        private fun JsonNode.text(name: String): String? = path(name).takeIf { it.isString }?.asString()

        // 9999년. 이보다 큰 값은 초가 아니다.
        private const val MAX_EPOCH_SECOND = 253_402_300_799L
    }
}

// 로그인을 쓸 수 없다. message는 사람에게 보여 줄 이유와 할 일이다. token은 들어 있지 않다.
class CodexLoginException(message: String) : RuntimeException(message)

// 로그인 폴더의 token을 갱신한다. 하지 못했으면 IllegalStateException이다.
fun interface CodexLoginRefresher {
    fun refresh(directory: Path)
}

// agent의 image에 든 Codex CLI에 갱신을 시킨다. ADE가 OpenAI의 로그인 서버를 직접 부르지 않는다.
// 이 container에는 저장소도 prompt도 없고 모델도 부르지 않는다. 그래서 갱신 token이 든 폴더를 그대로 연결한다.
// 로그인 서버는 agent의 proxy가 허용하지 않는 주소라, agent의 network가 아니라 Docker의 기본 network로 나간다.
class DockerCodexLoginRefresher(
    // 설정의 ade.container.image. 저장소마다 설치한 image는 쓰지 않는다.
    private val image: String,
    private val network: String = "bridge",
    // 테스트가 갱신할 주소를 바꾼다.
    private val environment: Map<String, String> = emptyMap(),
    private val jsonMapper: JsonMapper = JsonMapper(),
    private val limit: Duration = Duration.ofMinutes(1),
) : CodexLoginRefresher {
    private val docker = CommandLine("docker", Duration.ofSeconds(30))

    override fun refresh(directory: Path) {
        val folder: Path = directory.toAbsolutePath().normalize()
        val name = "ade-codex-login-${UUID.randomUUID()}"
        val arguments: List<String> = buildList {
            addAll(listOf("run", "--rm", "--interactive", "--init", "--name", name, "--log-driver", "none"))
            addAll(listOf("--network", network, "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--memory", "1g", "--pids-limit", "512"))
            // 폴더의 주인으로 실행해야 고친 파일을 서버가 읽는다.
            userId(folder)?.let { addAll(listOf("--user", it)) }
            addAll(listOf("--mount", "type=bind,src=$folder,dst=$CODEX_HOME"))
            environment.forEach { (key, value) -> addAll(listOf("--env", "$key=$value")) }
            // image의 시작 명령(테스트용 DB)은 필요 없다.
            addAll(listOf("--entrypoint", "codex", image, "app-server"))
        }
        val process: Process = try {
            ProcessBuilder(listOf("docker") + arguments).directory(folder.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (e: IOException) {
            throw IllegalStateException("docker 명령을 실행하지 못했다: ${e.message}")
        }
        try {
            val conversation: CompletableFuture<Unit> = CompletableFuture.supplyAsync { converse(process) }
            conversation.get(limit.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw IllegalStateException("${limit.toSeconds()}초 안에 끝나지 않았다")
        } catch (e: ExecutionException) {
            throw IllegalStateException(e.cause?.message ?: "Codex가 답하지 않았다")
        } finally {
            process.destroyForcibly()
            try {
                // docker 명령이 먼저 죽어도 container는 계속 돈다.
                docker.run(folder, "rm", "--force", name)
            } catch (e: IllegalStateException) {
                // 이미 없다.
            }
        }
    }

    // 연결을 열고 계정을 읽으면서 갱신을 시킨다. 답에는 token이 없다.
    private fun converse(process: Process) {
        process.outputStream.bufferedWriter().use { writer ->
            val reader = process.inputReader()
            fun send(message: Map<String, Any?>) {
                writer.write(jsonMapper.writeValueAsString(message))
                writer.newLine()
                writer.flush()
            }
            fun answerTo(id: Int): JsonNode {
                while (true) {
                    val line: String = reader.readLine() ?: throw IllegalStateException("Codex가 답하기 전에 끝났다")
                    val message: JsonNode = try {
                        jsonMapper.readTree(line)
                    } catch (e: JacksonException) {
                        continue
                    }
                    if (!message.has("method") && message.path("id").asInt(0) == id) return message
                }
            }
            send(mapOf("id" to INITIALIZE, "method" to "initialize", "params" to mapOf("clientInfo" to mapOf("name" to "ade", "version" to "1"))))
            answerTo(INITIALIZE)
            send(mapOf("method" to "initialized"))
            send(mapOf("id" to READ_ACCOUNT, "method" to "account/read", "params" to mapOf("refreshToken" to true)))
            val error: JsonNode = answerTo(READ_ACCOUNT).path("error")
            if (!error.isMissingNode) throw IllegalStateException("Codex가 갱신하지 못했다: ${error.path("message").asString("").take(MAX_LOGGED_LENGTH)}")
        }
        // 입력을 닫으면 codex가 끝난다. 고친 파일은 답하기 전에 썼다.
        process.waitFor(EXIT_WAIT.toMillis(), TimeUnit.MILLISECONDS)
    }

    // Windows에는 번호가 없다. Docker Desktop이 권한을 맞춰 준다.
    private fun userId(directory: Path): String? {
        if ("unix" !in directory.fileSystem.supportedFileAttributeViews()) return null
        val owner: Map<String, Any> = Files.readAttributes(directory, "unix:uid,gid")
        return "${owner["uid"]}:${owner["gid"]}"
    }

    companion object {
        // image가 정한 Codex의 폴더(docker/agent/Dockerfile의 CODEX_HOME).
        const val CODEX_HOME = "/home/agent/.codex"

        private const val INITIALIZE = 1
        private const val READ_ACCOUNT = 2
        private const val MAX_LOGGED_LENGTH = 300
        private val EXIT_WAIT: Duration = Duration.ofSeconds(10)
    }
}
