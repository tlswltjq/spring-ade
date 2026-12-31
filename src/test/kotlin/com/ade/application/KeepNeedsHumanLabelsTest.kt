package com.ade.application

import com.ade.FakeIssueClassifier
import com.ade.FakeIssueReader
import com.ade.ProjectAppTest
import com.ade.TestGoals
import com.ade.domain.AgentResult
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Goal
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquiryStatus
import com.ade.domain.InquirySubject
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueLabel
import com.ade.domain.IssueTriage
import com.ade.domain.LabelChange
import com.ade.domain.MergeGrade
import com.ade.domain.OpenIssue
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Remark
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.domain.TriageJob
import com.ade.domain.TriageResult
import com.ade.domain.TriageStatus
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionTemplate

@Import(TestGoals::class)
class KeepNeedsHumanLabelsTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val collectNewIssues: CollectNewIssues,
    @param:Autowired private val triageNextIssue: TriageNextIssue,
    @param:Autowired private val startAssignedIssues: StartAssignedIssues,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val chooseIssueFlow: ChooseIssueFlow,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val classifier: FakeIssueClassifier,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val inquiryRepository: InquiryRepository,
    @param:Autowired private val issueTriageRepository: IssueTriageRepository,
    @param:Autowired private val taskRepository: TaskRepository,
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
    @DisplayName("정보가 부족한 이슈에는 추천과 답변하는 방법을 댓글로 남기고 needs-human만 붙인다. 댓글로 답하고 라벨을 떼면 답을 넣어 다시 분류하고 종류와 등급을 붙인다")
    fun answersTriage() {
        hold(1)

        val asked: String = comments.written.single()
        assertTrue(listOf("부족한 내용을 알려 주세요.", "판단 이유: 어느 화면인지 알 수 없습니다.", "1. 로그인 화면으로 보고 진행합니다. (추천)", "2. 모든 화면을 고칩니다.", "`needs-human` 라벨을 떼 주세요", "댓글 없이 라벨만 떼면 라벨을 뗀 분을 담당자로 지정하고", "분류 결과: 정보 부족").all { it in asked }, asked)
        assertFalse("/ade" in asked || "이슈 본문에 추가" in asked, asked)
        // 외부인의 이슈를 승인한 글로 작업할 때, 모델이 이슈를 읽고 쓴 질문은 빼고 담당자의 답은 넣는다(HttpIssueReader).
        assertTrue(TriageResult.isReportedIn(asked))
        assertEquals(setOf("needs-human"), labelsOf(1))
        assertEquals(TriageStatus.DONE, triageOf(1).status)

        say(1, "2")
        say(1, "모바일은 빼 주세요")
        classifier.reset()
        unlabel(1)
        pass()

        val answered: Inquiry = questionsOf(1).single()
        assertEquals(listOf(InquiryStatus.ANSWERED, 2, WRITER), listOf(answered.status, answered.answer?.option, answered.answer?.by))
        assertFalse(TriageResult.isReportedIn(comments.written[1]))
        assertTrue(comments.written[1].let { "답변을 반영해 이슈를 다시 분류합니다." in it && "모든 화면을 고칩니다." in it && "모바일은 빼 주세요" in it }, comments.written[1])
        pass()

        val prompt: String = classifier.jobs.single().prompt
        assertTrue(listOf("# 담당자가 정한 것", "모든 화면을 고칩니다.", "모바일은 빼 주세요").all { it in prompt }, prompt)
        assertEquals(setOf("bug", "tier:T1"), labelsOf(1))
        assertTrue("### 분류 결과: 작업 필요" in comments.written[2], comments.written[2])
        repeat(2) { pass() }
        assertEquals(3, comments.written.size)
        assertEquals(1, classifier.jobs.size)
    }

    @Test
    @DisplayName("작은 수정(T1)으로 분류한 이슈는 답변 댓글 없이 라벨만 떼면 2분을 기다렸다가 추천한 선택지로 진행한다")
    fun followsRecommendation() {
        hold(1, SMALL)
        assertTrue("댓글 없이 라벨만 떼면 추천한 1번으로 진행합니다." in comments.written.single(), comments.written.single())
        unlabel(1)
        pass()
        assertTrue(questionsOf(1).single().isOpen)
        assertEquals(emptySet<String>(), labelsOf(1))

        age(1)
        pass()

        assertEquals(1, questionsOf(1).single().answer?.option)
        assertTrue("`$WRITER`님이 댓글 없이 `needs-human` 라벨을 떼어, ${questionsOf(1).single().id.label}의 추천 선택지를 답변으로 처리했습니다." in comments.written[1], comments.written[1])
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees)
    }

    @Test
    @DisplayName("T1이 아닌 이슈는 답변 댓글 없이 라벨만 떼면 2분을 기다렸다가 라벨을 뗀 사람을 담당자로 지정하고 질문을 취소한다. 추천대로 진행하거나 다시 분류하지 않는다")
    fun handsOver() {
        hold(1)
        classifier.reset()
        unlabel(1)
        pass()
        assertTrue(questionsOf(1).single().isOpen)
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees)

        age(1)
        repeat(3) { pass() }

        val question: Inquiry = questionsOf(1).single()
        assertEquals(listOf(InquiryStatus.WITHDRAWN, null), listOf(question.status, question.answer))
        assertEquals(listOf(WRITER), issueTracker.open.getValue(1).assignees)
        assertEquals(emptySet<String>(), labelsOf(1))
        assertEquals(2, comments.written.size)
        assertTrue(
            listOf("`$WRITER`님이 댓글 없이 `needs-human` 라벨을 떼어 `$WRITER`님을 담당자로 지정했습니다.", "질문(${question.id.label})을 취소하고", "담당자를 해제한 뒤 이슈에 `ade` 라벨을 다시 붙여 주세요.").all { it in comments.written[1] },
            comments.written[1],
        )
        assertEquals(TriageStatus.DONE, triageOf(1).status)
        assertEquals(0, classifier.jobs.size)
        assertEquals(0, count("needs_human_label"))
    }

    @Test
    @DisplayName("담당자로 지정하지 못하면 아무것도 취소하지 않고, 이유를 남기고 라벨을 다시 붙인다")
    fun keepsQuestionWhenNotAssigned() {
        hold(1)
        issueTracker.unassignable += WRITER
        age(1, remove = true)
        pass()

        assertTrue(questionsOf(1).single().isOpen)
        assertTrue("`$WRITER` 계정을 담당자로 지정하지 못했습니다. 댓글로 답변을 작성한 뒤 라벨을 떼 주세요." in comments.written.last(), comments.written.last())
        assertEquals(setOf("needs-human"), labelsOf(1))
    }

    @Test
    @DisplayName("묻기 전의 댓글, 서버와 외부인의 댓글, 쓰기 권한이 없는 협업자의 댓글은 답이 아니다")
    fun ignoresOtherComments() {
        open(1)
        say(1, "묻기 전에 쓴 말", at = Instant.now().minus(Duration.ofHours(1)))
        ask(1, SMALL)
        say(1, "외부인의 말", by = IssueAuthor("stranger", "NONE"))
        say(1, "읽기만 하는 협업자의 말", by = IssueAuthor("reader", "COLLABORATOR"))
        say(1, "<!-- ade:cmt_00000000000000000000000000000000 -->\n서버의 말")
        age(1, remove = true)
        pass()

        assertEquals("로그인 화면으로 보고 진행합니다.\n덧붙인 말: 질문한 뒤 이슈에 추가한 내용이 있으면 그 내용을 우선합니다.", questionsOf(1).single().answer?.text)
    }

    @Test
    @DisplayName("쓰기 권한이 없는 사람이나 bot이 라벨을 떼면 답으로 받지 않고, 이유를 남기고 다시 붙인다. 같은 일이 되풀이되면 세 번까지만 다시 붙인다")
    fun refusesStrangers() {
        hold(1)
        say(1, "2")
        unlabel(1, by = "triager")
        pass()
        assertTrue(comments.written.last().let { "`triager` 계정은" in it && "쓰기 권한이 필요합니다." in it && "라벨을 다시 붙였습니다." in it }, comments.written.last())
        assertEquals(setOf("needs-human"), labelsOf(1))

        repeat(4) {
            issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, "stale[bot]", isBot = true, at = Instant.now().plusSeconds(it + 1L))
            pass()
        }

        assertEquals(emptySet<String>(), labelsOf(1))
        assertEquals(5, comments.written.size)
        assertTrue("더는 다시 붙이지 않습니다. ADE 화면에서 답변해 주세요." in comments.written.last(), comments.written.last())
        assertTrue(questionsOf(1).single().isOpen)
        // 화면에서는 답할 수 있다.
        classifier.reset()
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        pass()
        assertEquals(setOf("bug", "tier:T1"), labelsOf(1))
    }

    @Test
    @DisplayName("없는 선택지를 고르면 이유를 남기고 라벨을 다시 붙인다. 다시 답하면 그 답을 받는다")
    fun asksAgainForUnusable() {
        hold(1)
        say(1, "5")
        unlabel(1)
        pass()
        assertTrue("선택지는 1번부터 2번까지입니다." in comments.written.last(), comments.written.last())
        assertEquals(setOf("needs-human"), labelsOf(1))

        say(1, "1")
        unlabel(1)
        pass()
        assertEquals(1, questionsOf(1).single().answer?.option)
    }

    @Test
    @DisplayName("화면에서 답하면 라벨을 뗀다")
    fun removesLabelAfterScreen() {
        hold(1)
        classifier.behavior = { throw InterruptedException() }

        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Text("이렇게 합니다"), viewer)
        keepNeedsHumanLabels.execute()

        assertEquals(emptySet<String>(), labelsOf(1))
        assertEquals(0, count("needs_human_label"))
    }

    @Test
    @DisplayName("한 이슈가 답을 기다려도 다른 이슈는 계속 분류하고 작업을 시작한다")
    fun continuesOthers() {
        hold(1)
        classifier.reset()
        open(2)
        issueTracker.label(2, IssueLabel.ADE, WRITER, Instant.now())
        pass()

        assertEquals(setOf("ade", "bug", "tier:T1"), labelsOf(2))
        pass()
        assertEquals(TaskStatus.QUEUED, taskRepository.findAll(project.ref, 2).single().status)
        assertTrue(questionsOf(1).single().isOpen)
    }

    @Test
    @DisplayName("`ade` 라벨로 맡긴 이슈를 분류하다가 물었으면 답을 받을 때까지 시작하지 않는다. 질문을 보고 `ade` 라벨을 붙이면 바로 시작하고 질문은 거둔다")
    fun waitsBeforeStarting() {
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now())
        ask(1)
        repeat(2) { pass() }
        assertEquals(0, taskRepository.findAll(project.ref, 1).size)

        issueTracker.unlabel(1, IssueLabel.ADE, WRITER)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(5))
        repeat(2) { pass() }

        assertEquals(1, taskRepository.findAll(project.ref, 1).size)
        assertEquals(InquiryStatus.WITHDRAWN, questionsOf(1).single().status)
        assertEquals(setOf("ade"), labelsOf(1))
    }

    @Test
    @DisplayName("`ade` 라벨로 맡긴 이슈는 답을 받아 다시 분류한 뒤에 시작한다")
    fun startsAfterAnswer() {
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now())
        ask(1)
        classifier.reset()
        say(1, "1")
        unlabel(1)
        keepNeedsHumanLabels.execute()
        startAssignedIssues.execute()
        assertEquals(0, taskRepository.findAll(project.ref, 1).size)

        repeat(2) { pass() }

        assertEquals(1, taskRepository.findAll(project.ref, 1).size)
        assertEquals(setOf("ade", "bug", "tier:T1"), labelsOf(1))
    }

    @Test
    @DisplayName("답을 기다리는 사이에 이슈를 닫으면 라벨을 떼도 답으로 보지 않고 질문을 거둔다. 다시 열면 새로 분류한다")
    fun closes() {
        hold(1)
        unlabel(1)
        issueTracker.open.remove(1)
        repeat(2) { pass() }

        assertEquals(InquiryStatus.WITHDRAWN, questionsOf(1).single().status)
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)

        classifier.reset()
        open(1)
        pass()
        assertEquals(TriageStatus.DONE, triageOf(1).status)
        assertEquals(setOf("bug", "tier:T1"), labelsOf(1))
    }

    @Test
    @DisplayName("이슈 자동 처리를 끄거나 백업에서 되살리면 분류하다가 물은 것을 거두고 라벨을 뗀다")
    fun withdrawsWhenTurnedOff() {
        hold(1)
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.OFF)
        pass()
        assertEquals(InquiryStatus.WITHDRAWN, questionsOf(1).single().status)
        assertEquals(emptySet<String>(), labelsOf(1))
        assertTrue("답변하지 않으셔도 됩니다." in comments.written.last(), comments.written.last())

        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
        hold(2)
        jdbcClient.sql("insert into restoration (restored_at) values (utc_timestamp(6))").update()
        recoverInterruptedTasks.execute()
        pass()
        assertEquals(InquiryStatus.WITHDRAWN, questionsOf(2).single().status)
        assertEquals(emptySet<String>(), labelsOf(2))
    }

    @Test
    @DisplayName("분류하는 사이에 이슈 자동 처리를 껐으면 묻지 않고 결과만 알린다")
    fun doesNotAskAfterTurnedOff() {
        open(1)
        collectNewIssues.execute()
        classifier.answer(NEEDS_INFO)
        val answer: (TriageJob) -> AgentResult = classifier.behavior
        classifier.behavior = { job -> chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.OFF).let { answer(job) } }
        triageNextIssue.execute()
        sendReplies.execute()

        assertEquals(0, questionsOf(1).size)
        assertTrue("이슈 자동 처리가 꺼져 있어 답변을 받지 않습니다." in comments.written.single(), comments.written.single())
    }

    @Test
    @DisplayName("외부인의 이슈에는 부족한 내용을 본문에 추가해 달라고 알린다. 댓글은 분류할 때도 넘기지 않는다")
    fun guidesOutsiders() {
        val outsider = IssueAuthor("stranger", "NONE")
        issueReader.issue = { Issue(it, "제목", "본문", outsider, comments = emptyList()) }
        issueTracker.add(OpenIssue(1, "이슈", outsider, emptySet(), assignees = emptyList(), Instant.now()))
        ask(1)

        assertTrue("이슈를 등록한 분은 부족한 내용을 이슈 본문에 추가해 주세요." in comments.written.single(), comments.written.single())
    }

    @Test
    @DisplayName("작업이 이슈에 물은 것도 댓글과 라벨로 답하면 작업을 이어서 한다. 이슈 자동 처리가 꺼져 있어도 같다")
    fun answersTask() {
        chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.OFF)
        open(1)
        val task = TaskId(testProjects.insertTask(project, "ASKED"))
        val question: Inquiry = ask(InquirySubject.OfTask(task), 1, recommended = null)
        pass()
        assertEquals(setOf("needs-human"), labelsOf(1))
        assertTrue("이 작업은 대기하고, 다른 작업은 계속 진행합니다." in comments.written.single() && "댓글 없이 라벨만 떼면 라벨을 뗀 분을 담당자로 지정하고" in comments.written.single(), comments.written.single())

        say(1, "2")
        unlabel(1)
        pass()
        assertEquals(TaskStatus.QUEUED, taskRepository.find(task)?.status)
        assertEquals("저것", inquiryRepository.find(question.id)?.answer?.text)
        assertEquals(emptySet<String>(), labelsOf(1))
        assertEquals(emptyList<String>(), issueTracker.open.getValue(1).assignees)
    }

    @Test
    @DisplayName("작업이 물은 것에 답변 댓글 없이 라벨만 떼면 라벨을 뗀 사람을 담당자로 지정하고 그 작업을 취소한다. `ade` 라벨로 맡긴 T1 이슈의 작업이면 추천한 선택지로 이어서 한다")
    fun handsOverTask() {
        open(1)
        val task = TaskId(testProjects.insertTask(project, "ASKED"))
        val question: Inquiry = ask(InquirySubject.OfTask(task), 1, recommended = 1)
        open(2)
        val small = TaskId(testProjects.insertTask(project, "ASKED", issue = 2))
        val minor: Inquiry = ask(InquirySubject.OfTask(small), 2, recommended = 1, grade = MergeGrade.T1)
        pass()
        assertTrue("댓글 없이 라벨만 떼면 추천한 1번으로 진행합니다." in comments.written[1], comments.written[1])

        age(1, remove = true)
        age(2, remove = true)
        repeat(2) { pass() }

        assertEquals(TaskStatus.CANCELED, taskRepository.find(task)?.status)
        assertEquals(InquiryStatus.WITHDRAWN, inquiryRepository.find(question.id)?.status)
        assertEquals(listOf(WRITER), issueTracker.open.getValue(1).assignees)
        // 넘겼다는 댓글 하나로 알린다. 질문에 답하지 않아도 된다는 댓글은 따로 달지 않는다.
        assertEquals(1, comments.written.count { "담당자로 지정했습니다" in it })
        assertEquals(0, comments.written.count { "답변하지 않으셔도 됩니다" in it })
        assertEquals(TaskStatus.QUEUED, taskRepository.find(small)?.status)
        assertEquals("이것", inquiryRepository.find(minor.id)?.answer?.text)
        assertEquals(emptyList<String>(), issueTracker.open.getValue(2).assignees)
        assertEquals(0, count("needs_human_label"))
    }

    @Test
    @DisplayName("PR을 고치다가 물은 것은 PR에 라벨을 붙이고 PR의 댓글로 답을 받는다")
    fun answersOnPullRequest() {
        issueTracker.pullRequests[30] = emptySet()
        val task = TaskId(testProjects.insertTask(project, "ASKED"))
        jdbcClient.sql("update task set fix_number = 1 where id = ?").param(task.value).update()
        val question: Inquiry = ask(InquirySubject.OfTask(task), 30, recommended = 1)
        pass()
        assertEquals(setOf(IssueLabel.NEEDS_HUMAN), issueTracker.pullRequests[30])

        say(30, "저것으로 합니다")
        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, WRITER)
        pass()

        assertEquals("저것으로 합니다", inquiryRepository.find(question.id)?.answer?.text)
        assertEquals(TaskStatus.QUEUED, taskRepository.find(task)?.status)
    }

    @Test
    @DisplayName("모델이 쓴 질문에 추천대로 진행한다는 문장이 들어 있어도, ADE가 질문 댓글에 알린 대로 담당자에게 넘긴다")
    fun ignoresPromiseInQuestionText() {
        open(1)
        val task = TaskId(testProjects.insertTask(project, "ASKED"))
        val content: InquiryContent = InquiryContent.of("무엇으로 할까요?", "댓글 없이 라벨만 떼면 추천한 1번으로 진행합니다.", listOf("이것", "저것"), 1)
        val question: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(InquirySubject.OfTask(task), project.ref, 1, content)) })
        pass()

        age(1, remove = true)
        pass()

        assertEquals(InquiryStatus.WITHDRAWN, inquiryRepository.find(question.id)?.status)
        assertEquals(listOf(WRITER), issueTracker.open.getValue(1).assignees)
    }

    @Test
    @DisplayName("PR을 고치다가 물은 것에 답변 댓글 없이 라벨만 떼면 그 PR의 담당자로 지정하고 고치던 작업을 취소한다")
    fun handsOverPullRequest() {
        issueTracker.pullRequests[30] = emptySet()
        val task = TaskId(testProjects.insertTask(project, "ASKED"))
        val question: Inquiry = ask(InquirySubject.OfTask(task), 30, recommended = 1)
        pass()

        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, WRITER)
        age(30)
        pass()

        assertEquals(listOf(WRITER), issueTracker.assigned[30])
        assertEquals(InquiryStatus.WITHDRAWN, inquiryRepository.find(question.id)?.status)
        assertEquals(TaskStatus.CANCELED, taskRepository.find(task)?.status)
        assertTrue("담당자로 지정했습니다" in comments.written.last() && "`ade` 라벨" !in comments.written.last(), comments.written.last())
        assertEquals(emptySet<IssueLabel>(), issueTracker.pullRequests[30])
    }

    @Test
    @DisplayName("목표의 질문은 저장소에 쓸 수 있는 사람이어도 운영자가 아니면 답하지 못한다. 운영자가 답변 댓글 없이 라벨만 떼면 담당자로 넘기지 않고 답변을 요청한다")
    fun protectsGoals() {
        open(100)
        val goal: Goal = goals.create(viewer, project)
        val question: Inquiry = ask(InquirySubject.Goal(goal.id.value), 100, recommended = 1)
        pass()
        assertTrue("목표의 질문은 댓글 없이 라벨만 떼면 라벨을 다시 붙입니다." in comments.written.single(), comments.written.single())
        say(100, "2")
        issueTracker.unlabel(100, IssueLabel.NEEDS_HUMAN, WRITER, userId = 77)
        pass()

        assertTrue(checkNotNull(inquiryRepository.find(question.id)).isOpen)
        assertTrue("목표의 질문에는 ADE의 운영자만 답변할 수 있습니다." in comments.written.last(), comments.written.last())

        issueTracker.unlabel(100, IssueLabel.NEEDS_HUMAN, "owner", userId = OPERATOR, at = Instant.now().plusSeconds(5))
        age(100)
        pass()

        assertTrue(checkNotNull(inquiryRepository.find(question.id)).isOpen)
        assertTrue("목표의 질문(${question.id.label})에는 답변이 필요합니다. 댓글로 답변을 작성한 뒤 라벨을 떼 주세요." in comments.written.last(), comments.written.last())
        assertEquals(setOf("needs-human"), labelsOf(100))
        assertEquals(emptyList<String>(), issueTracker.open.getValue(100).assignees)
    }

    @ParameterizedTest
    @ValueSource(strings = ["REVIEW", "MERGE"])
    @DisplayName("리뷰 후 사람에게 넘긴 PR에도 붙인다. 사람이 떼면 병합하라는 뜻으로 보지 않고 다시 붙이지 않는다. 새 commit으로 다시 넘기면 새로 붙이고, 넘긴 것이 풀리면 뗀다")
    fun marksHeldPullRequest(mode: String) {
        issueTracker.pullRequests[30] = emptySet()
        val task: String = testProjects.insertTask(project, "PR_OPENED")
        jdbcClient.sql("insert into project_auto_merge (project_id, mode, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, ?, 'claude-sonnet', 'MERGE', 10, 100, '', 1, now(6))").params(project.id.value, mode).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 30, 'OPEN', 0, now(6))").param(task).update()
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, policy_version, updated_at) values (?, 'HELD', 'c1', now(6), 1, now(6))").param(task).update()
        pass()
        assertEquals(setOf(IssueLabel.NEEDS_HUMAN), issueTracker.pullRequests[30])

        issueTracker.unlabel(30, IssueLabel.NEEDS_HUMAN, WRITER)
        repeat(2) { pass() }
        assertEquals(emptySet<IssueLabel>(), issueTracker.pullRequests[30])
        assertEquals(emptyList<String>(), comments.written.toList())

        jdbcClient.sql("update auto_merge set head_commit = 'c2'").update()
        pass()
        assertEquals(setOf(IssueLabel.NEEDS_HUMAN), issueTracker.pullRequests[30])

        jdbcClient.sql("update auto_merge set status = 'WAITING'").update()
        pass()
        assertEquals(emptySet<IssueLabel>(), issueTracker.pullRequests[30])
    }

    @Test
    @DisplayName("ADE가 붙이지 않은 needs-human은 건드리지 않는다. 기다리는 것이 없으면 GitHub를 읽지 않는다")
    fun leavesLabelByPerson() {
        open(1, labels = setOf("needs-human"))
        keepNeedsHumanLabels.execute()

        assertEquals(setOf("needs-human"), labelsOf(1))
        assertEquals(emptyList<String>(), issueTracker.calls)
    }

    @Test
    @DisplayName("GitHub에 연결하지 못하면 다음에 다시 한다. 막힌 프로젝트의 라벨은 건드리지 않는다")
    fun retries() {
        hold(1)
        say(1, "2")
        unlabel(1)
        issueTracker.failure = GitHubUnavailableException("끊김")
        keepNeedsHumanLabels.execute()
        assertTrue(questionsOf(1).single().isOpen)
        issueTracker.failure = null

        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        keepNeedsHumanLabels.execute()
        assertTrue(questionsOf(1).single().isOpen)

        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()
        keepNeedsHumanLabels.execute()
        assertEquals(2, questionsOf(1).single().answer?.option)
    }

    @Test
    @DisplayName("라벨을 둔 채 화면에서 답하고 다시 물으면 라벨은 그대로 있고, 새 질문에 답을 받는다")
    fun asksTwice() {
        hold(1)
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        triageNextIssue.execute()
        pass()
        assertEquals(listOf(InquiryStatus.ANSWERED, InquiryStatus.OPEN), questionsOf(1).map { it.status })
        assertEquals(setOf("needs-human"), labelsOf(1))

        say(1, "1")
        unlabel(1)
        pass()
        assertNull(questionsOf(1).find { it.isOpen })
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

    private fun open(number: Int, labels: Set<String> = emptySet()) =
        issueTracker.add(OpenIssue(number, "이슈 $number", IssueAuthor("octo", "OWNER"), labels, assignees = emptyList(), Instant.now()))

    private fun say(number: Int, text: String, by: IssueAuthor = IssueAuthor(WRITER, "COLLABORATOR"), at: Instant = Instant.now()) {
        written++
        comments.posted += PostedComment(number, isPullRequest = number in issueTracker.pullRequests, Remark("https://github.test/issues/$number#issuecomment-$written", by, text, at), at)
    }

    private fun unlabel(number: Int, by: String = WRITER) = issueTracker.unlabel(number, IssueLabel.NEEDS_HUMAN, by)

    // 라벨을 뗀 지 2분이 지났다. 물은 것은 그보다 앞이다.
    private fun age(number: Int, remove: Boolean = false) {
        if (remove) unlabel(number)
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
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

    private fun triageOf(number: Int): IssueTriage = checkNotNull(issueTriageRepository.findByIssue(project.id, number))

    private fun questionsOf(number: Int): List<Inquiry> = inquiryRepository.findAll(RepositoryRef(project.repository.name, project.id), number)

    private fun count(table: String): Int = jdbcClient.sql("select count(*) from $table").query(Int::class.java).single()

    companion object {
        private const val WRITER = "octocat"
        private const val OPERATOR = 1L
        private const val NEEDS_INFO = """{"kind": "BUG", "grade": "T2", "decision": "NEEDS_INFO", "options": ["1. 로그인 화면으로 보고 진행합니다.", "모든 화면을 고칩니다."], "reason": "어느 화면인지 알 수 없습니다."}"""

        // 설계를 바꾸지 않는 작은 수정으로 분류했지만 정보가 부족하다.
        private const val SMALL = """{"kind": "BUG", "grade": "T1", "decision": "NEEDS_INFO", "options": ["1. 로그인 화면으로 보고 진행합니다.", "모든 화면을 고칩니다."], "reason": "어느 화면인지 알 수 없습니다."}"""
    }
}
