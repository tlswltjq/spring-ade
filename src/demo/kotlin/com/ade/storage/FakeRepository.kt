package com.ade.storage

import com.ade.domain.visibleText
import com.sun.net.httpserver.HttpExchange
import java.net.URLDecoder
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 가짜 GitHub의 저장소 하나. 이슈를 돌려주고, PR을 기억한다. HTTP server는 FakeGitHub나 FakeGitHubApp이 띄우고 요청을 넘긴다.
open class FakeRepository(
    // 지금의 "owner/name".
    @Volatile var name: String,
    private val webUrl: String,
    val isPrivate: Boolean = false,
    // CI의 로그를 내주는 주소. 뒤에 job의 번호가 붙는다.
    private val logUrl: () -> String,
) {
    private val owner: String get() = name.substringBefore('/')

    // 저장소의 소유자의 숫자 id. 이슈와 댓글의 글쓴이다.
    @Volatile
    var ownerId: Long = 1

    // API로 단 댓글의 글쓴이. GitHub App이면 "이름[bot]"이다. 없으면 소유자다.
    @Volatile
    var bot: String? = null

    // 이슈 번호와 본문. 글쓴이는 저장소의 소유자다.
    val issues: MutableMap<Int, String> = ConcurrentHashMap()

    // 저장소에 권한이 없는 사람이 등록한 이슈의 번호와 그 사람의 이름.
    val outsiders: MutableMap<Int, String> = ConcurrentHashMap()

    // 이슈마다 먼저 끝나야 하는 이슈의 번호(blocked by).
    val blockers: MutableMap<Int, List<Int>> = ConcurrentHashMap()

    // GraphQL로 이슈의 본문을 읽은 뒤, 답하기 전에 할 일. 예: 그사이 본문을 고친다.
    @Volatile
    var afterReadText: () -> Unit = {}

    // 이슈에 붙은 라벨의 이름, 라벨을 붙이고 뗀 기록(GitHub의 답 그대로다), 마지막으로 바뀐 때, 본문을 고친 때.
    private val labels: MutableMap<Int, Set<String>> = ConcurrentHashMap()
    private val labelEvents: MutableMap<Int, List<Map<String, Any?>>> = ConcurrentHashMap()
    private val issueUpdatedAt: MutableMap<Int, Instant> = ConcurrentHashMap()
    private val issueEditedAt: MutableMap<Int, Instant> = ConcurrentHashMap()

    // 저장소에 있는 라벨.
    private val knownLabels: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // 이슈 번호와 제목. 없으면 "제목"이다.
    val titles: MutableMap<Int, String> = ConcurrentHashMap()

    // 닫은 이슈의 번호.
    val closedIssues: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    // 그 가운데 하지 않기로 하고 닫은 것(not planned).
    val notPlannedIssues: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    // API로 만든 이슈의 번호. 글쓴이는 댓글처럼 bot이다. bot이 없으면 소유자다.
    val createdIssues: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    // API로 이슈를 만든 GitHub App의 id. 없으면 알려 주지 않는다.
    @Volatile
    var appId: Long? = null

    // 이 값이 있으면 이슈를 만들거나 닫는 요청에 이 상태로 답한다. 만들거나 닫지 않는다.
    @Volatile
    var issueFailure: Int? = null

    // 이슈를 만든 뒤에 할 일. false면 답하지 않고 연결을 끊는다.
    @Volatile
    var afterCreateIssue: () -> Boolean = { true }

    // 만든 지 이만큼 지나야 이슈의 목록에 나온다. 진짜 GitHub도 몇 초 늦다. 하나씩 읽는 것은 바로 된다.
    @Volatile
    var issueListLag: Duration = Duration.ZERO

    // 받은 PR 생성 요청.
    val pullRequests: MutableList<JsonNode> = CopyOnWriteArrayList()

    // PR의 번호마다 바뀐 값. 없으면 열려 있다. 예: "merged_at" to "2026-01-01T00:00:00Z". 연 때(created_at)도 바꿀 수 있다.
    val changes: MutableMap<Int, Map<String, String>> = ConcurrentHashMap()

    // fork에서 보낸 PR과 초안인 PR, bot이 연 PR의 번호.
    val forks: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    val drafts: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    val bots: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    // branch의 마지막 commit.
    @Volatile
    var headOf: (String) -> String = { "0".repeat(40) }

    // branch의 PR을 병합할 수 있는지. 충돌하면 false고, 아직 계산하지 않았으면 null이다. 이미 병합한 PR에는 늘 null로 답한다.
    @Volatile
    var mergeableOf: (String) -> Boolean? = { true }

    // branch의 PR을 지금 병합할 수 있는지. 보호 규칙까지 본 것이다.
    @Volatile
    var mergeableStateOf: (String) -> String = { "clean" }

    // PR이 바꾼 파일. GitHub의 답 그대로다.
    @Volatile
    var filesOf: (String) -> List<Map<String, Any?>> = { files }

    @Volatile
    var files: List<Map<String, Any?>> = listOf(mapOf("filename" to "README.md", "status" to "modified", "additions" to 1, "deletions" to 1, "patch" to "@@ -1 +1 @@\n-# old\n+# new"))

    // 기준 branch의 마지막 commit과, PR의 commit에 없는 commit의 수.
    @Volatile
    var baseHead: String = "b".repeat(40)

    @Volatile
    var baseHeadOf: () -> String = { baseHead }

    @Volatile
    var behindOf: (String) -> Int = { 0 }

    // 받은 병합과 기준 branch 합치기 요청. "번호 본문"이다.
    val merges: MutableList<String> = CopyOnWriteArrayList()
    val updates: MutableList<String> = CopyOnWriteArrayList()

    // 기준 branch를 합치게 했을 때 할 일. PR의 branch를 받는다. 예: headOf와 behindOf를 바꾼다.
    @Volatile
    var onUpdate: (String) -> Unit = {}

    // 병합할 때 기준 branch에 commit을 만드는 일. PR의 branch와 commit의 메시지를 받고 만든 commit을 돌려준다.
    @Volatile
    var onMerge: (String, String) -> String = { _, _ -> MERGE_COMMIT }

    // PR의 번호마다 병합한 commit.
    private val mergeCommits: MutableMap<Int, String> = ConcurrentHashMap()

    // 병합할 수 없을 때(mergeableOf) 병합을 거절하는 말.
    @Volatile
    var refusal: String = "Pull Request is not mergeable"

    // PR의 commit마다 글쓴이의 email과 부모의 수.
    @Volatile
    var commits: List<Pair<String, Int>> = emptyList()

    // commit마다 CI의 결과(conclusion). null이면 아직 돌고 있다.
    @Volatile
    var ciOf: (String) -> String? = { "success" }

    // 실패한 job의 로그. 줄마다 시각을 붙이고, 진짜처럼 BOM으로 시작해 내준다.
    @Volatile
    var ciLog: String = ""

    // 로그를 둔 다른 서버가 받은 Authorization header.
    val logAuthorizations: MutableSet<String?> = CopyOnWriteArraySet()

    // 받은 Authorization header.
    val authorizations: MutableSet<String?> = CopyOnWriteArraySet()

    // 이 값이 있으면 PR 요청에 이 상태로 답한다.
    @Volatile
    var failure: Int? = null

    // failure로 답할 때 함께 넣는 errors.
    @Volatile
    var errors: List<Map<String, String>> = emptyList()

    // PR을 만들기 전에 할 일. 예: 기다린다.
    @Volatile
    var beforeOpen: () -> Unit = {}

    // PR을 만든 뒤에 할 일. false면 답하지 않고 연결을 끊는다.
    @Volatile
    var afterOpen: () -> Boolean = { true }

    // PR의 번호마다 달린 댓글. 글쓴이는 저장소의 소유자다. 실제 GitHub와 달리 이슈와 PR의 번호가 겹칠 수 있다.
    val comments: MutableMap<Int, List<String>> = ConcurrentHashMap()

    // PR이 마지막으로 바뀐 때. 열거나 댓글을 달거나 commit을 더하면 바뀐다.
    private val updatedAt: MutableMap<Int, Instant> = ConcurrentHashMap()

    // PR마다 마지막으로 답한 commit. 달라졌으면 그사이 push한 것이다.
    private val heads: MutableMap<Int, String> = ConcurrentHashMap()

    // 댓글마다 쓴 때.
    private val times: MutableMap<String, Instant> = ConcurrentHashMap()

    // true면 PR의 댓글도 실제로 쓴 때로 답한다. 아니면 차례대로 1초씩 늘어나는 옛 시각이다.
    @Volatile
    var datesPullRequestComments = false

    // 댓글을 단 뒤에 할 일. false면 답하지 않고 연결을 끊는다.
    @Volatile
    var afterComment: () -> Boolean = { true }

    // bot이 단 댓글.
    private val botComments: MutableSet<String> = CopyOnWriteArraySet()

    // 이슈마다 만든 때.
    private val createdAt: MutableMap<Int, Instant> = ConcurrentHashMap()

    private val json: JsonMapper = JsonMapper.builder().build()

    // "/repos/owner/name"으로 시작하는 요청에 답한다. path는 그 뒤다.
    fun answer(exchange: HttpExchange, path: String) {
        if (path.isNotEmpty()) authorizations += exchange.requestHeaders.getFirst("Authorization")
        when {
            path.isEmpty() -> exchange.answer(200, mapOf("full_name" to name, "default_branch" to "main", "private" to isPrivate, "archived" to false))
            path == "/issues" -> if (exchange.requestMethod == "POST") createIssue(exchange) else listIssues(exchange)
            path.startsWith("/issues/") -> issue(exchange, path.removePrefix("/issues/"))
            path.startsWith("/pulls") -> pulls(exchange)
            path.startsWith("/compare/") -> compare(exchange, path.substringAfter("..."))
            path.startsWith("/actions/") -> actions(exchange, path.removePrefix("/actions/"))
            path.startsWith("/labels") -> repositoryLabel(exchange, path.removePrefix("/labels").removePrefix("/"))
            path.startsWith("/collaborators/") -> exchange.answer(200, mapOf("permission" to if (path.split('/')[2] == owner) "admin" else if (isPrivate) "none" else "read"))
            else -> exchange.answer(404, mapOf("message" to "Not Found"))
        }
    }

    // 바뀐 파일은 첫 쪽에만 300개까지 온다. GitHub도 그렇다.
    private fun compare(exchange: HttpExchange, head: String) {
        val files: List<Map<String, Any?>> = if (queryOf(exchange)["page"] == "1") filesOf(head).take(300) else emptyList()
        exchange.answer(200, mapOf("base_commit" to mapOf("sha" to baseHeadOf()), "behind_by" to behindOf(head), "files" to files))
    }

    // 로그를 둔 다른 서버의 답.
    fun answerLog(exchange: HttpExchange) {
        logAuthorizations += exchange.requestHeaders.getFirst("Authorization")
        val bytes: ByteArray = ciLog.lines().joinToString("\n", prefix = "\uFEFF") { "2026-01-01T00:00:00.1234567Z $it" }.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/plain")
        exchange.sendResponseHeaders(if (exchange.requestURI.rawQuery == "signature=a%2Fb") 200 else 403, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    // 사람이 이슈를 등록한다. outsider가 없으면 저장소의 소유자가 등록한 것이다.
    fun register(number: Int, title: String, body: String, outsider: String? = null) {
        titles[number] = title
        outsider?.let { outsiders[number] = it }
        issues[number] = body
    }

    // 이슈의 본문을 고친다.
    fun edit(number: Int, body: String) {
        issues[number] = body
        issueEditedAt[number] = touch(number)
    }

    fun labelsOf(number: Int): Set<String> = labels[number].orEmpty()

    // 저장소의 소유자가 라벨을 붙인다.
    fun label(number: Int, name: String) = changeLabel(number, name, isAdded = true, isByBot = false)

    // 저장소의 소유자가 라벨을 뗀다.
    fun unlabel(number: Int, name: String) = changeLabel(number, name, isAdded = false, isByBot = false)

    // 이미 붙어 있거나 붙어 있지 않으면 기록하지 않는다. GitHub도 그렇다.
    private fun changeLabel(number: Int, name: String, isAdded: Boolean, isByBot: Boolean) {
        labels.compute(number) { _, before ->
            if ((name in before.orEmpty()) != isAdded) {
                val event: Map<String, Any?> = mapOf(
                    "event" to if (isAdded) "labeled" else "unlabeled", "actor" to if (isByBot) botJson() else ownerJson(), "label" to mapOf("name" to name), "created_at" to "${touch(number)}",
                    "performed_via_github_app" to appId.takeIf { isByBot }?.let { mapOf("id" to it) },
                )
                labelEvents.compute(number) { _, events -> events.orEmpty() + event }
            }
            if (isAdded) before.orEmpty() + name else before.orEmpty() - name
        }
    }

    // 이슈에 변화가 있었다. GitHub의 시각은 초 단위다.
    private fun touch(number: Int): Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).also { issueUpdatedAt[number] = it }

    // GraphQL로 읽는 이슈의 제목과 본문, 고친 때.
    fun answerText(exchange: HttpExchange, number: Int) {
        val body: String? = issues[number]
        val answer: Map<String, Any?> = if (body == null) {
            mapOf("data" to mapOf("repository" to mapOf("issue" to null)), "errors" to listOf(mapOf("type" to "NOT_FOUND", "message" to "Could not resolve to an Issue with the number of $number.")))
        } else {
            val issue: Map<String, Any?> = mapOf("title" to (titles[number] ?: "제목"), "bodyText" to body.visibleText(), "lastEditedAt" to issueEditedAt[number]?.toString(), "renames" to mapOf("nodes" to emptyList<Any>()))
            mapOf("data" to mapOf("repository" to mapOf("issue" to issue)))
        }
        afterReadText()
        exchange.answer(200, answer)
    }

    // 저장소의 라벨을 찾거나 만든다.
    private fun repositoryLabel(exchange: HttpExchange, name: String) = when {
        exchange.requestMethod != "POST" -> if (name in knownLabels) exchange.answer(200, mapOf("name" to name)) else exchange.answer(404, mapOf("message" to "Not Found"))
        else -> json.readTree(exchange.requestBody)["name"].asString().let {
            knownLabels += it
            exchange.answer(201, mapOf("name" to it))
        }
    }

    // PR과 겹치지 않게 큰 번호부터 준다.
    private fun createIssue(exchange: HttpExchange) {
        val request: JsonNode = json.readTree(exchange.requestBody)
        issueFailure?.let { return exchange.answer(it, mapOf("message" to "거절")) }
        val number: Int = synchronized(createdIssues) {
            maxOf(FIRST_CREATED - 1, issues.keys.maxOrNull() ?: 0).plus(1).also {
                createdIssues += it
                titles[it] = request["title"].asString()
                createdAt[it] = Instant.now()
                issues[it] = request["body"].asString("")
            }
        }
        if (afterCreateIssue()) exchange.answer(201, describeIssue(number)) else exchange.close()
    }

    // 이슈의 목록. GitHub처럼 새것부터이고 열린 것만이며, PR도 섞여 있다. 정렬은 만든 때로만 한다.
    private fun listIssues(exchange: HttpExchange) {
        val query: Map<String, String> = queryOf(exchange)
        val visibleBefore: Instant = Instant.now().minus(issueListLag)
        val shown: List<Int> = issues.keys.sortedDescending().filter { (query["state"] == "all" || (it in closedIssues) == (query["state"] == "closed")) && (it !in createdIssues || !createdAt.getValue(it).isAfter(visibleBefore)) }
        val since: Instant = query["since"]?.let { Instant.parse(it) } ?: Instant.MIN
        val found: List<Map<String, Any?>> = shown.map(::describeIssue) +
            pullRequests.indices.filter { query["state"] != "closed" && "closed_at" !in changes[it + 1].orEmpty() }.map { index ->
                mapOf("number" to index + 1, "title" to pullRequests[index]["title"].asString(""), "state" to "open", "html_url" to "$webUrl/$name/pull/${index + 1}", "pull_request" to emptyMap<String, Any>(),
                    "user" to ownerJson(), "author_association" to "OWNER", "labels" to emptyList<Any>(), "assignees" to emptyList<Any>(), "created_at" to "2026-01-01T00:00:00Z", "updated_at" to "2026-01-01T00:00:00Z")
            }
        val sorted: List<Map<String, Any?>> = found.filter { !Instant.parse(it.getValue("updated_at").toString()).isBefore(since) }.let { if (query["direction"] == "asc") it.sortedBy { issue -> issue.getValue("created_at").toString() } else it }
        val size: Int = query["per_page"]?.toInt() ?: 30
        exchange.answer(200, sorted.drop(((query["page"]?.toInt() ?: 1) - 1) * size).take(size))
    }

    private fun describeIssue(number: Int): Map<String, Any?> {
        val time: String = "${createdAt.computeIfAbsent(number) { Instant.now() }.truncatedTo(ChronoUnit.SECONDS)}"
        val isBot: Boolean = bot != null && number in createdIssues
        val outsider: String? = outsiders[number]
        return mapOf("number" to number, "title" to (titles[number] ?: "제목"), "body" to issues.getValue(number), "state" to if (number in closedIssues) "closed" else "open", "state_reason" to if (number !in closedIssues) null else if (number in notPlannedIssues) "not_planned" else "completed", "html_url" to "$webUrl/$name/issues/$number", "comments" to comments[number].orEmpty().size,
            "user" to if (isBot) botJson() else if (outsider != null) mapOf("login" to outsider, "id" to OUTSIDER_ID, "type" to "User") else ownerJson(), "author_association" to if (isBot || outsider != null) "NONE" else "OWNER", "performed_via_github_app" to appId.takeIf { isBot }?.let { mapOf("id" to it) },
            "labels" to labelsOf(number).map { mapOf("name" to it) }, "assignees" to emptyList<Any>(), "created_at" to time, "updated_at" to (issueUpdatedAt[number]?.toString() ?: time))
    }

    private fun issue(exchange: HttpExchange, path: String) {
        if (path == "comments") return postedComments(exchange)
        val number: Int = path.substringBefore("/").toInt()
        when {
            path.endsWith("/comments") -> comments(exchange, number)
            number !in issues -> exchange.answer(404, mapOf("message" to "Not Found"))
            path.endsWith("/events") -> exchange.answer(200, if (queryOf(exchange)["page"] == "1") labelEvents[number].orEmpty() else emptyList())
            path.endsWith("/dependencies/blocked_by") -> exchange.answer(200, blockers[number].orEmpty().map { mapOf("number" to it, "state" to if (it in closedIssues) "closed" else "open") })
            path.endsWith("/labels") -> {
                json.readTree(exchange.requestBody)["labels"].values().forEach { changeLabel(number, it.asString(), isAdded = true, isByBot = bot != null) }
                exchange.answer(200, labelsOf(number).map { mapOf("name" to it) })
            }
            "/labels/" in path -> {
                val label: String = path.substringAfter("/labels/")
                val isAttached: Boolean = label in labelsOf(number)
                changeLabel(number, label, isAdded = false, isByBot = bot != null)
                exchange.answer(if (isAttached) 200 else 404, labelsOf(number).map { mapOf("name" to it) })
            }
            exchange.requestMethod == "PATCH" -> {
                issueFailure?.let { return exchange.answer(it, mapOf("message" to "거절")) }
                val asked: JsonNode = json.readTree(exchange.requestBody)
                if (asked["state"].asString() == "closed") closedIssues += number else closedIssues -= number
                if (asked.path("state_reason").asString("") == "not_planned") notPlannedIssues += number else notPlannedIssues -= number
                touch(number)
                exchange.answer(200, describeIssue(number))
            }
            else -> exchange.answer(200, describeIssue(number))
        }
    }

    private fun pulls(exchange: HttpExchange) = when {
        failure != null -> exchange.answer(failure!!, mapOf("message" to "거절", "errors" to errors))
        exchange.requestMethod == "POST" -> open(exchange)
        exchange.requestURI.path.endsWith("/commits") -> commits(exchange)
        exchange.requestURI.path.endsWith("/files") -> exchange.answer(200, filesOf(branchOf(exchange)).drop((queryOf(exchange).getValue("page").toInt() - 1) * 100).take(100))
        exchange.requestURI.path.endsWith("/merge") -> merge(exchange)
        exchange.requestURI.path.endsWith("/update-branch") -> updateBranch(exchange)
        exchange.requestURI.path.endsWith("/reviews") || exchange.requestURI.path.endsWith("/comments") -> exchange.answer(200, emptyList<Any>())
        exchange.requestMethod == "PATCH" -> close(exchange)
        exchange.requestURI.path.substringAfterLast('/').toIntOrNull() != null -> read(exchange)
        else -> {
            val query: Map<String, String> = queryOf(exchange)
            if (query["state"] == "open") listOpen(exchange, query)
            else {
                check(query["state"] == "all")
                val found = pullRequests.withIndex().filter { "$owner:${it.value["head"].asString()}" == query["head"] }
                exchange.answer(200, found.map { mapOf("html_url" to "$webUrl/$name/pull/${it.index + 1}") })
            }
        }
    }

    // 기준 branch로 보낸 열린 PR의 한 쪽.
    private fun listOpen(exchange: HttpExchange, query: Map<String, String>) {
        val opened: List<Int> = pullRequests.indices.map { it + 1 }.filter { "closed_at" !in changes[it].orEmpty() && pullRequests[it - 1]["base"].asString() == query["base"] }
        val size: Int = query.getValue("per_page").toInt()
        exchange.answer(
            200,
            opened.drop((query.getValue("page").toInt() - 1) * size).take(size).map { number ->
                val request: JsonNode = pullRequests[number - 1]
                mapOf(
                    "number" to number, "html_url" to "$webUrl/$name/pull/$number", "title" to request["title"].asString(), "draft" to (number in drafts), "created_at" to "2026-01-01T00:00:00Z",
                    "head" to mapOf("ref" to request["head"].asString(), "repo" to mapOf("id" to if (number in forks) 2 else 1)), "base" to mapOf("ref" to request["base"].asString(), "repo" to mapOf("id" to 1)),
                )
            },
        )
    }

    // "/pulls/번호/무엇"의 PR의 branch.
    private fun branchOf(exchange: HttpExchange): String = pullRequests[exchange.requestURI.path.substringBeforeLast('/').substringAfterLast('/').toInt() - 1]["head"].asString()

    // 보낸 commit이 지금의 마지막 commit일 때만 병합한다. 견주고 병합하는 사이에 commit이 더해지지 않게, 더하는 쪽도 이 저장소를 잠근다.
    private fun merge(exchange: HttpExchange) = synchronized(this) {
        val number: Int = exchange.requestURI.path.substringBeforeLast('/').substringAfterLast('/').toInt()
        val request: JsonNode = json.readTree(exchange.requestBody)
        val branch: String = pullRequests[number - 1]["head"].asString()
        when {
            request["sha"].asString() != headOf(branch) -> exchange.answer(409, mapOf("message" to "Head branch was modified. Review and try the merge again."))
            mergeableOf(branch) != true || "closed_at" in changes[number].orEmpty() -> exchange.answer(405, mapOf("message" to refusal))
            else -> {
                val now = "${Instant.now().truncatedTo(ChronoUnit.SECONDS)}"
                merges += "$number $request"
                val commit: String = onMerge(branch, request["commit_title"]?.asString().orEmpty())
                mergeCommits[number] = commit
                changes[number] = mapOf("merged_at" to now, "closed_at" to now)
                // GitHub는 기본 branch에 병합할 때만 PR의 본문에 적힌 이슈를 닫는다.
                if (pullRequests[number - 1]["base"].asString() == "main") {
                    CLOSES.findAll(pullRequests[number - 1].path("body").asString("")).map { it.groupValues[1].toInt() }.filter { it in issues }.forEach {
                        closedIssues += it
                        touch(it)
                    }
                }
                exchange.answer(200, mapOf("sha" to commit, "merged" to true, "message" to "Pull Request successfully merged"))
            }
        }
    }

    // 병합하지 않고 닫는다. 이미 끝난 PR이면 그대로다.
    private fun close(exchange: HttpExchange) {
        check(json.readTree(exchange.requestBody)["state"].asString() == "closed")
        changes.computeIfAbsent(exchange.requestURI.path.substringAfterLast('/').toInt()) { mapOf("closed_at" to "${Instant.now().truncatedTo(ChronoUnit.SECONDS)}") }
        read(exchange)
    }

    private fun updateBranch(exchange: HttpExchange) = synchronized(this) {
        val number: Int = exchange.requestURI.path.substringBeforeLast('/').substringAfterLast('/').toInt()
        val request: JsonNode = json.readTree(exchange.requestBody)
        val branch: String = pullRequests[number - 1]["head"].asString()
        if (request["expected_head_sha"].asString() != headOf(branch)) return@synchronized exchange.answer(422, mapOf("message" to "expected head sha didn't match current head ref."))
        updates += "$number $request"
        onUpdate(branch)
        exchange.answer(202, mapOf("message" to "Updating pull request branch.", "url" to "$webUrl/$name/pull/$number"))
    }

    // 실행의 번호는 commit이다. 실행마다 job이 하나다.
    private fun actions(exchange: HttpExchange, path: String) = when {
        path == "runs" -> {
            val commit: String = exchange.requestURI.query.substringAfter("head_sha=").substringBefore("&")
            val conclusion: String? = ciOf(commit)
            val run: Map<String, Any?> = mapOf(
                "id" to 1, "workflow_id" to 1, "run_number" to 1, "event" to "pull_request", "head_repository" to mapOf("full_name" to name),
                "status" to if (conclusion == null) "in_progress" else "completed", "conclusion" to conclusion,
            )
            exchange.answer(200, mapOf("workflow_runs" to listOf(run)))
        }
        path.endsWith("/jobs") -> {
            val step: Map<String, String> = mapOf("name" to "테스트", "conclusion" to "failure")
            exchange.answer(200, mapOf("jobs" to listOf(mapOf("id" to 7, "name" to "build", "conclusion" to "failure", "steps" to listOf(step)))))
        }
        else -> {
            exchange.responseHeaders.add("Location", "${logUrl()}/7?signature=a%2Fb")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
    }

    private fun ownerJson(): Map<String, Any> = mapOf("login" to owner, "id" to ownerId, "type" to "User")

    private fun botJson(): Map<String, Any> = mapOf("login" to checkNotNull(bot), "id" to BOT_ID, "type" to "Bot")

    private fun queryOf(exchange: HttpExchange): Map<String, String> = exchange.requestURI.rawQuery.orEmpty().split("&").filter { it.isNotEmpty() }
        .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8) }

    private fun read(exchange: HttpExchange) {
        val number: Int = exchange.requestURI.path.substringAfterLast('/').toInt()
        val branch: String = pullRequests.getOrNull(number - 1)?.get("head")?.asString() ?: return exchange.answer(404, mapOf("message" to "Not Found"))
        val change: Map<String, String> = changes[number].orEmpty()
        val head: String = headOf(branch)
        if (heads.put(number, head) != head) updatedAt[number] = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        exchange.answer(
            200,
            mapOf("html_url" to "$webUrl/$name/pull/$number", "title" to pullRequests[number - 1]["title"].asString(), "body" to pullRequests[number - 1]["body"]?.asString(), "user" to if (number in bots) mapOf("login" to "Copilot", "type" to "Bot") else ownerJson(), "head" to mapOf("sha" to head), "created_at" to (change["created_at"] ?: "2026-01-01T00:00:00Z"), "updated_at" to "${lastChange(number, change)}",
                "merged_at" to change["merged_at"], "closed_at" to change["closed_at"], "mergeable" to if ("merged_at" in change) null else mergeableOf(branch),
                "mergeable_state" to if ("merged_at" in change) "unknown" else mergeableStateOf(branch), "draft" to (number in drafts), "base" to mapOf("ref" to pullRequests[number - 1]["base"].asString()), "merge_commit_sha" to (mergeCommits[number] ?: MERGE_COMMIT)),
        )
    }

    private fun lastChange(number: Int, change: Map<String, String>): Instant =
        (listOf(updatedAt.getValue(number)) + listOfNotNull(change["merged_at"], change["closed_at"]).map { Instant.parse(it) }).max()

    // GitHub의 시각은 초 단위다. 사람과 bot이 함께 써도 누가 쓴 것인지 바뀌지 않게, 자리를 정하면서 적는다.
    fun comment(number: Int, body: String, isByBot: Boolean = false) {
        comments.compute(number) { _, before ->
            times["$number-${before.orEmpty().size}"] = Instant.now().truncatedTo(ChronoUnit.SECONDS)
            if (isByBot) botComments += "$number-${before.orEmpty().size}"
            before.orEmpty() + body
        }
        updatedAt[number] = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        if (number in issues) touch(number)
    }

    // 이슈와 PR의 댓글 모두. 쓴 뒤에 고치지 않은 것으로 본다.
    private fun postedComments(exchange: HttpExchange) {
        val query: Map<String, String> = exchange.requestURI.query.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
        val since: Instant = Instant.parse(query.getValue("since"))
        val found: List<Map<String, Any>> = comments.keys.flatMap { describe(it) }.filter { !Instant.parse(it.getValue("updated_at").toString()).isBefore(since) }.sortedBy { it.getValue("updated_at").toString() }
        exchange.answer(200, found.drop((query.getValue("page").toInt() - 1) * 100).take(100))
    }

    private fun describe(number: Int): List<Map<String, Any>> = comments[number].orEmpty().mapIndexed { index, body ->
        val url: String = "$webUrl/$name/${if (number in issues) "issues" else "pull"}/$number#issuecomment-$index"
        val writtenAt = "${Instant.parse("2026-01-01T00:00:00Z").plusSeconds(index + 1L)}"
        // 이슈의 댓글은 쓴 때가 맞아야 한다. 서버가 처음 보기 전의 것인지 가린다.
        val time: String = times["$number-$index"]?.takeIf { number in issues || datesPullRequestComments }?.toString() ?: writtenAt
        val isBot: Boolean = "$number-$index" in botComments
        val user: Map<String, Any> = if (isBot) botJson() else ownerJson()
        mapOf("html_url" to url, "issue_url" to "https://api.github.com/repos/$name/issues/$number", "body" to body, "user" to user, "author_association" to if (isBot) "NONE" else "OWNER",
            "created_at" to time, "updated_at" to time)
    }

    // PR의 댓글을 쓴 때는 차례대로 1초씩 늘어난다.
    private fun comments(exchange: HttpExchange, number: Int) {
        if (exchange.requestMethod == "POST") {
            comment(number, json.readTree(exchange.requestBody)["body"].asString(), isByBot = bot != null)
            return if (afterComment()) exchange.answer(201, emptyMap<String, Any>()) else exchange.close()
        }
        val page: Int = exchange.requestURI.query.substringAfter("&page=").toInt()
        val found: List<Map<String, Any>> = describe(number)
        exchange.answer(200, found.drop((page - 1) * 100).take(100))
    }

    private fun commits(exchange: HttpExchange) {
        val page: Int = exchange.requestURI.query.substringAfter("&page=").toInt()
        val found: List<Map<String, Any>> = commits.drop((page - 1) * 100).take(100)
            .map { (email, parents) -> mapOf("commit" to mapOf("author" to mapOf("email" to email)), "parents" to List(parents) { mapOf("sha" to "1") }) }
        exchange.answer(200, found)
    }

    private fun open(exchange: HttpExchange) {
        val request: JsonNode = json.readTree(exchange.requestBody)
        beforeOpen()
        val head: String = request["head"].asString()
        // 만들었으면 PR의 번호.
        val number: Int? = synchronized(pullRequests) {
            if (pullRequests.any { it["head"].asString() == head }) null else pullRequests.apply { add(request) }.size.also { updatedAt[it] = Instant.now().truncatedTo(ChronoUnit.SECONDS) }
        }
        if (!afterOpen()) return exchange.close()
        if (number == null) {
            val error = mapOf("resource" to "PullRequest", "code" to "custom", "message" to "A pull request already exists for $owner:$head.")
            exchange.answer(422, mapOf("message" to "Validation Failed", "errors" to listOf(error)))
        } else {
            exchange.answer(201, mapOf("html_url" to "$webUrl/$name/pull/$number"))
        }
    }

    private fun HttpExchange.answer(status: Int, body: Any) = answerJson(json, status, body)

    companion object {
        // App의 봇 계정의 숫자 id.
        const val BOT_ID = 900_000_001L
        private const val OUTSIDER_ID = 900_000_002L
        private val CLOSES = Regex("(?im)^closes #(\\d+)$")

        // API로 만든 이슈의 첫 번호.
        const val FIRST_CREATED = 101

        // 병합하면 기준 branch에 생기는 commit.
        val MERGE_COMMIT: String = "e".repeat(40)
    }
}

internal fun HttpExchange.answerJson(json: JsonMapper, status: Int, body: Any) {
    val bytes: ByteArray = json.writeValueAsBytes(body)
    responseHeaders.add("Content-Type", "application/json; charset=utf-8")
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}
