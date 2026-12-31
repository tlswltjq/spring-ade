package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueRequestRepository
import com.ade.storage.RestorationRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 이슈에 "/ade"로 시작하는 댓글이 있으면 그 이슈를 작업으로, "/ade 분석"이면 분석으로 접수한다. "/ade #12 뒤에"나 "/ade #12, #13 뒤에"로 시작하면 그 작업이 모두 끝난 뒤에 시작하게 한다. 시킬 수 있는 사람(RequestPolicy)의 글만 본다.
// 그 이슈에 맡긴 일이 이미 있으면(WorkOverlaps) 맡지 않고 알린다. 첫 줄이 "/ade 별도 작업"이면 그래도 맡는다.
// "/ade 목표"면 그 이슈에서 Goal을 시작한다(GoalIssueStarter). Goal의 이슈에 쓴 것이면 진행 중인 Goal의 지시를 더하거나 멈춘다(GoalCommander).
// 사람에게 물은 것의 답("/ade Q12 2")이면 답으로 받는다. PR의 댓글에서는 답만 보고, 고치라고 시킨 것은 ReviewFixStarter가 본다.
@Component
@ConditionalOnWorker
class IssueRequestSubmitter(
    private val projectCatalog: ProjectCatalog,
    private val issueComments: IssueComments,
    private val issueRequestRepository: IssueRequestRepository,
    private val restorationRepository: RestorationRepository,
    private val agentReader: AgentReader,
    private val taskSubmitter: TaskSubmitter,
    private val workOverlaps: WorkOverlaps,
    private val pullRequestTracker: PullRequestTracker,
    private val taskSequencer: TaskSequencer,
    private val analysisSubmitter: AnalysisSubmitter,
    private val inquiryRepository: InquiryRepository,
    private val inquiryDesk: InquiryDesk,
    // 프로젝트를 쓸 때만(ade.mode=app) 있다.
    private val goalCommander: ObjectProvider<GoalCommander>,
    private val goalIssueStarter: ObjectProvider<GoalIssueStarter>,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val issueReporter: IssueReporter,
    private val requestPolicy: RequestPolicy,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun submitAll() = projectCatalog.findReady().forEach {
        try {
            submitAll(it)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("이슈의 댓글을 읽지 못했다. 나중에 다시 한다: repo={}, {}", it.name, e.toString())
        }
    }

    private fun submitAll(repository: TargetRepository) {
        val watch: IssueWatch? = issueRequestRepository.findWatch(repository.ref)
        if (watch == null) {
            // 프로젝트는 활성화할 때 언제부터 볼지 정한다(ProjectMover). 여기서 정하지 않는다.
            if (repository.projectId == null) startWatch(repository)
            return
        }
        val comments: List<PostedComment> = issueComments.findSince(repository.ref, watch.readUntil.minus(OVERLAP))
        // 하나가 안 돼도 나머지를 한다. 안 된 것이 있으면 다음에 다시 읽는다.
        val failed: MutableSet<Int> = mutableSetOf()
        priorFirst(comments.filter { isNewRequest(repository, it, watch) }).forEach {
            // 먼저 끝나야 할 이슈를 아직 접수하지 못했으면 이것도 미룬다. 기다릴 작업이 없다고 거절하지 않는다.
            // 같은 이슈의 앞 댓글을 하지 못했어도 미룬다. 목표를 시작하지 못한 채로 하면 바꿀 지시가 작업이 되고, 앞의 "/ade 중지"를 나중에 하면 그 뒤에 시작한 목표를 멈춘다.
            val postponed: Boolean = it.issueNumber in failed || it.remark.priorNumbers.any { number -> number in failed }
            if (postponed || !submitSafely(repository, it)) failed += it.issueNumber
        }
        val last: Instant? = comments.maxOfOrNull { it.updatedAt }
        if (failed.isEmpty() && last != null && last.isAfter(watch.readUntil)) transactionTemplate.executeWithoutResult { issueRequestRepository.markRead(repository.ref, watch, last) }
    }

    // 앞의 이슈에 시킨 것을 먼저 접수하게 한다. 앞의 이슈의 댓글을 나중에 고쳤으면 늦게 읽힌다. 나머지는 읽은 차례 그대로다.
    private fun priorFirst(requests: List<PostedComment>): List<PostedComment> {
        val ordered: MutableList<PostedComment> = mutableListOf()
        val seen: MutableSet<PostedComment> = mutableSetOf()
        fun add(request: PostedComment) {
            if (!seen.add(request)) return
            requests.filter { it.issueNumber != request.issueNumber && it.issueNumber in request.remark.priorNumbers }.forEach { add(it) }
            ordered += request
        }
        requests.forEach { add(it) }
        return ordered
    }

    // 처음 보는 저장소면 지금부터 본다. 쌓여 있던 댓글로 여러 작업이 한꺼번에 시작되지 않는다.
    // 댓글을 쓴 때와 견주므로 GitHub의 시계로 적는다. 이 컴퓨터의 시계가 빠르면 그사이의 댓글을 놓친다.
    private fun startWatch(repository: TargetRepository) {
        val now: Instant = issueComments.currentTime(repository.ref)
        transactionTemplate.executeWithoutResult { issueRequestRepository.startWatch(repository.name, now) }
    }

    private fun isNewRequest(repository: TargetRepository, comment: PostedComment, watch: IssueWatch): Boolean = with(comment.remark) {
        isRequest && !isFromServer && !writtenAt.isBefore(watch.startedAt) && (requestPolicy.accepts(author) || isForDecider(repository, comment)) && !issueRequestRepository.exists(repository.ref, url)
    }

    // 답할 사람이 정해진 질문(Inquiry.decider)의 답이면, 일을 시킬 수 없는 사람의 것도 읽는다. 그 사람이 아니면 받지 않는다고 알린다.
    // 그 사람이 쓴 것은 답이 아니거나 저장소에 권한이 없어도 읽는다. 답했다고 믿고 기다리지 않게 까닭을 알린다.
    private fun isForDecider(repository: TargetRepository, comment: PostedComment): Boolean {
        if (!comment.isPullRequest) return false
        val inquiries: List<Inquiry> = inquiryRepository.findAll(repository.ref, comment.issueNumber)
        val answered: Inquiry? = InquiryRemark.of(comment.remark, inquiries)?.inquiry
        return inquiries.any { (it.isOpen || it == answered) && it.decider.equals(comment.remark.author.login, ignoreCase = true) } || (comment.remark.author.trusted && answered?.decider != null)
    }

    private fun submitSafely(repository: TargetRepository, comment: PostedComment): Boolean = try {
        submit(repository, comment)
        true
    } catch (e: Exception) {
        rethrowIfInterrupted(e)
        log.warn("댓글로 맡긴 것을 접수하지 못했다. 나중에 다시 한다: {}, {}", comment.remark.url, e.toString())
        false
    }

    private fun submit(repository: TargetRepository, comment: PostedComment) {
        val inquiries: List<Inquiry> = inquiryRepository.findAll(repository.ref, comment.issueNumber)
        val answer: InquiryRemark? = InquiryRemark.of(comment.remark, inquiries)
        when {
            answer != null -> submitAnswer(repository, comment, answer)
            comment.isPullRequest -> remind(repository, comment, inquiries)
            else -> submitRequest(repository, comment, inquiries)
        }
    }

    private fun submitAnswer(repository: TargetRepository, comment: PostedComment, answer: InquiryRemark) {
        // 백업한 뒤에 이미 받아 이어 갔을 수 있다.
        if (comment.remark.isBefore(restorationRepository.findLast())) return record(repository, comment) { issueReporter.answerRefused(repository.ref, comment, ANSWER_FORGOTTEN) }
        answer.inquiry?.takeUnless { it.mayBeAnsweredBy(comment.remark.author.login) }?.let { return record(repository, comment) { issueReporter.answerRefused(repository.ref, comment, "${it.id.label}에는 최종 결정권자(`${it.decider}`)만 답변할 수 있습니다.") } }
        if (!comment.remark.author.trusted) return record(repository, comment) { issueReporter.answerRefused(repository.ref, comment, NOT_TRUSTED) }
        when (answer) {
            is InquiryRemark.Answer -> try {
                record(repository, comment) { inquiryDesk.answer(answer.inquiry.id, answer.choice, comment.remark.author.login, comment.remark.url) }
            } catch (_: InquiryAlreadyAnsweredException) {
                // 읽은 뒤에 다른 곳에서 먼저 답했다. 닫힌 질문은 다시 열리지 않으므로 다시 읽으면 그렇게 답한다.
                submit(repository, comment)
            } catch (_: InquiryWithdrawnException) {
                submit(repository, comment)
            }
            else -> record(repository, comment) {
                // 같은 답을 또 썼으면 더 알릴 것이 없다.
                if (!(answer is InquiryRemark.Closed && answer.isSame)) issueReporter.answerRefused(repository.ref, comment, pullRequestWriter.answerRefusal(answer))
            }
        }
    }

    // 질문이 열려 있는 PR에 답이 아닌 것을 시켰으면 답하는 법을 알린다. 시킨 것은 ReviewFixStarter가 나중에 한다.
    // 묻기 전에 시킨 것이면 알리지 않는다. 그것을 하다가 물은 것일 수 있다.
    private fun remind(repository: TargetRepository, comment: PostedComment, inquiries: List<Inquiry>) {
        // 밖에서 연 PR을 병합할지 물은 것이면, 답할 사람이 아닌 쪽이 시킨 것은 바로 한다(OutsidePullRequestReviewer). 다시 리뷰하고 질문은 거둔다.
        val open: List<Inquiry> = inquiries.filter { it.isOpen && (it.decider == null || it.mayBeAnsweredBy(comment.remark.author.login)) && !it.askedAt.isAfter(comment.remark.writtenAt) }
        if (open.isEmpty() || comment.remark.isBefore(restorationRepository.findLast())) return
        record(repository, comment) { issueReporter.answerNeeded(repository.ref, comment, open) }
    }

    // 댓글을 처리한 것을 그 결과와 한 트랜잭션에서 적는다. 그사이 서버가 멈춰도 두 번 하지 않는다.
    // 프로젝트를 잠근 뒤에 작업과 질문을 잠근다(InquiryDesk). 작업을 접수하거나 고치기 시작하는 쪽도 같은 차례다.
    private fun record(repository: TargetRepository, comment: PostedComment, work: () -> Unit) = transactionTemplate.executeWithoutResult {
        // 읽는 사이에 프로젝트가 멈추거나 막혔으면 답하지 않는다.
        if (!projectGate.lockReady(repository.ref)) throw RepositoryNotAllowedException()
        work()
        issueRequestRepository.append(repository.ref, comment.remark.url, Instant.now(clock))
    }

    // 맡았으면 그 트랜잭션에서 댓글을 처리한 것과 답도 적는다. 맡지 못했으면 따로 적는다.
    private fun submitRequest(repository: TargetRepository, comment: PostedComment, inquiries: List<Inquiry>) {
        // 이슈를 분류하다가 물은 것은 새로 맡기면 답하지 않아도 된다(TaskSubmitter).
        val open: List<Inquiry> = inquiries.filter { it.isOpen && it.subject !is InquirySubject.Triage }
        // 순서나 "별도 작업"을 적었으면 작업을 맡기려던 것이다. 맡지 않는 까닭을 알린다.
        val goal: Goal? = if (comment.remark.priorNumbers.isEmpty() && !comment.remark.requestsSeparately) goalCommander.ifAvailable?.find(repository.ref, comment.issueNumber) else null
        // 목표에는 읽지 못한 순서도 지시의 글로 전해진다.
        val isOrderUnread: Boolean = goal == null && comment.remark.hasUnreadOrder
        val refusal: String = when {
            // 백업한 뒤에 맡아 PR까지 열었을 수 있다. 다시 하면 PR이 둘이 된다.
            comment.remark.isBefore(restorationRepository.findLast()) -> FORGOTTEN
            comment.remark.requestsGoal -> if (goal == null) startGoal(repository, comment) else if (goal.status.isEnded) GOAL_ENDED else GOAL_ACTIVE
            comment.remark.requestsAnalysis -> submitAnalysis(repository, comment)
            goal != null && with(goalCommander.getObject()) { isStop(read(comment.remark)) } -> return stop(repository, comment, goal)
            // 답하려고 쓴 것일 수 있다. 새로 맡거나 진행 중이라고만 답하지 않고 답하는 법을 알린다. 순서나 "별도 작업"을 적었으면 답이 아니다.
            open.isNotEmpty() && comment.remark.priorNumbers.isEmpty() && !isOrderUnread && !comment.remark.requestsSeparately -> return record(repository, comment) { issueReporter.answerNeeded(repository.ref, comment, open) }
            goal != null -> return revise(repository, comment, goal)
            isOrderUnread -> UNREAD_ORDER
            comment.remark.priorNumbers.size > TaskOrder.MAX_PRIORS -> TOO_MANY_PRIORS
            else -> refuseLateStop(repository, comment) ?: submitTask(repository, comment)
        } ?: return
        record(repository, comment) { issueReporter.refused(repository.ref, comment, refusal) }
    }

    // 멈춘 뒤에 서버가 꺼지면 다시 읽어 답만 한다. 이미 멈춘 것은 그대로다. 질문이 열려 있어도 멈춘다.
    // 사람이 쓴 이슈에서 시작한 Goal이면 다시 읽을 때는 보통 이슈다. 그때는 이미 멈췄다고 답한다(refuseLateStop).
    private fun stop(repository: TargetRepository, comment: PostedComment, goal: Goal) {
        val refusal: String? = goalCommander.getObject().stop(goal)
        // 다음 줄에 적은 것이 까닭이 아니라 시킬 일이었을 수 있다.
        val ignored: String? = IGNORED.takeUnless { with(goalCommander.getObject()) { isOnlyStop(read(comment.remark)) } }
        record(repository, comment) { issueReporter.goalCommanded(repository.ref, comment, refusal ?: listOfNotNull(STOPPED, RESTARTABLE.takeIf { goal.isIssueAdopted }, ignored).joinToString(" ")) }
    }

    // 멈출 Goal이 없는데 멈추라고 했으면 답할 말. 그 이슈에 남은 일이 있으면 그것을 멈췄다고 읽지 않게 알린다.
    private fun refuseLateStop(repository: TargetRepository, comment: PostedComment): String? {
        val refusal: String = goalCommander.ifAvailable?.refuseLateStop(repository.ref, comment.issueNumber, comment.remark) ?: return null
        val open: List<WorkOverlap> = workOverlaps.findOpen(repository.ref, comment.issueNumber)
        return if (open.isEmpty()) refusal else "$refusal 이 이슈에 별도로 맡긴 작업은 계속 진행 중입니다: ${describe(open)}. 중단하려면 ${waysToStop(open)}."
    }

    private fun waysToStop(works: List<WorkOverlap>): String = works.map {
        when (it.kind) {
            OverlapKind.PULL_REQUEST, OverlapKind.MERGED -> "PR은 GitHub에서 닫아 주세요"
            OverlapKind.TASK, OverlapKind.ANALYSIS -> "작업과 분석은 ADE 화면에서 취소해 주세요"
            OverlapKind.PROPOSALS, OverlapKind.QUESTIONS -> "제안은 ADE 화면에서 제외해 주세요"
        }
    }.distinct().joinToString(", ")

    // 받았으면 GoalReviser가 답까지 적는다.
    private fun revise(repository: TargetRepository, comment: PostedComment, goal: Goal) = record(repository, comment) {
        with(goalCommander.getObject()) { revise(goal, read(comment.remark), comment.remark.author.login) }?.let { issueReporter.goalCommanded(repository.ref, comment, it) }
    }

    // 시작하지 못했으면 그 이유를 돌려준다. rechecked는 submitTask와 같다.
    private fun startGoal(repository: TargetRepository, comment: PostedComment, rechecked: Boolean = false): String? = try {
        val starter: GoalIssueStarter? = goalIssueStarter.ifAvailable
        if (starter == null) NO_GOALS else starter.start(repository, comment, after = { goal ->
            issueRequestRepository.append(repository.ref, comment.remark.url, Instant.now(clock))
            issueReporter.goalStarted(repository.ref, comment, goal, mergesByServer = autoMergeRepository.findPolicy(goal.projectId).mode == ReviewMode.MERGE)
        })
    } catch (e: WorkOverlapException) {
        if (!rechecked && recheckAll(e.overlaps)) startGoal(repository, comment, rechecked = true)
        else "이 이슈에 이미 맡긴 작업이 있습니다: ${describe(e.overlaps)}.${choiceOf(e.overlaps)} 해당 작업을 완료하거나 중단한 뒤 `/ade 목표`라고 새로 작성해 주세요."
    } catch (_: GoalIssueException) {
        GOAL_ACTIVE
    }

    // 맡지 못했으면 그 이유를 돌려준다. rechecked는 열린 PR 때문에 맡지 못해 그 PR을 다시 읽은 뒤라는 뜻이다.
    private fun submitTask(repository: TargetRepository, comment: PostedComment, rechecked: Boolean = false): String? {
        try {
            val instruction: String? = comment.remark.instruction.ifEmpty { null }
            if (instruction != null && instruction.length > TaskOrder.MAX_INSTRUCTION_LENGTH) throw InstructionTooLongException(instruction.length - TaskOrder.MAX_INSTRUCTION_LENGTH)
            // 번호는 다르지만 같은 작업일 수 있다(이슈와 그 PR).
            val priors: List<TaskId> = comment.remark.priorNumbers.map { taskSequencer.choose(repository, comment.issueNumber, it) }.distinct()
            val order = TaskOrder(repository, comment.issueNumber, scope = null, instruction, agentReader.resolveName(repository, null), priors)
            taskSubmitter.submit(order, onCreated = { if (!comment.remark.requestsSeparately) workOverlaps.requireNoneOpen(it) }, after = { task ->
                // 이미 연 PR을 고치는 일이라 이 댓글로 시킨 것은 하지 않는다. 고친 결과도 이슈가 아니라 PR에 답한다.
                if (task.fixNumber > 0) throw FixInProgressException()
                issueRequestRepository.append(repository.ref, comment.remark.url, Instant.now(clock), taskId = task.id)
                val followers: List<Task> = taskSequencer.follow(task) ?: throw PriorTaskUnclearException(PriorTaskProblem.CIRCULAR)
                issueReporter.accepted(task, followers.filter { it.status == TaskStatus.QUEUED })
            })
            return null
        } catch (_: GoalIssueException) {
            return GOAL_ISSUE
        } catch (e: WorkOverlapException) {
            if (rechecked || !recheckAll(e.overlaps)) return refusalOf(e.overlaps)
            return submitTask(repository, comment, rechecked = true)
        } catch (_: InstructionTooLongException) {
            return "지시는 ${TaskOrder.MAX_INSTRUCTION_LENGTH}자까지 작성할 수 있습니다. 긴 내용은 이슈에 적고 댓글은 짧게 작성해 주세요."
        } catch (_: FixInProgressException) {
            return FIXING
        } catch (_: DifferentInstructionException) {
            return ANOTHER_ACTIVE
        } catch (_: DifferentAgentException) {
            return ANOTHER_ACTIVE
        } catch (_: DifferentPriorTaskException) {
            return ANOTHER_ORDER
        } catch (e: PriorTaskUnclearException) {
            return refusalOf(e.problem, (e.number?.let { setOf(it) } ?: comment.remark.priorNumbers).joinToString { "#$it" })
        } catch (_: AgentNotRegisteredException) {
            return NO_AGENT
        } catch (_: AgentNotSuitableException) {
            return UNFIT_AGENT
        }
    }

    // 병합하거나 닫고 바로 쓴 댓글이면 서버가 아직 모를 수 있다. 한번 거절한 댓글은 다시 보지 않으므로 지금 읽어 본다. 열린 PR이 없으면 false다.
    private fun recheckAll(overlaps: List<WorkOverlap>): Boolean =
        overlaps.filter { it.kind == OverlapKind.PULL_REQUEST }.onEach { recheck(TaskId(it.id)) }.isNotEmpty()

    // GitHub에 닿지 않으면 던져, 댓글을 나중에 다시 보게 한다. PR이 없어졌거나 볼 수 없으면 아는 대로 한다.
    private fun recheck(id: TaskId) {
        try {
            pullRequestTracker.refresh(id)
        } catch (e: IllegalStateException) {
            rethrowIfInterrupted(e)
            log.warn("이슈의 열린 PR을 읽지 못했다. 앞에서 읽은 대로 한다: task={}, {}", id.value, e.toString())
        }
    }

    // 고치려던 것이면 PR에, 따로 맡기려던 것이면 다시 쓰는 법을 함께 알린다.
    private fun refusalOf(overlaps: List<WorkOverlap>): String {
        val fix: String = if (overlaps.any { it.kind == OverlapKind.PULL_REQUEST }) " 해당 PR을 수정하려면 PR에 `/ade`로 시작하는 댓글을 작성해 주세요." else ""
        return "이 이슈에 이미 맡긴 작업이 있습니다: ${describe(overlaps)}.$fix${choiceOf(overlaps)} 별도 작업으로 맡기려면 첫 줄에 `/ade 별도 작업`만 적고 지시는 다음 줄부터 적은 댓글을 새로 작성해 주세요."
    }

    private fun choiceOf(overlaps: List<WorkOverlap>): String = if (overlaps.any { it.kind == OverlapKind.PROPOSALS }) " ADE 화면에서 제안을 모두 수락하거나 제외하면, 제안 때문에 새 작업이 막히지는 않습니다." else ""

    private fun describe(overlaps: List<WorkOverlap>): String = overlaps.joinToString {
        when (it.kind) {
            OverlapKind.PULL_REQUEST -> "열린 PR #${it.pullRequestNumber}"
            OverlapKind.MERGED -> "병합된 PR #${it.pullRequestNumber}"
            OverlapKind.TASK -> "완료되지 않은 작업 `${it.id}`"
            OverlapKind.ANALYSIS -> "진행 중인 분석 `${it.id}`"
            OverlapKind.PROPOSALS -> "처리하지 않은 제안이 있는 분석 `${it.id}`"
            OverlapKind.QUESTIONS -> "답변을 기다리는 분석 `${it.id}`"
        }
    }

    private fun refusalOf(problem: PriorTaskProblem, prior: String): String = when (problem) {
        PriorTaskProblem.NOT_FOUND -> "${prior}에서 선행 작업을 찾지 못했습니다. 해당 이슈에 먼저 작업을 맡긴 뒤 댓글을 새로 작성해 주세요."
        PriorTaskProblem.AMBIGUOUS -> "${prior}에 완료되지 않은 작업이 여러 개 있어 선행 작업을 정할 수 없습니다. 이슈 번호 대신 해당 작업의 PR 번호를 적어 새로 작성해 주세요. 중단된 작업만 있다면 ${prior}에 `/ade`를 다시 작성한 뒤 요청해 주세요."
        PriorTaskProblem.GOAL -> "${prior}의 목표는 선행 작업으로 지정할 수 없습니다. 목표에서 생성한 이슈나 PR의 번호를 적어 새로 작성해 주세요."
        PriorTaskProblem.OUTSIDE -> "ADE가 생성하지 않은 PR(${prior})은 선행 작업으로 지정할 수 없습니다. 해당 PR이 병합된 뒤 순서를 빼고 새로 작성해 주세요."
        PriorTaskProblem.SAME_ISSUE -> "${prior}의 작업은 이 이슈의 작업이라 선행 작업으로 지정할 수 없습니다. 순서를 빼거나 다른 번호를 적어 새로 작성해 주세요."
        PriorTaskProblem.CIRCULAR -> "${prior}의 작업이${if (',' in prior) " (모두 또는 일부가)" else ""} 이 이슈의 작업을 기다리고 있어, 접수하면 두 작업이 서로를 기다리게 됩니다. 순서를 빼고 새로 작성해 주세요."
    }

    // 맡지 못했으면 그 이유를 돌려준다. 댓글에 함께 적은 말은 넘기지 않는다. 분석은 시작할 때 이슈의 댓글을 모두 읽는다.
    private fun submitAnalysis(repository: TargetRepository, comment: PostedComment): String? {
        try {
            analysisSubmitter.submit(repository, comment.issueNumber, agentReader.readDefaultForAnalysis(repository).profile.name, after = { submission ->
                issueRequestRepository.append(repository.ref, comment.remark.url, Instant.now(clock), analysisId = submission.analysis.id)
                issueReporter.accepted(submission)
            })
            return null
        } catch (_: GoalIssueException) {
            return GOAL_ISSUE
        } catch (_: DifferentAnalysisAgentException) {
            return ANOTHER_ANALYST
        } catch (_: AgentNotRegisteredException) {
            return NO_ANALYST
        } catch (_: AgentNotSuitableException) {
            return NO_ANALYST
        }
    }

    companion object {
        // 조금 앞의 것부터 다시 읽는다. 이미 한 것은 주소로 가린다. 같은 때에 바뀐 댓글이 늦게 보여도 놓치지 않는다.
        private val OVERLAP: Duration = Duration.ofMinutes(1)

        private const val GOAL_ISSUE = "이 이슈는 ADE가 여러 이슈로 나누어 진행하는 목표이므로, 별도의 작업이나 분석으로 접수하지 않습니다. 목표의 지시를 변경하려면 `/ade ` 뒤에 변경할 내용만 적고, 중단하려면 `/ade 중지`라고 작성해 주세요. 나눈 이슈 중 하나에 요청할 내용은 해당 이슈에 작성해 주세요."
        private const val STOPPED = "목표를 중단했습니다. 대기 중이거나 실행 중인 작업은 취소합니다. 이미 병합한 변경과 열려 있는 PR은 그대로 유지합니다."
        private const val IGNORED = "중지 요청 아래에 적은 내용은 새로운 지시로 처리하지 않았습니다."
        private const val RESTARTABLE = "이 이슈는 닫지 않습니다. 다시 시작하려면 이슈를 수정하고 `/ade 목표`라고 새로 작성해 주세요."
        private const val GOAL_ACTIVE = "이미 진행 중인 목표입니다. 변경할 내용이 있으면 `/ade ` 뒤에 적어 주세요."
        private const val GOAL_ENDED = "완료되거나 중단된 목표의 이슈입니다. ADE가 생성한 이슈에서는 목표를 다시 시작할 수 없습니다. 새 이슈를 작성하고 그 이슈에 `/ade 목표`라고 작성해 주세요."
        private const val NO_GOALS = "이 서버에서는 목표 기능을 사용할 수 없습니다. GitHub App으로 연결한 서버(`ade.mode=app`)에서만 지원합니다. 이슈 하나를 작업으로 맡기려면 `/ade`라고 작성해 주세요."
        private const val ANOTHER_ACTIVE = "이 이슈에서 다른 지시로 접수한 작업이 진행 중입니다. 완료된 뒤 새로 요청해 주세요."
        private const val ANOTHER_ORDER = "이 이슈에서 다른 순서로 접수한 작업이 진행 중입니다. 완료하거나 취소한 뒤 새로 요청해 주세요."
        private const val UNREAD_ORDER = "작업 순서를 지정한 것인지 확인할 수 없어 시작하지 않았습니다. 순서를 지정하려면 첫 줄에 `/ade #12, #13 뒤에`처럼 번호와 `뒤에`만 적고, 지시는 다음 줄부터 작성해 주세요. 순서가 아니라면 번호 앞에 다른 내용을 적어 주세요. 예: `/ade 지시: #12 뒤에 있는 버튼을 삭제해 줘`"
        private const val TOO_MANY_PRIORS = "선행 이슈나 PR은 ${TaskOrder.MAX_PRIORS}개까지 지정할 수 있습니다. 번호를 줄여 새로 작성해 주세요."
        private const val FIXING = "이 이슈의 PR을 수정하고 있습니다. 해당 PR에 요청할 내용은 PR에 댓글로 작성해 주세요. 새 작업을 맡기려면 수정이 끝난 뒤 첫 줄에 `/ade 별도 작업`만 적은 댓글을 새로 작성해 주세요."
        private const val FORGOTTEN = "이후 서버를 백업에서 복구해 이미 처리한 작업인지 확인할 수 없습니다. 이 이슈의 PR이나 분석 결과가 없다면 새로 요청해 주세요."
        private const val ANSWER_FORGOTTEN = "이후 서버를 백업에서 복구해 이미 반영한 답변인지 확인할 수 없습니다. 질문이 아직 대기 중이면 새로 답변해 주세요."
        private const val NOT_TRUSTED = "최종 결정권자로 지정되어 있지만 이 저장소에 권한이 없어 답변을 반영할 수 없습니다. 저장소 소유자가 협력자(collaborator)로 추가한 뒤 새로 답변하거나, ADE 화면에서 답변해 주세요."
        private const val UNFIT_AGENT = "기본 에이전트가 코드를 수정할 수 없습니다. 에이전트의 역할이 다르거나 코드 수정 도구가 없습니다. 기본 에이전트를 변경하거나 도구를 추가한 뒤 새로 요청해 주세요."
        private const val NO_AGENT = "작업을 실행할 기본 에이전트가 서버에 등록되어 있지 않습니다. 에이전트를 등록한 뒤 새로 요청해 주세요."
        private const val ANOTHER_ANALYST = "다른 에이전트가 이 이슈를 분석하고 있습니다. 완료된 뒤 새로 요청해 주세요."
        private const val NO_ANALYST = "분석을 실행할 에이전트가 없습니다. 분석 에이전트를 등록하고 서버 설정 `ade.default-analyst`에 이름을 지정한 뒤 새로 요청해 주세요."
    }
}

// 저장소의 이슈의 댓글을 언제부터, 어디까지 읽었는지.
class IssueWatch(
    // 이보다 먼저 쓴 댓글에는 움직이지 않는다.
    val startedAt: Instant,
    val readUntil: Instant,
)
