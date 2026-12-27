package com.ade.storage

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 가짜 GitHub의 로그인과 옮겨진 저장소의 답. 나머지는 이것을 쓰는 테스트가 본다.
class FakeGitHubAppTest(
    @param:TempDir private val temp: Path,
) {
    private val gitHub = FakeGitHubApp(temp.resolve("repositories").createDirectory())
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json: JsonMapper = JsonMapper.builder().build()

    @AfterEach
    fun stop() = gitHub.close()

    @Test
    @DisplayName("로그인하면 한 번만 쓸 수 있는 code를 주고, 그것을 token으로 바꾼다. 설치 화면은 정한 주소로 돌아온다")
    fun logsIn() {
        val user: Long = gitHub.addUser("octo")
        val back = "http://localhost:8080/login/back"
        // RFC 7636의 예시다.
        val login: String = location("/login/oauth/authorize?client_id=${gitHub.clientId}&redirect_uri=${encode(back)}&state=s%2B1&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256")
        assertTrue(login.startsWith("$back?code=") && login.endsWith("&state=s%2B1"), login)
        val code: String = login.substringAfter("code=").substringBefore("&")
        fun exchange(vararg more: Pair<String, String>): JsonNode = post(mapOf("client_id" to gitHub.clientId, "client_secret" to gitHub.clientSecret, "redirect_uri" to back, "code" to code) + more)

        val token: JsonNode = exchange("code_verifier" to "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        assertEquals(user, json.readTree(get("/user", token["access_token"].asString()).body())["id"].asLong())
        assertEquals("bad_verification_code", exchange("code_verifier" to "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")["error"].asString())
        val renewed: JsonNode = exchange("grant_type" to "refresh_token", "refresh_token" to token["refresh_token"].asString())
        assertEquals(200, get("/user", renewed["access_token"].asString()).statusCode())

        gitHub.installing = gitHub.install("octo", user)
        gitHub.setupUrl = "http://localhost:8080/installed"
        assertEquals("http://localhost:8080/installed?installation_id=${gitHub.installing}&setup_action=install&state=x", location("/apps/${gitHub.slug}/installations/new?state=x"))
    }

    @Test
    @DisplayName("이름이 바뀐 저장소는 새 주소를 알려 주고, git은 그것을 따라간다. 권한이 없으면 있는지도 알려 주지 않는다")
    fun redirectsRenamed() {
        val installation: Long = gitHub.install("octo")
        val repository: Long = gitHub.addRepository(installation, "octo/old", files = mapOf("src/a.txt" to "a"), isPrivate = false).id
        val hidden: Long = gitHub.addRepository(installation, "octo/hidden").id
        gitHub.rename(repository, "octo/new")
        gitHub.rename(hidden, "octo/hidden-now")

        assertEquals("${gitHub.url}/repositories/$repository/issues", location("/repos/octo/old/issues"))
        assertEquals(404, get("/repos/octo/hidden/issues", token = null).statusCode())
        val git = CommandLine("git", Duration.ofMinutes(1))
        git.run(temp, "clone", "--quiet", "${gitHub.url}/octo/old.git", "clone")
        assertEquals("a", git.run(temp.resolve("clone"), "show", "HEAD:src/a.txt"))
    }

    private fun location(path: String): String = get(path, token = null).headers().firstValue("Location").orElse("")

    private fun get(path: String, token: String?): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI(gitHub.url + path)).apply { token?.let { header("Authorization", "Bearer $it") } }.build(), HttpResponse.BodyHandlers.ofString())

    private fun post(form: Map<String, String>): JsonNode {
        val body: String = form.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
        return json.readTree(http.send(HttpRequest.newBuilder(URI("${gitHub.url}/login/oauth/access_token")).POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body())
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
}
