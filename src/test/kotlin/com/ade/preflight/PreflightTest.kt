package com.ade.preflight

import com.ade.AdeProperties
import com.ade.domain.ResourceType
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.math.BigDecimal
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createFile
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment

class PreflightTest(
    @param:TempDir private val temp: Path,
) {
    private val resource = AdeProperties.Resource("claude-main", ResourceType.CLAUDE_SUBSCRIPTION, "sk-ant-oat01-secret")
    private val repository = AdeProperties.Repository("octo/sample", "main", checks = listOf(AdeProperties.Check(listOf("."), "./gradlew test")))
    private val gitHub = AdeProperties.GitHub(token = "github_pat_secret")
    private val workspace = AdeProperties.Workspace(temp.resolve("ade"))

    @Test
    @DisplayName("맞게 적었으면 통과한다")
    fun acceptsSettings() {
        assertEquals(listOf("OK 저장소 1개, 자원 1개"), check(AdeProperties(listOf(repository), listOf(resource), "agent", gitHub, workspace)))
    }

    @Test
    @DisplayName("비었거나 잘못 적은 것을 처음에서 멈추지 않고 모두 찾는다")
    fun findsEveryProblem() {
        val found: List<String> = check(
            AdeProperties(
                repositories = listOf(AdeProperties.Repository("", "main"), AdeProperties.Repository("sample", "main"), AdeProperties.Repository("octo/other", "main")),
                resources = listOf(
                    AdeProperties.Resource("claude-main", ResourceType.CLAUDE_SUBSCRIPTION, ""),
                    AdeProperties.Resource("key", ResourceType.ANTHROPIC_API_KEY, "wrapped\ntoken", budgetUsd = BigDecimal.ONE),
                    AdeProperties.Resource("no-budget", ResourceType.ANTHROPIC_API_KEY, "key"),
                ),
                github = AdeProperties.GitHub(token = " "),
                workspace = workspace,
            ),
        )

        assertEquals(
            listOf(
                "FAIL ade.repositories의 name이 비어 있습니다.",
                "FAIL 저장소의 이름이 owner/name 모양이 아닙니다: sample",
                "WARN octo/other에 checks가 없습니다. 검증 없이 PR을 엽니다.",
                "FAIL 자원 claude-main의 credential이 비어 있습니다.",
                "FAIL 자원 key의 credential에 빈칸, 줄바꿈이나 쓸 수 없는 글자가 있습니다.",
                "FAIL 자원 no-budget: API key에는 0보다 큰 budget-usd를 적어야 합니다.",
                "FAIL ade.github.token을 적어야 합니다. 작업을 접수만 하려면 ade.worker.enabled를 false로 둡니다.",
                "WARN ade.default-agent가 없습니다. 작업을 맡길 때마다 agent를 적어야 합니다.",
            ),
            found,
        )
    }

    @Test
    @DisplayName("하나씩은 맞지만 함께 쓸 수 없는 것도 찾는다")
    fun findsConflicts() {
        val found: List<String> = check(
            AdeProperties(listOf(repository, repository), listOf(resource, AdeProperties.Resource("second", ResourceType.CLAUDE_SUBSCRIPTION, "token")), "agent", gitHub, workspace),
        )

        assertEquals(listOf("FAIL ade.repositories에 같은 저장소가 두 번 있습니다.", "FAIL 같은 회사의 구독은 하나만 등록할 수 있습니다: claude-main, second"), found)
    }

    @Test
    @DisplayName("설정 파일을 다른 사용자가 읽을 수 있으면 알린다")
    fun warnsAboutOpenFile() {
        temp.resolve("ade-local.yml").createFile().setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--"))

        val found: List<String> = SettingsCheck(Settings(MockEnvironment(), AdeProperties()), temp).run().map { it.message }

        assertTrue(found.first().contains("다른 사용자도 읽을 수 있습니다"), found.toString())
    }

    @Test
    @DisplayName("설정 파일을 읽지 못한 이유에 적은 값을 보여 주지 않는다")
    fun hidesValuesOfBrokenFile() {
        val broken: Settings = load("ade:\n  github:\n    token: secret-1\n   resources: [secret-2\n")
        assertTrue(broken.problem!!.message.contains("4번째 줄"), broken.problem!!.message)

        // token을 다른 자리에 적었다.
        val misplaced: Settings = load("ade:\n  resources:\n    - name: a\n      type: secret-1\n      credential: x\n")
        assertTrue(misplaced.problem!!.message.contains("ade.resources[0].type"), misplaced.problem!!.message)

        listOf(broken, misplaced).forEach { assertFalse(it.problem!!.message.contains("secret"), it.problem!!.message) }
    }

    @Test
    @DisplayName("서버와 같은 기본값을 읽는다")
    fun loadsServerSettings() {
        val settings: Settings = load("ade:\n  worker:\n    concurrency: 3\n")

        assertEquals(null, settings.problem)
        assertEquals(3, settings.properties.worker.concurrency)
        assertTrue(settings.properties.workspace!!.root.endsWith(".ade"))
    }

    @Test
    @DisplayName("모든 항목을 적고, 하나라도 실패하면 실패로 끝낸다. 인증 정보는 가린다")
    fun reportsEverything() {
        val bytes = ByteArrayOutputStream()

        val passed: Boolean = report(
            listOf(
                "첫째" to { listOf(ok("됨"), warn("설명 s3cret-value", "고친다"), skipped("못 봄")) },
                "둘째" to { error("header s3cret-value") },
                "셋째" to { listOf(fail("안 됨", "한 줄\n두 줄")) },
            ),
            listOf("s3cret-value"), PrintStream(bytes, true, Charsets.UTF_8),
        )

        val output: String = bytes.toString(Charsets.UTF_8)
        assertFalse(passed)
        assertFalse(output.contains("s3cret-value"), output)
        listOf("[통과] 됨", "[주의] 설명 ***", "[건너뜀] 못 봄", "header ***", "[실패] 안 됨", "2개를 고친 뒤").forEach { assertTrue(output.contains(it), output) }
        assertTrue(report(listOf("첫째" to { listOf(warn("주의")) }), emptyList(), PrintStream(bytes)))
    }

    @Test
    @DisplayName("파일 이름의 문자 집합과 작업 폴더를 확인한다")
    fun checksMachine() {
        val good = AdeProperties(workspace = workspace)
        // 폴더를 만들 자리에 파일이 있다.
        val bad = AdeProperties(workspace = AdeProperties.Workspace(temp.resolve("file").createFile().resolve("ade")))
        fun failures(properties: AdeProperties, encoding: String): List<String> =
            MachineCheck(Settings(MockEnvironment(), properties), temp, encoding).run().filter { it.level == Level.FAIL }.map { it.message.substringBefore(":") }

        assertEquals(emptyList<String>(), failures(good, "UTF-8"))
        assertEquals(listOf("파일 이름의 문자 집합이 UTF-8이 아닙니다", "작업 폴더에 쓸 수 없습니다"), failures(bad, "ANSI_X3.4-1968"))
    }

    private fun check(properties: AdeProperties): List<String> {
        temp.resolve("ade-local.yml").toFile().createNewFile()
        temp.resolve("ade-local.yml").setPosixFilePermissions(PosixFilePermissions.fromString("rw-------"))
        return SettingsCheck(Settings(MockEnvironment(), properties), temp).run().map { "${it.level} ${it.message}" }
    }

    private fun load(yaml: String): Settings {
        val file: Path = temp.resolve("extra.yml").apply { writeText(yaml) }
        return Settings.load(temp, "--spring.config.additional-location=${file.toUri()}")
    }
}
