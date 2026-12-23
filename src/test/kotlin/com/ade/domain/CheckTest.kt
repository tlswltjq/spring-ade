package com.ade.domain

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class CheckTest {
    @Test
    @DisplayName("파일이 바뀐 폴더에서만 실행한다. \".\"은 무엇이 바뀌어도 실행한다")
    fun runsInChangedDirectories() {
        val check: Check = check("auth", "services/order", "gateway")

        assertEquals(listOf("auth", "services/order"), check.runsFor(listOf("auth/A.kt", "services/order/src/B.kt", "gateway.md")).map { it.directory })
        assertEquals(emptyList<String>(), check.runsFor(listOf("README.md", "services/stock/C.kt", "my/auth/D.kt")).map { it.directory })
        assertEquals(listOf("."), check(".").runsFor(listOf("README.md")).map { it.directory })
    }

    @Test
    @DisplayName("저장소 밖을 가리키거나 형식이 다른 폴더는 받지 않는다")
    fun rejectsInvalidPaths() {
        listOf("", "/auth", "auth/", "../other", "auth/../..", "./auth", "auth//src").forEach {
            assertThrows(IllegalArgumentException::class.java, { check(it) }, it)
        }
        assertThrows(IllegalArgumentException::class.java) { check() }
        listOf(".github", "a.b/..c", "모듈").forEach { check(it) }
    }

    private fun check(vararg paths: String) = Check(paths.toList(), "./gradlew test", Duration.ofMinutes(1))
}
