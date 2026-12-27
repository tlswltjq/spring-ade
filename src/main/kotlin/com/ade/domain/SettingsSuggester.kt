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
        val found: List<Build> = listOfNotNull(findGradle(snapshot, files), findMaven(snapshot, files), findNode(snapshot, files), findPython(files.keys), findGo(files.keys))
        val notes: MutableList<String> = found.flatMap { it.notes }.toMutableList()
        if (found.isEmpty()) notes += "저장소의 맨 위에서 아는 빌드 파일을 찾지 못했습니다. 하위 폴더에 있으면 그 폴더와 검증 명령을 직접 적어 주세요."
        val profile: String? = findProfile(found.flatMap { it.tools }.distinctBy { it.name }, notes)
        val checks: List<Check> = found.mapNotNull { it.command }.map { Check(listOf(Check.ROOT), it, TIME_LIMIT) }
        return SettingsSuggestion(ProjectSettings(project.repository.defaultBranch, agent = null, analyst = null, profile, checks), notes)
    }

    // 찾은 빌드 도구 하나. command가 없으면 검증 명령을 짐작하지 못한 것이다.
    private class Build(
        val command: String?,
        // 기본 image에 없어 실행 환경이 설치해야 하는 것.
        val tools: List<Tool>,
        val notes: List<String>,
    )

    // 실행 환경이 설치해야 하는 언어나 도구.
    private class Tool(
        val name: String,
        // 서버의 설정에 적은 환경의 이름이나 명령에서 찾을 것.
        val pattern: Regex,
        // 그것만 설치하는 환경의 이름. 서버에 들어 있거나(BuiltInSetups) 설정에 같은 이름으로 적은 것이다. 없으면 서버의 설정에 적어야 한다.
        val profile: String?,
    )

    private fun findGradle(snapshot: RepositorySnapshot, files: Map<String, RepositoryEntry>): Build? = when {
        "gradlew" in files -> {
            // toolchain에 적은 버전은 바로 그 JDK가 있어야 한다. 받아 오는 주소는 열려 있지 않다.
            val java: Int? = GRADLE_FILES.firstNotNullOfOrNull { files[it]?.let { file -> read(snapshot, file) }?.let(TOOLCHAIN::find) }?.groupValues?.get(1)?.toInt()
            Build("./gradlew test", listOfNotNull(java?.takeIf { it != DEFAULT_JAVA }?.let { javaOf(it, listOf("gradle-java-$it", "java-$it")) }), listOf("gradlew가 있어 Gradle로 테스트합니다. ${jdkNote(java)}"))
        }
        GRADLE_FILES.any { it in files } -> Build(command = null, emptyList(), listOf("Gradle의 빌드 파일은 있는데 gradlew가 없습니다. 저장소에 Gradle wrapper를 더해 주세요."))
        else -> null
    }

    private fun findMaven(snapshot: RepositorySnapshot, files: Map<String, RepositoryEntry>): Build? {
        val pom: RepositoryEntry = files["pom.xml"] ?: return null
        // 낮은 버전은 JDK 21로도 compile한다.
        val java: Int? = read(snapshot, pom)?.let(POM_JAVA::find)?.groupValues?.get(1)?.toInt()?.takeIf { it > DEFAULT_JAVA }
        val jdk: List<Tool> = listOfNotNull(java?.let { javaOf(it, listOf("java-$it")) })
        if ("mvnw" in files) return Build("./mvnw -B test", jdk, listOf("mvnw가 있어 Maven으로 테스트합니다. ${jdkNote(java)}"))
        return Build("mvn -B test", jdk + MAVEN, listOf("pom.xml이 있어 Maven으로 테스트합니다. mvnw가 없어 실행 환경에 Maven이 있어야 합니다. ${jdkNote(java)}"))
    }

    // profiles는 앞의 것부터 서버에 있는지 본다.
    private fun javaOf(version: Int, profiles: List<String>) = Tool("Java $version", Regex("java[@-](temurin-)?$version(?![0-9])", RegexOption.IGNORE_CASE), profiles.find { it in setupProfiles.all })

    private fun jdkNote(java: Int?): String = if (java == null || java == DEFAULT_JAVA) "기본 환경의 JDK ${DEFAULT_JAVA}을 씁니다." else "빌드 파일에 적힌 Java $java 버전이 필요합니다."

    // 너무 큰 파일은 읽지 않는다.
    private fun read(snapshot: RepositorySnapshot, file: RepositoryEntry): String? = if (file.size > MAX_FILE_BYTES) null else projectSnapshots.reader().read(snapshot, file.path)

    private fun findNode(snapshot: RepositorySnapshot, files: Map<String, RepositoryEntry>): Build? {
        val file: RepositoryEntry = files["package.json"] ?: return null
        val content: JsonNode? = read(snapshot, file)?.let(::readJson)
        val install: String = when {
            "pnpm-lock.yaml" in files -> "pnpm install --frozen-lockfile"
            "yarn.lock" in files -> if (".yarnrc.yml" in files || usesNewYarn(content)) "yarn install --immutable" else "yarn install --frozen-lockfile"
            "package-lock.json" in files || "npm-shrinkwrap.json" in files -> "npm ci"
            else -> return Build(command = null, listOf(NODE), listOf("package.json은 있는데 lock 파일이 없습니다. 설치하는 명령과 검증 명령을 직접 적어 주세요."))
        }
        val script: String = SCRIPTS.firstOrNull { name -> content?.path("scripts")?.path(name)?.takeIf { it.isString }?.asString()?.let { NO_TEST !in it } == true }
            ?: return Build(command = null, listOf(NODE), listOf("package.json에 test나 build가 없습니다. 검증 명령을 직접 적어 주세요."))
        return Build("$install\n${install.substringBefore(' ')} run $script", listOf(NODE), listOf("package.json과 lock 파일이 있어 라이브러리를 받고 ${script}를 실행합니다."))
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
        return Build(command, listOf(PYTHON), listOf("Python 저장소로 보여 pytest로 테스트합니다. 다른 도구를 쓰면 고쳐 주세요."))
    }

    private fun findGo(files: Set<String>): Build? = if ("go.mod" in files) Build("go test ./...", listOf(GO), listOf("go.mod가 있어 Go로 테스트합니다.")) else null

    // 저장소에서 온 명령은 쓰지 않는다. 서버를 관리하는 사람이 설정에 적은 것에 필요한 도구가 모두 나오면 그것을, 아니면 서버에 들어 있는 것을 고른다.
    private fun findProfile(tools: List<Tool>, notes: MutableList<String>): String? {
        if (tools.isEmpty()) return null
        val names: String = tools.joinToString { it.name }
        val matched: List<String> = setupProfiles.configured.filter { (name, runtime) -> tools.all { it.pattern.containsMatchIn("$name\n${runtime.setup.orEmpty()}") } }.keys.toList()
        if (matched.size > 1) {
            notes += "${names}에 맞는 실행 환경이 여럿입니다. 하나를 골라 주세요: ${matched.joinToString()}"
            return null
        }
        val found: String? = matched.singleOrNull() ?: tools.map { it.profile }.takeIf { null !in it }?.let { setupProfiles.join(it.filterNotNull()) }?.takeIf { setupProfiles.find(it) != null }
        notes += if (found != null) "$names 환경은 서버가 설치합니다: $found" else "$names 환경이 서버에 없습니다. 서버의 설정(ade.setup-profiles)에 더한 뒤 골라 주세요."
        return found
    }

    companion object {
        private const val DEFAULT_JAVA = 21
        private val NODE = Tool("Node", wordOf("node"), "node-24")
        private val PYTHON = Tool("Python", wordOf("python"), "python-3.14")
        private val GO = Tool("Go", wordOf("go"), "go-1.25")
        private val MAVEN = Tool("Maven", wordOf("maven"), "maven-3.9")

        // 예: languageVersion = JavaLanguageVersion.of(17), kotlin { jvmToolchain(17) }
        private val TOOLCHAIN = Regex("(?:JavaLanguageVersion\\.of|jvmToolchain)\\s*\\(?\\s*[\"']?(\\d{1,2})(?!\\d)")
        private val POM_JAVA = Regex("<(?:java\\.version|maven\\.compiler\\.(?:release|source|target))>\\s*(\\d{1,2})\\s*<")
        private val GRADLE_FILES = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
        private val SCRIPTS = listOf("test", "build")

        // npm init이 채우는 것. 늘 실패한다.
        private const val NO_TEST = "no test specified"
        private const val MAX_FILE_BYTES = 1024 * 1024L
        private val TIME_LIMIT: Duration = Duration.ofMinutes(15)

        private fun wordOf(tool: String): Regex = Regex("(?<![A-Za-z])$tool(?![A-Za-z])", RegexOption.IGNORE_CASE)
    }
}
