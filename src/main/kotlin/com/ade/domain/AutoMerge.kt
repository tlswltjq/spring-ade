package com.ade.domain

import java.time.Duration
import java.time.Instant

// 프로젝트의 PR을 어디까지 맡을지와 자동 병합 규칙. 저장하면 바로 따른다. 프로젝트의 설정(ProjectRevision)과 달리 이미 연 PR도 지금의 규칙을 따른다.
data class AutoMergePolicy(
    // ADE가 연 PR과 밖에서 연 PR에 똑같이 쓴다.
    val mode: ReviewMode,
    // PR을 리뷰할 에이전트. OFF가 아니면 있다.
    val reviewer: String?,
    val method: MergeMethod,
    // 바뀐 파일과 줄이 이보다 많으면 깊은 리뷰를 한 번 더 한다.
    val maxFiles: Int,
    val maxLines: Int,
    // 바뀌면 사람에게 넘길 파일의 모양(PathPattern).
    val protectedPaths: List<String>,
    // 저장할 때마다 는다. 한 번도 저장하지 않았으면 0이다.
    val version: Int,
    // 병합한 뒤에 문제가 있어 서버가 멈췄으면 그 이유. 사람이 병합까지 다시 맡기면 없어진다.
    val haltedReason: String? = null,
    // true면 Goal의 PR만 병합하고 나머지는 판정만 한다. 맡지 않거나 서버가 멈춰도 남아, 다시 맡기면 그대로 따른다. 바꾸는 것은 사람이다.
    val goalOnly: Boolean = false,
    // 밖에서 연 PR을 병합할지 정할 사람의 GitHub 이름. 정하지 않았으면 없다. 그때 누구인지는 DecisionMakers가 정한다.
    val decisionMaker: String? = null,
    // 사람의 승인 없이 병합할 범위. ADE가 연 PR과 밖에서 연 PR에 함께 쓴다.
    val scope: MergeScope = MergeScope.DOCUMENTS,
) {
    // Goal의 것이 아닌 PR을 어디까지 맡는지. 밖에서 연 PR도 든다.
    val modeOutsideGoal: ReviewMode get() = if (mode == ReviewMode.MERGE && goalOnly) ReviewMode.REVIEW else mode

    // 이 작업의 PR을 어디까지 맡는지.
    fun modeOf(task: Task): ReviewMode = if (task.goalId == null) modeOutsideGoal else mode

    // 기본값에는 있지만 이 규칙에는 없는 보호 경로. 규칙을 저장한 뒤에 기본값이 늘었거나 사람이 뺀 것이다. 저장한 규칙은 저절로 바꾸지 않는다.
    val missingPaths: List<String> get() = DEFAULT.protectedPaths.filter { path -> protectedPaths.none { it.equals(path, ignoreCase = true) } }

    companion object {
        // 처음에 채워 두는 값. 사람이 고칠 수 있다. 데이터, 로그인과 권한, 돈, 빌드와 배포, 스스로 병합하는 기준을 건드리는 것이다.
        val DEFAULT = AutoMergePolicy(
            ReviewMode.OFF, reviewer = null, MergeMethod.MERGE, maxFiles = 10, maxLines = 300,
            protectedPaths = listOf(
                "migration", "migrations", "*.sql",
                "*auth*", "*login*", "*security*", "*permission*", "*secret*", "*.pem", ".env*",
                "*payment*", "*billing*", "*refund*", "*settlement*",
                "*.gradle", "*.gradle.kts", "gradle", "gradlew*", "gradle.properties", "buildSrc", "pom.xml", "mvnw*", ".mvn", "package.json", "*lock.json", "*.lock", "pnpm-lock.yaml", "requirements*.txt", "pyproject.toml", "go.mod",
                "Makefile", "*.sh", "Jenkinsfile", ".gitlab-ci.yml", ".husky", ".npmrc", "conftest.py", "Cargo.toml", "Dockerfile*", "*compose*.yml", "*compose*.yaml", "application*.yml", "application*.yaml", "application*.properties", "deploy", "*.tf",
                "*automerge*", "*auto-merge*", "*mergereview*", "*merge-review*", "*mergegrade*", "*verdict*", "allowed-hosts*",
            ),
            version = 0,
        )
    }
}

// 리뷰를 통과하면 사람의 승인 없이 병합할 범위. T3와 T4는 어느 쪽이든 사람이 승인한다.
enum class MergeScope {
    // 문서 파일만 바꾼 T1.
    DOCUMENTS,

    // T1과 T2.
    SMALL_CHANGES,
}

// PR을 어디까지 맡는지. 누가 연 PR이든 같다.
enum class ReviewMode {
    // 리뷰하지 않는다.
    OFF,

    // 판정과 이유를 PR에 댓글로 단다. 병합은 사람이 한다.
    REVIEW,

    // 판정하고, 기준을 통과하면 병합한다. 사람이 정할 것은 넘긴다. 밖에서 연 PR이면 최종 결정권자에게 PR에서 묻는다.
    MERGE,
}

// 바뀐 파일만 보고, 첫 리뷰만으로 병합하지 않을 까닭을 찾는다. AI에 묻지 않는다.
class AutoMergeRules(
    private val policy: AutoMergePolicy,
) {
    // 사람만 풀 수 있는 까닭. 사람이 보기로 한 파일이거나, 읽어도 무엇이 바뀌는지 다 알 수 없다. 없으면 null이다.
    fun findBlocker(files: List<ChangedFile>): String? = findProblems(files).firstOrNull { !it.byDeepReview }?.reason

    // 더 깊이 읽으면 풀리는 까닭. 첫 리뷰를 통과한 뒤 깊은 리뷰(FixCause.MergeReview.deepFor)까지 통과하면 병합한다. 여럿이면 모두 잇고, 없으면 null이다.
    fun findDoubt(files: List<ChangedFile>): String? = findProblems(files).filter { it.byDeepReview }.ifEmpty { null }?.describe()

    // 걸린 것 모두. 먼저 알릴 것부터다. known은 이미 알린 것의 RuleProblem.keys다. 이름은 몇 개만 적으므로 처음 알리는 파일을 앞에 둔다.
    fun findProblems(files: List<ChangedFile>, known: Set<String> = emptySet()): List<RuleProblem> {
        if (files.isEmpty()) return listOf(RuleProblem("변경된 파일이 없습니다.", setOf("empty")))
        val odd: List<String> = files.map { it.path }.filter { ODD_NAME.containsMatchIn(it) }
        val lines: Int = files.sumOf { it.lines }
        val patterns: List<PathPattern> = (ALWAYS_PROTECTED + policy.protectedPaths).map { PathPattern(it) }
        val touched: List<String> = files.filter { file -> listOfNotNull(file.path, file.previousPath).any { path -> patterns.any { it.matches(path) } } }.map { it.path }
        // 이름만 바꾼 파일도 든다. GitHub는 이미지나 jar의 내용을 함께 바꿔도 바뀐 줄이 0이라고 답해 가릴 수 없다.
        val unreadable: List<String> = files.filter { it.patch == null }.map { it.path }
        // 테스트가 아닌 곳으로 옮겨도 돌지 않게 된다.
        val lostTests: List<String> = files.mapNotNull { file -> (if (file.removed) file.path else file.previousPath?.takeIf { !isTest(file.path) })?.takeIf { isTest(it) } }
        val submodules: List<String> = files.filter { it.patch.orEmpty().contains(SUBMODULE) }.map { it.path }
        fun problemOf(rule: String, paths: List<String>, byDeepReview: Boolean = false, reason: (List<String>) -> String): RuleProblem? =
            if (paths.isEmpty()) null else RuleProblem(reason(paths.sortedBy { "$rule $it" in known }), paths.map { "$rule $it" }.toSet(), byDeepReview)
        return listOfNotNull(
            problemOf("odd", odd) { "이름에 보이지 않는 문자가 포함된 파일이 있습니다." },
            problemOf("protected", touched) { "보호 경로의 파일을 변경했습니다: ${name(it)}" },
            if (files.size > policy.maxFiles) RuleProblem("변경된 파일이 ${files.size}개로, 설정된 최대 ${policy.maxFiles}개를 초과합니다.", setOf("files"), byDeepReview = true) else null,
            if (lines > policy.maxLines) RuleProblem("변경된 줄이 ${lines}줄로, 설정된 최대 ${policy.maxLines}줄을 초과합니다.", setOf("lines"), byDeepReview = true) else null,
            problemOf("lost-test", lostTests, byDeepReview = true) { "테스트 파일을 삭제하거나 이동했습니다: ${name(it)}" },
            problemOf("submodule", submodules) { "submodule이 가리키는 커밋을 변경했습니다." },
            problemOf("unreadable", unreadable) { "변경 내용을 텍스트로 확인할 수 없는 파일이 있습니다: ${name(it)}" },
            if (isTooLong(files)) RuleProblem(TOO_LONG, setOf("long")) else null,
        )
    }

    // 리뷰할 수 없는 까닭. 없으면 null이다.
    fun findUnreadable(files: List<ChangedFile>): String? = if (files.isEmpty()) "변경된 파일이 없습니다." else if (isTooLong(files)) TOO_LONG else null

    // 바뀐 파일이 사람의 승인 없이 병합할 범위(AutoMergePolicy.scope)를 벗어났으면 그것. 리뷰어가 T1이라고 해도 본다. 리뷰어는 틀릴 수 있다.
    fun findOutOfScope(files: List<ChangedFile>): RuleProblem? {
        if (policy.scope == MergeScope.SMALL_CHANGES) return null
        val others: List<String> = files.filterNot { file -> listOfNotNull(file.path, file.previousPath).all { isDocument(it) } }.map { it.path }
        return if (others.isEmpty()) null else RuleProblem("문서가 아닌 파일을 변경했습니다(${name(others)}). $ONLY_DOCUMENTS", SCOPE)
    }

    // 등급이 그 범위를 벗어난 까닭. T3와 T4는 범위와 상관없이 사람이 승인하므로 여기서 보지 않는다(AutoMergeJudge.findGradeProblem).
    fun findOutOfScope(grade: MergeGrade?): String? =
        if (policy.scope == MergeScope.DOCUMENTS && grade == MergeGrade.T2) "등급이 ${grade.description}입니다. $ONLY_DOCUMENTS" else null

    // 확실하지 않으면 문서가 아닌 것으로 본다. 프로그램이나 에이전트가 읽는 글일 수 있는 폴더, 도구의 설정을 두는 폴더(".cursor"), ".txt"처럼 설정에도 쓰는 이름(requirements.txt, CMakeLists.txt)은 뺀다.
    private fun isDocument(path: String): Boolean = DOCUMENT.containsMatchIn(path) && path.split('/').dropLast(1).none { it.lowercase() in PROGRAM_FOLDERS || it.startsWith('.') }

    private fun isTest(path: String): Boolean = path.contains("test", ignoreCase = true) || path.contains("spec", ignoreCase = true)

    private fun name(paths: List<String>): String = paths.joinToString(limit = MAX_NAMES) { path -> "`${path.replace("`", "").let { if (it.length <= MAX_PATH_LENGTH) it else it.cutTo(MAX_PATH_LENGTH) + "…" }}`" }

    companion object {
        // agent를 묶는 규칙, 의도와 병합의 기준을 적은 문서, CI, git의 설정. 설정으로 뺄 수 없다.
        val ALWAYS_PROTECTED: List<String> = listOf(".github", ".claude", ".codex", "AGENTS.md", "AGENTS.override.md", "CLAUDE.md", "CLAUDE.local.md", "INTENT.md", "CONTRIBUTING.md", "CODEOWNERS", ".gitattributes", ".gitmodules", ".mcp.json")

        // 줄바꿈 같은 글자. 화면에서 다른 이름으로 보이게 한다.
        private val ODD_NAME = Regex("""[\p{Cntrl}\p{Cf}\u0085\u2028\u2029]""")
        private const val SUBMODULE = "Subproject commit "
        private val DOCUMENT = Regex("""\.(?:md|markdown|adoc|asciidoc|rst)$""", RegexOption.IGNORE_CASE)
        private val PROGRAM_FOLDERS: Set<String> = setOf("src", "resources", "templates", "prompts", "agents", "skills", "commands")
        // findOutOfScope가 준 RuleProblem의 keys.
        val SCOPE: Set<String> = setOf("scope")
        private const val ONLY_DOCUMENTS = "자동 병합 범위가 '문서만'이라서 승인이 필요합니다."
        private const val MAX_NAMES = 5
        private const val MAX_PATH_LENGTH = 200

        // 리뷰하는 agent의 prompt에 들어간다.
        const val MAX_PATCH_LENGTH = 100_000
        const val TOO_LONG = "변경 내용이 너무 많아 리뷰할 수 없습니다."

        fun isTooLong(files: List<ChangedFile>): Boolean = files.size >= PullRequests.MAX_CHANGES || files.any { it.patch.orEmpty().length > MAX_PATCH_LENGTH }
    }
}

// 규칙에 걸린 것 하나. keys는 어느 규칙에 어느 파일이 걸렸는지다. 사람이 이미 듣고 정한 것인지 이것으로 견준다(Inquiry.told). 개수는 기준 branch를 합치기만 해도 달라져 넣지 않는다.
// byDeepReview면 깊은 리뷰로 풀린다.
class RuleProblem(val reason: String, val keys: Set<String>, val byDeepReview: Boolean = false)

fun List<RuleProblem>.describe(): String = joinToString(" ") { it.reason }

// 파일의 모양. "/"가 없으면 경로의 어느 마디와도 견준다. 예: "*.sql", "migration"(그 이름의 폴더 아래 모두). 있으면 저장소의 처음부터 견준다. 예: "services/order"
// "*"는 "/"가 아닌 글자, "**"는 모든 글자다. 대소문자를 가리지 않는다.
class PathPattern(pattern: String) {
    private val regex: Regex = run {
        val body: String = TOKEN.replace(pattern.trim('/')) {
            when (it.value) {
                "**/" -> "(?:.*/)?"
                "**" -> ".*"
                "*" -> "[^/]*"
                else -> Regex.escape(it.value)
            }
        }
        Regex(if ('/' in pattern.trim('/')) "$body(?:/.*)?" else "(?:.*/)?$body(?:/.*)?", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    }

    fun matches(path: String): Boolean = regex.matches(path)

    companion object {
        private val TOKEN = Regex("""\*\*/|\*\*|\*|[^*]+""")
    }
}

// PR 하나의 자동 병합이 어디까지 왔는지.
data class AutoMergeState(
    val taskId: TaskId,
    val status: AutoMergeStatus,
    // 마지막으로 본 PR의 commit과 그것을 처음 본 때.
    val headCommit: String,
    val headSince: Instant,
    // 왜 그 상태인지. 사람이 읽는다.
    val reason: String?,
    // PR에 마지막으로 알린 것.
    val notified: String?,
    val policyVersion: Int,
    // MERGED일 때만 있다.
    val mergeCommit: String?,
    // 마지막으로 본 때. MERGED면 병합한 때다.
    val updatedAt: Instant,
    // MERGED일 때만 있다.
    val after: AfterMerge? = null,
    // 되돌리는 PR의 주소나, 만들지 못한 이유. 병합한 뒤 CI가 실패했을 때만 있다.
    val revertUrl: String? = null,
    val revertFailure: String? = null,
    // headCommit이 기준 branch를 합치기만 한 것이면 그전의 commit들. 먼저 본 것부터다. 밖에서 연 PR에만 있다.
    val earlierHeads: List<String> = emptyList(),
    // 지금의 변경을 병합할지 물은 것. MERGED면 그 병합을 승인한 것이고, 자동 병합했으면 없다. ADE가 연 PR이면 최종 결정권자의 Approve를 적어 둔 것이다.
    val inquiryId: InquiryId? = null,
    // 병합하지 않고 닫은 때. 다시 열어도 남는다. ADE가 연 PR이면 실패한 작업을 사람이 그만둔 때다.
    val closedAt: Instant? = null,
) {
    // 넘기며, 최종 결정권자가 Approve하면 병합한다고 알렸는지. 충돌처럼 먼저 풀어야 하는 이유면 아니다. ADE가 연 PR에만 있다.
    val awaitsApproval: Boolean get() = status == AutoMergeStatus.HELD && notified?.split(' ')?.getOrNull(1)?.startsWith(APPROVER) == true

    companion object {
        const val UNREADABLE = "새 커밋이나 기준 브랜치를 가져오지 못했습니다. 1분마다 다시 시도합니다. 문제가 계속되면 프로젝트의 기준 브랜치와 서버의 로그를 확인해 주세요."
        private const val APPROVER = "@"

        // noticeOf에 적은, 받지 않은 Approve(Remark.key).
        private val UNUSED = Regex(""" pull/\d+#\S+""")
        private const val MAX_NOTICE_LENGTH = 600

        // 사람에게 넘기며 알린 것을 가리는 값(notified). commit, Approve할 사람, 받지 않은 Approve, 이유가 같으면 다시 알리지 않는다.
        fun noticeOf(head: String, approver: String?, unused: Remark?, reason: String): String =
            listOfNotNull(head, approver?.let { "$APPROVER$it" }, unused?.key, reason).joinToString(" ").cutTo(MAX_NOTICE_LENGTH)

        // 이미 알린 것인지. Approve를 받지 않은 까닭까지 알린 뒤에 그 Approve를 취소했어도 알린 것이다. 전의 버전이 적은 것(notified)에는 Approve할 사람이 없다.
        fun isTold(notified: String?, head: String, approver: String?, unused: Remark?, reason: String): Boolean =
            notified != null && (notified == noticeOf(head, approver, unused, reason) || (unused == null && (notified.replaceFirst(UNUSED, "") == noticeOf(head, approver, unused = null, reason) || notified == noticeOf(head, approver = null, unused = null, reason))))

        // 기다리는 이유지만 저절로 풀리지 않는다. 사람이 볼 것(InboxRepository)이다.
        const val BASE_FAILED = "기준 브랜치의 CI가 실패한 상태라 복구될 때까지 병합하지 않습니다."

        const val CONFLICTED = "기준 브랜치와 충돌합니다. PR에 `/ade`라고 댓글을 작성하면 충돌을 해결하고 다시 확인합니다."

        // 사람이 할 것이 없다. 차례가 오면 서버가 푼다(ConflictFixStarter).
        const val CONFLICT_WAITING = "선행 PR이 병합되면 충돌을 해결합니다."

        // 밖에서 연 PR을 병합해도 된다고 정했다. 할 것은 ADE의 병합뿐이다(TurnSql).
        const val MERGE_SOON = "병합 가능하다고 판정했습니다. 곧 병합합니다."
        const val MERGE_NEXT = "병합 가능합니다. 먼저 병합할 PR을 기다립니다."

        // 되돌리는 PR을 만들지 않은 이유지만 문제는 풀렸다.
        const val BASE_RECOVERED = "그사이 기준 브랜치의 CI가 다시 통과했습니다."
    }
}

// 병합한 commit이 기준 branch에서 돈 CI. 서버가 병합했으면 MergeWatcher가, 사람이 병합했으면 BaseCiWatcher가 본다.
enum class AfterMerge {
    WATCHING,
    PASSED,
    FAILED,
    // CI가 없거나 취소돼 알 수 없다.
    UNKNOWN,
    ;

    companion object {
        private val SETTLE_TIME: Duration = Duration.ofMinutes(10)

        // 이만큼 지나도 시작하지 않으면 기준 branch에는 CI가 없는 저장소로 본다.
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)
        private val CI_LIMIT: Duration = Duration.ofDays(1)

        // 방금 읽은 CI로 정한다. 더 기다려야 하면 WATCHING이다. waited는 병합한 뒤 지난 시간이다.
        fun of(status: CiStatus?, waited: Duration): AfterMerge = when (status) {
            CiStatus.FAILED -> FAILED
            // 다른 workflow가 아직 시작하지 않았을 수 있다.
            CiStatus.PASSED -> if (waited > SETTLE_TIME) PASSED else WATCHING
            CiStatus.STOPPED -> if (waited > SETTLE_TIME) UNKNOWN else WATCHING
            null -> if (waited > CI_START_LIMIT) UNKNOWN else WATCHING
            CiStatus.RUNNING -> if (waited > CI_LIMIT) UNKNOWN else WATCHING
        }
    }
}

enum class AutoMergeStatus {
    // CI나 앞의 PR을 기다린다.
    WAITING,
    // 이 프로젝트에서 지금 병합하려는 PR이다. 한 번에 하나다.
    ACTIVE,
    // 사람에게 넘겼다. 바뀐 것이 있으면 다시 본다.
    HELD,
    // PR을 올린 쪽이 고치기를 기다린다. 밖에서 연 PR에만 있다. ADE가 연 PR은 ADE가 고친다.
    RETURNED,
    // GitHub에 병합을 시켰고 결과를 아직 모른다.
    MERGING,
    // 서버가 병합했다.
    MERGED,
}

// 병합 전 리뷰의 답.
class MergeVerdict(
    // APPROVED나 RETURNED, HELD다.
    val result: FixResult,
    // 마지막 줄 바로 앞에 적은 등급. 적지 않았거나 알아볼 수 없으면 없다.
    val grade: MergeGrade?,
    // 답에서 판정과 등급을 뺀 것.
    val report: String,
) {
    companion object {
        const val APPROVED = "VERDICT: MERGE"
        const val RETURNED = "VERDICT: FIX"
        const val HELD = "VERDICT: HOLD"
        private val RESULTS: Map<String, FixResult> = mapOf(APPROVED to FixResult.APPROVED, RETURNED to FixResult.RETURNED, HELD to FixResult.HELD)

        // 앞의 번호나 굵은 글씨, 뒤의 괄호("GRADE: T2 (소규모 기능 추가)")는 뜻이 달라지지 않아 받는다. 다른 말이 있으면 등급으로 읽지 않는다.
        private val GRADE = Regex("""(?:[-*]\s+|\d+[.)]\s+)?[*_`]*GRADE:[*_`]*\s*[*_`]*(T[1-4])[*_`]*(?:\s*\([^()\d]*\))?[*_`]*\.?""")

        // 정해 둔 모양이 아니어도 높은 등급을 적으려던 줄. 예: "GRADE: T3 - 기존 사용 방식 변경".
        private val HIGH_GRADE = Regex("""(?<![a-z])grade(?![a-z]).*(?<![a-z\d])(T[34])(?!\d)""", RegexOption.IGNORE_CASE)

        fun gradeLine(grade: MergeGrade): String = "GRADE: ${grade.name}"

        // 마지막 줄이 정해 둔 글 그대로일 때만 병합하거나 고친다. 비슷하게 적었거나 뒤에 다른 말이 있으면 넘긴 것이다.
        fun read(response: String?): MergeVerdict {
            val lines: List<String> = response.orEmpty().trimEnd().lines()
            val result: FixResult = RESULTS[lines.last()] ?: return MergeVerdict(FixResult.HELD, grade = null, lines.joinToString("\n").ifBlank { EMPTY })
            val graded: List<String> = lines.dropLast(1).takeLastWhile { it.isBlank() || findGrade(it) != null }
            val report: String = lines.dropLast(1 + graded.size).joinToString("\n").trimEnd()
            // 등급을 여럿 적었으면 높은 쪽이다. 정해 둔 모양으로 적지 않았어도 높은 등급이라고 했으면 그것으로 본다. 다시 물어 낮은 등급을 받지 않는다.
            val last: MergeGrade? = graded.mapNotNull { findGrade(it) }.maxOrNull()
            val grade: MergeGrade? = if (last == null) lines.mapNotNull { line -> HIGH_GRADE.find(line)?.let { MergeGrade.valueOf(it.groupValues[1].uppercase()) } }.maxOrNull() else (lines.mapNotNull { findGrade(it) } + last).max()
            return if (report.isBlank()) MergeVerdict(FixResult.HELD, grade, EMPTY) else MergeVerdict(result, grade, report)
        }

        // 판정이나 등급을 적은 줄. 읽는 것은 답의 맨 뒤에 이어진 것뿐이다.
        fun isVerdictLine(line: String): Boolean = line.trimEnd() in RESULTS || findGrade(line) != null

        private fun findGrade(line: String): MergeGrade? = GRADE.matchEntire(line.trim())?.let { MergeGrade.valueOf(it.groupValues[1]) }

        private const val EMPTY = "(리뷰 내용이 없습니다)"
    }
}
