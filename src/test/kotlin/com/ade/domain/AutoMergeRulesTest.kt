package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class AutoMergeRulesTest {
    @Test
    @DisplayName("작고 정해 둔 파일을 건드리지 않은 PR만 규칙에 맞는다")
    fun acceptsOnlySmall() {
        assertNull(problem(changed("src/Name.kt", lines = 300)))
        assertNull(problem(*Array(10) { changed("src/Name$it.kt") }))
        assertNull(problem(changed("src/New.kt", previousPath = "src/Old.kt")))

        assertEquals("바뀐 파일이 없습니다.", problem())
        assertEquals("바뀐 파일이 11개라 정해 둔 10개를 넘습니다.", problem(*Array(11) { changed("src/Name$it.kt") }))
        assertEquals("바뀐 줄이 301줄이라 정해 둔 300줄을 넘습니다.", problem(changed("a.kt", lines = 300), changed("b.kt", lines = 1)))
        assertEquals("테스트 파일을 지우거나 옮겼습니다: `src/test/NameTest.kt`", problem(changed("src/test/NameTest.kt", removed = true)))
        assertEquals("테스트 파일을 지우거나 옮겼습니다: `src/test/NameTest.kt`", problem(changed("docs/name.txt", previousPath = "src/test/NameTest.kt")))
        assertNull(problem(changed("src/test/OtherTest.kt", previousPath = "src/test/NameTest.kt")))
        // 내용이 함께 바뀌었는지 알 수 없다.
        assertEquals("바뀐 내용을 글로 볼 수 없는 파일이 있습니다: `libs/new.jar`", problem(changed("libs/new.jar", previousPath = "libs/old.jar", lines = 0, patch = null)))
        assertEquals("바뀐 내용을 글로 볼 수 없는 파일이 있습니다: `logo.png`", problem(changed("logo.png", lines = 0, patch = null)))
        assertEquals("submodule이 가리키는 커밋을 바꿨습니다.", problem(changed("lib", patch = "@@ -1 +1 @@\n-Subproject commit 1\n+Subproject commit 2")))
        assertEquals("바뀐 내용이 너무 길어 리뷰에 넘길 수 없습니다.", problem(changed("a.kt", patch = "+" + "a".repeat(100_000))))
    }

    @Test
    @DisplayName("걸린 규칙을 모두 알리고, 무엇이 걸렸는지는 이름을 줄이지 않고 남긴다. 개수가 달라져도 같은 것이 걸린 것이다")
    fun findsAll() {
        val long: String = "payment/" + "p".repeat(400)
        val files: List<ChangedFile> = (1..6).map { changed("payment/$it.kt") } + changed(long) + changed("src/test/PayTest.kt", removed = true)
        val rules = AutoMergeRules(policy(listOf("payment")).copy(maxFiles = 5))
        val problems: List<RuleProblem> = rules.findProblems(files)
        assertEquals(setOf("files", "lost-test src/test/PayTest.kt", "protected $long") + (1..6).map { "protected payment/$it.kt" }, problems.flatMap { it.keys }.toSet())
        assertEquals(problems.first().reason, rules.findProblem(files))
        assertTrue("바뀐 파일이 8개라 정해 둔 5개를 넘습니다. 테스트 파일을 지우거나 옮겼습니다: `src/test/PayTest.kt`" in problems.describe(), problems.describe())
        assertTrue(checkNotNull(problem(changed(long))).length < 300)
    }

    @Test
    @DisplayName("데이터, 로그인, 돈, 빌드와 배포를 건드리면 이름을 바꾸거나 지웠어도 사람에게 넘긴다")
    fun holdsRisky() {
        listOf(
            "src/main/resources/db/migration/V2__add.sql", "services/auth/src/Token.kt", "web/LoginForm.tsx", "SecurityConfig.java", "services/payment/src/Refund.kt", "order/PaymentClient.kt",
            "build.gradle.kts", "auth/build.gradle", "gradle-plugins/src/main/kotlin/java-conventions.gradle.kts", "buildSrc/src/A.kt", ".mvn/wrapper/a.jar", "gradle/libs.versions.toml", "package-lock.json", "Dockerfile", "docker-compose.prod.yml", "src/main/resources/application-prod.yml", ".env.local",
        ).forEach { assertEquals("사람이 보기로 한 파일을 바꿨습니다: `$it`", problem(changed(it))) }
        assertEquals("사람이 보기로 한 파일을 바꿨습니다: `src/Plain.kt`", problem(changed("src/Plain.kt", previousPath = "src/payment/Pay.kt", lines = 0, patch = null)))
        assertTrue(checkNotNull(problem(changed("db/migration/V1.sql", removed = true))).startsWith("사람이 보기로 한"))
    }

    @Test
    @DisplayName("CI와 agent를 묶는 규칙은 설정에서 모두 지워도 사람에게 넘긴다")
    fun alwaysHoldsRules() {
        listOf(".github/workflows/ci.yml", ".github/CODEOWNERS", "AGENTS.md", "auth/CLAUDE.md", ".claude/settings.json", ".gitmodules", "agents.md", "AGENTS.override.md", "CLAUDE.local.md")
            .forEach { assertEquals("사람이 보기로 한 파일을 바꿨습니다: `$it`", AutoMergeRules(policy(emptyList())).findProblem(listOf(changed(it)))) }
        listOf("\n", "\r", "\u0085", "\u2028", "\u202e").forEach { assertEquals("이름에 보이지 않는 글자가 든 파일이 있습니다.", problem(changed(".github/workflows/a${it}.yml"))) }
        assertNull(AutoMergeRules(policy(emptyList())).findProblem(listOf(changed("services/payment/Refund.kt"))))
    }

    @Test
    @DisplayName("모양에 /가 없으면 어느 마디와도, 있으면 저장소의 처음부터 견준다")
    fun matchesPatterns() {
        fun matches(pattern: String, path: String): Boolean = PathPattern(pattern).matches(path)

        assertTrue(matches("migration", "a/migration/b/V1.kt"))
        assertTrue(matches("*.sql", "a/b/c.SQL"))
        assertFalse(matches("migration", "a/migrations/V1.kt"))
        assertTrue(matches("services/order", "services/order/src/A.kt"))
        assertTrue(matches("/services/order/", "services/order/src/A.kt"))
        assertFalse(matches("services/order", "old/services/order/A.kt"))
        assertFalse(matches("services/order", "services/order-api/A.kt"))
        assertFalse(matches("services/*.kt", "services/a/B.kt"))
        assertTrue(matches("services/**/api", "services/api/B.kt"))
        assertTrue(matches("services/**/api", "services/a/b/api/B.kt"))
        assertTrue(matches(".github", ".github/a\nb.yml"))
        // 정규식의 글자는 글자 그대로다.
        assertFalse(matches("a.kt", "abkt"))
        assertTrue(matches("[id].tsx", "app/[id].tsx"))
    }

    @Test
    @DisplayName("리뷰의 마지막 줄이 정해 둔 글 그대로일 때만 병합하거나 고쳐도 된다고 본다")
    fun readsVerdict() {
        val approved: MergeVerdict = MergeVerdict.read("무엇을 바꿨다.\n\nVERDICT: MERGE\n")
        assertEquals(FixResult.APPROVED, approved.result)
        assertEquals("무엇을 바꿨다.", approved.report)

        listOf(
            null, "", "VERDICT: MERGE", "바꿨다.\nVERDICT: HOLD", "바꿨다.\nVERDICT: MERGE\n그런데 걱정된다.", "바꿨다.\n**VERDICT: MERGE**", "바꿨다.\n아니다. VERDICT: MERGE", "바꿨다.\nVERDICT: merge", "바꿨다.\n```\nVERDICT: MERGE\n```",
            "VERDICT: FIX", "1. 틀리다.\nVERDICT: FIX\n아니면 넘긴다.", "1. 틀리다.\nVERDICT: FIX 또는 VERDICT: HOLD", "1. 틀리다.\n**VERDICT: FIX**",
        ).forEach { assertEquals(FixResult.HELD, MergeVerdict.read(it).result, "$it") }
        assertEquals("RETURNED 1. 틀리다.", MergeVerdict.read("1. 틀리다.\nVERDICT: FIX\n").let { "${it.result} ${it.report}" })
        assertEquals("바꿨다.", MergeVerdict.read("바꿨다.\nVERDICT: HOLD").report)
    }

    private fun problem(vararg files: ChangedFile): String? = AutoMergeRules(policy(AutoMergePolicy.DEFAULT.protectedPaths)).findProblem(files.toList())

    private fun policy(paths: List<String>) = AutoMergePolicy(enabled = true, "reviewer", MergeMethod.MERGE, maxFiles = 10, maxLines = 300, paths, version = 1)

    private fun changed(path: String, previousPath: String? = null, removed: Boolean = false, lines: Int = 2, patch: String? = "@@ -1 +1 @@\n-a\n+b") = ChangedFile(path, previousPath, removed, lines, patch)
}
