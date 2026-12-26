package com.ade.demo

import com.ade.answerGit
import com.ade.storage.CommandLine
import com.ade.storage.FakeGitHub
import com.sun.net.httpserver.HttpExchange
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

// 체험(demo/)의 가짜 GitHub를 띄운다. 인자는 이 화면의 주소(예: http://localhost:8091), ADE의 화면의 주소, 예시 저장소의 파일이 있는 폴더다.
fun main(arguments: Array<String>) {
    val webUrl: String = arguments[0]
    // container 밖에서 연결할 수 있어야 한다. 밖에서 받는 주소는 compose가 127.0.0.1로 묶는다.
    DemoGitHub(InetSocketAddress(URI(webUrl).port), webUrl, arguments[1], Path.of(arguments[2]))
    println("ready: $webUrl")
}

// 테스트가 쓰는 가짜 GitHub에 사람이 누를 화면, CI, 병합을 더한 것. 저장소는 octo/sample 하나다. 끄면 모두 잊는다.
class DemoGitHub(address: InetSocketAddress, webUrl: String, adeUrl: String, sample: Path) : AutoCloseable {
    private val github = FakeGitHub(address, webUrl)
    private val git = CommandLine("git", Duration.ofMinutes(1), USER)
    private val bash = CommandLine("bash", Duration.ofMinutes(1), mapOf("LC_ALL" to "C.UTF-8"))
    private val root: Path = Files.createTempDirectory("demo-github")
    private val origin: Path = Files.createDirectories(root.resolve("octo/sample.git"))

    // commit마다 CI를 한 번 돌린다.
    private val ciRuns: MutableMap<String, CompletableFuture<String>> = ConcurrentHashMap()
    private val pages = DemoPages(github, adeUrl)

    init {
        createRepository(sample)
        DemoIssue.entries.forEach {
            github.titles[it.number] = it.title
            github.issues[it.number] = it.body
        }
        github.datesPullRequestComments = true
        github.headOf = ::headOf
        github.ciOf = ::ciOf
        github.afterOpen = {
            // 방금 연 PR이 마지막이다. 이미 연 때를 적은 것은 그대로 둔다.
            github.changes.putIfAbsent(github.pullRequests.size, mapOf("created_at" to now()))
            true
        }
        github.serve("/octo/sample.git/") { exchange -> exchange.answer { answerGit(root, it) } }
        // 이 가짜 GitHub가 언제 뜬 것인지. 새로 떴으면 서버도 새 DB로 시작한다(demo/start.sh).
        val startedAt: String = System.currentTimeMillis().toString()
        github.serve("/started-at") { exchange -> exchange.answer { it.text(200, "text/plain", startedAt) } }
        github.serve("/") { exchange -> exchange.answer(::show) }
    }

    private fun createRepository(sample: Path) {
        git.run(origin, "init", "--quiet", "--bare", "--initial-branch=main")
        val work: Path = root.resolve("work")
        git.run(root, "clone", "--quiet", "$origin", "$work")
        sample.toFile().copyRecursively(work.toFile())
        git.run(work, "add", "--all")
        git.run(work, "commit", "--quiet", "--message=예시 저장소를 만든다")
        git.run(work, "push", "--quiet", "origin", "HEAD:main")
    }

    private fun headOf(branch: String): String = git.run(origin, "rev-parse", "refs/heads/$branch").trim()

    // 저장소의 ci.sh를 실제로 실행한다. 아직 돌고 있으면 null이다.
    private fun ciOf(commit: String): String? = ciRuns.computeIfAbsent(commit) { CompletableFuture.supplyAsync { runCi(commit) } }.getNow(null)

    private fun runCi(commit: String): String {
        val folder: Path = Files.createTempDirectory(root, "ci")
        // index를 따로 쓴다. 저장소의 것을 함께 쓰면 동시에 도는 CI끼리 잠금에 걸린다.
        val checkout = CommandLine("git", Duration.ofMinutes(1), USER + ("GIT_INDEX_FILE" to "$folder.index"))
        return try {
            checkout.run(origin, "--work-tree=$folder", "restore", "--source=$commit", "--worktree", ":/")
            Thread.sleep(CI_TIME)
            bash.run(folder, "-c", "bash ci.sh >&2")
            "success"
        } catch (e: IllegalStateException) {
            github.ciLog = e.message.orEmpty()
            "failure"
        }
    }

    private fun show(exchange: HttpExchange) {
        val path: List<String> = exchange.requestURI.path.trim('/').split('/')
        val number: Int? = path.getOrNull(3)?.toIntOrNull()
        val branch: String? = if (path.getOrNull(2) == "pull" && number != null) github.pullRequests.getOrNull(number - 1)?.get("head")?.asString() else null
        val isIssue: Boolean = path.getOrNull(2) == "issues" && number in github.issues
        when {
            path == listOf("") -> exchange.redirect("/octo/sample")
            path == listOf("octo", "sample") -> exchange.html(200, pages.home())
            number == null || (branch == null && !isIssue) -> exchange.html(404, pages.notFound())
            exchange.requestMethod == "POST" -> {
                if (path.getOrNull(4) == "merge" && branch != null) merge(number, branch) else comment(number, exchange)
                exchange.redirect("/octo/sample/${path[2]}/$number")
            }
            branch == null -> exchange.html(200, pages.issue(number))
            else -> {
                val state: Map<String, String> = github.changes[number].orEmpty()
                val head: String = headOf(branch)
                // 병합하면 기준 branch가 움직인다. 갈라진 곳부터 비교하면 그 뒤에도 같다.
                val base: String = state["base"] ?: git.run(origin, "merge-base", "main", head).trim()
                val commits: List<String> = git.run(origin, "log", "--reverse", "--format=%h %s", "$base..$head").lines().filter { it.isNotBlank() }
                val ci: String? = if ("merged_at" in state) null else ciOf(head) ?: "running"
                exchange.html(200, pages.pullRequest(number, commits, git.run(origin, "diff", base, head), ci))
            }
        }
    }

    private fun comment(number: Int, exchange: HttpExchange) {
        val form: String = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
        val body: String = URLDecoder.decode(form.substringAfter("body=", ""), Charsets.UTF_8).trim()
        if (body.isNotEmpty()) github.comment(number, body)
    }

    // CI를 통과하지 않은 것은 병합하지 않는다. main의 CI가 깨지면 뒤의 PR도 모두 실패한다. 충돌해도 하지 않는다.
    @Synchronized
    private fun merge(number: Int, branch: String) {
        val before: Map<String, String> = github.changes[number].orEmpty()
        if ("merged_at" in before) return
        val head: String = headOf(branch)
        if (ciOf(head) != "success") return
        val base: String = git.run(origin, "merge-base", "main", head).trim()
        val tree: String = try {
            git.run(origin, "merge-tree", "--write-tree", "main", head).lines().first()
        } catch (e: IllegalStateException) {
            return github.comment(number, "앞서 병합한 것과 같은 곳을 고쳐 충돌한다. 이 체험에서는 충돌을 풀 수 없다.")
        }
        val merged: String = git.run(origin, "commit-tree", tree, "-p", "main", "-p", head, "-m", "Merge pull request #$number").trim()
        git.run(origin, "update-ref", "refs/heads/main", merged)
        github.changes[number] = before + mapOf("merged_at" to now(), "closed_at" to now(), "base" to base)
    }

    private fun now(): String = "${Instant.now().truncatedTo(ChronoUnit.SECONDS)}"

    override fun close() = github.close()

    companion object {
        private val CI_TIME: Duration = Duration.ofSeconds(5)
        private val USER: Map<String, String> = listOf("AUTHOR", "COMMITTER").flatMap { listOf("GIT_${it}_NAME" to "octo", "GIT_${it}_EMAIL" to "octo@example.com") }.toMap()
    }
}

private fun HttpExchange.answer(action: (HttpExchange) -> Unit) = try {
    action(this)
} catch (e: Exception) {
    e.printStackTrace()
    // 이미 답하기 시작했으면 연결만 끊는다.
    if (responseCode == -1) sendResponseHeaders(500, -1) else Unit
} finally {
    close()
}

private fun HttpExchange.redirect(path: String) {
    responseHeaders.add("Location", path)
    sendResponseHeaders(303, -1)
}

private fun HttpExchange.html(status: Int, body: String) = text(status, "text/html", body)

private fun HttpExchange.text(status: Int, type: String, body: String) {
    val bytes: ByteArray = body.toByteArray()
    responseHeaders.add("Content-Type", "$type; charset=utf-8")
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.write(bytes)
}
