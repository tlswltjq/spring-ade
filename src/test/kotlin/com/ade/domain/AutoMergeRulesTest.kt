package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class AutoMergeRulesTest {
    @Test
    fun allowsLargeReviewAcrossFiles() {
        val patch = "a".repeat(60_000)
        assertNull(blocker(changed("a.kt", patch = patch), changed("b.kt", patch = patch)))
    }

    @Test
    @DisplayName("작고 정해 둔 파일을 건드리지 않은 PR만 규칙에 맞는다")
    fun acceptsOnlySmall() {
        listOf(
            arrayOf(changed("src/Name.kt", lines = 300)), Array(10) { changed("src/Name$it.kt") }, arrayOf(changed("src/New.kt", previousPath = "src/Old.kt")),
            arrayOf(changed("src/test/OtherTest.kt", previousPath = "src/test/NameTest.kt")),
        ).forEach { assertEquals("null null", "${blocker(*it)} ${doubt(*it)}") }

        assertEquals("변경된 파일이 없습니다.", blocker())
        // 내용이 함께 바뀌었는지 알 수 없다.
        assertEquals("변경 내용을 텍스트로 확인할 수 없는 파일이 있습니다: `libs/new.jar`", blocker(changed("libs/new.jar", previousPath = "libs/old.jar", lines = 0, patch = null)))
        assertEquals("변경 내용을 텍스트로 확인할 수 없는 파일이 있습니다: `logo.png`", blocker(changed("logo.png", lines = 0, patch = null)))
        assertEquals("submodule이 가리키는 커밋을 변경했습니다.", blocker(changed("lib", patch = "@@ -1 +1 @@\n-Subproject commit 1\n+Subproject commit 2")))
        assertEquals("변경 내용이 너무 많아 리뷰할 수 없습니다.", blocker(changed("a.kt", patch = "+" + "a".repeat(100_000))))
    }

    @Test
    @DisplayName("크거나 테스트를 지운 것은 사람이 아니라 깊은 리뷰로 푼다. 까닭이 여럿이면 모두 알린다")
    fun doubtsLarge() {
        val lostTest = "테스트 파일을 삭제하거나 이동했습니다: `src/test/NameTest.kt`"
        listOf(
            "변경된 파일이 11개로, 설정된 최대 10개를 초과합니다." to Array(11) { changed("src/Name$it.kt") },
            "변경된 줄이 301줄로, 설정된 최대 300줄을 초과합니다." to arrayOf(changed("a.kt", lines = 300), changed("b.kt", lines = 1)),
            lostTest to arrayOf(changed("src/test/NameTest.kt", removed = true)),
            lostTest to arrayOf(changed("docs/name.txt", previousPath = "src/test/NameTest.kt")),
            "변경된 줄이 301줄로, 설정된 최대 300줄을 초과합니다. $lostTest" to arrayOf(changed("src/test/NameTest.kt", removed = true, lines = 301)),
        ).forEach { (expected: String, files: Array<ChangedFile>) -> assertEquals("null $expected", "${blocker(*files)} ${doubt(*files)}") }
    }

    @Test
    @DisplayName("걸린 규칙을 모두 알리고, 무엇이 걸렸는지는 이름을 줄이지 않고 남긴다. 개수가 달라져도 같은 것이 걸린 것이다")
    fun findsAll() {
        val long: String = "payment/" + "p".repeat(400)
        val files: List<ChangedFile> = (1..6).map { changed("payment/$it.kt") } + changed(long) + changed("src/test/PayTest.kt", removed = true)
        val rules = AutoMergeRules(policy(listOf("payment")).copy(maxFiles = 5))
        val problems: List<RuleProblem> = rules.findProblems(files)
        assertEquals(setOf("files", "lost-test src/test/PayTest.kt", "protected $long") + (1..6).map { "protected payment/$it.kt" }, problems.flatMap { it.keys }.toSet())
        assertEquals(problems.filter { it.byDeepReview }.describe(), rules.findDoubt(files))
        assertEquals(problems.single { !it.byDeepReview }.reason, rules.findBlocker(files))
        assertTrue("변경된 파일이 8개로, 설정된 최대 5개를 초과합니다. 테스트 파일을 삭제하거나 이동했습니다: `src/test/PayTest.kt`" in problems.describe(), problems.describe())
        assertTrue(checkNotNull(blocker(changed(long))).length < 300)
    }

    @Test
    @DisplayName("데이터, 로그인, 돈, 빌드와 배포를 건드리면 이름을 바꾸거나 지웠어도 사람에게 넘긴다")
    fun holdsRisky() {
        listOf(
            "src/main/resources/db/migration/V2__add.sql", "services/auth/src/Token.kt", "web/LoginForm.tsx", "SecurityConfig.java", "services/payment/src/Refund.kt", "order/PaymentClient.kt",
            "build.gradle.kts", "auth/build.gradle", "gradle-plugins/src/main/kotlin/java-conventions.gradle.kts", "buildSrc/src/A.kt", ".mvn/wrapper/a.jar", "gradle/libs.versions.toml", "package-lock.json", "Dockerfile", "docker-compose.prod.yml", "src/main/resources/application-prod.yml", ".env.local",
            // 스스로 병합하는 기준.
            "domain/AutoMergeJudge.kt", "domain/MergeReviewPromptWriter.kt", "domain/MergeGrade.kt", "domain/VerdictWriter.kt", "docker/proxy/allowed-hosts.txt",
        ).forEach { assertEquals("보호 경로의 파일을 변경했습니다: `$it`", blocker(changed(it))) }
        assertEquals("보호 경로의 파일을 변경했습니다: `src/Plain.kt`", blocker(changed("src/Plain.kt", previousPath = "src/payment/Pay.kt", lines = 0, patch = null)))
        assertTrue(checkNotNull(blocker(changed("db/migration/V1.sql", removed = true))).startsWith("보호 경로의 파일"))
    }

    @Test
    @DisplayName("CI와 agent를 묶는 규칙은 설정에서 모두 지워도 사람에게 넘긴다")
    fun alwaysHoldsRules() {
        listOf(".github/workflows/ci.yml", ".github/CODEOWNERS", "AGENTS.md", "auth/CLAUDE.md", ".claude/settings.json", ".gitmodules", "agents.md", "AGENTS.override.md", "CLAUDE.local.md", "INTENT.md", "CONTRIBUTING.md", "docs/contributing.md")
            .forEach { assertEquals("보호 경로의 파일을 변경했습니다: `$it`", AutoMergeRules(policy(emptyList())).findBlocker(listOf(changed(it)))) }
        listOf("\n", "\r", "\u0085", "\u2028", "\u202e").forEach { assertEquals("이름에 보이지 않는 문자가 포함된 파일이 있습니다.", blocker(changed(".github/workflows/a${it}.yml"))) }
        assertNull(AutoMergeRules(policy(emptyList())).findBlocker(listOf(changed("services/payment/Refund.kt"))))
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
        assertEquals("APPROVED T2 무엇을 바꿨다.", read("무엇을 바꿨다.\n\nGRADE: T2\nVERDICT: MERGE\n"))
        assertEquals("APPROVED T4 무엇을 바꿨다.", read("무엇을 바꿨다.\nGRADE: T4\n\nVERDICT: MERGE"))

        listOf(
            null, "", "VERDICT: MERGE", "GRADE: T1\nVERDICT: MERGE", "GRADE: T1\nGRADE: T2\nVERDICT: MERGE", "바꿨다.\nVERDICT: HOLD", "바꿨다.\nGRADE: T1\nVERDICT: MERGE\n그런데 걱정된다.", "바꿨다.\nGRADE: T1\n**VERDICT: MERGE**", "바꿨다.\nGRADE: T1\n아니다. VERDICT: MERGE",
            "바꿨다.\nGRADE: T1\nVERDICT: merge", "바꿨다.\n```\nGRADE: T1\nVERDICT: MERGE\n```", "VERDICT: FIX", "1. 틀리다.\nVERDICT: FIX\n아니면 넘긴다.", "1. 틀리다.\nVERDICT: FIX 또는 VERDICT: HOLD", "1. 틀리다.\n**VERDICT: FIX**",
        ).forEach { assertEquals(FixResult.HELD, MergeVerdict.read(it).result, "$it") }
        assertEquals("RETURNED null 1. 틀리다.", read("1. 틀리다.\nVERDICT: FIX\n"))
        assertEquals("RETURNED T1 1. 틀리다.", read("1. 틀리다.\nGRADE: T1\nVERDICT: FIX\n"))
        assertEquals("HELD null 바꿨다.", read("바꿨다.\nVERDICT: HOLD"))
        assertEquals("HELD T3 바꿨다.", read("바꿨다.\nGRADE: T3\nVERDICT: HOLD"))
    }

    @Test
    @DisplayName("등급은 바로 앞줄에 적은 것만 읽는다. 번호나 굵은 글씨, 뒤의 괄호는 봐준다. 여럿 적었거나 모양이 달라도 T3이나 T4라고 했으면 높은 쪽이다")
    fun readsGrade() {
        listOf("바꿨다.", "GRADE: T1\n바꿨다.", "바꿨다.\nGRADE: T5", "바꿨다.\ngrade: T1", "바꿨다.\nGRADE: T1 또는 T2", "바꿨다.\n등급은 GRADE: T1", "바꿨다.\nGRADE: T12", "바꿨다.\nGRADE: T31", "upgrade T3을 바꿨다.").forEach {
            assertEquals("APPROVED null $it", read("$it\nVERDICT: MERGE"))
        }
        listOf("**GRADE: T3**", "**GRADE:** T3", "`GRADE: T3`", "3. GRADE: T3", "- GRADE: T3", "GRADE: T3 (쓰던 방식이 바뀜)", "GRADE: T3.", "  GRADE: T3", "GRADE: T3\r").forEach {
            assertEquals("APPROVED T3 바꿨다.", read("바꿨다.\n$it\nVERDICT: MERGE"))
        }
        assertEquals("APPROVED T3 바꿨다.", read("바꿨다.\nGRADE: T3\n\nGRADE: T1\nVERDICT: MERGE"))
        assertEquals("APPROVED T3 바꿨다.\nGRADE: T3\n근거를 적는다.", read("바꿨다.\nGRADE: T3\n근거를 적는다.\nGRADE: T1\nVERDICT: MERGE"))
        listOf("GRADE: T3 - 쓰던 방식이 바뀜", "GRADE: T1 또는 T3", "GRADE: T1 (T3일 수도 있다)", "### GRADE: T3", "> GRADE: T3", "Grade : t3", "GRADE: T3이다", "```\nGRADE: T3\n```").forEach {
            assertEquals("APPROVED T3", read("바꿨다.\n$it\nVERDICT: MERGE").take(11))
        }
        assertEquals("T3 T4", MergeGrade.entries.filter { it.needsPerson }.joinToString(" "))
    }

    private fun read(response: String): String = MergeVerdict.read(response).let { "${it.result} ${it.grade} ${it.report}" }

    private fun blocker(vararg files: ChangedFile): String? = AutoMergeRules(policy(AutoMergePolicy.DEFAULT.protectedPaths)).findBlocker(files.toList())

    private fun doubt(vararg files: ChangedFile): String? = AutoMergeRules(policy(AutoMergePolicy.DEFAULT.protectedPaths)).findDoubt(files.toList())

    private fun policy(paths: List<String>) = AutoMergePolicy(enabled = true, "reviewer", MergeMethod.MERGE, maxFiles = 10, maxLines = 300, paths, version = 1)

    private fun changed(path: String, previousPath: String? = null, removed: Boolean = false, lines: Int = 2, patch: String? = "@@ -1 +1 @@\n-a\n+b") = ChangedFile(path, previousPath, removed, lines, patch)
}
