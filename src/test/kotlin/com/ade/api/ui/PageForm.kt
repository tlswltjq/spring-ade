package com.ade.api.ui

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import org.springframework.web.util.HtmlUtils

// 화면의 form 하나. JavaScript가 없는 browser처럼, 버튼이 든 form의 칸만 모아 보낸다.
class PageForm(
    page: Page,
    button: String,
) {
    private val form: String = checkNotNull(FORM.findAll(page.html).map { it.value }.find { "id=\"$button\"" in it }) { "$button 버튼이 든 form이 없습니다:\n${page.text}" }

    val action: String = unescape(checkNotNull(attribute(form.substringBefore('>'), "action")))

    val isDisabled: Boolean = "disabled" in checkNotNull(Regex("<button[^>]*id=\"${Regex.escape(button)}\"[^>]*>").find(form)).value

    // 화면을 열었을 때 칸에 들어 있던 값. 고른 checkbox가 여럿이면 이름이 같은 것이 여럿이다.
    private val values: List<Pair<String, String>> = buildList {
        // 고르지 않은 checkbox와 radio는 browser도 보내지 않는다.
        Regex("<input[^>]*>").findAll(form).filter { ("type=\"checkbox\"" !in it.value && "type=\"radio\"" !in it.value) || " checked" in it.value }.forEach { add(checkNotNull(attribute(it.value, "name")) to unescape(attribute(it.value, "value").orEmpty())) }
        Regex("(<textarea[^>]*>)([^<]*)</textarea>").findAll(form).forEach { add(checkNotNull(attribute(it.groupValues[1], "name")) to unescape(it.groupValues[2])) }
        Regex("(<select[^>]*>)(.*?)</select>", RegexOption.DOT_MATCHES_ALL).findAll(form).forEach {
            val options: List<String> = options(it.groupValues[2])
            add(checkNotNull(attribute(it.groupValues[1], "name")) to unescape(attribute(options.find { option -> "selected=" in option } ?: options.first(), "value").orEmpty()))
        }
    }

    val fields: Map<String, String> = values.toMap()

    // 그 이름의 칸에 들어 있던 값 모두.
    fun valuesOf(name: String): List<String> = values.filter { it.first == name }.map { it.second }

    // 그 이름의 checkbox로 고를 수 있는 값.
    fun checks(name: String): List<String> =
        Regex("<input[^>]*type=\"checkbox\"[^>]*>").findAll(form).map { it.value }.filter { attribute(it, "name") == name }.map { unescape(checkNotNull(attribute(it, "value"))) }.toList()

    // 그 칸에서 고를 수 있는 값.
    fun choices(name: String): List<String> = checkNotNull(Regex("<select[^>]*name=\"$name\"[^>]*>(.*?)</select>", RegexOption.DOT_MATCHES_ALL).find(form)).groupValues[1].let { options(it) }.map { unescape(attribute(it, "value").orEmpty()) }

    // changes에 적은 이름의 칸은 그 값으로 바꾼다. 이름이 같은 것을 여럿 적으면 모두 보낸다.
    fun request(port: Int, vararg changes: Pair<String, String>): HttpRequest.Builder {
        val kept: List<Pair<String, String>> = values.filter { (name, _) -> changes.none { it.first == name } }
        val body: String = (kept + changes).joinToString("&") { (name, value) -> "${URLEncoder.encode(name, Charsets.UTF_8)}=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        return HttpRequest.newBuilder(URI("http://127.0.0.1:$port$action")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body))
    }

    private fun options(html: String): List<String> = Regex("<option[^>]*>").findAll(html).map { it.value }.toList()

    private fun attribute(tag: String, name: String): String? = Regex(" $name=\"([^\"]*)\"").find(tag)?.groupValues?.get(1)

    private fun unescape(value: String): String = HtmlUtils.htmlUnescape(value)

    companion object {
        private val FORM = Regex("<form.*?</form>", RegexOption.DOT_MATCHES_ALL)
    }
}
