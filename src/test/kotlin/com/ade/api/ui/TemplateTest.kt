package com.ade.api.ui

import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.walk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class TemplateTest {
    @Test
    @DisplayName("상태를 바꾸는 form은 모두 th:action을 쓴다. Thymeleaf는 그래야 CSRF token을 넣는다")
    fun postsWithToken() {
        val forms: List<String> = Path.of("src/main/resources/templates").walk().filter { it.extension == "html" }
            .flatMap { file -> FORM.findAll(file.readText()).map { "${file.name} ${it.value}" } }.toList()

        assertTrue(forms.size > 10, forms.toString())
        assertEquals(emptyList<String>(), forms.filterNot { "th:action=" in it })
    }

    companion object {
        private val FORM = Regex("<form[^>]*method=\"post\"[^>]*>")
    }
}
