package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import java.nio.file.Path
import java.time.Duration
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 저장소의 빌드 파일을 보고 설정을 제안한다. 저장소의 명령은 실행하지 않고 파일만 읽는다. 맞는지는 확인(VerificationQueue)으로 실행해 본다.
// 맨 위에 실행할 빌드가 있으면 그것만, 없으면 하위 폴더에서 따로 빌드하는 폴더를 찾는다.
@Component
@ConditionalOnAppMode
class SettingsSuggester(
    private val projectSnapshots: ProjectSnapshots,
    private val projectRepository: ProjectRepository,
    private val setupProfiles: SetupProfiles,
    private val json: JsonMapper,
) {
    // branch가 없으면 저장한 설정의 기준 branch, 그것도 없으면 저장소의 기본 branch를 읽는다.
    fun suggest(project: Project, branch: String?): SettingsSuggestion {
        val baseBranch: String = branch ?: projectRepository.findLatestRevision(project.id)?.settings?.baseBranch ?: project.repository.defaultBranch
        if (!ProjectSettings.isBranchName(baseBranch)) throw SettingsRejectedException("기준 branch의 이름이 올바르지 않습니다.")
        val snapshot: RepositorySnapshot = projectSnapshots.take(TargetRepository(project.repository.name, baseBranch, setupProfiles.default, checks = emptyList(), project.id))
        val tree = SourceTree(snapshot, projectSnapshots.reader().list(snapshot, "", recursive = true).items.filter { it.type == EntryType.FILE })

        val notes: MutableList<String> = mutableListOf()
        val root: List<Build> = findBuilds(tree, "")
        val modules: List<Module> = if (root.any { it.command != null }) emptyList() else findModules(tree, notes)
        val found: List<Build> = if (modules.isEmpty()) root else modules.flatMap { it.builds }
        notes += found.map { it.note }.distinct()
        if (modules.isNotEmpty()) notes += "맨 위에는 실행할 테스트가 없어, 따로 빌드하는 폴더 ${modules.size}개를 찾았습니다. 바뀐 폴더와 거기에 기대는 폴더만 검증합니다."
        val profile: String? = findProfile(found, notes)
        val checks: List<Check> = if (modules.isEmpty()) root.mapNotNull { it.command }.map { Check(listOf(Check.ROOT), it, TIME_LIMIT) } else group(modules, notes)
        if (checks.isEmpty()) notes += "실행할 테스트를 찾지 못했습니다. 이대로 시작하면 서버가 검증하지 않고 PR을 엽니다."
        val runtime: AgentRuntime = checkNotNull(setupProfiles.find(profile))
        return SettingsSuggestion(ProjectSettings(baseBranch, agent = null, analyst = null, profile, checks), notes, runtime)
    }

    // 읽어 온 파일의 이름과 크기.
    private inner class SourceTree(val snapshot: RepositorySnapshot, files: List<RepositoryEntry>) {
        // 폴더마다 바로 안에 있는 파일. 맨 위는 빈 글이다.
        val folders: Map<String, Map<String, RepositoryEntry>> = files.groupBy { it.path.substringBeforeLast('/', "") }.mapValues { (_, entries) -> entries.associateBy { it.path.substringAfterLast('/') } }

        fun hasFileUnder(folder: String, name: Regex): Boolean = folders.any { (path, files) -> (folder.isEmpty() || path == folder || path.startsWith("$folder/")) && files.keys.any(name::matches) }

        // 너무 큰 파일은 읽지 않는다.
        fun read(file: RepositoryEntry?): String? = if (file == null || file.size > MAX_FILE_BYTES) null else projectSnapshots.reader().read(snapshot, file.path)
    }

    // 따로 빌드하는 하위 폴더.
    private class Module(
        val path: String,
        val builds: List<Build>,
        // 이 폴더의 빌드가 함께 쓰는 저장소 안의 폴더.
        val dependsOn: Set<String>,
    )

    private fun findBuilds(tree: SourceTree, folder: String): List<Build> {
        val files: Map<String, RepositoryEntry> = tree.folders[folder].orEmpty()
        return listOfNotNull(findGradle(tree, files), findMaven(tree, files), findNode(tree, files), findPython(tree, folder, files.keys), findGo(files.keys))
    }

    // 실행할 명령이 있는 폴더만. 그 안의 폴더는 바깥 폴더의 빌드에 든 것으로 본다.
    private fun findModules(tree: SourceTree, notes: MutableList<String>): List<Module> {
        val modules: MutableList<Module> = mutableListOf()
        for (folder: String in tree.folders.keys.filter { it.isNotEmpty() && isSource(it) }.sortedWith(compareBy({ it.count { char -> char == '/' } }, { it }))) {
            if (modules.any { folder.startsWith("${it.path}/") }) continue
            val builds: List<Build> = findBuilds(tree, folder).filter { it.command != null }
            if (builds.isNotEmpty()) modules += Module(folder, builds, includedBuilds(tree, folder))
        }
        if (modules.size > MAX_MODULES) notes += "폴더는 ${MAX_MODULES}개까지라 넣지 못한 것이 있습니다. 여기만 바뀌면 검증하지 않습니다: ${pathsOf(modules.drop(MAX_MODULES).map { it.path })}"
        return modules.take(MAX_MODULES)
    }

    // 받아 온 것, 만든 것, 예시와 테스트의 자료는 보지 않는다.
    private fun isSource(folder: String): Boolean = folder.split('/').let { segments -> segments.size <= MAX_DEPTH && segments.none { it.startsWith(".") || '*' in it || it.lowercase() in NOT_SOURCES } }

    // 예: settings.gradle.kts의 includeBuild("../libs/outbox"). 그 폴더가 다시 함께 쓰는 것까지 모두 찾는다. 맨 위는 빈 글이다.
    private fun includedBuilds(tree: SourceTree, folder: String): Set<String> {
        val found: MutableSet<String> = mutableSetOf()
        val left: ArrayDeque<String> = ArrayDeque(listOf(folder))
        while (left.isNotEmpty()) {
            val from: String = left.removeFirst()
            GRADLE_SETTINGS.mapNotNull { tree.read(tree.folders[from]?.get(it)) }.flatMap { INCLUDE_BUILD.findAll(it) }
                .map { Path.of(from).resolve(it.groupValues[1]).normalize().joinToString("/") }
                .filter { path -> path != folder && '*' !in path && tree.folders.keys.any { it == path || it.startsWith("$path/") } }
                .forEach { if (found.add(it)) left += it }
        }
        return found
    }

    // 명령과 기대는 폴더가 같은 것끼리 묶는다. 기대는 폴더를 먼저 검증하게, 기대는 것이 적은 폴더부터 둔다.
    private fun group(modules: List<Module>, notes: MutableList<String>): List<Check> {
        val groups: List<Check> = modules.sortedBy { it.dependsOn.size }.flatMap { module -> module.builds.map { module to checkNotNull(it.command) } }
            .groupBy { (module, command) -> command to module.dependsOn }
            .map { (key, members) -> Check(members.map { (module, _) -> module.path }, key.first, TIME_LIMIT, (key.second - "").sorted()) }
        // Check는 저장소 전체에 기대는 것을 적지 못한다.
        modules.filter { "" in it.dependsOn }.takeIf { it.isNotEmpty() }?.let { notes += "${pathsOf(it.map { module -> module.path })}: 저장소의 맨 위도 함께 빌드합니다. 맨 위의 코드만 바뀌면 검증하지 않으니, 필요하면 직접 고쳐 주세요." }
        groups.drop(MAX_CHECKS).takeIf { it.isNotEmpty() }?.let { notes += "검증은 ${MAX_CHECKS}개까지라 넣지 못한 폴더가 있습니다. 여기만 바뀌면 검증하지 않습니다: ${pathsOf(it.flatMap { check -> check.paths })}" }
        return groups.take(MAX_CHECKS)
    }

    private fun pathsOf(paths: List<String>): String = paths.distinct().joinToString(limit = 10)

    // 찾은 빌드 도구 하나. command가 없으면 검증 명령을 짐작하지 못한 것이다.
    private class Build(
        val command: String?,
        // 기본 image에 없어 실행 환경이 설치해야 하는 것.
        val tools: List<Tool>,
        val note: String,
        // 필요한 Java. Java를 쓰지 않으면 없다.
        val java: Int? = null,
    )

    // 실행 환경이 설치해야 하는 언어나 도구.
    private class Tool(
        val name: String,
        // 서버의 설정에 적은 환경의 이름이나 명령에서 찾을 것.
        val pattern: Regex,
        // 그것만 설치하는 환경의 이름. 서버에 들어 있거나(BuiltInSetups) 설정에 같은 이름으로 적은 것이고, 앞의 것이 낫다. 없으면 서버의 설정에 적어야 한다.
        val profiles: List<String>,
    )

    private fun findGradle(tree: SourceTree, files: Map<String, RepositoryEntry>): Build? {
        if ("gradlew" !in files) {
            return if (GRADLE_FILES.any { it in files }) Build(command = null, emptyList(), "Gradle의 빌드 파일은 있는데 gradlew가 없습니다. 저장소에 Gradle wrapper를 더해 주세요.") else null
        }
        // 다른 빌드를 모으기만 하면 여기에는 test가 없다.
        val settings: String? = GRADLE_SETTINGS.firstNotNullOfOrNull { tree.read(files[it]) }
        if (GRADLE_BUILDS.none { it in files } && settings != null && INCLUDE_BUILD.containsMatchIn(settings) && !INCLUDE.containsMatchIn(settings)) return null
        // toolchain에 적은 버전은 바로 그 JDK가 있어야 한다. 받아 오는 주소는 열려 있지 않다.
        val java: Int? = GRADLE_FILES.firstNotNullOfOrNull { tree.read(files[it])?.let(TOOLCHAIN::find) }?.groupValues?.get(1)?.toInt()
        return Build("./gradlew test", listOfNotNull(java?.takeIf { it != DEFAULT_JAVA }?.let { javaOf(it, if (it > DEFAULT_JAVA) listOf(gradleJava(it), "java-$it") else listOf("java-$it", gradleJava(it))) }), "gradlew가 있어 Gradle로 테스트합니다. ${jdkNote(java)}", java ?: DEFAULT_JAVA)
    }

    private fun findMaven(tree: SourceTree, files: Map<String, RepositoryEntry>): Build? {
        val pom: RepositoryEntry = files["pom.xml"] ?: return null
        // 낮은 버전은 JDK 21로도 compile한다.
        val java: Int? = tree.read(pom)?.let(POM_JAVA::find)?.groupValues?.get(1)?.toInt()?.takeIf { it > DEFAULT_JAVA }
        val jdk: List<Tool> = listOfNotNull(java?.let { javaOf(it, listOf("java-$it")) })
        if ("mvnw" in files) return Build("./mvnw -B test", jdk, "mvnw가 있어 Maven으로 테스트합니다. ${jdkNote(java)}", java ?: DEFAULT_JAVA)
        return Build("mvn -B test", jdk + MAVEN, "pom.xml이 있어 Maven으로 테스트합니다. mvnw가 없어 Setup profile에 Maven이 있어야 합니다. ${jdkNote(java)}", java ?: DEFAULT_JAVA)
    }

    // Gradle은 기본 JDK로 돌고 toolchain만 그 버전을 쓰는 환경. 다른 버전을 쓰는 빌드와 함께 돌 수 있다. 낮은 버전에는 앞에 두지 않는다. 옛 Gradle은 JDK 21에서 돌지 못한다.
    private fun gradleJava(version: Int): String = "gradle-java-$version"

    private fun javaOf(version: Int, profiles: List<String>) = Tool("Java $version", Regex("java[@-](temurin-)?$version(?![0-9])", RegexOption.IGNORE_CASE), profiles.filter { it in setupProfiles.all })

    private fun jdkNote(java: Int?): String = if (java == null || java == DEFAULT_JAVA) "기본 환경의 JDK ${DEFAULT_JAVA}을 씁니다." else "빌드 파일에 적힌 Java $java 버전이 필요합니다."

    private fun findNode(tree: SourceTree, files: Map<String, RepositoryEntry>): Build? {
        val file: RepositoryEntry = files["package.json"] ?: return null
        val content: JsonNode? = tree.read(file)?.let(::readJson)
        val install: String = when {
            "pnpm-lock.yaml" in files -> "pnpm install --frozen-lockfile"
            "yarn.lock" in files -> if (".yarnrc.yml" in files || usesNewYarn(content)) "yarn install --immutable" else "yarn install --frozen-lockfile"
            "package-lock.json" in files || "npm-shrinkwrap.json" in files -> "npm ci"
            else -> return Build(command = null, listOf(NODE), "package.json은 있는데 lock 파일이 없습니다. 설치하는 명령과 검증 명령을 직접 적어 주세요.")
        }
        val script: String = SCRIPTS.firstOrNull { name -> content?.path("scripts")?.path(name)?.takeIf { it.isString }?.asString()?.let { NO_TEST !in it } == true }
            ?: return Build(command = null, listOf(NODE), "package.json에 test나 build가 없습니다. 검증 명령을 직접 적어 주세요.")
        return Build("$install\n${install.substringBefore(' ')} run $script", listOf(NODE), "package.json과 lock 파일이 있어 라이브러리를 받고 ${script}를 실행합니다.")
    }

    // yarn은 2부터 인자의 이름이 다르다. 예: "packageManager": "yarn@4.1.0"
    private fun usesNewYarn(content: JsonNode?): Boolean =
        content?.path("packageManager")?.takeIf { it.isString }?.asString()?.let { it.startsWith("yarn@") && !it.startsWith("yarn@1.") } == true

    private fun readJson(text: String): JsonNode? = try {
        json.readTree(text)
    } catch (e: JacksonException) {
        null
    }

    // pytest는 저장소의 의존성에 없을 수 있어 함께 받는다.
    private fun findPython(tree: SourceTree, folder: String, files: Set<String>): Build? {
        val command: String = when {
            "uv.lock" in files -> "uv run --with pytest pytest"
            "requirements.txt" in files -> "pip install -r requirements.txt pytest\npython -m pytest"
            "pyproject.toml" in files -> "pip install -e . pytest\npython -m pytest"
            else -> return null
        }
        // 테스트가 하나도 없으면 pytest는 실패로 끝난다.
        if (!tree.hasFileUnder(folder, PYTHON_TEST)) return Build(command = null, listOf(PYTHON), "Python 저장소로 보이는데 테스트 파일(test_*.py)이 없습니다.")
        return Build(command, listOf(PYTHON), "Python 저장소로 보여 pytest로 테스트합니다. 다른 도구를 쓰면 고쳐 주세요.")
    }

    private fun findGo(files: Set<String>): Build? = if ("go.mod" in files) Build("go test ./...", listOf(GO), "go.mod가 있어 Go로 테스트합니다.") else null

    // 저장소에서 온 명령은 쓰지 않는다. 서버를 관리하는 사람이 설정에 적은 것에 필요한 도구가 모두 나오면 그것을, 아니면 서버에 들어 있는 것을 고른다.
    private fun findProfile(builds: List<Build>, notes: MutableList<String>): String? {
        val tools: List<Tool> = builds.flatMap { it.tools }.distinctBy { it.name }
        if (tools.isEmpty()) return null
        val names: String = tools.joinToString { it.name }
        val matched: List<String> = setupProfiles.configured.filter { (name, runtime) -> tools.all { it.pattern.containsMatchIn("$name\n${runtime.setup.orEmpty()}") } }.keys.toList()
        if (matched.size > 1) {
            notes += "${names}에 맞는 Setup profile이 여럿입니다. 하나를 골라 주세요: ${matched.joinToString()}"
            return null
        }
        val found: String? = matched.singleOrNull() ?: joinProfiles(tools, isJavaMixed = builds.mapNotNull { it.java }.distinct().size > 1)
        notes += if (found != null) "$names 환경은 서버가 설치합니다: $found" else "$names 환경이 서버에 없습니다. 서버의 설정(ade.setup-profiles)에 더한 뒤 골라 주세요."
        return found
    }

    // Java의 버전이 섞였으면 기본 JDK를 바꾸는 환경은 쓰지 않는다. 다른 폴더의 빌드가 깨진다.
    private fun joinProfiles(tools: List<Tool>, isJavaMixed: Boolean): String? {
        val profiles: List<String> = tools.map { tool -> tool.profiles.find { !isJavaMixed || !it.startsWith("java-") } ?: return null }
        return setupProfiles.join(profiles).takeIf { setupProfiles.find(it) != null }
    }

    companion object {
        private const val DEFAULT_JAVA = 21
        private val NODE = Tool("Node", wordOf("node"), listOf("node-24"))
        private val PYTHON = Tool("Python", wordOf("python"), listOf("python-3.14"))
        private val GO = Tool("Go", wordOf("go"), listOf("go-1.25"))
        private val MAVEN = Tool("Maven", wordOf("maven"), listOf("maven-3.9"))

        // 예: languageVersion = JavaLanguageVersion.of(17), kotlin { jvmToolchain(17) }
        private val TOOLCHAIN = Regex("(?:JavaLanguageVersion\\.of|jvmToolchain)\\s*\\(?\\s*[\"']?(\\d{1,2})(?!\\d)")
        private val POM_JAVA = Regex("<(?:java\\.version|maven\\.compiler\\.(?:release|source|target))>\\s*(\\d{1,2})\\s*<")
        private val GRADLE_BUILDS = listOf("build.gradle", "build.gradle.kts")
        private val GRADLE_SETTINGS = listOf("settings.gradle", "settings.gradle.kts")
        private val GRADLE_FILES = GRADLE_BUILDS + GRADLE_SETTINGS
        private val INCLUDE_BUILD = Regex("includeBuild\\s*\\(?\\s*[\"']([^\"']+)[\"']")
        private val INCLUDE = Regex("\\binclude\\s*[(\"']")
        private val PYTHON_TEST = Regex("test_.*\\.py|.*_test\\.py")
        private val SCRIPTS = listOf("test", "build")

        // npm init이 채우는 것. 늘 실패한다.
        private const val NO_TEST = "no test specified"
        private const val MAX_FILE_BYTES = 1024 * 1024L
        private val TIME_LIMIT: Duration = Duration.ofMinutes(15)

        // 하위 폴더를 찾는 깊이. 예: services/api/server
        private const val MAX_DEPTH = 3
        private const val MAX_MODULES = 50
        private const val MAX_CHECKS = 20
        private val NOT_SOURCES = setOf(
            "node_modules", "vendor", "third_party", "build", "dist", "out", "target", "venv", "test", "tests", "testdata", "fixtures", "resources", "templates", "example", "examples", "sample", "samples",
        )

        private fun wordOf(tool: String): Regex = Regex("(?<![A-Za-z])$tool(?![A-Za-z])", RegexOption.IGNORE_CASE)
    }
}
