package com.ade.storage

import com.ade.domain.GitHubConnection
import java.net.http.HttpClient
import java.time.Duration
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
