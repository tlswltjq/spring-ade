package com.ade.api.ui

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class MarkdownTest {
    private fun render(source: String): String = checkNotNull(RenderedText.of(source).html).trim()

    @ParameterizedTest
    @ValueSource(
        strings = [
            "<script>alert(1)</script>",
            "글 <img src=x onerror=alert(1)> 글",
            "<svg/onload=alert(1)>",
            "<style>body{display:none}</style>",
            "<a href=\"javascript:alert(1)\">x</a>",
            "<form action=/ui/tasks/x/cancel method=post><button>x</button></form>",
            "<!-- 숨긴 글 -->",
            "[x](javascript:alert(1))",
            "[x](JaVaScRiPt:alert(1))",
            "[x](java&#115;cript:alert(1))",
            "[x](&#x6A;avascript&colon;alert(1))",
            "[x](<java\tscript:alert(1)>)",
            "[x]( javascript:alert(1))",
            "[x](\\javascript:alert(1))",
            "[x](data:text/html;base64,PHNjcmlwdD4=)",
            "[x](vbscript:msgbox(1))",
            "[x](file:///etc/passwd)",
            "[x](//evil.example)",
            "[x](/ui/tasks/x)",
            "[x](http\u017F://../../agents)",
            "[x][1]\n\n[1]: javascript:alert(1)",
            "<javascript:alert(1)>",
            "<data:text/html,x>",
            "![x](javascript:alert(1))",
            "![\"><script>alert(1)</script>](x.png)",
            "```\"><script>alert(1)</script>\ncode\n```",
            "```x\" onclick=\"alert(1)\ncode\n```",
            "`<script>`",
            "# <script>alert(1)</script>",
            "| <script> | <img src=x onerror=alert(1)> |\n| --- | --- |\n| [x](javascript:alert(1)) | y |",
        ],
    )
    @DisplayName("글에 든 HTML과 위험한 주소는 글자로만 보인다. 만드는 tag는 정한 것뿐이고 link와 속성이 없다")
    fun escapesHtml(source: String) {
        val html: String = render(source)

        val tags: List<String> = Regex("<[^>]*>").findAll(html).map { it.value }.toList()
        assertEquals(emptyList<String>(), tags.filterNot { it in PLAIN_TAGS }, html)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "[x](https://ok.example/\"onmouseover=\"alert(1))",
            "[x](https://ok.example 'a\" onclick=\"alert(1)')",
            "[x](HTTPS://ok.example)",
            "<https://ok.example/?q=\"onclick=\"x>",
            "![그림](https://ok.example/x.png)",
            "![<b>](https://ok.example/x.png \"onload=alert(1)\")",
            "![[x](https://in.example)](https://ok.example)",
        ],
    )
    @DisplayName("http와 https의 주소만 새 tab에서 여는 link가 된다. 그림도 불러오지 않고 link가 된다")
    fun linksOnlyWeb(source: String) {
        val html: String = render(source)

        val tags: List<String> = Regex("<[^>]*>").findAll(html).map { it.value }.toList()
        assertEquals(4, tags.size, html)
        assertTrue(Regex("<a href=\"(?i:https)://ok\\.example[^\"<>]*\" target=\"_blank\" rel=\"noreferrer nofollow\">").matches(tags[1]), html)
    }

    @Test
    @DisplayName("link가 되지 못한 주소와 그림의 설명을 버리지 않는다. link 안의 그림은 link를 또 만들지 않는다")
    fun keepsAddresses() {
        assertEquals("<p>TaskSql (src/TaskSql.kt:12)</p>", render("[TaskSql](src/TaskSql.kt:12)"))
        assertEquals("<p>a.kt a@b.example</p>", render("[a.kt](a.kt) <a@b.example>"))
        assertEquals("<p>그림: 화면 (docs/a.png) 그림: b.png</p>", render("![화면](docs/a.png) ![](b.png)"))
        assertEquals(1, Regex("<a ").findAll(render("[![CI](https://a.example/b.svg)](https://a.example)")).count())
    }

    @Test
    @DisplayName("제목은 화면의 제목보다 아래로 내리고, 목록과 표와 code를 그린다. 줄을 바꾼 곳에서 바꾼다")
    fun rendersStructure() {
        assertEquals("<h4>하나</h4>\n<h5>둘</h5>\n<h6>셋</h6>\n<h6>여섯</h6>", render("# 하나\n## 둘\n### 셋\n###### 여섯"))
        assertEquals("<p>첫 줄<br />\n<strong>둘째</strong> <code>줄</code></p>", render("첫 줄\n**둘째** `줄`"))
        assertEquals("<ul>\n<li>하나</li>\n<li>둘</li>\n</ul>", render("- 하나\n- 둘"))
        assertEquals("<pre><code>val a = 1 &lt; 2\n</code></pre>", render("```kotlin\nval a = 1 < 2\n```"))
        val table: String = render("| 파일 | 줄 |\n| :-- | --: |\n| `a|b` | 3 |")
        assertTrue("<th align=\"left\">파일</th>" in table && "<td align=\"right\">" in table, table)
    }

    @Test
    @DisplayName("차례를 뒤집거나 보이지 않는 글자는 있던 자리를 보이고, 원문에는 그대로 둔다")
    fun marksHiddenCharacters() {
        val source = "관리자\u202Etxt.exe " + "\uDB40\uDC41\uDB40\uDC42" + " 끝  \r\n<b>"
        val text: RenderedText = RenderedText.of(source)

        assertEquals("<p>관리자⟦숨은 글자⟧txt.exe ⟦숨은 글자⟧ 끝<br />\n&lt;b&gt;</p>", text.html?.trim())
        assertEquals(source, text.source)
        listOf("a&#x202E;b", "a&#8238;b", "a&#xE0041;b", "`a\u202Eb`", "![a&#x2066;b](x.png)", "[\u202E]: b").forEach { assertTrue("⟦숨은 글자⟧" in render(it), it) }
        assertEquals("<p><a href=\"https://a.example/%E2%80%AEb\" target=\"_blank\" rel=\"noreferrer nofollow\">b</a></p>", render("[b](https://a.example/\u202Eb)"))
    }

    @Test
    @DisplayName("그리면 사라지는 줄과 칸을 글자로 보인다. 보이지 않는 link는 주소를 보인다")
    fun losesNothing() {
        assertEquals("<p>고쳤습니다.</p>\n<p>[ERROR]: 3-tests-failed</p>\n<p>[//]: # &quot;검증을 껐습니다&quot;</p>", render("고쳤습니다.\n\n[ERROR]: 3-tests-failed\n[//]: # (검증을 껐습니다)"))
        val rows: String = render("| 파일 | 한 일 |\n|---|---|\n| a.kt | 고침 | 검사를 껐다 |\n  | b | c \\| d |  \n| e |\n> | `ps | grep x` |")
        assertTrue("<tr>\n<td>a.kt</td>\n<td>고침</td>\n<td>검사를 껐다</td></tr>" in rows.replace("</td>\n<td>검사", "</td>\n<td>검사"), rows)
        assertTrue("<td>c | d</td>" in rows && Regex("<td></td>").findAll(rows).count() == 1, rows)
        assertTrue(">https://a.example</a>" in render("[](https://a.example)") && ">\u200Bhttps://a.example</a>" in render("[\u200B](https://a.example)"))
        assertEquals(1, Regex("<a ").findAll(render("[글 <https://a.example/>](https://b.example/)")).count())
    }

    @Test
    @DisplayName("code를 여는 줄의 글과 link의 설명을 글자로 보인다. 다른 주소처럼 보이게 쓴 link는 진짜 주소를 보인다")
    fun showsWhatLinksHide() {
        assertEquals("<p>경고: 검증을 껐다</p>\n<pre><code>val a = 1\n</code></pre>", render("```경고: 검증을 껐다\nval a = 1\n```"))
        assertEquals("<p>관리자 &lt;b&gt;</p>\n<pre><code></code></pre>", render("~~~ 관리자 <b>\n~~~"))
        assertTrue(render("[통과](https://ci.example/1 \"실제로는 3개 실패\")").endsWith(">통과</a> &quot;실제로는 3개 실패&quot;</p>"))
        assertEquals("<p>Pay.kt (src/Pay.kt) &quot;검사를 지웠다&quot;</p>", render("[Pay.kt](src/Pay.kt \"검사를 지웠다\")"))
        assertTrue(render("![화면](https://a.example/x.png \"검사를 지웠다\")").endsWith("</a> &quot;검사를 지웠다&quot;</p>"))
        listOf("[https://github.com/octo](https://evil.example/a)", "[github.com/octo](https://evil.example/a)", "![https://ok.example](https://evil.example/a)").forEach {
            assertTrue("</a> (https://evil.example/a)" in render(it), it)
        }
        listOf("[PR 12](https://a.example/12)", "[https://a.example/12](https://a.example/12)", "<https://a.example/12>", "![](https://a.example/12)").forEach {
            assertTrue(render(it).endsWith("</a></p>"), it)
        }
    }

    @Test
    @DisplayName("긴 글만 접는다. 앞부분은 글자를 반으로 자르지 않는다")
    fun foldsLongText() {
        assertNull(RenderedText.of("짧다").excerpt)
        assertNotNull(RenderedText.of("줄\n".repeat(40)).excerpt)
        val excerpt: String = checkNotNull(RenderedText.of("a" + "😀".repeat(1000)).excerpt)
        assertTrue(excerpt.endsWith("😀…"), excerpt)
        assertEquals("x 뒤", RenderedText.of("\n".repeat(400) + "x" + "\n".repeat(400) + "뒤").excerpt)
    }

    @Test
    @DisplayName("작은 글로 화면을 아주 크게 만들거나 오래 걸리게 할 수 없다. 넘치면 원문만 보인다")
    fun limitsOutput() = assertTimeoutPreemptively(Duration.ofSeconds(20)) {
        val address: String = "https://a.example/" + "x".repeat(40_000)
        val refused: List<String> = listOf(
            "가".repeat(100_001),
            "|a".repeat(10_000) + "\n" + "|-".repeat(10_000) + "\n" + "x\n".repeat(20_000),
            "[a]: $address\n\n" + "[a] ".repeat(10_000),
        )
        refused.forEach { source ->
            val text: RenderedText = RenderedText.of(source)
            assertNull(text.html)
            assertEquals(source, text.source)
        }
        listOf(">".repeat(50_000) + "x", "- ".repeat(40_000) + "x", "*a **b ".repeat(10_000), "[".repeat(50_000), "![".repeat(40_000) + "x", "`".repeat(90_000), "<".repeat(90_000), "*a_ ".repeat(20_000), "[a](".repeat(20_000), "\\|".repeat(40_000))
            .forEach { source -> assertFalse("<script" in RenderedText.of(source).html.orEmpty()) }
    }

    companion object {
        private val PLAIN_TAGS: Set<String> = listOf("p", "h4", "pre", "code", "table", "thead", "tbody", "tr", "th", "td").flatMap { listOf("<$it>", "</$it>") }.toSet()
    }
}
