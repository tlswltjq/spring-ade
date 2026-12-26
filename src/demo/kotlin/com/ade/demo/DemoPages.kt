package com.ade.demo

import com.ade.storage.FakeGitHub

// 가짜 GitHub의 화면. 진짜로 보이지 않게 늘 위에 가짜라고 적는다.
class DemoPages(
    private val github: FakeGitHub,
    private val adeUrl: String,
) {
    fun home(): String = page(
        "octo/sample",
        """
        <h1>octo/sample</h1>
        <p>이슈를 하나 열고 <code>/ade</code>라고 댓글을 쓰면 ADE가 맡는다. <a href="$adeUrl">ADE의 화면</a>에서 진행을 보고, 여기에서 PR을 본다.</p>
        <div id="live">
        <h2>이슈</h2>
        <ul>${DemoIssue.entries.joinToString("") { """<li><a href="/octo/sample/issues/${it.number}">#${it.number} ${escape(it.title)}</a><p>볼 수 있는 것: ${escape(it.shows)}</p></li>""" }}</ul>
        <h2>PR</h2>
        ${pullRequests().ifEmpty { "<p>아직 없다. ADE가 열면 여기에 나온다.</p>" }}
        </div>
        <h2>서버를 껐다 켜 보기</h2>
        <p>#101을 맡기고 agent가 실행 중일 때 terminal에서 서버를 강제로 끝냈다가 켠다. 끊긴 시도를 남기고 새 시도로 이어 간다.</p>
        <pre class="code">docker compose -f demo/compose.yml kill ade
docker compose -f demo/compose.yml start ade</pre>
        """,
    )

    private fun pullRequests(): String = github.pullRequests.withIndex().reversed()
        .joinToString("") { (index, request) -> """<li><a href="/octo/sample/pull/${index + 1}">#${index + 1} ${escape(request["title"].asString())}</a> ${state(index + 1)}</li>""" }
        .let { if (it.isEmpty()) "" else "<ul>$it</ul>" }

    fun issue(number: Int): String = page(
        "#$number ${github.titles[number]}",
        """
        <p><a href="/octo/sample">octo/sample</a></p>
        <h1>${escape(github.titles[number].orEmpty())} <span class="muted">#$number</span></h1>
        ${note(DemoIssue.entries.find { it.number == number }?.let { "볼 수 있는 것: ${it.shows}" })}
        <pre>${text(github.issues[number].orEmpty())}</pre>
        <div id="live">${comments(number)}</div>
        ${commentForm("/octo/sample/issues/$number", "/ade")}
        """,
    )

    // ci는 success, failure, running이다. 병합했으면 null이다.
    fun pullRequest(number: Int, commits: List<String>, diff: String, ci: String?): String {
        val request = github.pullRequests[number - 1]
        val ciText: String = when (ci) {
            null -> ""
            "success" -> """<p class="good">CI 통과</p>"""
            "running" -> "<p>CI가 도는 중이다. 통과하면 병합할 수 있다.</p>"
            else -> """<p class="bad">CI 실패. ADE가 로그를 읽고 고친다. 두 번까지 한다. 통과하면 병합할 수 있다.</p>"""
        }
        val merge: String = if (ci != "success") "" else """<form method="post" action="/octo/sample/pull/$number/merge"><button>병합</button></form>"""
        return page(
            "#$number ${request["title"].asString()}",
            """
            <p><a href="/octo/sample">octo/sample</a></p>
            <h1>${escape(request["title"].asString())} <span class="muted">#$number</span></h1>
            <div id="live">
            <p>${state(number)} <code>${escape(request["head"].asString())}</code>를 <code>main</code>으로</p>
            <details open><summary>본문</summary><pre>${text(request["body"].asString())}</pre></details>
            <h2>commit</h2>
            <ul>${commits.joinToString("") { "<li><code>${escape(it)}</code></li>" }}</ul>
            <h2>바뀐 것</h2>
            <pre class="diff">${diff.trimEnd().lines().joinToString("\n") { line(it) }}</pre>
            $ciText
            $merge
            ${comments(number)}
            </div>
            ${if (ci == null) "<p>병합했다. ADE는 끝난 PR의 댓글을 더 보지 않는다.</p>" else commentForm("/octo/sample/pull/$number", "/ade 바꾼 이유를 문서에도 적어 줘")}
            """,
        )
    }

    fun notFound(): String = page("없는 주소", """<p>체험에는 없는 주소다. <a href="/octo/sample">처음으로</a></p>""")

    private fun state(number: Int): String =
        if ("merged_at" in github.changes[number].orEmpty()) """<span class="good">병합됨</span>""" else "<span>열려 있음</span>"

    private fun line(text: String): String = when {
        text.startsWith("+") -> """<span class="good">${escape(text)}</span>"""
        text.startsWith("-") -> """<span class="bad">${escape(text)}</span>"""
        else -> escape(text)
    }

    // 진짜 GitHub처럼 ADE는 token의 주인으로 댓글을 단다. 보이지 않는 표시로 구별한다.
    private fun comments(number: Int): String = "<h2>댓글</h2>" + github.comments[number].orEmpty().joinToString("") {
        """<div class="comment"><p class="muted">${if (COMMENT.containsMatchIn(it)) "ADE가 octo의 token으로 단 댓글" else "octo(나)"}</p><pre>${text(it)}</pre></div>"""
    }.ifEmpty { "<p>없다.</p>" }

    private fun commentForm(action: String, default: String): String =
        """<form method="post" action="$action/comment"><textarea name="body" rows="3" aria-label="댓글">${escape(default)}</textarea><button>댓글 쓰기</button></form>
        <p class="muted">ADE는 <code>/ade</code>로 시작하는 댓글만 본다. 가짜 agent는 적은 말을 이해하지 못하고 정해 둔 일을 한다.</p>"""

    private fun note(text: String?): String = if (text == null) "" else """<p class="note">${escape(text)}</p>"""

    private fun text(markdown: String): String =
        escape(markdown.replace(COMMENT, "").trim()).replace(ADDRESS) { """<a href="${it.value}">${it.value}</a>""" }

    private fun escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(title: String, main: String): String =
        """
        <!DOCTYPE html>
        <html lang="ko">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>${escape(title)} · 가짜 GitHub</title>
        <style>$STYLE</style>
        </head>
        <body>
        <p class="banner">ADE 체험용 가짜 GitHub입니다. 진짜 GitHub와 연결되어 있지 않습니다.</p>
        <main>
        """.trimIndent() + main + "</main><script>$REFRESH</script></body></html>"

    companion object {
        private val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
        private val ADDRESS = Regex("""https?://[\w./:#-]*[\w/]""")

        // 적던 댓글이 사라지지 않게 바뀌는 곳만 새로 고친다. 접거나 펼친 것도 그대로 둔다.
        private const val REFRESH = """
            setInterval(async () => {
              const live = document.getElementById('live');
              if (!live || document.hidden) return;
              try {
                const page = new DOMParser().parseFromString(await (await fetch(location.href)).text(), 'text/html');
                const fresh = page.getElementById('live');
                const details = live.querySelector('details');
                if (details && !details.open) fresh.querySelector('details').open = false;
                if (fresh.innerHTML !== live.innerHTML) live.innerHTML = fresh.innerHTML;
              } catch (e) { /* 껐다. 켜지면 이어서 한다. */ }
            }, 2000);
        """
        private const val STYLE = """
            :root { color-scheme: light dark; --line: #8884; --good: #0a8f1f; --bad: #d03435; }
            body { margin: 0; font: 15px/1.6 system-ui, sans-serif; word-break: keep-all; overflow-wrap: anywhere; }
            main { max-width: 860px; margin: 0 auto; padding: 16px 24px 48px; }
            .banner { margin: 0; padding: 8px 24px; background: #fbb315; color: #191919; }
            .note { padding: 8px 12px; border: 1px solid #fbb315; border-radius: 6px; }
            .muted { color: #777; } .good { color: var(--good); } .bad { color: var(--bad); }
            h1 { font-size: 22px; } h2 { font-size: 17px; margin: 24px 0 8px; }
            pre { margin: 0; padding: 12px; border: 1px solid var(--line); border-radius: 6px; white-space: pre-wrap; font: inherit; }
            pre.diff, pre.code { font: 13px/1.5 ui-monospace, monospace; }
            .comment { margin-bottom: 12px; } .comment p { margin: 0 0 4px; }
            li p { margin: 0 0 8px; }
            textarea { display: block; width: 100%; box-sizing: border-box; margin: 16px 0 8px; font: inherit; }
        """
    }
}
