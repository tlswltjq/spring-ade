package com.ade.domain

import com.ade.ConditionalOnAppMode
import java.time.Duration
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 저장소의 맨 위에 있는 빌드 파일을 보고 설정을 제안한다. 저장소의 명령은 실행하지 않고 파일만 읽는다. 맞는지는 사람이 보고, 확인(VerificationQueue)으로 실행해 본다.
@Component
@ConditionalOnAppMode
class SettingsSuggester(
    private val projectSnapshots: ProjectSnapshots,
    private val setupProfiles: SetupProfiles,
    private val json: JsonMapper,
) {
    fun suggest(project: Project): SettingsSuggestion {
        val snapshot: RepositorySnapshot =
            projectSnapshots.take(TargetRepository(project.repository.name, project.repository.defaultBranch, setupProfiles.default, checks = emptyList(), project.id))
        val files: Map<String, RepositoryEntry> = projectSnapshots.reader().list(snapshot, "", recursive = false).items.filter { it.type == EntryType.FILE }.associateBy { it.path }
        val found: List<Build> = listOfNotNull(findGradle(files.keys), findMaven(files.keys), findNode(snapshot, files), findPython(files.keys), findGo(files.keys))
        val notes: MutableList<String> = found.flatMap { it.notes }.toMutableList()
        if (found.isEmpty()) notes += "저장소의 맨 위에서 아는 빌드 파일을 찾지 못했습니다. 하위 폴더에 있으면 그 폴더와 검증 명령을 직접 적어 주세요."
        val profile: String? = findProfile(found.mapNotNull { it.tool }, notes)
        val checks: List<Check> = found.mapNotNull { it.command }.map { Check(listOf(Check.ROOT), it, TIME_LIMIT) }
        return SettingsSuggestion(ProjectSettings(project.repository.defaultBranch, agent = null, analyst = null, profile, checks), notes)
    }

    // 찾은 빌드 도구 하나. command가 없으면 검증 명령을 짐작하지 못한 것이다.
    private class Build(
        val command: String?,
        // 기본 image에 없어 실행 환경이 설치해야 하는 것.
        val tool: String?,
        val notes: List<String>,
    )

    private fun findGradle(files: Set<String>): Build? = when {
        "gradlew" in files -> Build("./gradlew test", tool = null, listOf("gradlew가 있어 Gradle로 테스트합니다. $JDK"))
        GRADLE_FILES.any { it in files } -> Build(command = null, tool = null, listOf("Gradle의 빌드 파일은 있는데 gradlew가 없습니다. 저장소에 Gradle wrapper를 더해 주세요."))
        else -> null
    }

    private fun findMaven(files: Set<String>): Build? = when {
        "mvnw" in files -> Build("./mvnw -B test", tool = null, listOf("mvnw가 있어 Maven으로 테스트합니다. $JDK"))
        "pom.xml" in files -> Build("mvn -B test", "maven", listOf("pom.xml이 있어 Maven으로 테스트합니다. mvnw가 없어 실행 환경에 Maven이 있어야 합니다. $JDK"))
        else -> null
    }

    private fun findNode(snapshot: RepositorySnapshot, files: Map<String, RepositoryEntry>): Build? {
        val file: RepositoryEntry = files["package.json"] ?: return null
        val content: JsonNode? = if (file.size > MAX_FILE_BYTES) null else readJson(projectSnapshots.reader().read(snapshot, file.path))
        val install: String = when {
            "pnpm-lock.yaml" in files -> "pnpm install --frozen-lockfile"
            "yarn.lock" in files -> if (".yarnrc.yml" in files || usesNewYarn(content)) "yarn install --immutable" else "yarn install --frozen-lockfile"
            "package-lock.json" in files || "npm-shrinkwrap.json" in files -> "npm ci"
            else -> return Build(command = null, "node", listOf("package.json은 있는데 lock 파일이 없습니다. 설치하는 명령과 검증 명령을 직접 적어 주세요."))
        }
        val script: String = SCRIPTS.firstOrNull { name -> content?.path("scripts")?.path(name)?.takeIf { it.isString }?.asString()?.let { NO_TEST !in it } == true }
            ?: return Build(command = null, "node", listOf("package.json에 test나 build가 없습니다. 검증 명령을 직접 적어 주세요."))
        return Build("$install\n${install.substringBefore(' ')} run $script", "node", listOf("package.json과 lock 파일이 있어 라이브러리를 받고 ${script}를 실행합니다."))
    }

    // yarn은 2부터 인자의 이름이 다르다. 예: "packageManager": "yarn@4.1.0"
    private fun usesNewYarn(content: JsonNode?): Boolean =
        content?.path("packageManager")?.takeIf { it.isString }?.asString()?.let { it.startsWith("yarn@") && !it.startsWith("yarn@1.") } == true

    private fun readJson(text: String): JsonNode? = try {
        json.readTree(text)
    } catch (e: JacksonException) {
        null
    }

    private fun findPython(files: Set<String>): Build? {
        val command: String = when {
            "uv.lock" in files -> "uv run pytest"
            "requirements.txt" in files -> "pip install -r requirements.txt\npython -m pytest"
            "pyproject.toml" in files -> "pip install -e .\npython -m pytest"
            else -> return null
        }
        return Build(command, "python", listOf("Python 저장소로 보여 pytest로 테스트합니다. 다른 도구를 쓰면 고쳐 주세요."))
    }

    private fun findGo(files: Set<String>): Build? = if ("go.mod" in files) Build("go test ./...", "go", listOf("go.mod가 있어 Go로 테스트합니다.")) else null

    // 준비 명령은 서버의 설정에 적은 것 가운데서만 고른다. 이름이나 명령에 필요한 도구가 모두 나오는 것이 하나뿐일 때만 제안한다.
    private fun findProfile(tools: List<String>, notes: MutableList<String>): String? {
        if (tools.isEmpty()) return null
        val matched: List<String> = setupProfiles.all.filter { (name, runtime) -> tools.all { tool -> wordOf(tool).containsMatchIn("$name\n${runtime.setup.orEmpty()}") } }.keys.toList()
        when (matched.size) {
            0 -> notes += "${tools.joinToString()}이(가) 필요한데 맞는 실행 환경이 서버의 설정(ade.setup-profiles)에 없습니다. 서버에 더한 뒤 골라 주세요."
            1 -> notes += "실행 환경은 서버에 등록한 ${matched.single()}을(를) 골랐습니다. 버전이 맞는지 확인해 주세요."
            else -> notes += "${tools.joinToString()}에 맞는 실행 환경이 여럿입니다. 하나를 골라 주세요: ${matched.joinToString()}"
        }
        return matched.singleOrNull()
    }

    private fun wordOf(tool: String): Regex = Regex("(?<![A-Za-z])$tool(?![A-Za-z])", RegexOption.IGNORE_CASE)

    companion object {
        private const val JDK = "기본 환경에는 JDK 21이 있습니다. 다른 버전이 필요하면 그것을 설치하는 실행 환경을 골라 주세요."
        private val GRADLE_FILES = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
        private val SCRIPTS = listOf("test", "build")

        // npm init이 채우는 것. 늘 실패한다.
        private const val NO_TEST = "no test specified"
        private const val MAX_FILE_BYTES = 1024 * 1024L
        private val TIME_LIMIT: Duration = Duration.ofMinutes(15)
    }
}
