package com.ade.domain

import com.ade.testRuntime
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class CheckTest {
    @Test
    @DisplayName("파일이 바뀐 폴더에서만 실행한다. \".\"은 무엇이 바뀌어도 실행한다")
    fun runsInChangedDirectories() {
        val checks: List<Check> = listOf(check("auth", "services/order", "gateway"))

        assertEquals(listOf("auth", "services/order"), directories(checks, "auth/A.kt", "services/order/src/B.kt", "gateway.md"))
        assertEquals(emptyList<String>(), directories(checks, "README.md", "services/stock/C.kt", "my/auth/D.kt"))
        assertEquals(listOf("."), directories(listOf(check(".")), "README.md"))
        assertEquals(emptyList<String>(), directories(listOf(check("."))))
    }

    @Test
    @DisplayName("기대는 것이 바뀌면 그대로인 폴더에서도 실행한다. 이어진 것도 따라가고, 설정에 적은 순서로 실행한다")
    fun runsDependents() {
        val checks: List<Check> = listOf(
            check("e2e", dependsOn = listOf("order", "payment")),
            check("libs/outbox", "store"),
            check("order", "payment", dependsOn = listOf("libs/outbox", "gradle/libs.versions.toml")),
        )

        assertEquals(listOf("e2e", "libs/outbox", "order", "payment"), directories(checks, "libs/outbox/src/A.kt"))
        assertEquals(listOf("e2e", "order", "payment"), directories(checks, "gradle/libs.versions.toml"))
        assertEquals(listOf("e2e", "order"), directories(checks, "order/B.kt"))
        assertEquals(listOf("e2e"), directories(checks, "e2e/C.kt"))
        assertEquals(emptyList<String>(), directories(checks, "libs/outbox-old/D.kt", "gradle/libs.versions.toml.bak"))
    }

    @Test
    @DisplayName("기대는 것이 바뀐 검증만 더 실행한다. 서로 기대게 적었어도 한 번씩만 실행한다")
    fun runsEachOnce() {
        val lint = Check(listOf("order"), "lint", Duration.ofMinutes(1))
        assertEquals(listOf("libs", "order: ./gradlew test"), repository(listOf(check("libs"), lint, check("order", dependsOn = listOf("libs"))))
            .checkRunsFor(listOf("libs/A.kt")).map { if (it.directory == "libs") "libs" else "${it.directory}: ${it.command}" })

        val circular: List<Check> = listOf(check("a", dependsOn = listOf("b")), check("b", dependsOn = listOf("a")))
        assertEquals(listOf("a", "b"), directories(circular, "a/A.kt"))
    }

    @Test
    @DisplayName("기대는 것을 품은 위의 폴더가 영향받아도 이어진다. 그 폴더에서 다른 것만 바뀌었으면 이어지지 않는다")
    fun followsParentDirectory() {
        val checks: List<Check> = listOf(check("libs", dependsOn = listOf("versions.toml")), check("order", dependsOn = listOf("libs/outbox")))

        assertEquals(listOf("libs", "order"), directories(checks, "versions.toml"))
        assertEquals(listOf("libs", "order"), directories(checks, "libs/outbox/A.kt"))
        assertEquals(listOf("libs"), directories(checks, "libs/other/A.kt"))
    }

    @Test
    @DisplayName("저장소 밖을 가리키거나 형식이 다른 폴더는 받지 않는다")
    fun rejectsInvalidPaths() {
        listOf("", "/auth", "auth/", "../other", "auth/../..", "./auth", "auth//src", "services/*").forEach {
            assertThrows(IllegalArgumentException::class.java, { check(it) }, it)
        }
        assertThrows(IllegalArgumentException::class.java) { check() }
        listOf("", ".", "/libs", "libs/", "../libs", "libs/*").forEach {
            assertThrows(IllegalArgumentException::class.java, { check("auth", dependsOn = listOf(it)) }, it)
        }
        listOf(".github", "a.b/..c", "모듈").forEach { check(it) }
    }

    private fun directories(checks: List<Check>, vararg changedFiles: String): List<String> =
        repository(checks).checkRunsFor(changedFiles.toList()).map { it.directory }

    private fun repository(checks: List<Check>) = TargetRepository("octo/sample", "main", testRuntime("none"), checks)

    private fun check(vararg paths: String, dependsOn: List<String> = emptyList()) =
        Check(paths.toList(), "./gradlew test", Duration.ofMinutes(1), dependsOn)
}
