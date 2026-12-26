package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

// 게임 스토어의 테스트를 ade-agent image에서 돌려 얻은 출력을 줄여 쓴다(Gradle 9.9.3).
class CheckOutputTest {
    @Test
    @DisplayName("실패한 테스트의 이름과 이유가 그 뒤의 log에 밀려나면 앞에 붙이고, 도움말은 뺀다")
    fun showsFailedTests() {
        val summary: String = CheckOutput(FAILED_TEST).summary(700)

        assertTrue(summary.startsWith("GatewayTest > license로 넘긴다 FAILED\n    org.opentest4j.AssertionFailedError at GatewayTest.kt:883\n…\n"), summary)
        assertTrue("43 tests completed, 1 failed" in summary, summary)
        assertTrue(summary.endsWith("BUILD FAILED in 30s"), summary)
        assertFalse("--scan" in summary, summary)
        assertEquals(700, summary.length)
        // 이름이 끝부분에 이미 있으면 되풀이하지 않는다.
        assertEquals(1, Regex("license로 넘긴다").findAll(CheckOutput(FAILED_TEST).summary(100_000)).count())
    }

    @Test
    @DisplayName("compile 오류의 줄을 보인다. 아주 많아도 절반까지만 쓴다")
    fun showsCompileErrors() {
        val errors: String = (1..50).joinToString("\n") { "e: file:///workspace/gateway/src/A.kt:$it:1 Unresolved reference 'missing'." }
        val summary: String = CheckOutput("$errors\n${"w: 경고\n".repeat(200)}\nFAILURE: Build failed with an exception.").summary(700)

        assertTrue(summary.startsWith("e: file:///workspace/gateway/src/A.kt:1:1 Unresolved reference 'missing'.\n"), summary)
        assertTrue(summary.endsWith("FAILURE: Build failed with an exception."), summary)
        assertEquals(700, summary.length)
    }

    @Test
    @DisplayName("실패한 테스트가 많으면 이름부터 적고, 다 적지 못한 수를 센다")
    fun listsNamesFirst() {
        fun output(count: Int): String = (1..count).joinToString("\n") { "GatewayTest > ${it}번째 경로를 넘긴다 FAILED\n    org.opentest4j.AssertionFailedError at GatewayTest.kt:$it" } +
            "\n" + "끝난 뒤의 log\n".repeat(20)

        val five: String = CheckOutput(output(5)).summary(700)
        (1..5).forEach { assertTrue("GatewayTest > ${it}번째 경로를 넘긴다 FAILED" in five, five) }
        val many: String = CheckOutput(output(100)).summary(700)
        assertTrue(Regex("외 \\d+개").containsMatchIn(many) && many.length <= 700, many)
        // 긴 이름 하나가 나머지를 가리지 않는다.
        val long: String = CheckOutput("e: ${"긴 오류".repeat(200)}\n${output(2)}\n${"끝".repeat(700)}").summary(700)
        (1..2).forEach { assertTrue("${it}번째 경로를 넘긴다 FAILED" in long, long) }
        // 이모지의 가운데에서 자르지 않는다.
        assertEquals("🎮".repeat(349) + "끝", CheckOutput("🎮".repeat(400) + "끝").summary(700))
    }

    @Test
    @DisplayName("이유가 수천 줄이거나 한 줄이 아주 길어도 곧 끝난다")
    @Timeout(10)
    fun readsHostileOutput() {
        val deep: String = "ATest > 끝없이 부른다 FAILED\n" + "    at A.call(A.kt:1)\n".repeat(10_000)
        assertTrue(CheckOutput(deep).summary(700).startsWith("ATest > 끝없이 부른다 FAILED\n    at A.call(A.kt:1)\n…\n"))
        assertTrue(CheckOutput("* Try:\n" + "> a\n".repeat(50_000)).summary(700).isEmpty())
        assertFalse(CheckOutput("a" + " > ".repeat(66_000)).isDownloadFailure)
    }

    @Test
    @DisplayName("아는 문구가 없으면 끝부분을 그대로 남긴다")
    fun keepsTailOfOtherTools() {
        assertEquals("뒤".repeat(700), CheckOutput("앞" + "뒤".repeat(700)).summary(700))
        assertEquals("", CheckOutput("").summary(700))
    }

    @Test
    @DisplayName("라이브러리나 Gradle을 받다가 연결이 끊기거나 호출 한도에 걸린 것을 알아본다")
    fun tellsDownloadFailure() {
        listOf(
            TOO_MANY_REQUESTS,
            TOO_MANY_REQUESTS.replace("429 from server: Too Many Requests", "503 from server: Service Unavailable"),
            TOO_MANY_REQUESTS.replace("Received status code 429 from server: Too Many Requests", "Read timed out"),
            TOO_MANY_REQUESTS.replace("Received status code 429 from server: Too Many Requests", "PKIX path building failed: sun.security.provider.certpath.SunCertPathBuilderException"),
            TOO_MANY_REQUESTS.replace("Received status code 429 from server: Too Many Requests", "repo.maven.apache.org:443 failed to respond"),
            WRAPPER_UNREACHABLE,
            WRAPPER_TIMEOUT,
            // mvnw 3.2와 3.4
            "Exception in thread \"main\" java.io.IOException: Unable to tunnel through proxy. Proxy returns \"HTTP/1.1 503 Service Unavailable\"\n\tat org.apache.maven.wrapper.DefaultDownloader.downloadInternal(DefaultDownloader.java:95)",
            "Warning: Unsupported or unrecognized SSL message, retrying in 2s\nError: Unsupported or unrecognized SSL message\nFailed to install the Maven distribution",
            "Error: Failed to download https://repo.maven.apache.org/maven2/apache-maven-3.9.11-bin.zip: HTTP 429 Too Many Requests\nFailed to install the Maven distribution",
        ).forEach { assertTrue(CheckOutput(it).isDownloadFailure, it) }
    }

    @Test
    @DisplayName("없는 버전, 막힌 주소, 실패한 테스트는 기다려서 풀리지 않는다")
    fun tellsOtherFailures() {
        listOf(
            TOO_MANY_REQUESTS.replace("429 from server: Too Many Requests", "403 from server: Forbidden"),
            "> Could not find org.example:missing:1.0.\n  Searched in the following locations:\n    - https://repo.maven.apache.org/maven2/org/example/missing/1.0/missing-1.0.pom",
            "ClientTest > 끊기면 다시 부른다 FAILED\n    java.net.SocketTimeoutException: Read timed out\n$TOO_MANY_REQUESTS",
            "java.net.SocketTimeoutException: Read timed out",
            // mvnw 3.2의 -e. 테스트하는 프로그램의 log에 끊긴 연결이 있다.
            "Caused by: java.net.ConnectException: Connection refused\n[ERROR] Tests run: 1, Failures: 1\n[ERROR] There are test failures.\n    at org.apache.maven.wrapper.BootstrapMainStarter.start (BootstrapMainStarter.java:52)\n    at org.apache.maven.wrapper.MavenWrapperMain.main (MavenWrapperMain.java:76)",
            // 테스트하는 프로그램의 log에 같은 말이 있다.
            "Could not GET 'x'\nRead timed out\n\n* What went wrong:\nExecution failed for task ':jacocoTestCoverageVerification'.\n> Rule violated",
            // 다른 실패가 함께 있다.
            "$TOO_MANY_REQUESTS\n\n* What went wrong:\nExecution failed for task ':compileJava'.\n> Compilation failed",
            FAILED_TEST,
        ).forEach { assertFalse(CheckOutput(it).isDownloadFailure, it) }
    }

    companion object {
        private val FAILED_TEST: String = """
            > Task :testClasses UP-TO-DATE

            > Task :test

            GatewayTest > license로 넘긴다 FAILED
                org.opentest4j.AssertionFailedError at GatewayTest.kt:883
            com.esd.gateway.GatewayTest: 35개 중 성공 34, 실패 1, 건너뜀 0

        """.trimIndent() + "\n" +
            "2026-12-26T09:57:39.176Z  INFO 94 --- [gateway] [tomcat-shutdown] o.s.boot.tomcat.GracefulShutdown : Graceful shutdown complete\n".repeat(10) +
            """

            > Task :test FAILED
            5 actionable tasks: 1 executed, 4 up-to-date

            43 tests completed, 1 failed

            FAILURE: Build failed with an exception.

            * What went wrong:
            Execution failed for task ':test'.
            > There were failing tests. See the report at: file:///workspace/gateway/build/reports/tests/test/index.html

            * Try:
            > Run with --scan to get full insights from a Build Scan (powered by Develocity).

            BUILD FAILED in 30s
        """.trimIndent()

        private val TOO_MANY_REQUESTS: String = """
            FAILURE: Build failed with an exception.

            * What went wrong:
            A problem occurred configuring root project 'gateway'.
            > Could not resolve all artifacts for configuration 'classpath'.
               > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugins-bom:2.3.21.
                  > Could not get resource 'https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugins-bom/2.3.21/kotlin-gradle-plugins-bom-2.3.21.pom'.
                     > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugins-bom/2.3.21/kotlin-gradle-plugins-bom-2.3.21.pom'.
                        > Received status code 429 from server: Too Many Requests
            > There are 2 more failures with identical causes.

            BUILD FAILED in 10s
        """.trimIndent()

        private val WRAPPER_TIMEOUT: String = """
            Exception in thread "main" java.io.IOException: Downloading from https://services.gradle.org/distributions/gradle-9.9.3-bin.zip failed: timeout (10000ms)
            	at org.gradle.wrapper.Install.forceFetch(SourceFile:4)
            Caused by: java.net.SocketTimeoutException: Read timed out
        """.trimIndent()

        private val WRAPPER_UNREACHABLE: String = """
            Downloading https://services.gradle.org/distributions/gradle-9.9.3-bin.zip
            Exception in thread "main" java.net.UnknownHostException: ade-proxy
            	at java.base/java.net.Socket.connect(Socket.java:751)
            	at org.gradle.wrapper.Install.forceFetch(SourceFile:2)
            	at org.gradle.wrapper.GradleWrapperMain.main(SourceFile:67)
        """.trimIndent()
    }
}
