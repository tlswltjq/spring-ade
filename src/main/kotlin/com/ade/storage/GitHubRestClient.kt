package com.ade.storage

import com.ade.domain.GitHubConnection
import java.net.http.HttpClient
import java.time.Duration
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpHeaders
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient

private val TIMEOUT: Duration = Duration.ofSeconds(30)

// GitHub REST API를 부르는 client. 구현(Http…)마다 하나씩 만든다.
fun gitHubRestClient(connection: GitHubConnection): RestClient = RestClient.builder()
    .baseUrl(connection.apiUrl)
    .requestFactory(requestFactory())
    .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
    .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
    .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer ${connection.token}")
    .build()

// GitHub가 알려 준 다른 서버의 주소를 부르는 client. token을 넣지 않는다.
fun anonymousRestClient(): RestClient = RestClient.builder().requestFactory(requestFactory()).build()

// redirect는 따라가지 않는다. 다른 저장소로 옮겨진 이슈는 글쓴이와 저장소의 관계가 달라진다.
private fun requestFactory() =
    JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build()).apply { setReadTimeout(TIMEOUT) }

// 목록을 끝까지 읽는다. path에 다른 조건이 있으면 "?"부터 적는다.
fun <T : Any> RestClient.getAll(path: String, type: ParameterizedTypeReference<List<T>>): List<T> {
    val found: MutableList<T> = mutableListOf()
    val separator: String = if ('?' in path) "&" else "?"
    do {
        val page: List<T> = getPage("$path$separator", found.size / PAGE_SIZE + 1, type)
        found += page
    } while (page.size == PAGE_SIZE)
    return found
}

// 목록의 한 쪽. 번호는 1부터다. path는 "?"나 "&"로 끝난다. PAGE_SIZE개보다 적으면 마지막 쪽이다.
fun <T : Any> RestClient.getPage(path: String, number: Int, type: ParameterizedTypeReference<List<T>>): List<T> =
    get().uri("${path}per_page=$PAGE_SIZE&page=$number").exchange { _, response ->
        check(response.statusCode.value() == 200) { "status=${response.statusCode}, body=${response.bodyTo(String::class.java)?.take(500)}" }
        checkNotNull(response.bodyTo(type)) { "응답이 비어 있다" }
    }

const val PAGE_SIZE = 100
