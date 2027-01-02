package com.ade

import com.ade.domain.AgentContainers
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentRunner
import com.ade.domain.AgentRuntime
import com.ade.domain.AgentUsage
import com.ade.domain.BaseComparison
import com.ade.domain.BaseMerges
import com.ade.domain.CancelSignal
import com.ade.domain.ChangedFile
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.CheckRunner
import com.ade.domain.CollectedChanges
import com.ade.domain.CiRuns
import com.ade.domain.CiStatus
import com.ade.domain.ComparedChanges
import com.ade.domain.ComparedCommits
import com.ade.domain.ConflictComparisons
import com.ade.domain.ContainerOwner
import com.ade.domain.ConversationSetup
import com.ade.domain.EntryType
import com.ade.domain.FailedJob
import com.ade.domain.FixDroppedException
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueClassifier
import com.ade.domain.IssueComments
import com.ade.domain.IssueReader
import com.ade.domain.Limited
import com.ade.domain.LineMatch
import com.ade.domain.MergeConflict
import com.ade.domain.MergeMethod
import com.ade.domain.MergeResult
import com.ade.domain.Mergeability
import com.ade.domain.ModelConversation
import com.ade.domain.ModelConversations
import com.ade.domain.ModelReply
import com.ade.domain.ModelUsage
import com.ade.domain.OpenPullRequest
import com.ade.domain.PostedComment
import com.ade.domain.PullRequestComments
import com.ade.domain.PullRequestTalk
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.PullRequests
import com.ade.domain.Remark
import com.ade.domain.RepositoryEntry
import com.ade.domain.RepositoryRef
import com.ade.domain.RepositorySnapshot
import com.ade.domain.RepositorySnapshots
import com.ade.domain.RevertBranches
import com.ade.domain.RevertPush
import com.ade.domain.TargetRepository
import com.ade.domain.Task
import com.ade.domain.TaskFix
import com.ade.domain.TaskId
import com.ade.domain.ToolResult
import com.ade.domain.TriageJob
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceManager
import com.ade.domain.pathProblem
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.util.unit.DataSize

// worker를 켠 서버를 agent, git, Docker, GitHub 없이 띄운다. 테스트마다 할 일을 바꿔 끼운다.
@TestConfiguration(proxyBeanMethods = false)
class FakeWorkerConfiguration {
    @Bean
    @Primary
    fun agentRunner(): FakeAgentRunner = FakeAgentRunner()

    @Bean
    @Primary
    fun fakePullRequests(): FakePullRequests = FakePullRequests()

    @Bean
    @Primary
    fun fakeCiRuns(): FakeCiRuns = FakeCiRuns()

    @Bean
    @Primary
    fun fakeRevertBranches(): FakeRevertBranches = FakeRevertBranches()

    @Bean
    @Primary
    fun fakeBaseMerges(): FakeBaseMerges = FakeBaseMerges()

    @Bean
    @Primary
    fun fakeConflictComparisons(): FakeConflictComparisons = FakeConflictComparisons()

    @Bean
    @Primary
    fun fakePullRequestComments(): FakePullRequestComments = FakePullRequestComments()

    @Bean
    @Primary
    fun fakeIssueReader(): FakeIssueReader = FakeIssueReader()

    @Bean
    @Primary
    fun fakeIssueTracker(): FakeIssueTracker = FakeIssueTracker()

    @Bean
    @Primary
    fun fakeIssueClassifier(): FakeIssueClassifier = FakeIssueClassifier()

    @Bean
    @Primary
    fun fakeWorkspaceManager(): FakeWorkspaceManager = FakeWorkspaceManager()

    @Bean
    @Primary
    fun fakeRepositorySnapshots(): FakeRepositorySnapshots = FakeRepositorySnapshots()

    @Bean
    @Primary
    fun fakeModelConversations(): FakeModelConversations = FakeModelConversations()

    @Bean
    @Primary
    fun fakeCheckRunner(): FakeCheckRunner = FakeCheckRunner()

    @Bean
    @Primary
    fun fakeAgentContainers(): FakeAgentContainers = FakeAgentContainers()
}

class FakeAgentContainers : AgentContainers {
    // 저장소의 실행 환경을 준비할 때마다 부른다.
    @Volatile
    var onPrepare: () -> Unit = {}

    override fun verifyEnvironment() {}

    override fun prepare(runtime: AgentRuntime, cancel: CancelSignal) = onPrepare()

    override fun removeUnused() {}

    override fun removeAll(): Int = 0
}

class FakeAgentRunner : AgentRunner {
    // 실행한 작업의 id. 실행한 차례대로다.
    val ran: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    lateinit var behavior: (AgentJob) -> AgentResult

    init {
        reset()
    }

    fun reset() {
        ran.clear()
        behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다", sessionId = "session-1", cliVersion = "1.2.3") }
    }

    override fun run(job: AgentJob): AgentResult {
        ran += job.attempt.taskId.value
        return behavior(job)
    }
}

class FakeIssueClassifier : IssueClassifier {
    val jobs: MutableList<TriageJob> = CopyOnWriteArrayList()

    @Volatile
    lateinit var behavior: (TriageJob) -> AgentResult

    init {
        reset()
    }

    fun reset() {
        jobs.clear()
        answer("""{"kind": "BUG", "grade": "T1", "decision": "WORK", "reason": "저장 버튼을 누르면 오류가 납니다."}""")
    }

    fun answer(response: String) {
        behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = response, usage = AgentUsage(listOf(ModelUsage("sonnet", 10, 20, 0, 0, BigDecimal("0.02"))), complete = true)) }
    }

    override fun classify(job: TriageJob): AgentResult {
        jobs += job
        return behavior(job)
    }
}

class FakePullRequests : PullRequests {
    // 연 PR의 본문.
    val bodies: MutableList<String> = CopyOnWriteArrayList()

    // 연 PR과 병합한 commit의 제목.
    val titles: MutableList<String> = CopyOnWriteArrayList()

    // 본문에 적힌 검증. "폴더: 명령"이다.
    val checks: List<String> get() = bodies.flatMap { CHECK.findAll(it).map { check -> "${check.groupValues[1]}: ${check.groupValues[2]}" } }

    @Volatile
    lateinit var find: (Task) -> String?

    @Volatile
    lateinit var open: (Task) -> String

    // 저장소에 열려 있는 PR의 목록.
    @Volatile
    var listed: List<OpenPullRequest> = emptyList()

    // PR의 번호로 지금의 PR을 돌려준다.
    @Volatile
    lateinit var read: (Int) -> PullRequestSnapshot

    @Volatile
    var personCommits = 0

    @Volatile
    var personMerges = 0

    // PR의 번호마다 바뀐 파일.
    @Volatile
    lateinit var files: (Int) -> List<ChangedFile>

    // commit마다 바뀐 파일. 따로 정하지 않으면 files와 같고, 번호는 0으로 묻는다.
    @Volatile
    lateinit var changes: (String) -> List<ChangedFile>

    // PR의 commit이 기준 branch보다 뒤처진 commit의 수.
    @Volatile
    lateinit var behind: (String) -> Int

    // 기준 branch를 합치게 한 PR의 번호와 commit. 거절할 이유가 있으면 refuseUpdate다.
    val updated: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    var refuseUpdate: String? = null

    // 병합을 시킨 PR의 번호와 commit.
    val merged: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    lateinit var merge: (Int) -> MergeResult

    // 닫은 PR의 번호.
    val closed: MutableList<Int> = CopyOnWriteArrayList()

    // 닫지 못하게 할 PR의 번호.
    @Volatile
    var refusesClose: Set<Int> = emptySet()

    // 작업의 branch가 아닌, 서버가 만든 branch로 연 PR. branch마다 주소다.
    val opened: MutableMap<String, String> = ConcurrentHashMap()

    // PR을 연 뒤 답을 받지 못하게 한다.
    @Volatile
    var losesAnswer = false

    init {
        reset()
    }

    fun reset() {
        find = { null }
        open = { PR_URL }
        listed = emptyList()
        read = { PullRequestSnapshot(PullRequestState.OPEN, HEAD, OPENED_AT, endedAt = null, updatedAt = OPENED_AT, conflicted = false, baseBranch = "main", mergeability = Mergeability.READY) }
        personCommits = 0
        personMerges = 0
        files = { listOf(ChangedFile("src/Name.kt", previousPath = null, removed = false, lines = 2, patch = "@@ -1 +1 @@\n-old\n+new")) }
        changes = { files(0) }
        behind = { 0 }
        updated.clear()
        refuseUpdate = null
        merged.clear()
        merge = { MergeResult.Merged(MERGE_COMMIT) }
        bodies.clear()
        titles.clear()
        opened.clear()
        closed.clear()
        refusesClose = emptySet()
        losesAnswer = false
    }

    override fun find(task: Task): String? = find.invoke(task)

    override fun open(task: Task, title: String, body: String): String {
        bodies += body
        titles += title
        return open.invoke(task)
    }

    override fun find(repository: RepositoryRef, branch: String): String? = opened[branch]

    override fun findOpen(repository: RepositoryRef, baseBranch: String): List<OpenPullRequest> = listed

    override fun open(repository: RepositoryRef, branch: String, baseBranch: String, title: String, body: String): String {
        check(branch !in opened) { "이미 열린 PR이 있다: $branch" }
        val url = "https://github.com/octo/sample/pull/9${opened.size}"
        opened[branch] = url
        bodies += body
        if (losesAnswer) throw GitHubUnavailableException("답을 받지 못했다")
        return url
    }

    // 닫은 뒤에 읽으면 닫혀 있다.
    override fun read(repository: RepositoryRef, number: Int): PullRequestSnapshot = read.invoke(number).let { if (number in closed && it.state == PullRequestState.OPEN) PullRequestSnapshot(PullRequestState.CLOSED, it.headCommit, it.openedAt, endedAt = it.updatedAt, updatedAt = it.updatedAt, baseBranch = it.baseBranch) else it }

    override fun close(repository: RepositoryRef, number: Int) {
        check(number !in refusesClose) { "GitHub가 거절했다" }
        closed += number
    }

    override fun countPersonCommits(repository: RepositoryRef, number: Int): Int = personCommits

    override fun countPersonMerges(repository: RepositoryRef, number: Int): Int = personMerges

    override fun findFiles(repository: RepositoryRef, number: Int): List<ChangedFile> = files(number)

    override fun findChanges(repository: RepositoryRef, baseBranch: String, headCommit: String): List<ChangedFile> = changes(headCommit)

    override fun compareToBase(repository: RepositoryRef, baseBranch: String, headCommit: String) = BaseComparison(BASE, behind(headCommit))

    override fun updateBranch(repository: RepositoryRef, number: Int, headCommit: String): String? {
        updated += "$number $headCommit"
        return refuseUpdate
    }

    override fun merge(repository: RepositoryRef, number: Int, headCommit: String, method: MergeMethod, title: String, message: String): MergeResult {
        merged += "$number $headCommit"
        titles += title
        return merge.invoke(number)
    }

    companion object {
        const val PR_URL = "https://github.com/octo/sample/pull/1"
        val HEAD: String = "a".repeat(40)
        val BASE: String = "b".repeat(40)
        val MERGE_COMMIT: String = "e".repeat(40)
        val OPENED_AT: Instant = Instant.parse("2026-01-01T00:00:00Z")
        private val CHECK = Regex("- `(.+)`: `(.+)`")
    }
}

// 이슈의 댓글과 답도 맡는다.
class FakePullRequestComments : PullRequestComments, IssueComments {
    val remarks: MutableList<Remark> = CopyOnWriteArrayList()

    // 서버가 단 댓글.
    val written: MutableList<String> = CopyOnWriteArrayList()

    // 저장소의 이슈와 PR에 달린 댓글.
    val posted: MutableList<PostedComment> = CopyOnWriteArrayList()

    // 저장소의 댓글을 읽을 때마다 물어본 때.
    val asked: MutableList<Instant> = CopyOnWriteArrayList()

    // 댓글을 모두 읽은 횟수.
    val reads = AtomicInteger()

    // 읽으려고 하면 실패하는 저장소.
    val broken: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // 댓글을 단 뒤에 할 일.
    @Volatile
    lateinit var afterWrite: () -> Unit

    // GitHub의 시각을 물을 때 함께 할 일.
    @Volatile
    lateinit var onCurrentTime: () -> Unit

    // PR의 댓글을 읽을 때 함께 할 일.
    @Volatile
    lateinit var onRead: () -> Unit

    init {
        reset()
    }

    fun reset() {
        remarks.clear()
        posted.clear()
        asked.clear()
        written.clear()
        reads.set(0)
        broken.clear()
        afterWrite = {}
        onCurrentTime = {}
        onRead = {}
    }

    // GitHub처럼 글 없이 제출한 리뷰는 글에 넣지 않는다.
    override fun read(repository: RepositoryRef, number: Int): PullRequestTalk = remarks.sortedBy { it.writtenAt }.let { all -> PullRequestTalk(all.filter { it.review == null || it.body.isNotBlank() }, all.filter { it.verdict != null }) }.also {
        reads.incrementAndGet()
        onRead()
    }

    override fun findSince(repository: RepositoryRef, since: Instant): List<PostedComment> {
        check(repository.name !in broken) { "읽지 못했다" }
        asked += since
        return posted.filter { !it.updatedAt.isBefore(since) }.sortedBy { it.updatedAt }
    }

    override fun findOn(repository: RepositoryRef, number: Int): List<PostedComment> {
        check(repository.name !in broken) { "읽지 못했다" }
        return posted.filter { it.issueNumber == number }.sortedBy { it.remark.writtenAt }
    }

    override fun currentTime(repository: RepositoryRef): Instant {
        onCurrentTime()
        return CURRENT_TIME
    }

    override fun contains(repository: RepositoryRef, number: Int, mark: String): Boolean = written.any { mark in it }

    override fun write(repository: RepositoryRef, number: Int, body: String) {
        written += body
        afterWrite()
    }

    companion object {
        val CURRENT_TIME: Instant = Instant.parse("2026-01-02T03:04:05Z")
    }
}

class FakeConflictComparisons : ConflictComparisons {
    // 견준 두 commit. 견준 차례대로다.
    val compared: MutableList<ComparedCommits> = CopyOnWriteArrayList()

    @Volatile
    lateinit var commits: (Task) -> ComparedCommits

    @Volatile
    lateinit var compare: (Task) -> ComparedChanges

    init {
        reset()
    }

    fun reset() {
        compared.clear()
        commits = { ComparedCommits(base = "d".repeat(40), head = FakePullRequests.HEAD) }
        compare = { ComparedChanges("e".repeat(40), emptyList(), 0, emptyList(), 0, emptyList(), moreLanded = false, contained = false) }
    }

    override fun readCommits(task: Task): ComparedCommits = commits.invoke(task)

    override fun compare(task: Task, commits: ComparedCommits): ComparedChanges {
        compared += commits
        return compare.invoke(task)
    }
}

class FakeRevertBranches : RevertBranches {
    // 되돌린 commit.
    val reverted: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    var result: RevertPush = RevertPush.Pushed

    fun reset() {
        reverted.clear()
        result = RevertPush.Pushed
    }

    override fun push(repository: RepositoryRef, baseBranch: String, mergeCommit: String, branch: String, message: String): RevertPush {
        reverted += mergeCommit
        return result
    }
}

class FakeBaseMerges : BaseMerges {
    // 기준 branch를 합치기만 한 commit.
    val merged: MutableSet<String> = CopyOnWriteArraySet()

    // from에 기준 branch를 합치기만 하면 to인지. 바꾸지 않으면 어디서부터든 merged에 있는 commit이면 그렇다.
    @Volatile
    lateinit var isSameChange: (from: String, to: String) -> Boolean

    // clone을 읽지 못한다.
    @Volatile
    var fails = false

    init {
        reset()
    }

    fun reset() {
        merged.clear()
        isSameChange = { _, to -> to in merged }
        fails = false
    }

    override fun isOnlyBase(task: Task, number: Int, from: String, to: String): Boolean = if (fails) error("git merge-tree: exit 1") else isSameChange(from, to)
}

class FakeCiRuns : CiRuns {
    // commit마다 CI의 상태.
    @Volatile
    lateinit var status: (String) -> CiStatus?

    @Volatile
    lateinit var failedJobs: List<FailedJob>

    // 기준 branch의 실패한 job을 읽을 때 함께 할 일.
    @Volatile
    var onReadPushJobs: () -> Unit = {}

    // 실패한 job을 읽은 수.
    @Volatile
    var reads = 0

    // 기준 branch가 통과해도 아직 풀리지 않은 commit. 다른 workflow가 실패한 것이다.
    val unrecovered: MutableSet<String> = CopyOnWriteArraySet()

    // 뒤의 실행이 대신한 취소된 실행이 남은 commit.
    val replaced: MutableSet<String> = CopyOnWriteArraySet()

    init {
        reset()
    }

    fun reset() {
        status = { null }
        replaced.clear()
        unrecovered.clear()
        failedJobs = listOf(FailedJob("build", "테스트", "LoginTest 실패"))
        reads = 0
        onReadPushJobs = {}
    }

    override fun readStatus(repository: RepositoryRef, commit: String): CiStatus? = status(commit)

    override fun readPushStatus(repository: RepositoryRef, branch: String, commit: String): CiStatus? = status(commit)

    override fun hasReplacedRun(repository: RepositoryRef, commit: String): Boolean = commit in replaced

    // 기준 branch의 마지막 commit이 통과했으면 unrecovered가 아닌 것은 모두 고쳐진 것으로 한다.
    override fun findRecovered(repository: RepositoryRef, branch: String, commits: Set<String>): Set<String> = if (status(FakePullRequests.BASE) == CiStatus.PASSED) commits - unrecovered else emptySet()

    override fun findFailedJobs(repository: RepositoryRef, commit: String): List<FailedJob> = failedJobs.also { reads++ }

    override fun findFailedPushJobs(repository: RepositoryRef, branch: String, commit: String): List<FailedJob> = findFailedJobs(repository, commit).also { onReadPushJobs() }
}

class FakeIssueReader : IssueReader {
    // 이슈를 쓴 사람과 저장소의 관계.
    @Volatile
    var association: String = "OWNER"

    // 이슈를 읽을 때 함께 할 일.
    @Volatile
    var onFind: () -> Unit = {}

    // 있으면 이것을 돌려준다.
    @Volatile
    var issue: ((Int) -> Issue?)? = null

    override fun find(repository: RepositoryRef, number: Int, task: TaskId?): Issue? {
        onFind()
        issue?.let { return it(number) }
        return Issue(number, "제목", "본문", IssueAuthor("octo", association), comments = emptyList())
    }
}

class FakeWorkspaceManager : WorkspaceManager {
    companion object {
        const val PUSHED = "pushed-commit"
    }

    // 작업 공간이 남아 있는 작업의 id.
    val remaining: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // push한 commit의 메시지.
    val messages: MutableList<String> = CopyOnWriteArrayList()

    // agent가 바꾼 파일.
    @Volatile
    var changedFiles: List<String> = emptyList()

    @Volatile
    lateinit var push: () -> Boolean

    // 고친 commit이 이미 PR에 있는지.
    @Volatile
    var isPushed = false

    // 기준 branch와 합쳐 시작한 작업 공간의 충돌.
    @Volatile
    var conflict: MergeConflict? = null

    // 고치기로 만든 작업 공간이 시작한 commit.
    val startedFrom: MutableList<String> = CopyOnWriteArrayList()

    // 앞의 시도가 고친 것을 이어받은 작업의 id.
    val keptChanges: MutableList<String> = CopyOnWriteArrayList()

    // 기준 branch가 앞서갔어도 이어 쓰라고 한 작업의 id.
    val movedBases: MutableList<String> = CopyOnWriteArrayList()

    // 실패한 검증이 남긴 것을 치울 때 할 일. 남겨 둘 파일을 받는다.
    @Volatile
    var onDiscard: (List<String>) -> Unit = {}

    // PR의 commit에서 작업 공간을 새로 만들 때 할 일.
    @Volatile
    var onRemake: () -> Unit = {}

    @Volatile
    lateinit var onRemove: () -> Unit

    @Volatile
    var freeSpace: DataSize = DataSize.ofGigabytes(100)

    init {
        reset()
    }

    fun reset() {
        freeSpace = DataSize.ofGigabytes(100)
        unfinished = CollectedChanges.None
        remaining.clear()
        startedFrom.clear()
        keptChanges.clear()
        movedBases.clear()
        changedFiles = listOf("auth/build.gradle.kts")
        messages.clear()
        push = { true }
        isPushed = false
        conflict = null
        onRemove = {}
        onDiscard = {}
        onRemake = {}
    }

    // 시간이 초과된 작업 공간에서 모을 것.
    @Volatile
    var unfinished: CollectedChanges = CollectedChanges.None

    override fun collectUnfinished(task: Task, maxBytes: Int): CollectedChanges = unfinished

    override fun push(task: Task, message: String, fix: TaskFix?): String? = PUSHED.takeIf { push.invoke() }?.also { messages += message }

    override fun findPushed(task: Task, fix: TaskFix): String? = PUSHED.takeIf { isPushed }

    override fun prepare(task: Task, fix: TaskFix?, keepChanges: Boolean, allowMovedBase: Boolean): Workspace {
        // 이 고치기의 commit이 이미 PR에 있으면 고치려던 commit이 더는 마지막이 아니다.
        if (fix != null && isPushed) throw FixDroppedException("그사이 PR에 commit이 더해졌습니다.")
        fix?.let { startedFrom += it.headCommit; onRemake() }
        if (keepChanges && exists(task)) keptChanges += task.id.value
        if (allowMovedBase) movedBases += task.id.value
        remaining += task.id.value
        return get(task)
    }

    override fun findAll(): List<TaskId> = remaining.map { TaskId(it) }

    override fun exists(task: Task): Boolean = task.id.value in remaining

    override fun cleanUp() {}

    override fun get(task: Task) = Workspace(Path.of("/workspaces", task.id.value), task.branchName, Path.of("/git", task.id.value))

    override fun startCommit(task: Task): String = FakeRepositorySnapshots.COMMIT

    override fun findConflict(task: Task): MergeConflict? = conflict

    override fun changedFiles(task: Task): List<String> = changedFiles

    override fun editedFiles(task: Task): List<String> = changedFiles

    override fun discardChangesExcept(task: Task, files: List<String>) = onDiscard(files)

    override fun removeIgnoredFiles(task: Task) {}

    override fun remove(task: Task) {
        onRemove()
        remaining -= task.id.value
    }

    override fun removeAll() = remaining.clear()

    override fun freeSpace(): DataSize = freeSpace
}

// commit이 하나뿐인 저장소. 보통의 파일과 폴더만 있다.
class FakeRepositorySnapshots : RepositorySnapshots {
    // 경로마다 파일의 내용.
    val files: MutableMap<String, String> = ConcurrentHashMap()

    // commit을 받을 때 함께 할 일.
    @Volatile
    lateinit var onTake: () -> Unit

    // 찾을 때 함께 할 일.
    @Volatile
    lateinit var onSearch: () -> Unit

    init {
        reset()
    }

    fun reset() {
        files.clear()
        files["README.md"] = "# sample\n"
        onTake = {}
        onSearch = {}
    }

    override fun take(repository: TargetRepository): RepositorySnapshot {
        onTake()
        return RepositorySnapshot(repository.ref, COMMIT)
    }

    override fun find(snapshot: RepositorySnapshot, path: String): RepositoryEntry? = when {
        pathProblem(path) != null -> null
        path in files -> file(path)
        files.keys.any { it.startsWith("$path/") } -> RepositoryEntry(path, EntryType.DIRECTORY, size = 0)
        else -> null
    }

    override fun list(snapshot: RepositorySnapshot, directory: String, recursive: Boolean): Limited<RepositoryEntry> {
        val entries: List<RepositoryEntry> = under(directory).map { path ->
            val end: Int = if (recursive) -1 else path.indexOf('/', prefix(directory).length)
            if (end < 0) file(path) else RepositoryEntry(path.take(end), EntryType.DIRECTORY, size = 0)
        }
        return Limited(entries.distinctBy { it.path }, cut = false)
    }

    override fun read(snapshot: RepositorySnapshot, path: String): String = files.getValue(path)

    override fun search(snapshot: RepositorySnapshot, directory: String, text: String, limit: Int): Limited<LineMatch> {
        onSearch()
        val matches: List<LineMatch> = under(directory).flatMap { path ->
            files.getValue(path).lines().mapIndexed { index, line -> LineMatch(path, index + 1, line) }.filter { text in it.text }
        }
        return Limited(matches.take(limit), cut = matches.size > limit)
    }

    private fun file(path: String) = RepositoryEntry(path, EntryType.FILE, files.getValue(path).toByteArray().size.toLong())

    private fun under(directory: String): List<String> = files.keys.filter { it.startsWith(prefix(directory)) }.sorted()

    private fun prefix(directory: String): String = if (directory.isEmpty()) "" else "$directory/"

    companion object {
        val COMMIT: String = "c".repeat(40)
    }
}

// 정해 둔 답을 차례로 돌려주고, 다 쓰면 endless를 돌려준다. 대화를 닫았으면 closed다.
class FakeModelConversations : ModelConversations {
    val replies = ArrayDeque<ModelReply>()
    val received: MutableList<List<ToolResult>> = CopyOnWriteArrayList()
    val timeouts: MutableList<Duration> = CopyOnWriteArrayList()

    @Volatile
    lateinit var endless: () -> ModelReply

    @Volatile
    lateinit var onSend: () -> Unit

    @Volatile
    lateinit var setup: ConversationSetup

    @Volatile
    var closed = false

    init {
        reset()
    }

    fun reset() {
        replies.clear()
        received.clear()
        timeouts.clear()
        endless = { error("답이 없다") }
        onSend = {}
        closed = false
    }

    override fun open(setup: ConversationSetup): ModelConversation {
        this.setup = setup
        return object : ModelConversation {
            override fun send(results: List<ToolResult>, timeout: Duration): ModelReply {
                received += results
                timeouts += timeout
                onSend()
                return replies.removeFirstOrNull() ?: endless()
            }

            override fun close() {
                closed = true
            }
        }
    }
}

class FakeCheckRunner : CheckRunner {
    // 실행한 검증. "image 폴더: 명령"이다.
    val ran: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    lateinit var behavior: (CheckRun) -> CheckResult?

    init {
        reset()
    }

    fun reset() {
        ran.clear()
        behavior = { CheckResult(passed = true) }
    }

    override fun run(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, check: CheckRun, cancel: CancelSignal): CheckResult? {
        ran += "${runtime.image} ${check.directory}: ${check.command}"
        return behavior(check)
    }
}
