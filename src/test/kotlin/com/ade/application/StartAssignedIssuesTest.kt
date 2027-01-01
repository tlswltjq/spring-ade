package com.ade.application

import com.ade.FakeIssueClassifier
import com.ade.FakeIssueTracker
import com.ade.FakePullRequests
import com.ade.ProjectAppTest
import com.ade.TestGoals
import com.ade.domain.ApprovedText
import com.ade.domain.AssignmentStarter
import com.ade.domain.AttemptId
import com.ade.domain.FiledIssue
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Goal
import com.ade.domain.GoalStatus
import com.ade.domain.IssueAssignment
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueDraft
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueLabel
import com.ade.domain.IssueSource
import com.ade.domain.IssueText
import com.ade.domain.MergeGrade
import com.ade.domain.OpenIssue
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.storage.FiledIssueRepository
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.test.util.ReflectionTestUtils

@Import(TestGoals::class)
class StartAssignedIssuesTest(
    @param:Autowired private val collectNewIssues: CollectNewIssues,
    @param:Autowired private val triageNextIssue: TriageNextIssue,
    @param:Autowired private val startAssignedIssues: StartAssignedIssues,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val chooseIssueFlow: ChooseIssueFlow,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val classifier: FakeIssueClassifier,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val issueAssignmentRepository: IssueAssignmentRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val assignmentStarter: AssignmentStarter,
    @param:Autowired private val goals: TestGoals,
    @param:Autowired private val filedIssueRepository: FiledIssueRepository,
) : ProjectAppTest() {
    private lateinit var project: Project

    @BeforeEach
    fun turnOn() {
        clean()
        registerAgent.execute(testAgent())
        project = createProject(ProjectState.READY)
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        issueTracker.writers += WRITER
    }

    @AfterEach
    fun clean() {
        goals.clean()
        listOf("filed_issue", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "reply", "restored_task", "restoration", "auto_merge", "pull_request", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
        classifier.reset()
        pullRequests.reset()
    }

    @Test
    @DisplayName("먼저 등록한 라벨 이슈 500개에 담당자가 있어도 다음 요청을 한 번만 접수합니다")
    fun assignsBeyondReferenceLimit() {
        for (number in 1..500) {
            open(number, assignees = listOf(WRITER))
            label(number)
        }
        open(501, createdAt = OLD.plusSeconds(1))
        label(501)

        repeat(2) { pass() }

        assertEquals(501, tasks().single().issueNumber)
        assertEquals(tasks().single().id, latest(501).taskId)
    }

    @Test
    @DisplayName("쓰기 권한이 있는 사람이 라벨을 붙이면 작업과 시작 댓글을 하나씩 만든다. 다시 실행해도 늘지 않는다")
    fun starts() {
        open(1)
        issueTracker.label(1, IssueLabel.GRADES.getValue(MergeGrade.T3), WRITER, NOW)
        label(1)

        repeat(3) { pass() }

        val task: Task = tasks().single()
        assertEquals(TaskStatus.QUEUED, task.status)
        assertEquals(listOf(1, null, null, "main"), listOf(task.issueNumber, task.scope, task.instruction, task.baseBranch))
        val assignment: IssueAssignment = latest(1)
        assertEquals(listOf(WRITER, MergeGrade.T3, task.id), listOf(assignment.labeledBy, assignment.grade, assignment.taskId))
        assertNull(assignment.approved)
        val comment: String = comments.written.single()
        assertTrue("### ADE가 작업을 시작합니다" in comment && "`$WRITER`님이 `ade` 라벨을 붙여" in comment && task.id.value in comment, comment)
    }

    @Test
    @DisplayName("`ade` 라벨을 붙인 뒤에 등급이 T3, T4로 정해졌으면 라벨을 붙인 사람이 본 등급으로 적지 않는다")
    fun ignoresUnseenGrade() {
        open(1)
        label(1)
        issueTracker.label(1, IssueLabel.GRADES.getValue(MergeGrade.T4), WRITER, NOW.plusSeconds(1))

        pass()

        assertNotNull(latest(1).taskId)
        assertNull(latest(1).grade)
    }

    @Test
    @DisplayName("버그를 먼저, 그다음은 번호 순서로 시작한다. 시작하기를 기다리는 작업은 하나만 둔다")
    fun startsInOrder() {
        listOf(3 to setOf("enhancement"), 2 to emptySet(), 5 to setOf("Bug")).forEach { (number, labels) ->
            open(number, labels = labels)
            label(number)
        }

        val started: List<Int> = List(4) {
            pass()
            val number: Int? = tasks().singleOrNull { task -> task.status == TaskStatus.QUEUED }?.issueNumber
            jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
            number
        }.filterNotNull()

        assertEquals(listOf(5, 2, 3), started)
    }

    @Test
    @DisplayName("라벨이 없거나 담당자가 있으면 시작하지 않는다. 설정을 끈 프로젝트와 멈춘 프로젝트에서도 시작하지 않는다")
    fun ignoresOthers() {
        open(1)
        open(2, assignees = listOf("octocat"))
        label(2)
        pass()
        assertEquals(emptyList<Task>(), tasks())

        open(3)
        label(3)
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.OFF)
        issueTracker.calls.clear()
        pass()
        assertEquals(emptyList<String>(), issueTracker.calls)

        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        pass()
        assertEquals(emptyList<Task>(), tasks())
        assertEquals(emptyList<String>(), comments.written.toList())
    }

    @Test
    @DisplayName("쓰기 권한이 없는 사람이 붙인 라벨로는 시작하지 않고 한 번만 알린다. 이슈 템플릿이 붙인 라벨도 그렇다")
    fun refusesOutsiders() {
        open(1, author = OUTSIDER)
        label(1, by = OUTSIDER.login)
        // 기다리는 작업이 있어도 바로 알린다.
        open(2, labels = setOf("bug"))
        label(2)

        repeat(3) { pass() }

        assertEquals(listOf(2), tasks().map { it.issueNumber })
        assertNull(latest(1).taskId)
        val refusal: String = comments.written.single { "시작하지 않았습니다" in it }
        assertTrue("`stranger`님에게는 이 저장소의 쓰기 권한이 없어" in refusal && "라벨을 뗐다가 다시 붙여" in refusal, refusal)
    }

    @Test
    @DisplayName("외부인의 이슈는 라벨을 붙인 때의 제목과 본문을 저장해 시작한다")
    fun keepsApprovedText() {
        open(1, author = OUTSIDER)
        label(1)
        issueTracker.texts[1] = IssueText("승인한 제목", "승인한 본문", editedAt = NOW.minusSeconds(1))

        pass()

        assertEquals(1, tasks().size)
        val approved: ApprovedText = checkNotNull(latest(1).approved)
        assertEquals("승인한 제목" to "승인한 본문", approved.title to approved.body)
        assertTrue("라벨을 붙인 시점의 제목과 본문으로 작업합니다" in comments.written.single())
    }

    @Test
    @DisplayName("외부인의 이슈를 라벨을 붙인 뒤나 같은 초에 고쳤으면 시작하지 않는다. 확인하고 다시 붙이면 시작한다")
    fun refusesEditedText() {
        listOf(NOW, NOW.plusSeconds(1)).forEachIndexed { index, editedAt ->
            val number: Int = index + 1
            open(number, author = OUTSIDER)
            label(number)
            issueTracker.texts[number] = IssueText("제목", "바꿔치기한 본문", editedAt)
        }
        repeat(2) { pass() }
        assertEquals(emptyList<Task>(), tasks())
        assertEquals(2, comments.written.count { "제목이나 본문이 수정되어" in it })
        assertNull(latest(1).approved)

        relabel(1, NOW.plusSeconds(5))
        pass()
        assertEquals("바꿔치기한 본문", latest(1).approved?.body)
        assertEquals(1, tasks().single().issueNumber)
    }

    @Test
    @DisplayName("협업자여도 쓰기 권한이 없으면 외부인처럼 승인한 글로만 작업한다")
    fun keepsTextOfReaders() {
        val reader = IssueAuthor("reader", "COLLABORATOR")
        open(1, author = reader)
        label(1)
        issueTracker.texts[1] = IssueText("제목", "바꿔치기한 본문", editedAt = NOW.plusSeconds(5))
        pass()
        assertEquals(emptyList<Task>(), tasks())

        open(2, author = reader)
        label(2)
        pass()
        assertEquals(FakeIssueTracker.BODY, latest(2).approved?.body)
    }

    @Test
    @DisplayName("진행 중인 작업이 있는데 고친 글을 새로 승인하면, 그 작업은 이전에 승인한 글로 계속한다고 알린다")
    fun keepsFirstApproval() {
        open(1, author = OUTSIDER)
        label(1)
        pass()
        issueTracker.texts[1] = IssueText("제목", "보완한 본문", editedAt = NOW.plusSeconds(5))
        relabel(1, NOW.plusSeconds(10))
        repeat(2) { pass() }

        val task: Task = tasks().single()
        assertEquals(TaskStatus.QUEUED to FakeIssueTracker.BODY, task.status to issueAssignmentRepository.findByTask(task.id)?.approved?.body)
        assertTrue("작업을 취소했다는 댓글이 달린 뒤에 다시 붙여 주세요" in comments.written.last(), comments.written.last())
        assertEquals(2, comments.written.size)

        // 안내대로 라벨을 떼면 취소한다.
        unlabel(1)
        pass()
        assertEquals(TaskStatus.CANCELED, tasks().single().status)

        // 화면에서 다시 시도한 작업은 라벨을 떼도 취소하지 않으므로 다르게 안내한다.
        retryTask.execute(tasks().single().id, viewer)
        label(1, at = NOW.plusSeconds(20))
        pass()
        assertTrue("ADE 화면에서 작업을 취소하거나" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("승인한 글로 진행하는 사이에 작성자에게 쓰기 권한이 생겨도 승인한 글을 계속 쓴다")
    fun keepsApprovalOfNewWriter() {
        open(1, author = IssueAuthor("reader", "COLLABORATOR"))
        label(1)
        pass()
        issueTracker.writers += "reader"
        relabel(1, NOW.plusSeconds(10))
        pass()
        assertEquals(tasks().single().id to FakeIssueTracker.BODY, latest(1).taskId to latest(1).approved?.body)
    }

    @Test
    @DisplayName("차례를 기다리는 사이에 라벨을 붙인 사람이 쓰기 권한을 잃었으면 시작하지 않는다")
    fun rechecksPermission() {
        issueTracker.writers += "leaver"
        open(1)
        label(1)
        open(2)
        label(2, by = "leaver")
        pass()
        issueTracker.writers -= "leaver"
        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        pass()
        assertEquals(listOf(1), tasks().map { it.issueNumber })
        assertTrue("`leaver`님에게는 이 저장소의 쓰기 권한이 없어" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("진행 중인 작업이 있는데 권한이 없는 사람이 라벨을 다시 붙이면, 작업이 끝난 뒤에 알린다")
    fun staysQuietWhileRunning() {
        open(1)
        label(1)
        pass()
        unlabel(1)
        label(1, by = "triager", at = NOW.plusSeconds(10))
        pass()
        assertEquals(TaskStatus.QUEUED to 1, tasks().single().status to comments.written.size)

        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '실패'").update()
        pass()
        assertTrue("`triager`님에게는" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("작업이 끝난 뒤에는 라벨을 뗐다가 다시 붙여야 새로 시작한다. 진행 중이면 그 작업을 계속한다")
    fun restartsOnNewLabel() {
        open(1)
        label(1)
        pass()
        val first: TaskId = tasks().single().id

        relabel(1, NOW.plusSeconds(10))
        pass()
        assertEquals(listOf(first), tasks().map { it.id })
        assertTrue("이미 진행 중인 작업이 있어" in comments.written.last())

        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '실패'").update()
        pass()
        assertEquals(1, tasks().size)

        relabel(1, NOW.plusSeconds(20))
        pass()
        assertEquals(2, tasks().size)
        assertNotEquals(first, latest(1).taskId)
        assertEquals(3, comments.written.size)
    }

    @Test
    @DisplayName("먼저 끝나야 할 이슈가 열려 있으면 기다리고 다음 이슈를 한다. 그동안에는 5분에 한 번만 GitHub에 다시 묻는다")
    fun waitsForBlockers() {
        open(1, labels = setOf("bug"))
        label(1)
        open(2)
        open(3)
        issueTracker.blockers[1] = listOf(2)

        repeat(3) { pass() }
        assertEquals(emptyList<Task>(), tasks())
        assertEquals(listOf(1, 1, 1), listOf("findLabeler", "canWrite", "findOpenBlockers").map { call -> issueTracker.calls.count { it.startsWith(call) } })

        label(3)
        pass()
        assertEquals(listOf(3), tasks().map { it.issueNumber })

        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        issueTracker.blockers.clear()
        pass()
        assertEquals(listOf(3), tasks().map { it.issueNumber })
        // 5분이 지났다.
        (ReflectionTestUtils.getField(assignmentStarter, "blockedUntil") as MutableMap<*, *>).clear()
        pass()
        assertEquals(setOf(1, 3), tasks().map { it.issueNumber }.toSet())
    }

    @Test
    @DisplayName("방금 등록한 이슈는 분류가 끝나기를 기다린다. 10분이 지나도 분류하지 못했으면 시작한다")
    fun waitsForTriage() {
        open(1, createdAt = Instant.now())
        label(1)
        startAssignedIssues.execute()
        collectNewIssues.execute()
        startAssignedIssues.execute()
        assertEquals(emptyList<Task>(), tasks())

        triageNextIssue.execute()
        startAssignedIssues.execute()
        assertEquals(MergeGrade.T1, latest(1).grade)

        open(2, createdAt = Instant.now().minus(Duration.ofMinutes(11)))
        label(2)
        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        startAssignedIssues.execute()
        assertEquals(setOf(1, 2), tasks().map { it.issueNumber }.toSet())
    }

    @Test
    @DisplayName("'분류만'이면 라벨을 기다린다. '작은 이슈는 자동'이면 권한이 있는 사람이 등록한 T1, T2에만 라벨을 붙여 시작한다")
    fun startsSmallIssues() {
        open(1, createdAt = Instant.now())
        repeat(2) { wholePass() }
        assertFalse(issueTracker.open.getValue(1).has(IssueLabel.ADE))

        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        open(2, createdAt = Instant.now())
        open(3, createdAt = Instant.now(), labels = setOf("tier:T3"))
        open(4, createdAt = Instant.now(), author = OUTSIDER)
        open(5, createdAt = Instant.now(), assignees = listOf(WRITER))
        open(6, createdAt = Instant.now(), author = IssueAuthor("reader", "COLLABORATOR"))
        repeat(6) { wholePass() }

        assertEquals(listOf(2), issueTracker.open.values.filter { it.has(IssueLabel.ADE) }.map { it.number })
        assertEquals(listOf(2), tasks().map { it.issueNumber })
        val assignment: IssueAssignment = latest(2)
        assertNull(assignment.labeledBy)
        assertTrue(comments.written.any { "작은 이슈(T1)로 분류되어 자동으로 시작합니다" in it })

        // 사람이 라벨을 떼면 멈추고, 다시 붙이지 않는다.
        unlabel(2)
        repeat(2) { wholePass() }
        assertEquals(TaskStatus.CANCELED, tasks().single().status)
        assertFalse(issueTracker.open.getValue(2).has(IssueLabel.ADE))
    }

    @Test
    @DisplayName("분류하는 사이에 사람이 직접 맡겼거나, `ade` 라벨을 붙였다가 뗀 이슈에는 라벨을 붙이지 않는다. 다른 bot이 등록한 이슈에도 붙이지 않는다")
    fun leavesHandledIssues() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        listOf(1, 2).forEach { open(it, createdAt = Instant.now()) }
        open(3, createdAt = Instant.now(), author = IssueAuthor("feedback-form[bot]", "MEMBER"))
        collectNewIssues.execute()
        jdbcClient.sql("update task set issue_number = 1 where id = ?").param(testProjects.insertTask(project, "CANCELED")).update()
        label(2)
        unlabel(2)

        repeat(4) { wholePass() }

        assertEquals(emptyList<Int>(), issueTracker.open.values.filter { it.has(IssueLabel.ADE) }.map { it.number })
        assertEquals(listOf(TaskStatus.CANCELED), tasks().map { it.status })
    }

    @Test
    @DisplayName("ADE가 등록한 작은 이슈도 분류해 바로 시작한다. ADE가 만든 이슈에서 또 발견한 것은 사람이 라벨을 붙일 때까지 기다린다. 번호를 저장하기 전에는 접수하지 않는다")
    fun startsFiledIssues() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        val sources: List<Pair<IssueSource, Int>> = listOf(IssueSource.Screen(viewer.userId, viewer.login) to 0, IssueSource.Work(TaskId.next(), AttemptId("att_1"), number = 9) to 2)
        val filed: List<FiledIssue> = sources.mapIndexed { index, (source, depth) -> FiledIssue.of(project.id, IssueDraft("등록한 이슈 $index", "본문"), source, depth, NOW).let { it.copy(issue = it.issue.copy(requestedAt = NOW)) } }
        filed.forEach { filedIssueRepository.append(it) }
        listOf(1, 2).forEach { open(it, createdAt = Instant.now(), author = IssueAuthor("ade[bot]", "NONE")) }
        repeat(2) { wholePass() }
        assertEquals(emptyList<Int>(), jdbcClient.sql("select issue_number from issue_triage").query(Int::class.java).list())

        filed.forEachIndexed { index, issue -> filedIssueRepository.update(issue.filedAs(index + 1, NOW)) }
        listOf(1, 2).forEach { open(it, createdAt = Instant.now(), author = IssueAuthor("ade[bot]", "NONE", isServer = true)) }
        repeat(3) { wholePass() }
        assertEquals(listOf(1), issueTracker.open.values.filter { it.has(IssueLabel.ADE) }.map { it.number })
        assertEquals(listOf(1), tasks().map { it.issueNumber })
        assertNull(latest(1).approved)

        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        label(2)
        repeat(2) { wholePass() }
        assertEquals(setOf(1, 2), tasks().map { it.issueNumber }.toSet())
    }

    @Test
    @DisplayName("작업 중에 발견해 등록한 이슈는, 그 작업의 이슈를 쓴 사람에게 쓰기 권한이 있을 때만 바로 시작한다")
    fun startsFindingsOfWriters() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        issueTracker.closedAuthors += mapOf(21 to IssueAuthor(WRITER, "OWNER"), 22 to IssueAuthor("reader", "COLLABORATOR"))
        // 24번은 이슈를 지워 누가 썼는지 알 수 없다.
        val sources: Map<Int, IssueSource> = listOf(21, 22, 24).associateWith { IssueSource.Work(TaskId.next(), AttemptId("att_$it"), number = it) }
        sources.forEach { (number, source) -> file(number - 20, source, depth = 1) }
        repeat(5) { wholePass() }
        assertEquals(listOf(1), issueTracker.open.values.filter { it.has(IssueLabel.ADE) }.map { it.number })
        assertEquals(listOf(1), tasks().map { it.issueNumber })
    }

    @Test
    @DisplayName("ADE가 다른 이슈를 만들고 있어도 번호를 아는 이슈는 접수한다. 이슈 목록을 읽은 직후에 번호를 저장했어도 ADE가 등록한 이슈로 본다")
    fun collectsKnownIssues() {
        val stuck: FiledIssue = FiledIssue.of(project.id, IssueDraft("만들고 있는 이슈", "본문"), IssueSource.Screen(viewer.userId, viewer.login), 0, NOW)
        filedIssueRepository.append(stuck.copy(issue = stuck.issue.copy(requestedAt = NOW)))
        file(1, IssueSource.Screen(viewer.userId, viewer.login), depth = 0)
        // 목록을 읽을 때는 번호를 몰라 외부의 bot으로 보였다.
        open(1, createdAt = Instant.now(), author = IssueAuthor("ade[bot]", "NONE"))
        open(2, createdAt = Instant.now(), author = IssueAuthor("ade[bot]", "NONE"))
        collectNewIssues.execute()
        assertEquals(listOf(1 to true), jdbcClient.sql("select issue_number, trusted from issue_triage").query { row, _ -> row.getInt(1) to row.getBoolean(2) }.list())
    }

    @Test
    @DisplayName("ADE가 라벨을 붙이고 차례를 기다리는 사이에 사람이 맡겨 이미 끝난 이슈는 다시 시작하지 않고 알린다. 사람이 라벨을 다시 붙이면 시작한다")
    fun skipsFinishedIssues() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        open(1, labels = setOf("tier:T1"))
        issueTracker.addLabels(project.ref, 1, setOf(IssueLabel.ADE))
        testProjects.insertTask(project, "NO_CHANGES")
        repeat(2) { pass() }
        assertEquals(1, tasks().size)
        assertEquals(1, comments.written.count { "다른 방법으로 맡긴 작업이 이미 끝나" in it }, comments.written.toString())

        relabel(1, at = NOW.plusSeconds(60))
        pass()
        assertEquals(2, tasks().size)
    }

    @Test
    @DisplayName("ADE가 붙인 라벨이라도 아직 끝나지 않은 일이 있으면 무엇이 남았는지 알린다. 이미 끝났다고 하지 않는다")
    fun tellsUnfinishedWork() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        val opened: String = testProjects.insertTask(project, "PR_OPENED", issue = 1)
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 7, 'OPEN', 0, now(6))").param(opened).update()
        jdbcClient.sql("update task set scope = '일부' where id = ?").param(testProjects.insertTask(project, "RUNNING", issue = 2)).update()
        testProjects.insertTask(project, "NO_CHANGES", issue = 3)
        goals.create(viewer, project, issueNumber = 3)
        (1..3).forEach {
            open(it, labels = setOf("tier:T1"))
            issueTracker.addLabels(project.ref, it, setOf(IssueLabel.ADE))
        }

        repeat(4) { pass() }

        assertEquals(3, tasks().size)
        listOf("열린 PR #7", "완료되지 않은 작업", "여러 이슈로 나누어 진행 중인 목표입니다").forEach { text -> assertEquals(1, comments.written.count { text in it }, comments.written.toString()) }
        assertEquals(0, comments.written.count { "이미 끝나" in it })
    }

    @Test
    @DisplayName("ADE가 라벨을 붙인 뒤에 등급이 바뀌었으면 시작하지 않고 알린다. '분류만'으로 바꿨으면 기다린다")
    fun rechecksOwnLabel() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        open(1, labels = setOf("tier:T1"))
        open(2, labels = setOf("tier:T4"))
        listOf(1, 2).forEach { issueTracker.addLabels(project.ref, it, setOf(IssueLabel.ADE)) }
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        pass()
        assertEquals(emptyList<String>(), comments.written.toList())

        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.AUTO)
        repeat(2) { pass() }
        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        repeat(2) { pass() }
        assertEquals(listOf(1), tasks().map { it.issueNumber })
        assertEquals(1, comments.written.count { "등급이 T1, T2가 아닌 것으로 바뀌어" in it })

        // 작성자가 쓰기 권한을 잃었다.
        open(3, author = IssueAuthor("reader", "COLLABORATOR"), labels = setOf("tier:T1"))
        issueTracker.addLabels(project.ref, 3, setOf(IssueLabel.ADE))
        repeat(2) { pass() }
        assertEquals(listOf(1), tasks().map { it.issueNumber })
        assertTrue("이슈를 등록한 분의 쓰기 권한이 없어져" in comments.written.last(), comments.written.last())
    }

    @Test
    @DisplayName("라벨을 떼거나 이슈를 닫거나 담당자를 지정하면 작업을 취소한다. 사람이 그 뒤에 다시 시도한 작업은 취소하지 않는다")
    fun cancels() {
        val changes: List<(Int) -> Unit> = listOf(
            { unlabel(it) },
            { issueTracker.open.remove(it) },
            { issueTracker.open.computeIfPresent(it) { _, issue -> OpenIssue(issue.number, issue.title, issue.author, issue.labels, listOf("octocat"), issue.createdAt) } },
        )
        changes.forEachIndexed { index, change ->
            open(index + 1)
            label(index + 1)
            pass()
            val task: Task = tasks().single { it.issueNumber == index + 1 }
            if (index == 1) jdbcClient.sql("update task set status = 'RUNNING' where id = ?").param(task.id.value).update()
            if (index == 2) jdbcClient.sql("update task set status = 'ASKED' where id = ?").param(task.id.value).update()
            change(index + 1)
            pass()
            assertEquals(if (index == 1) TaskStatus.RUNNING to true else TaskStatus.CANCELED to false, checkNotNull(taskRepository.find(task.id)).let { it.status to it.cancelRequested }, "$index")
        }

        val first: TaskId = tasks().single { it.issueNumber == 1 }.id
        retryTask.execute(first, viewer)
        repeat(2) { pass() }
        assertEquals(TaskStatus.QUEUED, taskRepository.find(first)?.status)
    }

    @Test
    @DisplayName("실패한 작업의 라벨을 뗀 뒤 곧바로 사람이 다시 시도해도 취소하지 않는다")
    fun releasesRetriedTask() {
        open(1)
        label(1)
        pass()
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '실패'").update()
        unlabel(1)
        retryTask.execute(tasks().single().id, viewer)
        repeat(2) { pass() }
        assertEquals(TaskStatus.QUEUED, tasks().single().status)
        assertTrue(latest(1).isReleased)
    }

    @Test
    @DisplayName("이슈 자동 처리를 끄거나 프로젝트를 멈춘 뒤에도 라벨을 떼면 취소한다. push하기 직전이라 취소하지 못했으면 다시 확인한다")
    fun cancelsWithoutFlow() {
        listOf(1, 2).forEach {
            open(it)
            label(it)
            pass()
            jdbcClient.sql("update task set status = 'RUNNING' where issue_number = ?").param(it).update()
        }
        jdbcClient.sql("update task set cancel_state = 'CLOSED' where issue_number = 2").update()
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.OFF)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        listOf(1, 2).forEach { unlabel(it) }
        pass()
        assertEquals(listOf(true, false), listOf(1, 2).map { number -> tasks().single { it.issueNumber == number }.cancelRequested })

        // push하기 전에 서버가 멈춰, 다시 켜면 처음부터 실행한다.
        recoverInterruptedTasks.execute()
        pass()
        assertEquals(TaskStatus.CANCELED, tasks().single { it.issueNumber == 2 }.status)
    }

    @Test
    @DisplayName("PR을 연 작업은 라벨을 떼도 그대로 둔다. 열린 이슈가 500개를 넘어도 라벨이 붙은 이슈를 찾는다")
    fun keepsOthers() {
        open(1)
        label(1)
        repeat(500) { open(100 + it, createdAt = OLD.plusSeconds(1)) }
        repeat(2) { pass() }
        assertEquals(TaskStatus.QUEUED, tasks().single().status)
        issueTracker.open.keys.removeIf { it >= 100 }

        jdbcClient.sql("update task set status = 'PR_OPENED'").update()
        unlabel(1)
        pass()
        assertEquals(TaskStatus.PR_OPENED, tasks().single().status)
    }

    @Test
    @DisplayName("GitHub에 연결하지 못하면 취소하지도 거절하지도 않는다. 다시 연결되면 이어서 한다")
    fun survivesOutage() {
        open(1)
        label(1)
        pass()
        open(2)
        label(2)
        unlabel(1)
        issueTracker.failure = GitHubUnavailableException("끊김")
        pass()
        issueTracker.failure = IllegalStateException("status=403")
        pass()
        assertEquals(TaskStatus.QUEUED, tasks().single().status)

        issueTracker.failure = null
        pass()
        assertEquals(listOf(1 to TaskStatus.CANCELED, 2 to TaskStatus.QUEUED), tasks().map { it.issueNumber to it.status }.sortedBy { it.first })
        assertEquals(2, comments.written.count { "ADE가 작업을 시작합니다" in it })
    }

    @Test
    @DisplayName("이슈 하나만 GitHub에서 읽지 못해도 다른 이슈의 작업은 시작하고 취소한다")
    fun isolatesIssues() {
        open(1, labels = setOf("bug"))
        open(2)
        listOf(1, 2).forEach { label(it) }
        issueTracker.brokenIssues += 1
        pass()
        assertEquals(listOf(2), tasks().map { it.issueNumber })

        issueTracker.brokenIssues.clear()
        jdbcClient.sql("update task set status = 'RUNNING'").update()
        pass()
        listOf(1, 2).forEach { unlabel(it) }
        issueTracker.brokenIssues += 1
        pass()
        assertEquals(mapOf(1 to false, 2 to true), tasks().associate { it.issueNumber to it.cancelRequested })
    }

    @Test
    @DisplayName("한 프로젝트를 처리하지 못해도 다른 프로젝트의 이슈를 시작한다")
    fun isolatesProjects() {
        val broken: Project = createProject(ProjectState.READY)
        chooseIssueFlow.execute(viewer, broken.id, IssueFlowMode.TRIAGE)
        issueTracker.broken += broken.repository.name
        open(1)
        label(1)
        pass()
        assertEquals(listOf(project.id), tasks().map { it.projectId })

        issueTracker.broken.clear()
        pass()
        assertEquals(setOf(project.id, broken.id), tasks().map { it.projectId }.toSet())

        // 취소도 따로 한다.
        issueTracker.broken += broken.repository.name
        unlabel(1)
        pass()
        assertEquals(mapOf(project.id to TaskStatus.CANCELED, broken.id to TaskStatus.QUEUED), tasks().associate { it.projectId to it.status })
    }

    @Test
    @DisplayName("열린 PR이 있으면 시작하지 않고 알린다. 방금 병합한 PR이면 GitHub에서 다시 읽고 시작한다")
    fun refusesOverlaps() {
        val task: String = testProjects.insertTask(project, "PR_OPENED")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 7, 'OPEN', 0, now(6))").param(task).update()
        open(1)
        label(1)
        repeat(2) { pass() }
        assertEquals(1, tasks().size)
        val refusal: String = comments.written.single()
        assertTrue("열린 PR #7. PR을 병합하거나 닫아 주세요. 그 뒤에 `ade` 라벨을 뗐다가 다시 붙여 주세요." in refusal, refusal)

        val merged = PullRequestSnapshot(PullRequestState.MERGED, FakePullRequests.HEAD, OLD, endedAt = NOW, updatedAt = NOW)
        pullRequests.read = { merged }
        relabel(1, NOW.plusSeconds(10))
        pass()
        assertEquals(2, tasks().size)
    }

    @Test
    @DisplayName("진행 중인 목표에서 나눈 이슈는 시작하지 않는다. 목표가 끝났으면 시작한다")
    fun leavesGoalIssues() {
        val active: Goal = goals.create(viewer, project)
        val ended: Goal = goals.create(viewer, project, GoalStatus.STOPPED, issueNumber = 200)
        goals.addIssue(active, issueNumber = 1)
        goals.addIssue(ended, issueNumber = 2)
        listOf(1, 2, 100).forEach {
            open(it)
            label(it)
        }

        repeat(2) { pass() }
        jdbcClient.sql("update task set status = 'NO_CHANGES'").update()
        repeat(2) { pass() }

        assertEquals(listOf(2), tasks().map { it.issueNumber })
        assertEquals(1, comments.written.count { "진행 중인 목표에서 나눈 이슈입니다" in it })
        assertEquals(1, comments.written.count { "여러 이슈로 나누어 진행 중인 목표입니다" in it })
    }

    @Test
    @DisplayName("작업할 에이전트가 없으면 이유를 알린다")
    fun refusesWithoutAgent() {
        listOf("agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
        open(1)
        label(1)
        pass()
        assertTrue("에이전트가 ADE에 등록되어 있지 않습니다" in comments.written.single())
    }

    @Test
    @DisplayName("백업에서 되살린 뒤 다시 켜도, 그 전에 붙인 라벨로는 시작하지 않는다")
    fun ignoresOldLabelsAfterRestoring() {
        open(1)
        label(1, at = NOW.minus(Duration.ofMinutes(5)))
        jdbcClient.sql("insert into restoration (restored_at) values (utc_timestamp(6))").update()
        recoverInterruptedTasks.execute()
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)

        pass()
        assertEquals(emptyList<Task>(), tasks())
        assertEquals(emptyList<String>(), comments.written.toList())

        relabel(1, NOW)
        pass()
        assertEquals(1, tasks().size)
    }

    private fun open(number: Int, author: IssueAuthor = IssueAuthor(WRITER, "OWNER"), labels: Set<String> = emptySet(), assignees: List<String> = emptyList(), createdAt: Instant = OLD) =
        issueTracker.add(OpenIssue(number, "이슈 $number", author, labels, assignees, createdAt))

    // ADE가 GitHub에 등록해 번호까지 저장한 이슈.
    private fun file(number: Int, source: IssueSource, depth: Int) {
        val issue: FiledIssue = FiledIssue.of(project.id, IssueDraft("등록한 이슈 $number", "본문"), source, depth, NOW)
        filedIssueRepository.append(issue)
        filedIssueRepository.update(issue.filedAs(number, NOW))
        open(number, createdAt = Instant.now(), author = IssueAuthor("ade[bot]", "NONE", isServer = true))
    }

    private fun label(number: Int, by: String = WRITER, at: Instant = NOW) = issueTracker.label(number, IssueLabel.ADE, by, at)

    private fun unlabel(number: Int) = issueTracker.removeLabel(project.ref, number, IssueLabel.ADE)

    private fun relabel(number: Int, at: Instant) {
        unlabel(number)
        label(number, at = at)
    }

    private fun pass() {
        startAssignedIssues.execute()
        sendReplies.execute()
    }

    // 1분마다 하는 일을 모두 한 번씩 한다.
    private fun wholePass() {
        collectNewIssues.execute()
        triageNextIssue.execute()
        pass()
    }

    private fun latest(number: Int): IssueAssignment = issueAssignmentRepository.findLatest(project.id, listOf(number)).getValue(number)

    private fun tasks(): List<Task> = TaskStatus.entries.flatMap { taskRepository.find(it) }

    companion object {
        private const val WRITER = "octo"
        private val OUTSIDER = IssueAuthor("stranger", "NONE")

        // GitHub의 시각은 초 단위다.
        private val NOW: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        private val OLD: Instant = NOW.minus(Duration.ofDays(3))
    }
}
