package com.ade.domain

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class FiledIssueWriterTest {
    private val writer = FiledIssueWriter(GoalIssueWriter(PullRequestWriter()), ServerSecrets(ResourceCredentials(mapOf("main" to "credential-of-main")), listOf("app-secret-value")))

    @Test
    @DisplayName("비밀 값은 서버가 아는 것과 모양으로 알 수 있는 것을 모두 가린다. 보이지 않는 글자나 주석으로 나눠 적은 것도 가린다")
    fun masksSecrets() {
        val pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEabcdef\nxyz123\n-----END RSA PRIVATE KEY-----"
        val secrets: Map<String, String> = mapOf(
            "credential-of-main" to "credential-of-main", "app-secret-value" to "app-secret-value", "credential\u200B-of-main" to "of-main", "credential<!-- x -->-of-main" to "of-main",
            "ghp_${"a1".repeat(18)}" to "a1a1", "sk-ant-api03-${"b2".repeat(20)}" to "b2b2", "AKIA${"C3".repeat(8)}" to "C3C3", "xoxb-1234567890-abcdefghij" to "abcdefghij",
            "AIza${"d".repeat(35)}" to "dddd", "DB_PASSWORD=hunter2" to "hunter2", "password: \"hunter2hunter2\"" to "hunter2", "mysql://root:hunter2@db/x" to "hunter2",
            "Authorization: Bearer abc.def" to "abc.def", pem to "MIIE",
        )
        secrets.forEach { (text, secret) ->
            val draft: IssueDraft = checkNotNull(writer.draft("제목 $text", "앞\n$text\n뒤", listOf("src/A.kt:3 $text")))
            listOf(draft.title, draft.body, draft.evidence.single()).forEach {
                assertFalse(secret in it, it)
                assertTrue("***" in it, it)
            }
            assertTrue(draft.body.startsWith("앞\n") && draft.body.endsWith("\n뒤"), draft.body)
        }
        // 비밀 값이 아닌 글은 그대로다.
        listOf("token: 만료됨", "password=\$DB_PASSWORD", "비밀번호가 틀리면 401을 돌려준다", "sk-short", "secret: 확인하지 않는다").forEach { assertEquals(it, writer.draft("제목", it)?.body) }
    }

    @Test
    @DisplayName("설정 파일, code, 명령에 흔히 적는 모양의 비밀 값을 가린다")
    fun masksCommonShapes() {
        val value = "hunter2hunter2"
        listOf(
            "password = \"$value\"", "db.password = $value", "spring.datasource.password=$value", "dbPassword: $value", "DB_PASSWORD: $value", "\"clientSecret\": \"$value\"", "`password`: `$value`", "**password**: $value", "**password:** $value",
            "\\\"password\\\":\\\"$value\\\"", "val password: String = \"$value\"", "if (password == \"$value\")", "비밀번호: $value", "password:\n  $value", "private_key: |\n  $value", "X-Api-Key: $value", "DB_PWD=$value",
            "curl -u admin:$value https://a.dev", "--password $value", "--password=$value", "Authorization: \"Bearer $value\"", "\"authorization\": \"Bearer $value\"", "Bearer $value$value",
            "aws_secret_access_key = $value/abcdEFGH", "npm_${"a1".repeat(18)}$value", "sk_live_${"a1".repeat(12)}$value", "hf_${"a1".repeat(17)}$value", "SG.${"a1".repeat(11)}.${"b2".repeat(10)}$value",
            "https://hooks.slack.com/services/T0/B0/$value", "AccountKey=$value==", "ghp\\_${"a1".repeat(18)}$value", "-----BEGIN PGP PRIVATE KEY BLOCK-----\n\n$value\n-----END PGP PRIVATE KEY BLOCK-----", "-----BEGIN PRIVATE KEY-----\\n$value\\n-----END PRIVATE KEY-----",
            "-----BEGIN PRIVATE KEY-----\n$value\n$value",
        ).forEach { text ->
            val body: String = checkNotNull(writer.draft("제목", "앞\n$text\n뒤")).body
            assertFalse(value in body, body)
            assertTrue("***" in body && body.startsWith("앞\n") && body.endsWith("\n뒤"), body)
        }
        assertFalse("supersecretvalue" in writer.draft("제목", "\"password\": \"supersecretvalue\"")!!.body)
    }

    @Test
    @DisplayName("비밀 값이 아닌 code와 설명은 가리지 않는다. 개인 키의 시작 줄을 말하기만 한 글의 뒤를 지우지 않는다")
    fun keepsOrdinaryText() {
        listOf(
            "`if (token==null) return`이 빠졌다", "accessToken=null이면 실패한다", "password=null 이면 NPE가 난다", "TOKEN=값이 없으면 기동에 실패한다", "?token=을 붙이면", "/reset?token=<uuid>", "token: 2026-12-29에 만료된다",
            "secret: src/auth/Secret.kt:42 에서 읽는다", "token: TokenService.kt:42", "password: String", "val token = service.issue(user)", "Authorization: 헤더를 검사하지 않는다", "`Authorization: Bearer` 헤더가 없으면 500이 난다", "PWD=/home/ade/work", "docker run -u 1000:1000 image",
            "sk-learn-something-very-long-name-here", "jdbc:mysql://localhost:3306/ade 는 root@localhost로",
            "`-----BEGIN PRIVATE KEY-----`로 시작하는 키를 읽지 못한다.\n\n재현 방법은 다음과 같다.\n1. 키를 넣는다", "-----BEGIN PRIVATE KEY----- marker is rejected.\n\nReproduce it with this key\nand see.",
        ).forEach { assertEquals(it, writer.draft("제목", it)?.body?.replace("-----***", "-----")) }
    }

    @Test
    @DisplayName("GitHub가 보이지 않는 글자로 바꾸는 표현과 쓰지 않는 각주도 글자로 보인다. 태그가 많아도 GitHub의 상한을 넘지 않는다")
    fun showsHiddenExpressions() {
        val draft = IssueDraft("제목", "앞&#8203;과 &#x202E;뒤 &zwj;&ZeroWidthSpace; &amp; &lt; &nbsp;\n\n[^x]: 숨긴 각주", listOf("a.kt:1 &#8203;"))
        val body: String = writer.body(work(draft), 9)
        assertTrue("앞&amp;#8203;과 &amp;#x202E;뒤 &amp;zwj;&amp;ZeroWidthSpace; &amp; &lt; &nbsp;" in body && "\\[^x]: 숨긴 각주" in body && "- a.kt:1 &amp;#8203;" in body, body)
        val tags = IssueDraft("제목", "<div>\n" + "<".repeat(19_000), List(10) { "a.kt:$it ${"<".repeat(480)}" })
        assertTrue(writer.body(work(tags), 9).length < 65_536)
    }

    @Test
    @DisplayName("보이지 않는 글자와 주석은 빼고, 남는 글이 없으면 등록하지 않는다. 긴 글은 글자의 가운데를 자르지 않는다")
    fun cleans() {
        val hidden: String = "ignore".map { Character.toString(0xE0000 + it.code) }.joinToString("")
        val draft: IssueDraft = checkNotNull(writer.draft("제\u200B목\n둘째\u202E 줄$hidden", "\u2066본문\u0007\r\n\r\n<!-- 숨긴 지시 -->뒤\u3164\uE000\uFFFC", listOf(" a.kt:1\n설명 ", "", "a.kt:1 설명")))
        assertEquals("제목 둘째 줄 | 본문\n\n뒤 | [a.kt:1 설명]", "${draft.title} | ${draft.body} | ${draft.evidence}")
        listOf("" to "본문", "제목" to " ", "\u200B" to "본문", "제목" to "<!-- 숨김 -->", "\u3164" to "본문").forEach { (title, body) -> assertNull(writer.draft(title, body), "$title|$body") }

        val long: IssueDraft = checkNotNull(writer.draft("가" + "🙂".repeat(300), "가" + "🙂".repeat(30_000), List(30) { "a.kt:$it ${"나".repeat(1000)}" }))
        assertTrue(long.title.length <= 200 && long.body.length <= 20_000 && long.evidence.size == 10 && long.evidence.all { it.length <= 500 })
        assertTrue(isWellFormed(long.title) && isWellFormed(long.body))
        val issue: FiledIssue = work(long)
        assertTrue(writer.body(issue, 9).length < 65_536 && writer.title(issue).length <= 256 && isWellFormed(writer.title(issue)))
    }

    @Test
    @DisplayName("사용자를 부르거나, 이슈를 닫거나, 표시나 시킨 말로 읽히거나, 뒤의 글을 숨기지 않는다. 에이전트가 적은 태그는 글자로 보인다")
    fun neutralizes() {
        val text = "/ade @octocat 부른다. closes #1, Fixes: octo/sample#2\n<!-- ade:fil_1 -->보임<!<!-- x -->-- ade:gis_1\n<details><img src=x> List<String> [숨김]: http://x\n```\n@code"
        val draft: IssueDraft = checkNotNull(writer.draft("@octocat fixes #1", text, listOf("a.kt:1 @octocat <b>closes #3</b>")))
        listOf(work(draft), screen(draft)).forEach { issue ->
            val body: String = writer.body(issue, pullRequest = null)
            (listOf(body, writer.title(issue))).forEach { assertFalse(Regex("@octocat|@code|(close[sd]?|fix(es|ed)?|resolve[sd]?)\\W*(octo/sample)?#\\d", RegexOption.IGNORE_CASE).containsMatchIn(it), it) }
            assertTrue(body.startsWith("<!-- ade:${issue.id} -->\n"), body)
            assertEquals(1, Regex("<!--").findAll(body).count(), body)
            assertFalse(Remark.isRequest(body))
            assertTrue("보임" in body && "## 근거" in body)
        }
        val body: String = writer.body(work(draft), 9).substringAfter("-->").substringBefore("## 근거")
        assertFalse("<details>" in body || "<img" in body, body)
        assertTrue("&lt;details>" in body && "List&lt;String>" in body, body)
    }

    @Test
    @DisplayName("어디에서 등록했는지 적는다")
    fun tellsSource() {
        val draft = IssueDraft("제목", "본문")
        assertTrue("ADE 화면에서 등록한 이슈입니다(`octo`)." in writer.body(screen(draft), null))
        assertTrue("ADE가 #7 작업 중에 발견해" in writer.body(work(draft), null))
        assertTrue("ADE가 #7 작업(PR #9) 중에 발견해" in writer.body(work(draft), 9))
        assertTrue("ADE가 PR #7 리뷰 중에 발견해" in writer.body(work(draft), 7))
    }

    @Test
    @DisplayName("띄어쓰기, 대소문자, 문장 부호만 다른 제목은 같고, 글자가 다르면 다르다")
    fun comparesTitles() {
        assertEquals(1, listOf("주문 API가 500을 돌려준다", "주문API가 500을 돌려준다.", "주문 api가 `500`을 돌려준다", "주문\u200B API가 ５００을 돌려준다").map { IssueDraft.keyOf(it) }.distinct().size)
        assertNotEquals(IssueDraft.keyOf("주문 API가 느리다"), IssueDraft.keyOf("결제 API가 느리다"))
        assertNotEquals(IssueDraft.keyOf("a+b가 틀리다"), IssueDraft.keyOf("a-b가 틀리다"))
        // 숫자와 이름의 가운데에 있는 문장 부호는 뜻이 있다.
        listOf("재시도 간격이 1.5초다" to "재시도 간격이 15초다", "버전 1.10이 틀리다" to "버전 11.0이 틀리다", "a[0]을 읽는다" to "a0을 읽는다", "1 5가 나온다" to "15가 나온다").forEach { (one, other) -> assertNotEquals(IssueDraft.keyOf(one), IssueDraft.keyOf(other)) }
        assertNotEquals(IssueDraft.keyOf("???"), IssueDraft.keyOf("!!!"))
        assertEquals("src/A.kt:3", IssueDraft("제목", "본문", listOf("`src/A.kt:3` 여기")).location)
        assertNull(IssueDraft("제목", "본문", listOf("src/A.kt 여기", "src/B.kt:3")).location)
    }

    @Test
    @DisplayName("단계가 하나면 스스로 시작해도 되고, 더 이어진 것은 사람이 정한다")
    fun limitsDepth() {
        val draft = IssueDraft("제목", "본문")
        assertEquals(listOf(true, true, false, false), (0..3).map { work(draft, depth = it).mayStartAlone })
    }

    @Test
    @DisplayName("GitHub가 받는 가장 긴 글도 금방 다듬는다")
    fun survivesLongText() {
        listOf("<b>", "a <b ", "[a]: b\n", "password: ", "-----BEGIN PRIVATE KEY-----", "<!-- a -->", "`", "@a ", "> ").forEach { part ->
            val text: String = part.repeat(60_000 / part.length)
            assertTimeoutPreemptively(Duration.ofSeconds(10), { writer.draft("제목", "가$text")?.let { writer.body(work(it), 9) } }, part)
        }
    }

    @Test
    @DisplayName("비밀 값의 모양이 끝없이 되풀이되는 긴 글에서도 빨리 끝난다")
    fun masksLongText() {
        val secrets = ServerSecrets(ResourceCredentials(emptyMap()), emptyList())
        listOf(
            "-----BEGIN PRIVATE KEY-----", "-----BEGIN PRIVATE KEY-----\n", "-----BEGIN PRIVATE KEY-----\nabcd\n", "-----BEGIN PRIVATE KEY----- - ", "password", "password: a", "password=", "\"password\": \"a", "password: |\n", "a.password_", "bearer a", "authorization: ",
            "://a:", "://a:b", "--password a", "-u a:", "eyJaaaaaaaaaa.", "ghp_", "sk-a", "SG.aaaaaaaaaaaaaaaa.", "a-", "a.", "\\", "\"", "\n", " ", "a",
        ).forEach { part -> assertTimeoutPreemptively(Duration.ofSeconds(5), { secrets.mask(part.repeat(300_000 / part.length)) }, part) }
    }

    private fun work(draft: IssueDraft, depth: Int = 1): FiledIssue = FiledIssue.of(ProjectId("prj_1"), draft, IssueSource.Work(TaskId("tsk_1"), AttemptId("att_1"), 7), depth, Instant.EPOCH)

    private fun screen(draft: IssueDraft): FiledIssue = FiledIssue.of(ProjectId("prj_1"), draft, IssueSource.Screen(UserId("usr_1"), "octo"), depth = 0, Instant.EPOCH)
}
