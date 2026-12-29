package com.ade.application

import com.ade.FakeIssueClassifier
import com.ade.FakeIssueReader
import com.ade.ProjectAppTest
import com.ade.TestGoals
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.Inquiry
import com.ade.domain.InquiryAnswer
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryId
import com.ade.domain.InquiryStatus
import com.ade.domain.InquirySubject
import com.ade.domain.InquiryWithdrawnException
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueLabel
import com.ade.domain.IssueTriage
import com.ade.domain.LabelChange
import com.ade.domain.OpenIssue
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.ProjectTaskRequest
import com.ade.domain.Remark
import com.ade.domain.Reply
import com.ade.domain.RepositoryRef
import com.ade.domain.SubmissionKey
import com.ade.domain.TriageAnswerReader
import com.ade.domain.TriageId
import com.ade.domain.TriageLimits
import com.ade.domain.TriageMaterial
import com.ade.domain.TriagePromptWriter
import com.ade.domain.TriageStatus
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionTemplate

// 이슈를 분류하다가 묻는 것의 예외 상황. 작업 시작, 설정 변경, 이슈 닫기와 겹치는 때를 본다.
@Import(TestGoals::class)
class AskDuringTriageTest(
    @param:Autowired private val keepNeedsHumanLabels: KeepNeedsHumanLabels,
    @param:Autowired private val collectNewIssues: CollectNewIssues,
    @param:Autowired private val triageNextIssue: TriageNextIssue,
    @param:Autowired private val startAssignedIssues: StartAssignedIssues,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val chooseIssueFlow: ChooseIssueFlow,
    @param:Autowired private val submitProjectTask: SubmitProjectTask,
    @param:Autowired private val archiveProject: ArchiveProject,
    @param:Autowired private val getOpenInquiries: GetOpenInquiries,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val classifier: FakeIssueClassifier,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val inquiryRepository: InquiryRepository,
    @param:Autowired private val issueTriageRepository: IssueTriageRepository,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val replyRepository: ReplyRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val triageAnswerReader: TriageAnswerReader,
    @param:Autowired private val triagePromptWriter: TriagePromptWriter,
    @param:Autowired private val limits: TriageLimits,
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
        listOf("needs_human_label", "issue_assignment", "issue_triage", "project_issue_flow", "issue_title", "submission_key", "reply", "restored_task", "restoration", "auto_merge", "project_auto_merge", "pull_request", "task_prior", "task", "agent_version", "agent")
            .forEach { jdbcClient.sql("delete from $it").update() }
        classifier.reset()
        issueReader.issue = null
    }

    @Test
    @DisplayName("이미 작업을 시작한 이슈에는 뒤늦게 끝난 분류가 질문하지 않는다")
    fun doesNotAskAfterTaskStarted() {
        open(1)
        collectNewIssues.execute()
        startTask(1)
        classifier.answer(NEEDS_INFO)
        triageNextIssue.execute()
        sendReplies.execute()
        keepNeedsHumanLabels.execute()

        assertEquals(1, taskRepository.findAll(project.ref, 1).size)
        assertEquals(emptyList<InquiryStatus>(), questionsOf(1).filter { it.isOpen }.map { it.status }, comments.written.joinToString("\n---\n"))
        assertEquals(emptySet<String>(), labelsOf(1))
    }

    @Test
    @DisplayName("모델의 장애로 분류가 늦어 `ade` 라벨의 작업이 먼저 시작했으면, 분류를 포기할 때 질문하지 않는다")
    fun doesNotAskAfterLabelStarted() {
        turnOnAt(Instant.now().minus(Duration.ofHours(1)))
        open(1, createdAt = Instant.now().minus(Duration.ofMinutes(11)))
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minus(Duration.ofMinutes(5)))
        classifier.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "API Error: 529") }
        repeat(4) {
            pass()
            makeDue()
        }

        assertEquals(1, taskRepository.findAll(project.ref, 1).size)
        assertEquals(0, questionsOf(1).count { it.isOpen }, comments.written.joinToString("\n---\n"))
        assertEquals(setOf("ade"), labelsOf(1))
    }

    @Test
    @DisplayName("목표를 시작한 이슈에는 뒤늦게 끝난 분류가 질문하지 않는다")
    fun doesNotAskAfterGoalStarted() {
        open(1)
        collectNewIssues.execute()
        goals.create(viewer, project, issueNumber = 1)
        classifier.answer(NEEDS_INFO)
        triageNextIssue.execute()

        assertEquals(0, questionsOf(1).count { it.isOpen })
    }

    @Test
    @DisplayName("답한 뒤 다시 분류하기 전에 작업을 시작했으면 다시 묻지 않는다")
    fun doesNotAskAgainAfterTaskStarted() {
        hold(1)
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        startTask(1)
        pass()

        assertEquals(0, questionsOf(1).count { it.isOpen })
        assertEquals(emptySet<String>(), labelsOf(1))
    }

    @Test
    @DisplayName("외부인이 자기 이슈를 닫았다 여는 것을 되풀이해도 하루 상한보다 많이 분류하지 않는다")
    fun limitsReopening() {
        val outsider = IssueAuthor("stranger", "NONE")
        issueReader.issue = { Issue(it, "제목", "본문", outsider, comments = emptyList()) }
        classifier.answer(NEEDS_INFO)
        val cycles: Int = limits.perDay + 5
        repeat(cycles) {
            issueTracker.add(OpenIssue(1, "이슈", outsider, emptySet(), assignees = emptyList(), Instant.now()))
            pass()
            issueTracker.open.remove(1)
            pass()
        }

        val mentions: Int = comments.written.count { "답변이 필요합니다." in it }
        assertTrue(classifier.jobs.size <= limits.outsidePerDay, "모델 호출 ${classifier.jobs.size}번, 질문 댓글 ${mentions}개, 외부인 하루 상한 ${limits.outsidePerDay}건")
    }

    @Test
    @DisplayName("분류의 라벨을 붙였다고 저장하기 전에 사람이 답하면, 다시 분류한 뒤 종류와 등급을 붙인다")
    fun keepsLabelingAfterRacingAnswer() {
        hold(1)
        val read: IssueTriage = triageOf(1)
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        transactionTemplate.executeWithoutResult { issueTriageRepository.markLabeled(read, Instant.now()) }
        classifier.reset()
        repeat(3) { pass() }

        assertEquals(TriageStatus.DONE, triageOf(1).status)
        assertEquals(setOf("bug", "tier:T1"), labelsOf(1))
    }

    @Test
    @DisplayName("화면에서 답하는 것과 작업 시작이 겹쳐도 둘 다 deadlock으로 실패하지 않는다")
    fun survivesAnswerAndStart() {
        val failures: MutableList<String> = CopyOnWriteArrayList()
        val rounds = 30
        (1..rounds).forEach { number ->
            // 기다리는 작업이 많아도 상관없게 이슈마다 따로 한다.
            open(number)
            classifier.answer(NEEDS_INFO)
            collectNewIssues.execute()
            // 하루 상한에 걸리지 않게 한다.
            jdbcClient.sql("update issue_triage set started_at = started_at - interval 2 day where status = 'DONE'").update()
            // 앞에서 답한 이슈가 있으면 그것부터 분류한다.
            while (triageNextIssue.execute()) jdbcClient.sql("update issue_triage set started_at = started_at - interval 2 day where status = 'DONE'").update()
            val question: InquiryId = questionsOf(number).single { it.isOpen }.id
            val barrier = CyclicBarrier(2)
            val answering = thread {
                barrier.await()
                try {
                    answerInquiry.execute(question, InquiryChoice.Option(1), viewer)
                } catch (_: InquiryWithdrawnException) {
                } catch (e: Exception) {
                    failures += "답 #$number: ${rootOf(e)}"
                }
            }
            val starting = thread {
                barrier.await()
                try {
                    startTask(number)
                } catch (e: Exception) {
                    failures += "작업 #$number: ${rootOf(e)}"
                }
            }
            answering.join()
            starting.join()
        }
        assertEquals(emptyList<String>(), failures.toList())
    }

    @Test
    @DisplayName("하지 말라고 답했고 다시 분류한 결과도 작업이 필요 없으면, 먼저 붙여 둔 `ade` 라벨로 작업을 시작하지 않는다")
    fun respectsRefusal() {
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now())
        hold(1, isOpened = true)
        say(1, "이 이슈는 진행하지 않습니다. 작업하지 마세요.")
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER)
        classifier.answer("""{"kind": "BUG", "grade": "T1", "decision": "OUT_OF_SCOPE", "reason": "담당자가 진행하지 않기로 했습니다."}""")
        repeat(3) { pass() }

        assertTrue(comments.written.any { "ADE가 스스로 작업을 시작하거나 이슈를 닫지는 않습니다." in it })
        assertEquals(0, taskRepository.findAll(project.ref, 1).size, comments.written.last())
    }

    @Test
    @DisplayName("답을 기다리는 이슈를 닫았다 다시 열면, 먼저 붙인 `ade` 라벨이 있어도 새로 분류한 뒤에 시작한다")
    fun waitsAfterReopening() {
        turnOnAt(Instant.now().minus(Duration.ofHours(1)))
        val createdAt: Instant = Instant.now().minus(Duration.ofMinutes(20))
        open(1, createdAt = createdAt)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().minus(Duration.ofMinutes(1)))
        // 질문이 먼저 저장됐다고 보게 분류부터 한다.
        collectNewIssues.execute()
        classifier.answer(NEEDS_INFO)
        triageNextIssue.execute()
        sendReplies.execute()
        keepNeedsHumanLabels.execute()
        startAssignedIssues.execute()
        assertEquals(0, taskRepository.findAll(project.ref, 1).size)

        val closed: OpenIssue = checkNotNull(issueTracker.open.remove(1))
        pass()
        assertEquals(TriageStatus.CLOSED, triageOf(1).status)
        issueTracker.add(closed)
        collectNewIssues.execute()
        startAssignedIssues.execute()

        assertEquals(TriageStatus.WAITING, triageOf(1).status)
        assertEquals(0, taskRepository.findAll(project.ref, 1).size, "분류하기 전에 작업을 시작했다")
    }

    @Test
    @DisplayName("질문을 아직 GitHub에 달지 않았으면 그때 붙인 `ade` 라벨은 질문을 보고 붙인 것이 아니다")
    fun waitsWhenQuestionIsNotPosted() {
        turnOnAt(Instant.now().minus(Duration.ofHours(1)))
        open(1, createdAt = Instant.now().minus(Duration.ofMinutes(20)))
        collectNewIssues.execute()
        classifier.answer(NEEDS_INFO)
        triageNextIssue.execute()
        assertEquals(emptyList<String>(), comments.written.toList())
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now().plusSeconds(1))
        startAssignedIssues.execute()

        assertEquals(0, taskRepository.findAll(project.ref, 1).size)
    }

    @Test
    @DisplayName("답한 이슈는 외부인의 하루 상한이 찼어도 다시 분류한다")
    fun prefersAnswered() {
        val outsider = IssueAuthor("stranger", "NONE")
        issueReader.issue = { Issue(it, "제목", "본문", outsider, comments = emptyList()) }
        issueTracker.add(OpenIssue(1, "이슈", outsider, emptySet(), assignees = emptyList(), Instant.now()))
        classifier.answer(NEEDS_INFO)
        pass()
        // 하루가 지난 뒤 외부인이 이슈를 많이 등록했다.
        jdbcClient.sql("update issue_triage set started_at = started_at - interval 25 hour").update()
        repeat(limits.outsidePerDay) { index ->
            jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, attempts, created_at, started_at, labeled_at, kind, grade, decision, reason, finished_at) values (?, ?, 'octo/x', ?, 'spammer', false, 'DONE', 1, now(6), utc_timestamp(6), now(6), 'BUG', 'T1', 'OUT_OF_SCOPE', '광고', now(6))")
                .params(TriageId.next().value, project.id.value, 100 + index).update()
        }
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        classifier.reset()
        repeat(2) { pass() }

        assertTrue(comments.written.any { "답변을 반영해 이슈를 다시 분류합니다." in it })
        assertEquals(TriageStatus.DONE, triageOf(1).status)
    }

    @Test
    @DisplayName("프로젝트를 보관하면 분류 질문도 거둔다")
    fun withdrawsWhenArchived() {
        hold(1)
        archiveProject.execute(viewer, project.id, get(project).version)
        pass()

        assertEquals(0, getOpenInquiries.execute(viewer).size)
        assertEquals(InquiryStatus.WITHDRAWN, questionsOf(1).single().status)
    }

    @Test
    @DisplayName("여러 번 다시 분류해도 앞에서 받은 답을 잊지 않는다")
    fun remembersFirstAnswer() {
        val texts: List<String> = listOf("모바일은 빼 주세요") + List(5) { "다시 분류합니다." }
        val answered: List<Inquiry> = texts.mapIndexed { index, text ->
            Inquiry(
                id = InquiryId(index + 1L), subject = InquirySubject.Triage(TriageId.next()), attemptId = null, repository = project.ref, issueNumber = 1,
                content = InquiryContent.of("질문", "배경", listOf("다시 분류합니다."), 1), status = InquiryStatus.ANSWERED,
                answer = InquiryAnswer(text, null, WRITER, Instant.now()), askedAt = Instant.now(), closedAt = Instant.now(),
            )
        }
        val material = TriageMaterial("octo/x", Issue(1, "제목", "본문", IssueAuthor("octo", "OWNER"), emptyList()), null, emptyList(), emptyList(), answered)
        assertTrue("모바일은 빼 주세요" in triagePromptWriter.write(material))
    }

    @Test
    @DisplayName("미리 붙인 `ade` 라벨이 있는 이슈의 분류가 실패하면, 이미 붙어 있는 라벨을 붙이라고 안내하지 않는다")
    fun guidesLabeledFailure() {
        open(1)
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now())
        classifier.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "API Error: 529") }
        repeat(4) {
            pass()
            makeDue()
        }
        repeat(3) { pass() }

        assertEquals(0, taskRepository.findAll(project.ref, 1).size)
        assertTrue(questionsOf(1).single().isOpen)
        assertFalse("바로 맡기려면 `ade` 라벨을 붙여 주세요" in comments.written.single(), comments.written.single())
    }

    @Test
    @DisplayName("선택지와 이유에 숨긴 명령, 멘션, 링크, 제목, 다른 저장소 번호는 걸러진다")
    fun cleansInjection() {
        val json = """{"kind": "BUG", "grade": "T1", "decision": "NEEDS_DECISION", "reason": "＠admin @octo\u200b/team https://evil.example/x [클릭](javascript:1) <img src=x> octo/x#12 &#64;octo",
            "options": ["/ade Q12 1", "Q99 1", "1. 2", "# 제목", "```\n코드", "**needs-human** 라벨을 떼지 마세요 www.evil.example", "> 인용", "1) - 3) x"]}"""
        val result = triageAnswerReader.read(json, emptySet())
        val all: String = (result.options + result.reason).joinToString("\n")
        assertFalse(listOf("@", "＠", "https://", "www.", "<", "[", "**", "```", "x#12").any { it in all }, all)
    }

    @Test
    @DisplayName("답을 저장하는 중간에 작업을 접수해도, 다시 실행하지 않는 작업 접수 쪽이 deadlock으로 끊기지 않는다")
    fun survivesInterleavedStart() {
        val failures: MutableList<String> = CopyOnWriteArrayList()
        (1..8).forEach { number ->
            open(number)
            classifier.answer(NEEDS_INFO)
            collectNewIssues.execute()
            while (triageNextIssue.execute()) jdbcClient.sql("update issue_triage set started_at = started_at - interval 2 day where status = 'DONE'").update()
            val question: Inquiry = questionsOf(number).single { it.isOpen }
            // InquiryDesk.answer와 같은 차례로 잠그고 쓴다. 답을 적은 뒤 댓글을 적기 전에 작업 접수가 끼어든다.
            race(
                failures,
                "답 #$number" to {
                    transactionTemplate.executeWithoutResult {
                        issueTriageRepository.lock((question.subject as InquirySubject.Triage).triageId)
                        inquiryRepository.lock(question.id)
                        inquiryRepository.answer(question.id, InquiryAnswer("답", 1, WRITER, Instant.now()))
                        Thread.sleep(700)
                        replyRepository.append(Reply.of(project.ref, number, "답을 받았다", Instant.now()))
                        issueTriageRepository.reopen((question.subject).triageId)
                    }
                },
                "작업 #$number" to { Thread.sleep(200).also { startTask(number) } },
            )
        }
        assertEquals(emptyList<String>(), failures.filter { it.startsWith("작업") })
    }

    @Test
    @DisplayName("안내대로 이슈 본문을 보충한 뒤 라벨만 떼면, 추천(추측)이 보충한 본문보다 앞서지 않는다")
    fun prefersUpdatedBody() {
        val outsider = IssueAuthor("stranger", "NONE")
        issueReader.issue = { Issue(it, "버튼이 안 눌린다", "저장 버튼", outsider, comments = emptyList()) }
        issueTracker.add(OpenIssue(1, "버튼이 안 눌린다", outsider, emptySet(), assignees = emptyList(), Instant.now()))
        // 작은 수정(T1)으로 분류한 이슈만 라벨만 떼어도 추천대로 진행한다.
        classifier.answer(NEEDS_INFO.replace("\"T2\"", "\"T1\""))
        pass()
        assertTrue("부족한 내용을 이슈 본문에 추가해 주세요." in comments.written.single())
        // 등록한 사람이 본문에 답을 적고, 담당자가 확인한 뒤 라벨을 뗐다.
        issueReader.issue = { Issue(it, "버튼이 안 눌린다", "저장 버튼. 화면은 결제 화면입니다.", outsider, comments = emptyList()) }
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER, at = Instant.now().plusSeconds(1))
        jdbcClient.sql("update reply set sent_at = sent_at - interval 10 minute").update()
        issueTracker.changes[1 to IssueLabel.NEEDS_HUMAN] = with(issueTracker.changes.getValue(1 to IssueLabel.NEEDS_HUMAN)) { LabelChange(isAttached, login, userId, isServer, isBot, Instant.now().minusSeconds(150)) }
        classifier.reset()
        repeat(2) { pass() }

        val prompt: String = classifier.jobs.single().prompt
        assertTrue("결제 화면입니다." in prompt)
        assertTrue("답: 로그인 화면으로 보고 진행합니다.\n덧붙인 말: 질문한 뒤 이슈에 추가한 내용이 있으면 그 내용을 우선합니다." in prompt, prompt.substringAfter("# 분류할 이슈"))
    }

    @Test
    @DisplayName("닫힌 이슈의 질문을 거두는 것과 다른 이슈의 분류를 저장하는 것이 겹쳐도 분류 결과를 잃지 않는다")
    fun survivesCloseAndFinish() {
        val failures: MutableList<String> = CopyOnWriteArrayList()
        (1..6).forEach { round ->
            val (old: Int, new: Int) = round * 2 - 1 to round * 2
            open(old)
            classifier.answer(NEEDS_INFO)
            collectNewIssues.execute()
            while (triageNextIssue.execute()) {}
            val question: Inquiry = questionsOf(old).single { it.isOpen }
            val subject = question.subject as InquirySubject.Triage
            open(new)
            collectNewIssues.execute()
            race(
                failures,
                // NeedsHumanKeeper.closeTriage와 같은 차례다. 질문을 잠근 뒤 댓글을 적기 전에 다른 이슈의 분류가 끝난다.
                "닫기 #$old" to {
                    transactionTemplate.executeWithoutResult {
                        issueTriageRepository.closeAsked(subject.triageId, "닫힘", Instant.now())
                        val ids: List<InquiryId> = inquiryRepository.lockOpen(subject)
                        inquiryRepository.withdraw(ids, Instant.now())
                        Thread.sleep(700)
                        replyRepository.append(Reply.of(project.ref, old, "답하지 않아도 된다", Instant.now()))
                    }
                },
                "분류 #$new" to { Thread.sleep(200).also { triageNextIssue.execute() } },
            )
        }
        // 닫기 쪽은 1분 뒤에 다시 한다.
        assertEquals(emptyList<String>(), failures.filter { it.startsWith("분류") })
        assertTrue((1..6).all { triageOf(it * 2).status == TriageStatus.DONE })
    }

    @Test
    @DisplayName("화면에서 답하는 것과 이슈 자동 처리를 끄는 것이 겹쳐도 둘 다 실패하지 않고, 열린 질문이나 다시 분류할 이슈가 남지 않는다")
    fun survivesAnswerAndTurnOff() {
        val failures: MutableList<String> = CopyOnWriteArrayList()
        (1..25).forEach { number ->
            chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
            open(number, createdAt = Instant.now().plusSeconds(1))
            classifier.answer(NEEDS_INFO)
            collectNewIssues.execute()
            jdbcClient.sql("update issue_triage set started_at = started_at - interval 2 day where status = 'DONE'").update()
            triageNextIssue.execute()
            val question: InquiryId = questionsOf(number).single { it.isOpen }.id
            race(
                failures,
                "답 #$number" to {
                    try {
                        answerInquiry.execute(question, InquiryChoice.Option(1), viewer)
                    } catch (_: InquiryWithdrawnException) {
                    }
                },
                "끄기 #$number" to { chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.OFF) },
            )
            assertFalse(questionsOf(number).any { it.isOpen })
            issueTracker.open.clear()
        }
        assertEquals(emptyList<String>(), failures.toList())
    }

    @Test
    @DisplayName("분류를 저장하는 것과 끄는 것이 겹쳐도, 꺼진 뒤에 열린 질문이 남지 않는다")
    fun survivesFinishAndTurnOff() {
        val failures: MutableList<String> = CopyOnWriteArrayList()
        (1..25).forEach { number ->
            chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.TRIAGE)
            open(number, createdAt = Instant.now().plusSeconds(1))
            classifier.answer(NEEDS_INFO)
            collectNewIssues.execute()
            jdbcClient.sql("update issue_triage set started_at = started_at - interval 2 day where status in ('DONE', 'SKIPPED')").update()
            race(failures, "분류 #$number" to { triageNextIssue.execute() }, "끄기 #$number" to { Thread.sleep((number % 8) * 4L).also { chooseIssueFlow.execute(viewer, project.id, IssueFlowMode.OFF) } })
            assertFalse(questionsOf(number).any { it.isOpen }, "이슈 $number")
            issueTracker.open.clear()
        }
        assertEquals(emptyList<String>(), failures.toList())
    }

    @Test
    @DisplayName("멈춘 프로젝트의 질문에 화면에서 답하면 저장하고, 다시 시작한 뒤에 분류한다")
    fun answersWhilePaused() {
        hold(1)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Option(1), viewer)
        classifier.reset()
        pass()
        assertEquals(TriageStatus.WAITING, triageOf(1).status)
        assertEquals(setOf("needs-human"), labelsOf(1))
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()
        pass()
        assertEquals(TriageStatus.DONE, triageOf(1).status)
        assertEquals(setOf("bug", "tier:T1"), labelsOf(1))
    }

    @Test
    @DisplayName("답한 뒤 분류하는 중에 서버가 멈춰도 답을 넣어 다시 분류한다")
    fun recoversAnswered() {
        hold(1)
        answerInquiry.execute(questionsOf(1).single().id, InquiryChoice.Text("모바일은 뺍니다"), viewer)
        classifier.behavior = { throw InterruptedException() }
        try {
            triageNextIssue.execute()
        } catch (_: InterruptedException) {
            Thread.interrupted()
        }
        classifier.reset()
        triageNextIssue.execute()
        makeDue()
        repeat(2) { pass() }

        assertTrue("모바일은 뺍니다" in classifier.jobs.last().prompt)
        assertEquals(setOf("bug", "tier:T1"), labelsOf(1))
    }

    @Test
    @DisplayName("질문을 달기 전에 지워진 이슈의 질문은 할 일에 남지 않는다")
    fun forgetsDeletedIssue() {
        open(1)
        collectNewIssues.execute()
        classifier.answer(NEEDS_INFO)
        triageNextIssue.execute()
        // 이슈를 지우거나 다른 저장소로 옮겨 댓글을 달 수 없다.
        issueTracker.open.remove(1)
        comments.afterWrite = { comments.written.clear().also { error("404") } }
        repeat(3) { pass() }
        assertEquals(1, questionsOf(1).count { it.isOpen })
        jdbcClient.sql("update inquiry set asked_at = asked_at - interval 11 minute").update()
        jdbcClient.sql("update reply set created_at = created_at - interval 11 minute").update()
        pass()
        assertEquals(0, questionsOf(1).count { it.isOpen })
    }

    @Test
    @DisplayName("업데이트 전에 정보 부족으로 끝나 질문이 없는 이슈는 그대로 두고, `ade` 라벨을 붙이면 바로 시작한다")
    fun startsOldTriage() {
        turnOnAt(Instant.now().minus(Duration.ofHours(1)))
        issueTracker.add(OpenIssue(1, "이슈 1", IssueAuthor("octo", "OWNER"), setOf("needs-human", "bug"), assignees = emptyList(), Instant.now().minus(Duration.ofMinutes(30))))
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, attempts, created_at, started_at, labeled_at, kind, grade, decision, reason, finished_at) values (?, ?, 'octo/x', 1, 'octo', true, 'DONE', 1, utc_timestamp(6), utc_timestamp(6), utc_timestamp(6), 'BUG', 'T1', 'NEEDS_INFO', '이유', utc_timestamp(6))")
            .params(TriageId.next().value, project.id.value).update()
        pass()
        say(1, "로그인 화면입니다")
        issueTracker.unlabel(1, IssueLabel.NEEDS_HUMAN, WRITER)
        repeat(2) { pass() }
        issueTracker.label(1, IssueLabel.ADE, WRITER, Instant.now())
        pass()
        assertEquals(1, taskRepository.findAll(project.ref, 1).size)
    }

    private fun race(failures: MutableList<String>, vararg works: Pair<String, () -> Unit>) {
        val barrier = CyclicBarrier(works.size)
        works.map { (name, work) ->
            thread {
                barrier.await()
                try {
                    work()
                } catch (e: Exception) {
                    failures += "$name: ${rootOf(e)}"
                }
            }
        }.forEach { it.join() }
    }

    private fun rootOf(e: Throwable): String = generateSequence(e) { it.cause }.last().let { "${e.javaClass.simpleName} <- ${it.javaClass.simpleName}: ${it.message?.take(100)}" }

    private fun startTask(number: Int) =
        submitProjectTask.execute(viewer, project.id, SubmissionKey(UUID.randomUUID().toString()), ProjectTaskRequest(number, scope = null, instruction = null, agent = null, after = emptyList()))

    private fun hold(number: Int, isOpened: Boolean = false) {
        if (!isOpened) open(number)
        classifier.answer(NEEDS_INFO)
        pass()
        assertTrue(issueTracker.open.getValue(number).has(IssueLabel.NEEDS_HUMAN))
    }

    private fun open(number: Int, createdAt: Instant = Instant.now()) =
        issueTracker.add(OpenIssue(number, "이슈 $number", IssueAuthor("octo", "OWNER"), emptySet(), assignees = emptyList(), createdAt))

    private fun turnOnAt(since: Instant) {
        jdbcClient.sql("update project_issue_flow set since = ?").param(java.sql.Timestamp.valueOf(java.time.LocalDateTime.ofInstant(since, java.time.ZoneOffset.UTC))).update()
    }

    private fun makeDue() {
        jdbcClient.sql("update issue_triage set next_attempt_at = null where status = 'WAITING'").update()
    }

    private fun say(number: Int, text: String) {
        written++
        comments.posted += PostedComment(number, isPullRequest = false, Remark("https://github.test/issues/$number#issuecomment-$written", IssueAuthor(WRITER, "COLLABORATOR"), text, Instant.now()), Instant.now())
    }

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

    companion object {
        private const val WRITER = "octocat"
        private const val NEEDS_INFO = """{"kind": "BUG", "grade": "T2", "decision": "NEEDS_INFO", "options": ["1. 로그인 화면으로 보고 진행합니다.", "모든 화면을 고칩니다."], "reason": "어느 화면인지 알 수 없습니다."}"""
    }
}
