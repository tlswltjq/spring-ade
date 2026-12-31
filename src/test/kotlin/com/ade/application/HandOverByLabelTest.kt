package com.ade.application

import com.ade.FakeIssueClassifier
import com.ade.FakeIssueReader
import com.ade.ProjectAppTest
import com.ade.TestGoals
import com.ade.domain.Goal
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquiryStatus
import com.ade.domain.InquirySubject
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueHandover
import com.ade.domain.IssueLabel
import com.ade.domain.LabelChange
import com.ade.domain.MergeGrade
import com.ade.domain.OpenIssue
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Remark
import com.ade.domain.RepositoryRef
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.storage.InquiryRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionTemplate

// 댓글 없이 needs-human 라벨만 떼어 담당자에게 넘길 때, `ade` 라벨이나 화면의 답변이나 다른 질문과 겹치는 경우.
@Import(TestGoals::class)
class HandOverByLabelTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val collectNewIssues: CollectNewIssues,
    @param:Autowired private val triageNextIssue: TriageNextIssue,
    @param:Autowired private val startAssignedIssues: StartAssignedIssues,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val chooseIssueFlow: ChooseIssueFlow,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val classifier: FakeIssueClassifier,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val inquiryRepository: InquiryRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val issueHandover: IssueHandover,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val goals: TestGoals,
) : ProjectAppTest() {
    private lateinit var project: Project
    private var written = 0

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
        listOf("needs_human_label", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "reply", "restored_task", "restoration", "auto_merge", "project_auto_merge", "pull_request", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
        classifier.reset()
        issueReader.issue = null
    }

    @Test
    @DisplayName("질문을 본 뒤 `ade` 라벨을 붙이고 댓글 없이 needs-human 라벨도 뗐으면, 담당자로 지정하지 않고 작업을 시작한다")
    fun adeLabelWithSilentRemoval() {
        hold(1)
        // 질문을 확인하고 답변 없이 바로 맡긴다. needs-human은 정리 삼아 같이 뗐다.
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(2))
        age(1, remove = true)
        repeat(4) { pass() }

        val state = "담당자=${issueTracker.open.getValue(1).assignees}, 작업=${taskRepository.findAll(project.ref, 1).map { it.status }}, 질문=${questionsOf(1).map { it.status }}, 댓글=${comments.written.drop(1)}"
        assertEquals(1, taskRepository.findAll(project.ref, 1).size, state)
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees, state)
        assertEquals(listOf(InquiryStatus.WITHDRAWN), questionsOf(1).map { it.status }, state)
        assertEquals(0, issueTracker.calls.count { it.startsWith("assign ") }, state)
        // 질문을 취소했다는 것은 한 번만 알린다.
        assertEquals(1, comments.written.count { "`ade` 라벨이 있어 담당자로 지정하지 않았습니다" in it }, state)
        assertEquals(0, comments.written.count { "답변하지 않으셔도 됩니다" in it }, state)
        assertEquals(0, count("needs_human_label"), state)
        assertTrue("needs-human" !in labelsOf(1), state)
    }

    @Test
    @DisplayName("쓰기 권한이 없는 사람이 붙인 `ade` 라벨은 ADE에 맡긴 것이 아니다. 라벨을 뗀 사람을 담당자로 지정한다")
    fun adeLabelByOutsider() {
        hold(1)
        issueTracker.label(1, IssueLabel.ADE, "stranger", Instant.now().plusSeconds(2))
        age(1, remove = true)
        repeat(4) { pass() }

        val state = "담당자=${issueTracker.open.getValue(1).assignees}, 작업=${taskRepository.findAll(project.ref, 1).map { it.status }}, 댓글=${comments.written.drop(1)}"
        assertEquals(listOf(WRITER), issueTracker.open.getValue(1).assignees, state)
        assertEquals(0, taskRepository.findAll(project.ref, 1).size, state)
        assertEquals(listOf(InquiryStatus.WITHDRAWN), questionsOf(1).map { it.status }, state)
    }

    @Test
    @DisplayName("`ade` 라벨을 붙이고 1분 뒤에 needs-human을 떼어도 결과가 같다")
    fun adeLabelThenRemovalAMinuteLater() {
        hold(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(2))
        pass()
        if (issueTracker.open.getValue(1).has(IssueLabel.NEEDS_HUMAN)) age(1, remove = true)
        repeat(4) { pass() }

        val state = "담당자=${issueTracker.open.getValue(1).assignees}, 작업=${taskRepository.findAll(project.ref, 1).map { it.status }}, 질문=${questionsOf(1).map { it.status }}"
        assertEquals(1, taskRepository.findAll(project.ref, 1).size, state)
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees, state)
    }

    @Test
    @DisplayName("라벨만 뗀 뒤 넘기기 직전에 ADE 화면에서 답했으면, 담당자로 지정하지 않고 답한 작업을 이어서 한다")
    fun screenAnswerRacesWithHandover() {
        val task: Task = startByAdeLabel(1)
        jdbcClient.sql("update task set status = 'ASKED' where id = ?").param(task.id.value).update()
        val question: Inquiry = ask(InquirySubject.OfTask(task.id), 1, recommended = 1)
        pass()
        assertTrue("댓글 없이 라벨만 떼면 라벨을 뗀 분을 담당자로 지정하고" in comments.written.last(), comments.written.last())
        age(1, remove = true)
        // NeedsHumanKeeper가 열린 질문을 읽은 뒤 GitHub의 댓글과 권한을 읽는 사이에, 사람이 ADE 화면에서 답했다.
        val read: Inquiry = checkNotNull(inquiryRepository.find(question.id))
        answerInquiry.execute(question.id, InquiryChoice.Option(2), viewer)
        assertEquals(TaskStatus.QUEUED, taskRepository.find(task.id)?.status)
        // 읽어 둔 질문으로 넘긴다(LabelAnswerer.settleUnanswered -> IssueHandover.handOver).
        issueHandover.handOver(project.ref, 1, listOf(read), WRITER)
        repeat(2) { pass() }

        val state = "담당자=${issueTracker.open.getValue(1).assignees}, 작업=${taskRepository.find(task.id)?.status}, 질문=${inquiryRepository.find(question.id)?.status}, 댓글=${comments.written.takeLast(2)}"
        assertEquals(InquiryStatus.ANSWERED, inquiryRepository.find(question.id)?.status, state)
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees, state)
        assertTrue(taskRepository.find(task.id)?.status != TaskStatus.CANCELED, state)
    }

    @Test
    @DisplayName("한 이슈에 담당자에게 넘기는 질문이 있으면, 추천대로 진행한다고 알린 질문도 함께 넘긴다. 사람과 ADE가 한 이슈를 나눠 맡지 않는다")
    fun handsOverPromisedRecommendationTogether() {
        open(1)
        // `/ade 별도 작업`으로 같은 이슈에 따로 맡긴 작업(등급을 모른다)과, `ade` 라벨로 맡긴 T1 작업이 함께 묻고 있다.
        val other = TaskId(testProjects.insertTask(project, "ASKED"))
        jdbcClient.sql("update task set scope = 'docs' where id = ?").param(other.value).update()
        val small = TaskId(testProjects.insertTask(project, "ASKED"))
        val minor: Inquiry = ask(InquirySubject.OfTask(small), 1, recommended = 1, grade = MergeGrade.T1)
        val handed: Inquiry = ask(InquirySubject.OfTask(other), 1, recommended = 1)
        pass()
        assertTrue(comments.written.any { "${minor.id.label}. 답변이 필요합니다" in it && "댓글 없이 라벨만 떼면 추천한 1번으로 진행합니다." in it }, comments.written.toString())
        assertTrue(comments.written.any { "${handed.id.label}. 답변이 필요합니다" in it && "담당자로 지정하고" in it }, comments.written.toString())

        age(1, remove = true)
        repeat(2) { pass() }

        val state = "T1 작업=${taskRepository.find(small)?.status}, T1 질문=${inquiryRepository.find(minor.id)?.status}, 다른 작업=${taskRepository.find(other)?.status}, 담당자=${issueTracker.open.getValue(1).assignees}, 댓글=${comments.written.drop(2)}"
        assertEquals(listOf(WRITER), issueTracker.open.getValue(1).assignees, state)
        assertEquals(listOf(InquiryStatus.WITHDRAWN, InquiryStatus.WITHDRAWN), listOf(minor, handed).map { inquiryRepository.find(it.id)?.status }, state)
        assertEquals(listOf(TaskStatus.CANCELED, TaskStatus.CANCELED), listOf(small, other).map { taskRepository.find(it)?.status }, state)
        // 넘겼다는 댓글 하나에 취소한 질문을 모두 적는다.
        assertEquals(1, comments.written.count { "담당자로 지정했습니다" in it && minor.id.label in it && handed.id.label in it }, state)
    }

    @Test
    @DisplayName("질문보다 먼저 붙인 `ade` 라벨은 질문을 보고 맡긴 것이 아니다. 담당자에게 넘기고, 되풀이해도 다시 지정하거나 분류하지 않으며, 담당자를 해제해도 시작하지 않는다")
    fun doesNotRepeatAfterHandover() {
        turnOnAt(Instant.now().minus(Duration.ofHours(1)))
        // 방금 등록해 분류를 기다리는 이슈에 미리 `ade` 라벨을 붙였다. 질문은 그 뒤에 달린다(아래에서 질문 댓글을 5분 전으로 옮긴다).
        open(1, createdAt = Instant.now().minus(Duration.ofMinutes(8)))
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minus(Duration.ofMinutes(7)))
        ask(1)
        classifier.reset()
        age(1, remove = true, minutes = 5)
        repeat(6) { pass() }

        assertEquals(listOf(WRITER), issueTracker.open.getValue(1).assignees)
        assertEquals(1, issueTracker.calls.count { it.startsWith("assign ") }, issueTracker.calls.filter { it.startsWith("assign ") }.toString())
        assertEquals(1, comments.written.count { "담당자로 지정했습니다" in it }, comments.written.toString())
        assertEquals(2, comments.written.size, comments.written.toString())
        assertEquals(0, classifier.jobs.size)
        assertEquals(0, taskRepository.findAll(project.ref, 1).size)
        assertEquals(0, count("needs_human_label"))
        assertEquals(setOf("ade"), labelsOf(1))

        // 담당자만 해제했다. 질문보다 먼저 붙인 `ade` 라벨은 그대로다.
        unassign(1)
        repeat(5) { pass() }

        assertEquals(0, taskRepository.findAll(project.ref, 1).size, comments.written.toString())
        assertEquals(0, classifier.jobs.size)
        assertTrue(comments.written.size <= 3, comments.written.toString())
        assertEquals(emptySet<String>(), labelsOf(1) - "ade")
    }

    @Test
    @DisplayName("목표의 질문과 작업의 질문이 한 이슈에 있을 때 운영자가 라벨만 떼면, 작업의 질문만 넘기고 목표의 질문은 다시 묻는다. 되풀이해도 댓글이 늘지 않는다")
    fun handsOverTaskNextToGoalQuestion() {
        open(100)
        issueTracker.writers += "owner"
        val goal: Goal = goals.create(viewer, project)
        val ofGoal: Inquiry = ask(InquirySubject.Goal(goal.id.value), 100, recommended = 1)
        val task = TaskId(testProjects.insertTask(project, "ASKED", issue = 100))
        val ofTask: Inquiry = ask(InquirySubject.OfTask(task), 100, recommended = 1)
        pass()
        issueTracker.unlabel(100, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR)
        age(100)
        repeat(4) { pass() }

        val state = "목표 질문=${inquiryRepository.find(ofGoal.id)?.status}, 작업 질문=${inquiryRepository.find(ofTask.id)?.status}, 작업=${taskRepository.find(task)?.status}, 담당자=${issueTracker.open.getValue(100).assignees}, 댓글=${comments.written.drop(2)}"
        assertEquals(InquiryStatus.OPEN, inquiryRepository.find(ofGoal.id)?.status, state)
        assertEquals(InquiryStatus.WITHDRAWN, inquiryRepository.find(ofTask.id)?.status, state)
        assertEquals(TaskStatus.CANCELED, taskRepository.find(task)?.status, state)
        assertEquals(listOf("owner"), issueTracker.open.getValue(100).assignees, state)
        assertEquals(setOf("needs-human"), labelsOf(100), state)
        assertEquals(1, comments.written.count { "담당자로 지정했습니다" in it }, state)
        assertEquals(1, comments.written.count { "목표의 질문(${ofGoal.id.label})에는 답변이 필요합니다." in it }, state)
        assertEquals(1, issueTracker.calls.count { it.startsWith("assign ") }, state)
    }

    @Test
    @DisplayName("라벨부터 떼고 2분 안에 댓글로 답하면 넘기지 않고 그 답을 받는다")
    fun answersWithinGrace() {
        hold(1)
        classifier.reset()
        unlabel(1)
        pass()
        say(1, "2")
        age(1)
        repeat(2) { pass() }

        assertEquals(2, questionsOf(1).first().answer?.option)
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees)
    }

    @Test
    @DisplayName("`ade` 라벨로 맡긴 작업의 질문을 넘기면 작업을 취소하고 라벨에서 풀며, 되풀이해도 같은 라벨로 다시 시작하지 않는다")
    fun handsOverAssignedTask() {
        val task: Task = startByAdeLabel(1)
        jdbcClient.sql("update task set status = 'ASKED' where id = ?").param(task.id.value).update()
        // 등급 라벨이 없을 때 붙인 `ade`라 등급을 모른다. 넘긴다.
        jdbcClient.sql("update issue_assignment set grade = null where task_id = ?").param(task.id.value).update()
        val question: Inquiry = ask(InquirySubject.OfTask(task.id), 1, recommended = 1)
        pass()
        age(1, remove = true)
        repeat(6) { pass() }

        assertEquals(TaskStatus.CANCELED, taskRepository.find(task.id)?.status)
        assertEquals(InquiryStatus.WITHDRAWN, inquiryRepository.find(question.id)?.status)
        assertEquals(1, jdbcClient.sql("select count(*) from issue_assignment where task_id = ? and released_at is not null").param(task.id.value).query(Int::class.java).single())
        assertEquals(1, taskRepository.findAll(project.ref, 1).size)
        assertEquals(1, issueTracker.calls.count { it.startsWith("assign ") })
        assertEquals(1, comments.written.count { "담당자로 지정했습니다" in it }, comments.written.toString())
        assertEquals(0, comments.written.count { "답변하지 않으셔도 됩니다" in it }, comments.written.toString())
        assertEquals(0, count("needs_human_label"))

        // 담당자를 해제해도, 같은 라벨로는 다시 시작하지 않는다.
        unassign(1)
        val before: Int = comments.written.size
        repeat(4) { pass() }
        assertEquals(1, taskRepository.findAll(project.ref, 1).size)
        assertEquals(TaskStatus.CANCELED, taskRepository.find(task.id)?.status)
        assertEquals(before, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("담당자로 지정만 하고 서버가 멈췄다 켜져도, 질문과 작업과 라벨 기록이 어긋난 채 남지 않는다")
    fun survivesStopAfterAssign() {
        val task: Task = startByAdeLabel(1)
        jdbcClient.sql("update task set status = 'ASKED' where id = ?").param(task.id.value).update()
        jdbcClient.sql("update issue_assignment set grade = null where task_id = ?").param(task.id.value).update()
        val question: Inquiry = ask(InquirySubject.OfTask(task.id), 1, recommended = 1)
        pass()
        age(1, remove = true)
        // IssueHandover.handOver가 GitHub에 담당자를 지정한 직후에 서버가 멈췄다.
        issueTracker.assign(project.ref, 1, WRITER)
        repeat(4) { pass() }

        val state = "작업=${taskRepository.find(task.id)?.status}, 질문=${inquiryRepository.find(question.id)?.status}, 라벨=${labelsOf(1)}, 댓글=${comments.written.drop(2)}"
        assertEquals(TaskStatus.CANCELED, taskRepository.find(task.id)?.status, state)
        assertEquals(InquiryStatus.WITHDRAWN, inquiryRepository.find(question.id)?.status, state)
        assertEquals(0, count("needs_human_label"), state)
        assertTrue("needs-human" !in labelsOf(1), state)
        assertEquals(1, jdbcClient.sql("select count(*) from issue_assignment where task_id = ? and released_at is not null").param(task.id.value).query(Int::class.java).single(), state)
        assertEquals(1, taskRepository.findAll(project.ref, 1).size, state)
    }

    @Test
    @DisplayName("담당자를 지정한 뒤 DB에 적기 전에 프로젝트를 멈췄으면 아무것도 취소하지 않고, 다시 시작하면 마저 넘긴다")
    fun waitsWhilePaused() {
        open(1)
        val task = TaskId(testProjects.insertTask(project, "ASKED"))
        val question: Inquiry = ask(InquirySubject.OfTask(task), 1, recommended = 1)
        pass()
        age(1, remove = true)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        val result: Result<Boolean> = runCatching { issueHandover.handOver(project.ref, 1, listOf(checkNotNull(inquiryRepository.find(question.id))), WRITER) }
        repeat(2) { pass() }
        assertEquals(listOf(TaskStatus.ASKED, InquiryStatus.OPEN), listOf(taskRepository.find(task)?.status, inquiryRepository.find(question.id)?.status), result.toString())

        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()
        repeat(2) { pass() }
        assertEquals(listOf(TaskStatus.CANCELED, InquiryStatus.WITHDRAWN), listOf(taskRepository.find(task)?.status, inquiryRepository.find(question.id)?.status))
        assertEquals(1, comments.written.count { "담당자로 지정했습니다" in it }, comments.written.toString())
        assertEquals(0, count("needs_human_label"))
    }

    // `ade` 라벨로 작업을 시작한다. 분류 결과는 작업 필요(T1)다.
    private fun startByAdeLabel(number: Int): Task {
        open(number)
        issueTracker.label(number, IssueLabel.ADE, WRITER, Instant.now())
        repeat(2) { pass() }
        return taskRepository.findAll(project.ref, number).single()
    }

    private fun hold(number: Int, answer: String = NEEDS_INFO) {
        open(number)
        ask(number, answer)
    }

    // 분류하다가 묻고 라벨까지 붙인다.
    private fun ask(number: Int, answer: String = NEEDS_INFO) {
        classifier.answer(answer)
        pass()
        assertTrue(issueTracker.open.getValue(number).has(IssueLabel.NEEDS_HUMAN))
    }

    private fun ask(subject: InquirySubject, number: Int, recommended: Int?, grade: MergeGrade? = null): Inquiry {
        val content: InquiryContent = InquiryContent.of("무엇으로 할까요?", "배경", listOf("이것", "저것"), recommended)
        return checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(subject, project.ref, number, content, grade = grade)) })
    }

    private fun open(number: Int, labels: Set<String> = emptySet(), createdAt: Instant = Instant.now()) =
        issueTracker.add(OpenIssue(number, "이슈 $number", IssueAuthor("octo", "OWNER"), labels, assignees = emptyList(), createdAt))

    // GitHub에서 담당자를 모두 해제한다.
    private fun unassign(number: Int) {
        issueTracker.open[number] = with(issueTracker.open.getValue(number)) { OpenIssue(number, title, author, labels, assignees = emptyList(), createdAt, appId, updatedAt = updatedAt.plusSeconds(1)) }
    }

    private fun turnOnAt(since: Instant) {
        jdbcClient.sql("update project_issue_flow set since = ?").param(Timestamp.valueOf(LocalDateTime.ofInstant(since, ZoneOffset.UTC))).update()
    }

    private fun say(number: Int, text: String, by: IssueAuthor = IssueAuthor(WRITER, "COLLABORATOR"), at: Instant = Instant.now()) {
        written++
        comments.posted += PostedComment(number, isPullRequest = number in issueTracker.pullRequests, Remark("https://github.test/issues/$number#issuecomment-$written", by, text, at), at)
    }

    private fun unlabel(number: Int, by: String = WRITER) = issueTracker.unlabel(number, IssueLabel.NEEDS_HUMAN, by)

    // 라벨을 뗀 지 2분이 지났다. 물은 것은 그보다 앞이다.
    private fun age(number: Int, remove: Boolean = false, minutes: Int = 10) {
        if (remove) unlabel(number)
        jdbcClient.sql("update reply set sent_at = sent_at - interval $minutes minute").update()
        val change: LabelChange = issueTracker.changes.getValue(number to IssueLabel.NEEDS_HUMAN)
        issueTracker.changes[number to IssueLabel.NEEDS_HUMAN] = with(change) { LabelChange(isAttached, login, userId, isServer, isBot, Instant.now().minusSeconds(150)) }
    }

    // 1분마다 하는 일을 한 번씩 한다.
    private fun pass() {
        collectNewIssues.execute()
        startAssignedIssues.execute()
        triageNextIssue.execute()
        sendReplies.execute()
        keepNeedsHumanLabels.execute()
        sendReplies.execute()
    }

    private fun labelsOf(number: Int): Set<String> = issueTracker.open.getValue(number).labels

    private fun questionsOf(number: Int): List<Inquiry> = inquiryRepository.findAll(RepositoryRef(project.repository.name, project.id), number)

    private fun count(table: String): Int = jdbcClient.sql("select count(*) from $table").query(Int::class.java).single()

    companion object {
        private const val WRITER = "octocat"
        private const val OPERATOR = 1L
        private const val NEEDS_INFO = """{"kind": "BUG", "grade": "T2", "decision": "NEEDS_INFO", "options": ["1. 로그인 화면으로 보고 진행합니다.", "모든 화면을 고칩니다."], "reason": "어느 화면인지 알 수 없습니다."}"""
    }
}
