package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.IssueRequestRepository
import com.ade.storage.RestorationRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 이슈에 "/ade"로 시작하는 댓글이 있으면 그 이슈를 작업으로, "/ade 분석"이면 분석으로 접수한다. "/ade #12 뒤에"로 시작하면 그 작업이 끝난 뒤에 시작하게 한다. 시킬 수 있는 사람(RequestPolicy)의 글만 본다. PR의 댓글은 ReviewFixStarter가 본다.
@Component
@ConditionalOnWorker
class IssueRequestSubmitter(
    private val projectCatalog: ProjectCatalog,
    private val issueComments: IssueComments,
    private val issueRequestRepository: IssueRequestRepository,
    private val restorationRepository: RestorationRepository,
    private val agentReader: AgentReader,
    private val taskSubmitter: TaskSubmitter,
    private val taskSequencer: TaskSequencer,
    private val analysisSubmitter: AnalysisSubmitter,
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
            val postponed: Boolean = it.remark.priorNumbers.any { number -> number in failed }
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
        !comment.isPullRequest && isRequest && requestPolicy.accepts(author) && !isFromServer && !writtenAt.isBefore(watch.startedAt) && !issueRequestRepository.exists(repository.ref, url)
    }

    private fun submitSafely(repository: TargetRepository, comment: PostedComment): Boolean = try {
        submit(repository, comment)
        true
    } catch (e: Exception) {
        rethrowIfInterrupted(e)
        log.warn("댓글로 맡긴 것을 접수하지 못했다. 나중에 다시 한다: {}, {}", comment.remark.url, e.toString())
        false
    }

    // 접수한 것과 댓글을 처리한 것, 답을 한 트랜잭션에서 적는다. 그사이 서버가 멈춰도 두 번 접수하지 않는다.
    private fun submit(repository: TargetRepository, comment: PostedComment) {
        val refusal: String = when {
            // 백업한 뒤에 맡아 PR까지 열었을 수 있다. 다시 하면 PR이 둘이 된다.
            comment.remark.isBefore(restorationRepository.findLast()) -> FORGOTTEN
            comment.remark.requestsAnalysis -> submitAnalysis(repository, comment)
            else -> submitTask(repository, comment)
        } ?: return
        transactionTemplate.executeWithoutResult {
            // 읽는 사이에 프로젝트가 멈추거나 막혔으면 답하지 않는다.
            if (!projectGate.lockReady(repository.ref)) throw RepositoryNotAllowedException()
            issueRequestRepository.append(repository.ref, comment.remark.url, Instant.now(clock))
            issueReporter.refused(repository.ref, comment, refusal)
        }
    }

    // 맡지 못했으면 그 이유를 돌려준다.
    private fun submitTask(repository: TargetRepository, comment: PostedComment): String? {
        try {
            val instruction: String? = comment.remark.instruction.ifEmpty { null }
            if (instruction != null && instruction.length > TaskOrder.MAX_INSTRUCTION_LENGTH) throw InstructionTooLongException()
            val prior: TaskId? = findPrior(repository, comment)
            val order = TaskOrder(repository, comment.issueNumber, scope = null, instruction, agentReader.resolveName(repository, null), prior)
            taskSubmitter.submit(order, after = { task ->
                // 이미 연 PR을 고치는 일이라 이 댓글로 시킨 것은 하지 않는다. 고친 결과도 이슈가 아니라 PR에 답한다.
                if (task.fixNumber > 0) throw FixInProgressException()
                issueRequestRepository.append(repository.ref, comment.remark.url, Instant.now(clock), taskId = task.id)
                val followers: List<Task> = taskSequencer.follow(task) ?: throw PriorTaskUnclearException(PriorTaskProblem.CIRCULAR)
                issueReporter.accepted(task, followers.filter { it.status == TaskStatus.QUEUED })
            })
            return null
        } catch (_: GoalIssueException) {
            return GOAL_ISSUE
        } catch (_: InstructionTooLongException) {
            return "지시는 ${TaskOrder.MAX_INSTRUCTION_LENGTH}자까지다. 긴 내용은 이슈에 적고 댓글은 짧게 쓴다."
        } catch (_: FixInProgressException) {
            return FIXING
        } catch (_: DifferentInstructionException) {
            return ANOTHER_ACTIVE
        } catch (_: DifferentAgentException) {
            return ANOTHER_ACTIVE
        } catch (_: DifferentPriorTaskException) {
            return ANOTHER_ORDER
        } catch (e: PriorTaskUnclearException) {
            return refusalOf(e.problem, comment.remark.priorNumbers.first())
        } catch (_: AgentNotRegisteredException) {
            return NO_AGENT
        } catch (_: AgentNotSuitableException) {
            return NO_AGENT
        }
    }

    private fun findPrior(repository: TargetRepository, comment: PostedComment): TaskId? {
        val numbers: Set<Int> = comment.remark.priorNumbers.ifEmpty { return null }
        return taskSequencer.choose(repository, comment.issueNumber, numbers.singleOrNull() ?: throw PriorTaskUnclearException(PriorTaskProblem.MANY))
    }

    private fun refusalOf(problem: PriorTaskProblem, number: Int): String = when (problem) {
        PriorTaskProblem.NOT_FOUND -> "먼저 끝나야 할 작업을 #${number}에서 찾지 못했다. 그 이슈에 먼저 시킨 뒤에 새로 쓴다."
        PriorTaskProblem.AMBIGUOUS -> "#${number}에 끝나지 않은 작업이 여럿이라 무엇을 기다릴지 알 수 없다. 이슈 대신 그 작업이 연 PR의 번호를 적어 새로 쓴다. 멈춘 작업뿐이면 #${number}에 `/ade`를 다시 쓴 뒤에 시킨다."
        PriorTaskProblem.SAME_ISSUE -> "#${number}의 작업은 이 이슈를 맡은 작업이라 기다리게 할 수 없다. 순서를 빼거나 다른 번호를 적어 새로 쓴다."
        PriorTaskProblem.CIRCULAR -> "#${number}의 작업이 이 이슈의 작업을 기다리고 있어, 맡으면 서로를 기다리게 된다. 순서를 빼고 새로 쓴다."
        PriorTaskProblem.MANY -> "기다릴 작업은 하나만 적는다. 그 작업들을 차례로 이어 맡기고, 맨 뒤의 번호 하나를 적어 새로 쓴다."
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

        private const val GOAL_ISSUE = "이 이슈는 ADE가 여러 이슈로 나누어 하는 Goal이라, 작업이나 분석으로 따로 맡지 않는다. 나눈 이슈 하나에 시킬 것이면 그 이슈에 새로 쓰고, Goal을 멈추거나 답하는 것은 ADE의 화면에서 한다."
        private const val ANOTHER_ACTIVE = "이 이슈를 다른 지시로 맡은 작업이 진행 중이다. 끝난 뒤에 새로 시킨다."
        private const val ANOTHER_ORDER = "이 이슈를 다른 순서로 맡은 작업이 진행 중이다. 끝나거나 취소한 뒤에 새로 시킨다."
        private const val FIXING = "이 이슈로 연 PR을 고치는 중이다. 그 PR에 시킬 것이면 PR에 댓글을 쓰고, 새 작업을 맡기려면 끝난 뒤에 다시 쓴다."
        private const val FORGOTTEN = "그 뒤에 서버의 기록을 백업에서 되살려, 이미 한 일인지 알 수 없다. 이 이슈로 연 PR이나 분석이 없으면 새로 시킨다."
        private const val NO_AGENT = "맡을 기본 에이전트가 서버에 등록되어 있지 않다. 등록한 뒤에 새로 시킨다."
        private const val ANOTHER_ANALYST = "이 이슈를 다른 에이전트가 분석하는 중이다. 끝난 뒤에 새로 시킨다."
        private const val NO_ANALYST = "분석을 맡을 에이전트가 없다. 분석하는 에이전트를 등록하고, 서버의 설정 `ade.default-analyst`에 그 이름을 적은 뒤에 새로 시킨다."
    }
}

// 저장소의 이슈의 댓글을 언제부터, 어디까지 읽었는지.
class IssueWatch(
    // 이보다 먼저 쓴 댓글에는 움직이지 않는다.
    val startedAt: Instant,
    val readUntil: Instant,
)
