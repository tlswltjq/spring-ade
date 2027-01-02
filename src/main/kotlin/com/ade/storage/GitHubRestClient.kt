package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.RepositoryRef
import java.io.IOException
import java.net.http.HttpClient
import java.time.Duration
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.client.ClientHttpRequestFactory
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.util.StreamUtils
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.UnknownContentTypeException

private val TIMEOUT: Duration = Duration.ofSeconds(30)

// GitHub REST API. 저장소마다 자기 token으로 부른다.
@Component
@ConditionalOnWorker
class GitHubApi(
    private val endpoint: GitHubEndpoint,
    private val credentials: GitHubCredentialProvider,
) {
    private val requestFactory: ClientHttpRequestFactory = requestFactory()

    // 저장소의 이름은 바뀔 수 있어 부를 일이 있을 때마다 새로 받는다.
    fun open(repository: RepositoryRef): RepositoryApi {
        val name: String = credentials.access(repository).name
        return RepositoryApi(name, rest = client(repository, "${endpoint.apiUrl}/repos/$name"), graphQl = client(repository, "${endpoint.apiUrl}/graphql"))
    }

    // 계정처럼 저장소에 속하지 않는 정보를 그 저장소의 token으로 읽는다. 경로는 API 주소 뒤부터 적는다. 예: "/users/octo"
    fun openSite(repository: RepositoryRef): RestClient = client(repository, endpoint.apiUrl)

    fun checks(repository: RepositoryRef): RestClient {
        val name = credentials.checksAccess(repository).name
        return client(repository, "${endpoint.apiUrl}/repos/$name", checks = true)
    }

    private fun client(repository: RepositoryRef, url: String, checks: Boolean = false): RestClient = RestClient.builder()
        .baseUrl(url)
        .requestFactory(requestFactory)
        .requestInterceptor(Authorization(repository, checks))
        .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
        .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
        .build()

    // token은 여러 쪽을 읽는 사이에도 바뀔 수 있어 요청마다 넣는다.
    private inner class Authorization(private val repository: RepositoryRef, private val checks: Boolean) : ClientHttpRequestInterceptor {
        private fun currentToken(): String = if (checks) credentials.checksAccess(repository).token else credentials.access(repository).token

        override fun intercept(request: HttpRequest, body: ByteArray, execution: ClientHttpRequestExecution): ClientHttpResponse {
            val token: String = currentToken()
            request.headers.setBearerAuth(token)
            val response: ClientHttpResponse = execution.execute(request, body)
            if (response.statusCode.value() != 401 || !credentials.discard(repository, token)) return response
            response.close()
            // 쓰는 요청은 여기서 다시 보내지 않는다. GitHub에 닿지 못한 것처럼 알리면, 부르는 쪽이 이미 되었는지 찾아본 뒤에 다시 한다.
            if (request.method != HttpMethod.GET) throw IOException("GitHub가 token을 거절했다. 새 token으로 다시 해야 한다.")
            request.headers.setBearerAuth(currentToken())
            return execution.execute(request, body)
        }
    }
}

// 저장소 하나를 부르는 client. rest에는 저장소의 주소 뒤부터 적는다. 예: "/issues/1"
class RepositoryApi(
    // 지금의 "owner/name".
    val name: String,
    val rest: RestClient,
    // REST로 읽을 수 없는 것만 여기로 읽는다. 주소는 하나다.
    val graphQl: RestClient,
)

// GitHub를 부르는 일 하나. 답을 받지 못했으면 GitHubUnavailableException이다.
fun <T> callGitHub(action: () -> T): T = try {
    action()
} catch (e: RestClientException) {
    // GitHub 앞의 서버가 JSON 대신 HTML로 답할 때도 있다.
    val isOutage: Boolean = e is UnknownContentTypeException || generateSequence<Throwable>(e) { it.cause }.any { it is IOException }
    throw if (isOutage) GitHubUnavailableException(e.message.orEmpty(), cause = e) else e
}

// 기대하지 않은 답을 예외로 바꾼다. 기다리면 풀리는 것이면 GitHubUnavailableException, 아니면 IllegalStateException이다. GitHub는 거절한 이유를 본문에 적는다.
// 호출 한도: https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api
fun RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse.failure(): RuntimeException {
    val status: Int = statusCode.value()
    val body: String = StreamUtils.copyToString(body, Charsets.UTF_8).take(500)
    val detail = "status=$status, body=$body"
    val retryAfter: Duration? = headers.getFirst(HttpHeaders.RETRY_AFTER)?.toLongOrNull()?.let { Duration.ofSeconds(it) }
    val isLimited: Boolean = status == 429 || (status == 403 && (retryAfter != null || headers.getFirst(REMAINING) == "0" || "rate limit" in body))
    return when {
        isLimited -> GitHubUnavailableException(detail, retryAfter ?: untilReset(headers) ?: LIMIT_WAIT)
        status >= 500 -> GitHubUnavailableException(detail, retryAfter)
        else -> IllegalStateException(detail)
    }
}

// 1시간의 호출 수를 다 썼으면 초기화되는 시각을 알려 준다. 이 컴퓨터의 시계가 틀렸을 수 있어 GitHub의 시각과 견준다.
private fun untilReset(headers: HttpHeaders): Duration? {
    val reset: Long = headers.getFirst(RESET)?.toLongOrNull()?.takeIf { headers.getFirst(REMAINING) == "0" } ?: return null
    if (headers.date < 0) return null
    return Duration.ofSeconds(maxOf(reset - headers.date / 1000, 0) + 1)
}

private const val REMAINING = "x-ratelimit-remaining"
private const val RESET = "x-ratelimit-reset"

// 얼마나 기다릴지 알려 주지 않으면 적어도 1분을 기다리라고 한다.
private val LIMIT_WAIT: Duration = Duration.ofMinutes(1)

// GitHub가 알려 준 다른 서버의 주소를 부르는 client. token을 넣지 않는다.
fun anonymousRestClient(): RestClient = RestClient.builder().requestFactory(requestFactory()).build()

// redirect는 따라가지 않는다. 다른 저장소로 옮겨진 이슈는 글쓴이와 저장소의 관계가 달라진다.
internal fun requestFactory() =
    JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build()).apply { setReadTimeout(TIMEOUT) }

// 목록을 끝까지 읽는다. path에 다른 조건이 있으면 "?"부터 적는다. 주소에 쓸 수 없는 글자가 들 수 있는 값은 "{이름}"으로 적고 variables로 넘긴다.
fun <T : Any> RestClient.getAll(path: String, type: ParameterizedTypeReference<List<T>>, vararg variables: Any): List<T> {
    val found: MutableList<T> = mutableListOf()
    val separator: String = if ('?' in path) "&" else "?"
    do {
        val page: List<T> = getPage("$path$separator", found.size / PAGE_SIZE + 1, type, *variables)
        found += page
    } while (page.size == PAGE_SIZE)
    return found
}

// 목록의 한 쪽. 번호는 1부터다. path는 "?"나 "&"로 끝난다. PAGE_SIZE개보다 적으면 마지막 쪽이다.
fun <T : Any> RestClient.getPage(path: String, number: Int, type: ParameterizedTypeReference<List<T>>, vararg variables: Any): List<T> =
    get().uri("${path}per_page=$PAGE_SIZE&page=$number", *variables).exchange { _, response ->
        if (response.statusCode.value() != 200) throw response.failure()
        checkNotNull(response.bodyTo(type)) { "응답이 비어 있다" }
    }

const val PAGE_SIZE = 100
