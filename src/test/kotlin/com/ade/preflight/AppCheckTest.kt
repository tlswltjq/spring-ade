package com.ade.preflight

import com.ade.AdeProperties
import com.ade.domain.AdeMode
import com.ade.storage.FakeGitHubApp
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import kotlin.io.path.createDirectory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment

// ade.mode=app일 때 GitHub App의 id와 private key를 점검한다.
class AppCheckTest(
    @param:TempDir private val temp: Path,
) {
    private val gitHub = FakeGitHubApp(temp.resolve("repositories").createDirectory())
    private val key: Path = gitHub.writePrivateKey(temp.resolve("key.pem"))

    @AfterEach
    fun stop() = gitHub.close()

    @Test
    @DisplayName("저장소와 token을 적지 않아도 되고, GitHub가 App을 받아들이는지 본다")
    fun acceptsApp() {
        gitHub.install("octo")
        val settings: Settings = settings(app(gitHub.appId, key))

        assertEquals(emptyList<String>(), describe(SettingsCheck(settings, temp).run()).filter { "저장소가" in it || "token" in it || "ade.app" in it })
        assertEquals(listOf("OK GitHub App으로 연결했습니다. 설치한 계정은 1개입니다."), describe(GitHubCheck(settings, Clock.systemUTC()).run()))
        gitHub.withoutPermission(gitHub.install("other"), "actions")
        assertEquals("FAIL other에 설치한 App에 권한이 모자랍니다: actions=read", describe(GitHubCheck(settings, Clock.systemUTC()).run()).last())
    }

    @Test
    @DisplayName("key를 다른 사용자도 읽을 수 있으면 주의를 주고, 없거나 다른 App의 id면 실패로 알린다")
    fun findsProblems() {
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"))
        fun settingsProblems(app: AdeProperties.App): List<String> = describe(SettingsCheck(settings(app), temp).run()).filter { "App" in it || "ade.app" in it }

        assertEquals(listOf("WARN GitHub App의 private key 파일을 이 컴퓨터의 다른 사용자도 읽을 수 있습니다: $key"), settingsProblems(app(gitHub.appId, key)))
        assertEquals(listOf("FAIL ade.app.id에 GitHub App의 숫자 id를 적어야 합니다."), settingsProblems(app(null, key)))
        val none: AdeProperties.App = app(gitHub.appId, temp.resolve("none.pem"))
        assertTrue(settingsProblems(none).single().startsWith("FAIL ade.app.private-key-path의 파일을 읽을 수 없습니다"))
        assertEquals(listOf("SKIPPED 쓸 수 있는 GitHub App의 설정이 없습니다."), describe(GitHubCheck(settings(none), Clock.systemUTC()).run()))
        assertTrue(describe(GitHubCheck(settings(app(1, key)), Clock.systemUTC()).run()).single().startsWith("FAIL GitHub가 App을 받아들이지 않았습니다"))
    }

    // 로그인의 설정은 LoginConfigurationTest가 본다.
    private fun app(id: Long?, key: Path) =
        AdeProperties.App("https://ade.example.com", id = id, slug = "ade", clientId = "client", clientSecret = "secret", privateKeyPath = key, operatorId = 1)

    private fun settings(app: AdeProperties.App) = Settings(MockEnvironment(), AdeProperties(mode = AdeMode.APP, app = app, github = AdeProperties.GitHub(apiUrl = gitHub.url, gitUrl = gitHub.url)))

    private fun describe(findings: List<Finding>): List<String> = findings.map { "${it.level} ${it.message}" }
}
