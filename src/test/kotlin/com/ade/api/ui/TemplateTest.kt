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

    @Test
    @DisplayName("화면의 본문을 숨기는 class를 main에 쓰지 않는다. 같은 이름을 다른 뜻으로 쓰면 화면이 빈다")
    fun showsMain() {
        val classes: Set<String> = Path.of("src/main/resources/templates").walk().filter { it.extension == "html" }
            .flatMap { file -> MAIN.findAll(file.readText()).flatMap { it.groupValues[1].split(" ") } }.toSet()
        val hidden: List<String> = HIDDEN.findAll(Path.of("src/main/resources/static/ui/style.css").readText()).map { it.groupValues[1] }.toList()

        assertTrue("narrow" in classes, classes.toString())
        assertTrue(hidden.isNotEmpty())
        assertEquals(emptyList<String>(), hidden.filter { it in classes })
    }

    companion object {
        private val FORM = Regex("<form[^>]*method=\"post\"[^>]*>")
        private val MAIN = Regex("<main[^>]* class=\"([^\"]*)\"")

        // 다른 조건 없이 class 하나만으로 숨기는 줄.
        private val HIDDEN = Regex("(?m)^\\s*\\.([\\w-]+) \\{[^}]*display: none")
    }
}
