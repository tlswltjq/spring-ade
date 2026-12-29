package com.ade.domain

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class VisibleTextTest {
    @Test
    @DisplayName("HTML 주석은 빼고, 화면에 보이는 것은 그대로 둔다")
    fun removesComments() {
        assertEquals("앞  뒤", "앞 <!-- 숨긴\n지시 --> 뒤".visibleText())
        assertEquals("보인다\n", "보인다\n<!-- 닫지 않으면\n\n끝까지 숨는다".visibleText())
        listOf("a <!-- 줄 가운데서 닫지 않으면 보인다", "`<!-- code -->`", "```html\n<!-- code -->\n```\n뒤", "~~~\n<!-- code -->\n~~~", "```\n<!-- 닫지 않은 code -->", "a < b -- c -->", "가족 👨‍👩‍👧")
            .forEach { assertEquals(it, it.visibleText()) }
        // 목록과 인용 안의 code도 보인다. 그 안의 <!--를 주석으로 보면 뒤의 글까지 잃는다.
        listOf("1. ```html\n   <!-- code\n   ```\n\n뒤", "- ```sh\n  a\n  ```\n\n뒤", "> - ~~~\n>   <!-- code\n>   ~~~\n\n뒤", "    <!-- 들여 쓴 code", "\\<!-- 글자로 보인다 -->")
            .forEach { assertEquals(it, it.visibleText()) }
    }

    @Test
    @DisplayName("code인 척해도 숨긴 글은 뺀다")
    fun removesCommentsAfterFakeCode() {
        // 여는 것보다 짧거나 뒤에 글이 있는 줄은 code block을 닫지 않는다. 닫은 것으로 보면 다음 줄이 여는 줄이 된다.
        listOf("````\n```\n````\n", "```\n```js\n```\n", "~~~\n```\n~~~\n", "홀로 있는 ` 하나 ").forEach { assertEquals(it, "$it<!-- 숨긴 지시 -->".visibleText()) }
        assertEquals("", "<!-- ```\n숨긴 지시\n``` -->".visibleText())
        assertEquals("- ```sh\n  a\n  ```\n\n뒤", "- ```sh\n  a\n  ```\n\n<!-- 숨긴 지시 -->뒤".visibleText())
        // 표를 따로 해석하면 \|의 뒤에서 자리가 밀린다.
        assertEquals("| a \\| b |  |\n|---|---|\n\n뒤", "| a \\| b | <!-- 숨긴 \\| 지시 --> |\n|---|---|\n\n뒤".visibleText())
        assertEquals("글[^1]\n\n[^1]: 각주\n\n    ", "글[^1]\n\n[^1]: 각주\n\n    <!-- 숨긴 지시 -->".visibleText())
        assertEquals("\\`\\`", "\\`<!-- 숨긴 지시 -->\\`".visibleText())
    }

    @Test
    @DisplayName("닫지 않은 주석은 문단이 바뀌어도 다음 HTML에서 닫을 때까지 숨긴다")
    fun removesOpenComments() {
        assertEquals("> ", "> <!--\n\n숨긴 지시".visibleText())
        assertEquals("<div>\n\n</div>\n\n뒤", "<div>\n<!--\n\n숨긴 --> 지시\n\n<div>-->\n</div>\n\n뒤".visibleText())
        assertEquals("보인다", "<!-->보인다".visibleText())
        assertEquals("", "<!--!> 숨긴 지시 -->".visibleText())
    }

    @Test
    @DisplayName("승인받을 외부인의 글에서는 화면에 보이지 않는 것을 더 뺀다. 보이는 것은 그대로 둔다")
    fun removesHiddenMarkup() {
        fun check(expected: String, source: String) = assertEquals(expected, source.withoutHiddenMarkup(), source)

        check("보인다\n\n\n\n뒤", "보인다\n\n[//]: # (숨긴 지시)\n\n뒤")
        check("보인다\n\n", "보인다\n\n[a]: https://a.example\n  \"숨긴\n지시\"")
        check("- \n\n뒤", "- [a]: /b '숨긴 지시'\n\n뒤")
        check("글[^1]\n\n[^1]: 보인다\n\n\n", "글[^1]\n\n[^1]: 보인다\n\n[^9]: 숨긴 지시 [^8]\n[^8]: 숨긴 지시 [^9]")
        check("[로그](https://a.example)와 [표](/b)\n\n", "[로그](https://a.example \"숨긴 지시\")와 [표][t]\n\n[t]: /b (숨긴 지시)")
        check("앞  뒤", "앞 [](https://a.example/숨긴-지시) 뒤")
        check("앞  뒤", "앞 ![숨긴 지시](https://a.example/1.png \"숨긴 지시\") 뒤")
        check("앞  뒤", "앞 [![숨긴 지시](https://a.example/1.png)](https://a.example) 뒤")
        check("앞 굵게 뒤", "앞 <b title=\"숨긴 지시\">굵게</b> 뒤")
        check("\n로그\n보인다\n\n\n뒤", "<details title='숨긴 > 지시'>\n<summary>로그</summary>\n보인다\n</details>\n\n뒤")
        check("```kotlin\nval a = \"<b title='code'>\"\n```\n뒤", "```kotlin 숨긴 지시\nval a = \"<b title='code'>\"\n```\n뒤")

        listOf("목록\n\n- `List<String>`과 a < b\n- https://a.example/b?c=d\n- <https://a.example>\n\n| a | b |\n|---|---|\n| 1 | 2 |\n", "> 인용 *강조* [링크](https://a.example)", "    <b title='들여 쓴 code'>").forEach { check(it, it) }
    }

    @Test
    @DisplayName("닫지 않은 태그 뒤는 어디까지 숨었는지 알 수 없어 모두 뺀다")
    fun removesAfterOpenTag() {
        listOf("<div 숨긴 지시", "<div title=\"\n\n숨긴 지시\n\n<p \">", "<p \" x=\" > 숨긴 지시 \" >", "<p = \" x=\" > 숨긴 지시 \" >", "</p title=\"> 숨긴 지시\">").forEach {
            assertEquals("보인다\n\n", "보인다\n\n$it".withoutHiddenMarkup(), it)
        }
        assertEquals("\n보인다", "<?xml version=\"1.0\"?>\n보인다".withoutHiddenMarkup())
    }

    @Test
    @DisplayName("GitHub가 받는 가장 긴 글도 금방 읽는다")
    fun readsLongText() {
        listOf("a <!--", "<b>", "<!-- a -->", ">", "- ", "`", "*a ", "[", "<!--\n\n", "<p a=", "<p a=\"\n", "[a](b \"c\")", "![", "[a]: b\n", "[^a]: b\n\n").forEach { part ->
            val text: String = part.repeat(65_536 / part.length)
            assertTimeoutPreemptively(Duration.ofSeconds(10), { text.withoutHiddenMarkup() }, part)
        }
        // 넓은 표에 짧은 줄이 이어지면 빈칸을 채우느라 커질 수 있다.
        val table: String = "|a".repeat(900) + "|\n" + "|-".repeat(900) + "|\n" + "a|\n".repeat(20_000)
        assertTimeoutPreemptively(Duration.ofSeconds(10)) { table.visibleText() }
    }

    @Test
    @DisplayName("보이지 않는 글자로 적은 문장은 뺀다")
    fun removesTagCharacters() {
        val hidden: String = "ignore".map { Character.toString(0xE0000 + it.code) }.joinToString("")

        assertEquals("보인다", "보$hidden${"인다"}".visibleText())
    }

    @Test
    @DisplayName("이슈, 댓글, 시킨 말에서 모두 뺀다. 숨긴 글만 있는 /ade는 시킨 말이 없는 것이다")
    fun appliesEverywhere() {
        val owner = IssueAuthor("octo", "OWNER")
        val issue = Issue(1, "제목 <!-- 그대로 보인다 -->", "본문<!-- 숨김 -->", owner, listOf(IssueComment("댓글<!-- 숨김 -->", owner, Instant.EPOCH), IssueComment("${Reply.MARK}cmt_1 -->\n답", owner, Instant.EPOCH)))

        assertEquals("제목: 제목 <!-- 그대로 보인다 -->\n\n본문\n\n--- 댓글: octo, 1970-01-01T00:00:00Z\n\n댓글\n\n--- 서버가 단 답: octo, 1970-01-01T00:00:00Z\n\n답\n\n", issue.trustedText())
        assertEquals("고쳐 줘", Remark("url", owner, "/ade 고쳐 줘 <!-- 숨김 -->", Instant.EPOCH).text)
        // /ade를 먼저 떼면 남은 빈칸이나 code의 시작 때문에 다르게 해석된다.
        listOf("/ade <!-- 숨김 -->", "/ade    <!-- 숨김 -->", "/ade\t<!-- 숨김 -->").forEach { assertEquals("", Remark("url", owner, it, Instant.EPOCH).text) }
        assertEquals("```", Remark("url", owner, "/ade ```\n<!-- 숨김 -->", Instant.EPOCH).text)
    }
}
