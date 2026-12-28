package com.ade.storage

import com.ade.domain.FixedCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubUnavailableException
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class HttpGitHubPicturesTest {
    // 주소마다 돌려줄 글의 목록. 이슈는 하나만 든다.
    private val answers: MutableMap<String, List<Map<String, String?>>> = ConcurrentHashMap()

    // 받은 요청의 주소와 Accept, Authorization.
    private val requests: MutableList<String> = CopyOnWriteArrayList()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}"
    private val pictures = GitHubEndpoint(url, gitUrl = "", pictureUrl = "$url/pictures").let { HttpGitHubPictures(GitHubApi(it, FixedCredentialProvider("token")), it) }
    private val json: JsonMapper = JsonMapper.builder().build()

    @Volatile
    private var status = 200

    @BeforeEach
    fun start() {
        server.createContext("/repos/octo/sample/") { exchange ->
            val path: String = exchange.requestURI.path.removePrefix("/repos/octo/sample")
            requests += "$path ${exchange.requestHeaders["Accept"]} ${exchange.requestHeaders.getFirst("Authorization")}"
            val found: List<Map<String, String?>> = answers[path].orEmpty()
            val bytes: ByteArray = json.writeValueAsBytes(if (path == "/issues/12") found.firstOrNull() else found)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(if (path == "/issues/12" && found.isEmpty()) 404 else status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/pictures/") { exchange ->
            requests += "${exchange.requestURI} ${exchange.requestHeaders.getFirst("Authorization")}"
            when (exchange.requestURI.path) {
                "/pictures/moved" -> exchange.responseHeaders.add("Location", "$url/pictures/ok").also { exchange.sendResponseHeaders(302, -1) }
                "/pictures/expired" -> exchange.sendResponseHeaders(403, -1)
                else -> exchange.sendResponseHeaders(200, 0).also { exchange.responseBody.write(ByteArray(100)) }
            }
            exchange.close()
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    @DisplayName("이슈, 댓글, PR의 댓글과 review를 HTML로 읽어 잠깐 쓸 수 있는 주소를 찾는다")
    fun locates() {
        answers["/issues/12"] = listOf(written("""<p><a target="_blank" href="$url/pictures/1/1-${A.uppercase()}.png?jwt=a.b&amp;x=1"><img src="$url/pictures/1/1-${A.uppercase()}.png?jwt=a.b&amp;x=1" alt="${B}"></a></p>""", "NONE"))
        answers["/issues/12/comments"] = listOf(written(null), written(img(B)))
        answers["/issues/3/comments"] = listOf(written(img(C)))
        answers["/pulls/3/comments"] = listOf(written(img(D), "COLLABORATOR"))
        answers["/pulls/3/reviews"] = listOf(written(img(E), "MEMBER"))

        assertEquals(mapOf(A to URI("$url/pictures/1/1-${A.uppercase()}.png?jwt=a.b&x=1")), pictures.locate(SAMPLE, 12, 3, setOf(A)))
        // 다 찾으면 더 읽지 않는다.
        assertEquals(listOf("/issues/12 [application/vnd.github.html+json] Bearer token"), requests)

        assertEquals(setOf(A, B, C, D, E), pictures.locate(SAMPLE, 12, 3, setOf(A, B, C, D, E, F)).keys)
        assertEquals(setOf(A, B), pictures.locate(SAMPLE, 12, null, setOf(A, B, C)).keys)
    }

    @Test
    @DisplayName("저장소에 권한이 없는 사람의 댓글과, 정해 둔 서버가 아닌 주소에서는 찾지 않는다")
    fun ignoresOthers() {
        answers["/issues/12"] = listOf(
            written(
                listOf("https://evil.example/1-$A.png", "$url/pictures.evil.example/1-$A.png", "$url/pictures/x?next=1-$A", "http://169.254.169.254/$A", "$url/pictures/1-$A|.png")
                    .joinToString("") { """<img src="$it">""" },
            ),
        )
        answers["/issues/12/comments"] = listOf(written(img(B), "NONE"), written(img(B), "CONTRIBUTOR"))

        assertEquals(emptyMap<String, URI>(), pictures.locate(SAMPLE, 12, 3, setOf(A, B)))
    }

    @Test
    @DisplayName("GitHub가 답하지 않으면 GitHubUnavailableException이다. 이슈가 없으면 찾지 못한 것이다")
    fun tellsOutage() {
        assertEquals(emptyMap<String, URI>(), pictures.locate(SAMPLE, 12, null, setOf(A)))
        status = 502
        assertThrows(GitHubUnavailableException::class.java) { pictures.locate(SAMPLE, 12, null, setOf(A)) }
    }

    @Test
    @DisplayName("token 없이 상한보다 한 byte 많은 데까지만 받는다. redirect는 따르지 않는다")
    fun downloads() {
        assertEquals(11, pictures.download(URI("$url/pictures/ok?jwt=a%2Fb"), 10).size)
        assertEquals(100, pictures.download(URI("$url/pictures/ok"), 1000).size)
        assertEquals(listOf("/pictures/ok?jwt=a%2Fb null", "/pictures/ok null"), requests)
        listOf("moved", "expired").forEach { assertThrows(IllegalStateException::class.java) { pictures.download(URI("$url/pictures/$it"), 10) } }
        assertEquals(4, requests.size)
    }

    private fun written(html: String?, association: String = "OWNER"): Map<String, String?> = mapOf("body_html" to html, "author_association" to association)

    private fun img(id: String): String = """<img src="$url/pictures/1/1-$id.png?jwt=a">"""

    companion object {
        private val IDS: List<String> = (1..6).map { "0a000000-0000-4000-8000-00000000000$it" }
        private val A: String = IDS[0]
        private val B: String = IDS[1]
        private val C: String = IDS[2]
        private val D: String = IDS[3]
        private val E: String = IDS[4]
        private val F: String = IDS[5]
    }
}
