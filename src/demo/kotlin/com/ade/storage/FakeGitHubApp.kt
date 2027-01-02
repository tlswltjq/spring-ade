package com.ade.storage

import com.ade.answerGit
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.SignatureException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 이 컴퓨터에 띄운 가짜 GitHub. 비공개 저장소 여럿, GitHub App과 그 설치, 로그인을 흉내 낸다. REST API, git, 화면의 주소가 모두 url 하나다.
// token은 GitHub처럼 본다: 끝났거나 모르는 것은 401, 고르지 않은 저장소는 404, 받지 않은 권한은 403이다.
class FakeGitHubApp(
    // 저장소를 둘 폴더. 비어 있어야 한다.
    private val root: Path,
    address: InetSocketAddress = InetSocketAddress("127.0.0.1", 0),
    val appId: Long = 4242,
    val slug: String = "ade-test",
    val clientId: String = "fake-client-id",
    val clientSecret: String = "fake-client-secret",
) : AutoCloseable {
    private val server: HttpServer = HttpServer.create(address, 0)
    val url: String = "http://127.0.0.1:${server.address.port}"

    private val json: JsonMapper = JsonMapper.builder().build()
    private val git = CommandLine("git", Duration.ofMinutes(1), USER)
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val nextId = AtomicLong(1)

    private val installations: MutableMap<Long, Installation> = ConcurrentHashMap()
    private val repositories: MutableMap<Long, Repository> = ConcurrentHashMap()

    // 이름이 바뀐 저장소의 옛 이름. 다른 저장소가 그 이름을 쓰기 시작하면 없앤다.
    private val oldNames: MutableMap<String, Long> = ConcurrentHashMap()
    private val installationTokens: MutableMap<String, InstallationGrant> = ConcurrentHashMap()
    private val users: MutableMap<Long, User> = ConcurrentHashMap()
    private val userTokens: MutableMap<String, UserGrant> = ConcurrentHashMap()
    private val refreshTokens: MutableMap<String, Long> = ConcurrentHashMap()
    private val codes: MutableMap<String, Code> = ConcurrentHashMap()

    // 받은 요청과 답한 상태. 예: "GET /repos/octo/first/pulls/1 404". query는 적지 않는다.
    val requests: MutableList<String> = CopyOnWriteArrayList()

    // 새로 준 설치 token을 쓸 수 있는 시간.
    @Volatile
    var tokenLifetime: Duration = Duration.ofHours(1)

    // 새로 준 사용자 token을 쓸 수 있는 시간.
    @Volatile
    var userTokenLifetime: Duration = Duration.ofHours(8)

    // 로그인 화면에서 로그인할 사람. 없으면 처음 더한 사람이다.
    @Volatile
    var signedInUser: Long? = null

    // App을 설치하는 화면에서 누를 설치와, 설치한 뒤에 돌아갈 주소(App의 Setup URL).
    @Volatile
    var installing: Long? = null

    @Volatile
    var setupUrl: String? = null

    // 요청마다 답하기 전에 할 일. false면 처리하지 않는다. 그때는 스스로 답하거나 연결을 끊는다.
    @Volatile
    var intercept: (HttpExchange) -> Boolean = { true }

    init {
        server.createContext("/") { exchange ->
            try {
                if (intercept(exchange)) route(exchange, exchange.requestURI.path)
            } catch (e: Refused) {
                if (e.status == 401) exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"GitHub\"")
                exchange.answer(e.status, mapOf("message" to e.message))
            } catch (e: Exception) {
                e.printStackTrace()
                // 이미 답하기 시작했으면 연결만 끊는다.
                if (exchange.responseCode == -1) exchange.sendResponseHeaders(500, -1)
            } finally {
                requests += "${exchange.requestMethod} ${exchange.requestURI.path} ${exchange.responseCode}"
                exchange.close()
            }
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
    }

    // ---- 사람이 GitHub에서 하는 일

    // 계정 하나에 App을 설치한다. 설치의 id를 돌려준다.
    fun install(account: String, accountId: Long = nextId.incrementAndGet(), id: Long = nextId.incrementAndGet()): Long {
        installations[id] = Installation(id, accountId, account)
        return id
    }

    // App의 설정에서 그 권한을 빠뜨리고 만들었다.
    fun grantChecks(installationId: Long) {
        installations.getValue(installationId).permissions += "checks" to "write"
    }

    fun withoutPermission(installationId: Long, name: String) {
        installations.getValue(installationId).let { it.permissions -= name }
    }

    fun suspend(installationId: Long) {
        installations.getValue(installationId).suspendedAt = Instant.now()
    }

    fun unsuspend(installationId: Long) {
        installations.getValue(installationId).suspendedAt = null
    }

    fun uninstall(installationId: Long) {
        installations.remove(installationId)
        repositories.values.filter { it.installationId == installationId }.forEach { it.installationId = null }
    }

    // 저장소를 만들고 설치가 볼 수 있게 한다. main에 README.md와 files가 있다. 이름의 앞부분은 설치한 계정이어야 한다. git으로 쓰지 않을 것이면 hasGit을 끈다.
    fun addRepository(
        installationId: Long,
        name: String,
        files: Map<String, String> = emptyMap(),
        id: Long = nextId.incrementAndGet(),
        isPrivate: Boolean = true,
        hasGit: Boolean = true,
    ): Repository {
        check(repositories.values.none { it.name == name }) { "이미 있는 이름이다: $name" }
        oldNames.remove(name)
        if (hasGit) createGit(name, mapOf("README.md" to "$name\n") + files)
        return Repository(id, name, isPrivate, installationId).also {
            it.ownerId = installations.getValue(installationId).accountId
            it.bot = "$slug[bot]"
            it.appId = appId
            it.headOf = { branch -> git.run(folderOf(it.name), "rev-parse", "refs/heads/$branch").trim() }
            it.datesPullRequestComments = true
            repositories[id] = it
        }
    }

    private fun createGit(name: String, files: Map<String, String>) {
        val folder: Path = Files.createDirectories(folderOf(name))
        git.run(folder, "init", "--quiet", "--bare", "--initial-branch=main")
        val work: Path = Files.createTempDirectory(root, "work")
        git.run(work, "clone", "--quiet", "$folder", ".")
        files.forEach { (path, content) ->
            val file: Path = work.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, content)
            // 예: gradlew
            if (content.startsWith("#!")) file.toFile().setExecutable(true)
        }
        git.run(work, "add", "--all")
        git.run(work, "commit", "--quiet", "--message=처음")
        git.run(work, "push", "--quiet", "origin", "HEAD:main")
        work.toFile().deleteRecursively()
    }

    // 병합하면 git의 main도 옮기고, 바뀐 파일과 기준 branch보다 뒤진 commit의 수, 충돌하는지를 git에서 읽게 한다. 기준 branch를 합치게 하면 PR의 branch도 옮긴다.
    fun mergeInGit(repository: Repository) = with(repository) {
        val folder: Path = folderOf(name)
        fun run(vararg arguments: String): String = git.run(folder, *arguments).trim()
        baseHeadOf = { run("rev-parse", "refs/heads/main") }
        // 비교하는 commit은 PR의 마지막 commit이다.
        behindOf = { run("rev-list", "--count", "$it..refs/heads/main").toInt() }
        filesOf = { branch ->
            run("diff", "--numstat", "main...$branch").lines().filter { it.isNotEmpty() }.map { line ->
                val (added: String, deleted: String, path: String) = line.split("\t")
                mapOf("filename" to path, "status" to "modified", "additions" to added.toInt(), "deletions" to deleted.toInt(), "patch" to run("diff", "main...$branch", "--", path).substringAfter("+++ ").substringAfter("\n"))
            }
        }
        fun commit(tree: String, message: String, vararg parents: String): String = run("commit-tree", tree, *parents.flatMap { listOf("-p", it) }.toTypedArray(), "-m", message)
        // 충돌하면 1로 끝난다.
        fun merged(branch: String): String? = git.runBounded(folder, "merge-tree", "--write-tree", "main", branch, maxBytes = 1_000_000, successCodes = setOf(0, 1)).takeIf { it.exitCode == 0 }?.text?.lines()?.first()
        // 기준 branch가 바뀌면 잠시 null이다. GitHub도 다시 계산하는 동안 그렇게 답한다.
        var movedAt: Instant = Instant.EPOCH
        fun isCalculating(): Boolean = Instant.now().isBefore(movedAt.plusMillis(800))
        mergeableOf = { if (isCalculating()) null else merged(it) != null }
        mergeableStateOf = { if (isCalculating()) "unknown" else if (merged(it) == null) "dirty" else "clean" }
        onUpdate = { branch ->
            val head: String = run("rev-parse", "refs/heads/$branch")
            merged(branch)?.let { run("update-ref", "refs/heads/$branch", commit(it, "Merge branch 'main'", head, "main"), head) }
        }
        onMerge = { branch, title ->
            val tree: String = run("merge-tree", "--write-tree", "main", branch).lines().first()
            commit(tree, title.ifEmpty { "병합" }, "main", branch).also {
                run("update-ref", "refs/heads/main", it)
                movedAt = Instant.now()
            }
        }
    }

    // 이미 push한 branch로 PR을 열고 번호를 돌려준다. GitHub처럼 refs/pull/번호/head로도 받을 수 있고, branch에 더한 commit을 따라간다.
    fun openPullRequest(repository: Repository, branch: String, title: String): Int = synchronized(repository.pullRequests) {
        // 목록에 보이면 서버가 바로 받을 수 있다.
        val number: Int = repository.pullRequests.size + 1
        git.run(folderOf(repository.name), "symbolic-ref", "refs/pull/$number/head", "refs/heads/$branch")
        repository.pullRequests.add(json.valueToTree(mapOf("title" to title, "head" to branch, "base" to "main", "body" to "밖에서 열었다.")))
        number
    }

    // 설치의 저장소 목록에서 뺀다. 저장소는 그대로 있다.
    fun removeFromInstallation(repositoryId: Long) {
        repositories.getValue(repositoryId).installationId = null
    }

    fun addToInstallation(installationId: Long, repositoryId: Long) {
        repositories.getValue(repositoryId).installationId = installationId
    }

    fun rename(repositoryId: Long, name: String) {
        check(repositories.values.none { it.name == name }) { "이미 있는 이름이다: $name" }
        val repository: Repository = repositories.getValue(repositoryId)
        Files.createDirectories(folderOf(name).parent)
        if (Files.exists(folderOf(repository.name))) Files.move(folderOf(repository.name), folderOf(name), StandardCopyOption.ATOMIC_MOVE)
        oldNames.remove(name)
        oldNames[repository.name] = repositoryId
        repository.name = name
    }

    // 다른 계정으로 옮긴다. 그 계정에도 App이 설치되어 있으면 installationId를 준다.
    fun transfer(repositoryId: Long, name: String, installationId: Long?) {
        rename(repositoryId, name)
        repositories.getValue(repositoryId).installationId = installationId
    }

    fun repository(id: Long): Repository = repositories.getValue(id)

    fun folderOf(name: String): Path = root.resolve("$name.git")

    // admin은 그 사람이 관리하는 저장소, visible은 볼 수만 있는 저장소의 id다.
    fun addUser(login: String, id: Long = nextId.incrementAndGet(), admin: Set<Long> = emptySet(), visible: Set<Long> = emptySet()): Long {
        users[id] = User(id, login, admin, visible)
        return id
    }

    // 로그인 화면을 거치지 않고 그 사람의 token을 준다.
    fun createUserToken(userId: Long): String = "ghu_${UUID.randomUUID()}".also { userTokens[it] = UserGrant(userId, Instant.now().plus(userTokenLifetime)) }

    fun revokeUserTokens(userId: Long) {
        userTokens.values.removeIf { it.userId == userId }
        refreshTokens.values.removeIf { it == userId }
    }

    // 준 설치 token을 모두 지금 끝낸다.
    fun expireInstallationTokens() = installationTokens.replaceAll { _, grant -> InstallationGrant(grant.installationId, grant.repositoryIds, grant.permissions, Instant.EPOCH) }

    // 지금까지 준 설치 token.
    val issuedTokens: Set<String> get() = installationTokens.keys.toSet()

    // GitHub가 주는 것과 같은 모양(PKCS#1)의 private key.
    fun writePrivateKey(path: Path): Path {
        // JDK가 주는 PKCS#8에서 앞의 26 byte("RSA key다"라는 머리)를 뺀다.
        val pkcs1: ByteArray = keys.private.encoded.let { it.copyOfRange(26, it.size) }
        val content: String = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs1)
        Files.writeString(path, "-----BEGIN RSA PRIVATE KEY-----\n$content\n-----END RSA PRIVATE KEY-----\n")
        path.toFile().apply { setReadable(false, false); setReadable(true, true) }
        return path
    }

    // GitHub처럼 서명해 webhook을 보내고 답의 상태를 돌려준다. 같은 deliveryId로 다시 부르면 다시 보낸 것이다.
    fun deliver(target: String, secret: String, event: String, payload: Map<String, Any?>, deliveryId: String = "${UUID.randomUUID()}"): Int {
        val body: ByteArray = json.writeValueAsBytes(payload)
        val request: HttpRequest = HttpRequest.newBuilder(URI(target)).header("Content-Type", "application/json").header("X-GitHub-Event", event).header("X-GitHub-Delivery", deliveryId)
            .header("X-Hub-Signature-256", sign(secret, body)).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        return HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() }
    }

    // ---- HTTP

    private fun route(exchange: HttpExchange, path: String) {
        val parts: List<String> = path.trim('/').split('/')
        when {
            parts[0] == "app" -> app(exchange, parts)
            path == "/installation/repositories" -> installationRepositories(exchange)
            path == "/user" -> userOf(exchange).let { exchange.answer(200, mapOf("id" to it.id, "login" to it.login, "type" to "User")) }
            path == "/user/installations" -> userInstallations(exchange)
            parts[0] == "users" && parts.size == 2 -> account(exchange, parts[1])
            path.startsWith("/user/installations/") && path.endsWith("/repositories") -> userRepositories(exchange, parts[2].toLong())
            path == "/login/oauth/authorize" -> authorize(exchange)
            path == "/login/oauth/access_token" -> accessToken(exchange)
            parts[0] == "apps" && path.endsWith("/installations/new") -> install(exchange)
            path == "/graphql" -> graphQl(exchange)
            parts[0] == "logs" -> repositories.getValue(parts[1].toLong()).answerLog(exchange)
            parts[0] == "repos" && parts.size >= 3 -> repository(exchange, "${parts[1]}/${parts[2]}", path)
            parts.size >= 3 && parts[1].endsWith(".git") -> git(exchange, "${parts[0]}/${parts[1].removeSuffix(".git")}", path)
            else -> throw Refused(404, "Not Found")
        }
    }

    private fun app(exchange: HttpExchange, parts: List<String>) {
        verifyProof(exchange)
        if (parts.size == 1) return exchange.answer(200, mapOf("id" to appId, "slug" to slug, "client_id" to clientId))
        if (parts.size == 2) return exchange.answerPage(installations.values.sortedBy { it.id }.map(::toJson)) { it }
        val installation: Installation = installations[parts[2].toLong()] ?: throw Refused(404, "Not Found")
        if (parts.size == 3) exchange.answer(200, toJson(installation)) else issue(exchange, installation)
    }

    // 누구나 볼 수 있는 계정의 정보. token을 넣었으면 쓸 수 있는 것이어야 한다.
    private fun account(exchange: HttpExchange, login: String) {
        if (exchange.requestHeaders.getFirst("Authorization") != null) grantOf(exchange)
        val id: Long = if (login == "$slug[bot]") FakeRepository.BOT_ID else users.values.find { it.login == login }?.id ?: throw Refused(404, "Not Found")
        exchange.answer(200, mapOf("id" to id, "login" to login, "type" to if (id == FakeRepository.BOT_ID) "Bot" else "User"))
    }

    private fun issue(exchange: HttpExchange, installation: Installation) {
        if (installation.suspendedAt != null) throw Refused(403, "This installation has been suspended")
        val request: JsonNode = exchange.requestBody.readAllBytes().let { if (it.isEmpty()) json.createObjectNode() else json.readTree(it) }
        val accessible: Set<Long> = repositoriesOf(installation.id).map { it.id }.toSet()
        val ids: Set<Long>? = request.get("repository_ids")?.values()?.map { it.asLong() }?.toSet()
        if (ids != null && !accessible.containsAll(ids)) throw Refused(422, "There is at least one repository that does not exist or is not accessible to the parent installation.")
        val permissions: Map<String, String> = request.get("permissions")?.properties()?.associate { it.key to it.value.asString() } ?: installation.permissions
        if (permissions.any { (name, level) -> !allows(installation.permissions[name], level) }) throw Refused(422, "The permissions requested are not granted to this installation.")
        // 길이와 모양은 바뀔 수 있다. 지금의 진짜 token처럼 길게 만든다.
        val token: String = "ghs_${appId}_" + (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "")
        val expiresAt: Instant = Instant.now().plus(tokenLifetime)
        installationTokens[token] = InstallationGrant(installation.id, ids, permissions, expiresAt)
        exchange.answer(201, mapOf("token" to token, "expires_at" to "$expiresAt", "permissions" to permissions, "repository_selection" to if (ids == null) "all" else "selected"))
    }

    private fun installationRepositories(exchange: HttpExchange) {
        val grant: InstallationGrant = grantOf(exchange)
        val found: List<Repository> = repositoriesOf(grant.installationId).filter { grant.repositoryIds == null || it.id in grant.repositoryIds }
        exchange.answerPage(found.map { toJson(it) }) { mapOf("total_count" to found.size, "repositories" to it) }
    }

    private fun userInstallations(exchange: HttpExchange) {
        val user: User = userOf(exchange)
        val found: List<Installation> = installations.values.sortedBy { it.id }.filter { installation -> installation.accountId == user.id || repositoriesOf(installation.id).any { user.canSee(it.id) } }
        exchange.answerPage(found.map(::toJson)) { mapOf("total_count" to found.size, "installations" to it) }
    }

    private fun userRepositories(exchange: HttpExchange, installationId: Long) {
        val user: User = userOf(exchange)
        val installation: Installation = installations[installationId] ?: throw Refused(404, "Not Found")
        val found: List<Repository> = repositoriesOf(installationId).filter { user.canSee(it.id) }
        if (found.isEmpty() && installation.accountId != user.id) throw Refused(404, "Not Found")
        if (installation.suspendedAt != null) throw Refused(403, "This installation has been suspended")
        exchange.answerPage(found.map { toJson(it) + ("permissions" to mapOf("admin" to (it.id in user.admin), "push" to (it.id in user.admin), "pull" to true)) }) {
            mapOf("total_count" to found.size, "repositories" to it)
        }
    }

    private fun repository(exchange: HttpExchange, name: String, path: String) {
        val rest: String = path.removePrefix("/repos/$name")
        val found: Repository? = repositories.values.firstOrNull { it.name == name }
        val moved: Long? = oldNames[name]
        val target: Repository = found ?: moved?.let { repositories[it] } ?: throw Refused(404, "Not Found")
        val permission: String = when {
            rest.startsWith("/issues") || rest.startsWith("/labels") -> "issues"
            rest.startsWith("/pulls") -> "pull_requests"
            rest.startsWith("/actions") -> "actions"
            else -> "metadata"
        }
        checkAccess(exchange, target, permission, if (exchange.requestMethod == "GET") "read" else "write")
        if (found == null) return exchange.redirect(301, "$url/repositories/$moved$rest")
        target.answer(exchange, rest)
    }

    // 이슈의 본문만 읽는다. 어떤 값을 달라고 했는지는 보지 않는다.
    private fun graphQl(exchange: HttpExchange) {
        val variables: JsonNode = json.readTree(exchange.requestBody)["variables"]
        val target: Repository = repositories.values.firstOrNull { it.name == "${variables["owner"].asString()}/${variables["name"].asString()}" } ?: throw Refused(404, "Not Found")
        checkAccess(exchange, target, "issues", "read")
        target.answerText(exchange, variables["number"].asInt())
    }

    private fun git(exchange: HttpExchange, name: String, path: String) {
        val moved: Repository? = oldNames[name]?.let { repositories[it] }
        val target: Repository = repositories.values.firstOrNull { it.name == name } ?: moved ?: throw Refused(404, "Not Found")
        val isPush: Boolean = "git-receive-pack" in exchange.requestURI.toString()
        checkAccess(exchange, target, "contents", if (isPush) "write" else "read")
        if (target === moved) return exchange.redirect(301, "$url/${moved.name}.git${exchange.requestURI.toString().substringAfter(".git")}")
        check(path.startsWith("/${target.name}.git/"))
        answerGit(root, exchange)
    }

    // 공개 저장소는 누구나 읽는다. 설치 token만 받는다.
    private fun checkAccess(exchange: HttpExchange, repository: Repository, permission: String, level: String) {
        if (exchange.requestHeaders.getFirst("Authorization") == null) {
            if (repository.isPrivate && permission != "contents") throw Refused(404, "Not Found")
            if (!repository.isPrivate && level == "read") return
            throw Refused(401, "Requires authentication")
        }
        val grant: InstallationGrant = grantOf(exchange)
        val isVisible: Boolean = repository.installationId == grant.installationId && (grant.repositoryIds == null || repository.id in grant.repositoryIds)
        if (!isVisible) {
            if (!repository.isPrivate && level == "read") return
            throw Refused(404, "Not Found")
        }
        if (permission != "metadata" && !allows(grant.permissions[permission], level)) throw Refused(403, "Resource not accessible by integration")
    }

    private fun grantOf(exchange: HttpExchange): InstallationGrant {
        val grant: InstallationGrant? = installationTokens[tokenOf(exchange)]
        if (grant == null || Instant.now().isAfter(grant.expiresAt)) throw Refused(401, "Bad credentials")
        // 설치를 지우면 준 token도 바로 끝난다.
        val installation: Installation = installations[grant.installationId] ?: throw Refused(401, "Bad credentials")
        if (installation.suspendedAt != null) throw Refused(403, "This installation has been suspended")
        return grant
    }

    private fun userOf(exchange: HttpExchange): User {
        val grant: UserGrant? = userTokens[tokenOf(exchange)]
        if (grant == null || Instant.now().isAfter(grant.expiresAt)) throw Refused(401, "Bad credentials")
        return users.getValue(grant.userId)
    }

    // REST는 Bearer, git은 Basic으로 보낸다.
    private fun tokenOf(exchange: HttpExchange): String {
        val header: String = exchange.requestHeaders.getFirst("Authorization").orEmpty()
        return if (header.startsWith("Basic ")) String(Base64.getDecoder().decode(header.removePrefix("Basic "))).substringAfter(':') else header.substringAfter(' ', "")
    }

    // GitHub가 보는 것: 서명, App의 id, 10분 안에 끝나는지.
    private fun verifyProof(exchange: HttpExchange) {
        val parts: List<String> = tokenOf(exchange).split('.')
        if (parts.size != 3) throw Refused(401, "A JSON web token could not be decoded")
        val decoder: Base64.Decoder = Base64.getUrlDecoder()
        val isSigned: Boolean = try {
            Signature.getInstance("SHA256withRSA").run {
                initVerify(keys.public)
                update("${parts[0]}.${parts[1]}".toByteArray())
                verify(decoder.decode(parts[2]))
            }
        } catch (e: SignatureException) {
            // 길이가 다른 key로 서명했다.
            false
        }
        val claims: JsonNode = json.readTree(decoder.decode(parts[1]))
        val now: Long = Instant.now().epochSecond
        if (!isSigned || json.readTree(decoder.decode(parts[0]))["alg"].asString() != "RS256") throw Refused(401, "A JSON web token could not be decoded")
        if (claims["iss"].asString() !in setOf("$appId", clientId)) throw Refused(404, "Integration not found")
        if (claims["iat"].asLong() > now || claims["exp"].asLong() < now) throw Refused(401, "'Expiration time' claim ('exp') must be a numeric value representing the future time at which the assertion expires")
        if (claims["exp"].asLong() > now + 600) throw Refused(401, "'Expiration time' claim ('exp') is too far in the future")
    }

    // ---- 로그인

    // 화면에서 묻지 않고 바로 허용한 것으로 한다.
    private fun authorize(exchange: HttpExchange) {
        val query: Map<String, String> = parse(exchange.requestURI.rawQuery.orEmpty())
        if (query["client_id"] != clientId) throw Refused(404, "Not Found")
        val redirectUri: String = query["redirect_uri"] ?: throw Refused(400, "redirect_uri가 없다")
        val user: Long = signedInUser ?: users.keys.minOrNull() ?: throw Refused(404, "로그인할 사람이 없다")
        val code: String = UUID.randomUUID().toString()
        codes[code] = Code(user, redirectUri, query["code_challenge"])
        exchange.redirect(302, redirectUri + (if ('?' in redirectUri) "&" else "?") + "code=$code" + query["state"]?.let { "&state=${encode(it)}" }.orEmpty())
    }

    // GitHub는 거절할 때도 200으로 답한다.
    private fun accessToken(exchange: HttpExchange) {
        val form: Map<String, String> = parse(exchange.requestBody.readAllBytes().decodeToString())
        if (form["client_id"] != clientId || form["client_secret"] != clientSecret) return exchange.answer(200, mapOf("error" to "incorrect_client_credentials"))
        val user: Long = if (form["grant_type"] == "refresh_token") {
            // 한 번만 쓸 수 있다.
            refreshTokens.remove(form["refresh_token"].orEmpty()) ?: return exchange.answer(200, mapOf("error" to "bad_refresh_token"))
        } else {
            val code: Code? = codes.remove(form["code"].orEmpty())
            val isSame: Boolean = code != null && (form["redirect_uri"] == null || form["redirect_uri"] == code.redirectUri) && (code.challenge == null || challengeOf(form["code_verifier"].orEmpty()) == code.challenge)
            if (code == null || !isSame) return exchange.answer(200, mapOf("error" to "bad_verification_code"))
            code.userId
        }
        val refreshToken: String = "ghr_${UUID.randomUUID()}".also { refreshTokens[it] = user }
        exchange.answer(
            200,
            mapOf("access_token" to createUserToken(user), "expires_in" to userTokenLifetime.toSeconds(), "refresh_token" to refreshToken, "refresh_token_expires_in" to 15_897_600, "token_type" to "bearer", "scope" to ""),
        )
    }

    private fun install(exchange: HttpExchange) {
        val state: String? = parse(exchange.requestURI.rawQuery.orEmpty())["state"]
        val target: String = setupUrl ?: throw Refused(404, "setupUrl을 정하지 않았다")
        exchange.redirect(302, "$target?installation_id=${checkNotNull(installing)}&setup_action=install" + state?.let { "&state=${encode(it)}" }.orEmpty())
    }

    private fun challengeOf(verifier: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    // ---- 값

    private fun repositoriesOf(installationId: Long): List<Repository> = repositories.values.filter { it.installationId == installationId }.sortedBy { it.id }

    private fun toJson(installation: Installation): Map<String, Any?> = mapOf(
        "id" to installation.id, "app_id" to appId, "app_slug" to slug, "account" to mapOf("id" to installation.accountId, "login" to installation.account, "type" to "User"), "target_id" to installation.accountId, "target_type" to "User",
        "repository_selection" to "selected", "permissions" to installation.permissions, "suspended_at" to installation.suspendedAt?.toString(), "html_url" to "$url/settings/installations/${installation.id}",
    )

    private fun toJson(repository: Repository): Map<String, Any?> = mapOf(
        "id" to repository.id, "name" to repository.name.substringAfter('/'), "full_name" to repository.name, "private" to repository.isPrivate, "default_branch" to "main", "archived" to false,
    )

    private fun allows(granted: String?, wanted: String): Boolean = granted == "write" || (granted == "read" && wanted == "read")

    private fun parse(query: String): Map<String, String> = query.split("&").filter { it.isNotEmpty() }.associate { decode(it.substringBefore("=")) to decode(it.substringAfter("=", "")) }

    private fun decode(value: String): String = URLDecoder.decode(value, Charsets.UTF_8)

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    // per_page와 page대로 잘라 답한다. 다음 쪽이 있으면 GitHub처럼 Link에 적는다.
    private fun <T> HttpExchange.answerPage(all: List<T>, wrap: (List<T>) -> Any) {
        val query: Map<String, String> = parse(requestURI.rawQuery.orEmpty())
        val size: Int = minOf(query["per_page"]?.toInt() ?: 30, 100)
        val page: Int = query["page"]?.toInt() ?: 1
        if (all.size > page * size) responseHeaders.add("Link", "<$url${requestURI.path}?per_page=$size&page=${page + 1}>; rel=\"next\"")
        answer(200, wrap(all.drop((page - 1) * size).take(size)))
    }

    private fun HttpExchange.answer(status: Int, body: Any) = answerJson(json, status, body)

    private fun HttpExchange.redirect(status: Int, target: String) {
        responseHeaders.add("Location", target)
        sendResponseHeaders(status, -1)
    }

    override fun close() = server.stop(0)

    // name과 이슈, PR 등은 FakeRepository에 있다.
    inner class Repository(val id: Long, name: String, isPrivate: Boolean, @Volatile var installationId: Long?) : FakeRepository(name, url, isPrivate, logUrl = { "$url/logs/$id" })

    private class Installation(val id: Long, val accountId: Long, val account: String) {
        @Volatile
        var suspendedAt: Instant? = null

        @Volatile
        var permissions: Map<String, String> = mapOf("metadata" to "read", "contents" to "write", "issues" to "write", "pull_requests" to "write", "actions" to "read")
    }

    // repositoryIds가 없으면 설치의 저장소 모두다.
    private class InstallationGrant(val installationId: Long, val repositoryIds: Set<Long>?, val permissions: Map<String, String>, val expiresAt: Instant)

    private class User(val id: Long, val login: String, val admin: Set<Long>, val visible: Set<Long>) {
        fun canSee(repositoryId: Long): Boolean = repositoryId in admin || repositoryId in visible
    }

    private class UserGrant(val userId: Long, val expiresAt: Instant)

    private class Code(val userId: Long, val redirectUri: String, val challenge: String?)

    private class Refused(val status: Int, override val message: String) : RuntimeException(message)

    companion object {
        private val USER: Map<String, String> = listOf("AUTHOR", "COMMITTER").flatMap { listOf("GIT_${it}_NAME" to "octo", "GIT_${it}_EMAIL" to "octo@example.com") }.toMap()

        // GitHub가 X-Hub-Signature-256에 넣는 값.
        fun sign(secret: String, body: ByteArray): String =
            "sha256=" + HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }.doFinal(body))
    }
}
