package com.ade.api.ui

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.springframework.web.util.HtmlUtils

// 테스트에서 받은 화면. 사람이 읽는 순서대로 글만 본다.
class Page(
    val response: HttpResponse<String>,
) {
    val html: String = response.body()

    // tag를 떼고 빈칸을 하나로 줄인 것. 표의 한 줄(tr)처럼 따로 보이는 것은 줄을 바꾼다.
    val lines: List<String> = HtmlUtils.htmlUnescape(
        html.substringAfter("<main").substringAfter(">").substringBefore("</main>").replace(Regex("\\s+"), " ").replace(Regex("</(tr|li|h1|h2|h3|pre|p|div|nav|dl|summary|details)>"), "\n").replace(Regex("<[^>]*>"), " "),
    ).lines().map { it.trim().replace(Regex(" +"), " ") }.filter { it.isNotEmpty() }

    val text: String = lines.joinToString("\n")

    fun line(start: String): String = checkNotNull(lines.find { it.startsWith(start) }) { "\"$start\"로 시작하는 줄이 없습니다:\n$text" }

    // 왼쪽 메뉴의 이름과, 지금 보는 곳인지. 프로젝트의 목록까지 보이는 차례대로다.
    val menu: List<Pair<String, Boolean>> = Regex("<a ([^>]*)>(.*?)</a>").findAll(html.replace(Regex("\\s+"), " ").substringAfter("<header", "").substringBefore("</header>"))
        .filter { "class=\"brand\"" !in it.value }.map { HtmlUtils.htmlUnescape(it.groupValues[2].replace(Regex("<[^>]*>"), "")).trim() to ("aria-current=\"page\"" in it.groupValues[1]) }.toList()

    // 그 id의 link가 가리키는 주소.
    fun href(id: String): String = HtmlUtils.htmlUnescape(checkNotNull(Regex("<a [^>]*id=\"${Regex.escape(id)}\"[^>]*>").find(html)) { "$id 링크가 없습니다." }.value.substringAfter("href=\"").substringBefore("\""))
}

// 화면을 열고 form을 보낸다. browser와 달리 다른 주소로 옮겨 가지 않는다.
class PageClient(
    private val port: Int,
) {
    private val http: HttpClient = HttpClient.newHttpClient()

    fun get(path: String): Page = send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")))

    fun send(request: HttpRequest.Builder): Page = Page(http.send(request.build(), HttpResponse.BodyHandlers.ofString()))
}
