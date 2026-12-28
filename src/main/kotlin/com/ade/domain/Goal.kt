package com.ade.domain

import java.math.BigDecimal
import java.time.Instant

// Goal의 id. "gol_" + 16진수 32자.
@JvmInline
value class GoalId(val value: String)

// 사람이 프로젝트에 적은 지시 하나. 서버가 이슈로 나누고, 차례로 맡기고, 끝날 때까지 되풀이한다.
data class Goal(
    val id: GoalId,
    val projectId: ProjectId,
    val instruction: String,
    // 시작할 때의 기준 branch.
    val baseBranch: String,
    val status: GoalStatus,
    // 지금 몇 바퀴째인지. 첫 바퀴를 시작하기 전이면 0이다.
    val round: Int,
    val limits: GoalLimits,
    // 첫 바퀴에서 지시를 풀어 적은 요구 사항. 끝났는지는 이것을 하나씩 보고 정한다. 아직 없으면 비어 있다.
    val requirements: List<String>,
    // 이 Goal의 GitHub 이슈.
    val issue: IssuePublication,
    // 지금 왜 나아가지 못하는지. 사람이 읽는다.
    val note: String?,
    val createdBy: UserId,
    val createdAt: Instant,
    val updatedAt: Instant,
    val endedAt: Instant?,
    // 지시가 바뀌어 하던 것을 맞추고 있으면 그것을 시작한 때. 맞출 때까지 새로 실행하거나 병합하지 않는다.
    val revisingSince: Instant? = null,
    // 사람이 쓴 이슈에서 시작했다(GoalIssueStarter). 끝나거나 멈추면 그 이슈는 보통 이슈로 돌아간다(GoalRepository.findByIssue).
    val isIssueAdopted: Boolean = false,
) {
    // 이 Goal의 이슈를 닫을지. 사람이 쓴 이슈는 다 했을 때만 닫는다.
    val closesIssue: Boolean get() = status == GoalStatus.DONE || (status == GoalStatus.STOPPED && !isIssueAdopted)

    // 서버의 사정으로 한 바퀴를 더 한다. 사람이 정한 횟수를 쓰지 않는다.
    fun withOneMoreRound(now: Instant): Goal = copy(limits = limits.copy(rounds = limits.rounds + 1), updatedAt = now)
}

// 진행 중인 Goal에 사람이 도중에 더한 지시. 앞의 지시와 어긋나면 나중 것을 따른다.
class GoalInstruction(
    val goalId: GoalId,
    // Goal마다 1부터 센다.
    val number: Int,
    val text: String,
    // 더한 사람의 GitHub 이름.
    val by: String,
    val createdAt: Instant,
    // 이것을 보고 나눈 바퀴. 아직 보지 않았으면 없다.
    val round: Int?,
) {
    val isPending: Boolean get() = round == null
}

enum class GoalStatus {
    ACTIVE,

    // 사람의 답을 기다린다. 이미 맡긴 작업은 계속한다.
    ASKING,

    // 상한에 닿았다. 새로 실행하지 않고, 더 할지 답을 기다린다.
    LIMITED,
    DONE,

    // 사람이 멈췄다.
    STOPPED,
    ;

    val isEnded: Boolean get() = this == DONE || this == STOPPED

    // 이 Goal의 작업을 실행해도 되는지. TaskSql.GOAL_READY와 같아야 한다.
    val isRunnable: Boolean get() = this == ACTIVE || this == ASKING
}

// Goal 하나에서 쓸 수 있는 양. 닿으면 사람에게 묻고, 계속하라고 하면 처음의 값만큼 는다. 설정 ade.goal에서 만든다(AdeConfiguration).
data class GoalLimits(
    val rounds: Int,
    val issues: Int,
    // 추정 비용.
    val budgetUsd: BigDecimal,
) {
    init {
        require(rounds > 0 && issues > 0 && budgetUsd.signum() > 0) { "ade.goal의 상한은 0보다 커야 합니다." }
    }
}

// GitHub에 이슈를 만드는 일이 어디까지 왔는지. Goal의 이슈와 나눈 이슈에 함께 쓴다.
data class IssuePublication(
    // 만들었으면 있다.
    val number: Int?,
    // 만들라고 하기 바로 앞에 적은 때. number가 없는데 이것이 있으면 만들어졌는지 모르는 것이다.
    val requestedAt: Instant?,
    // GitHub가 거절한 횟수.
    val refusals: Int,
    val closedAt: Instant?,
) {
    // 여러 번 거절당했다. 사람이 고치고 답할 때까지 다시 하지 않는다.
    val isRefused: Boolean get() = refusals >= MAX_REFUSALS

    companion object {
        const val MAX_REFUSALS = 3
        val NONE = IssuePublication(null, null, 0, null)
    }
}

// 한 바퀴. 무엇이 남았는지 정하는 작업(TaskKind.PLAN)이 앞에 있고, 거기서 나온 이슈가 모두 멈추면 다음 바퀴다.
data class GoalRound(
    val goalId: GoalId,
    val number: Int,
    val taskId: TaskId,
    // 나누기가 아직 끝나지 않았거나 실패했으면 없다.
    val outcome: GoalOutcome?,
    val summary: String?,
    // 요구 사항마다 본 것.
    val findings: List<GoalFinding>,
    // 본 commit.
    val baseCommit: String?,
    val createdAt: Instant,
    val plannedAt: Instant?,
    val closedAt: Instant?,
    // 이 작업을 서버가 다시 시킨 횟수.
    val retries: Int = 0,
) {
    // 나누는 작업의 답을 기다린다. 답을 받기 전에 닫은 바퀴의 답은 쓰지 않는다. 닫은 뒤에 기준 branch가 바뀌었을 수 있고, 거기에 넣은 이슈는 아무도 맡지 않는다.
    val awaitsPlan: Boolean get() = outcome == null && closedAt == null
}

enum class GoalOutcome {
    ISSUES,
    DONE,
    QUESTION,
}

// 요구 사항 하나를 지금의 코드가 채웠는지. agent의 말이다.
data class GoalFinding(
    // requirements의 번호. 1부터 센다.
    val requirement: Int,
    val isMet: Boolean,
    // 근거. "경로"나 "경로:줄" 뒤에 무엇을 보았는지 적은 것이다.
    val evidence: List<String>,
)

// 나눈 이슈.
data class GoalIssue(
    // "gis_" + 16진수 32자.
    val id: String,
    val goalId: GoalId,
    // Goal마다 1부터 센다.
    val number: Int,
    val round: Int,
    val title: String,
    val body: String,
    // 먼저 끝나야 할 이슈들의 number. 없으면 비어 있다.
    val after: List<Int>,
    val issue: IssuePublication,
    // 서버가 맡긴 작업. 지금의 작업은 이슈의 번호로 찾는다.
    val taskId: TaskId?,
    val retries: Int,
    val status: GoalIssueStatus,
    val reason: String?,
    val createdAt: Instant,
) {
    // 하지 않기로 했고, 작업이나 PR이 아직 남았을 수 있다. GitHub의 이슈까지 닫았으면 끝난 것이다. 그 뒤에 사람이 다시 연 PR은 닫지 않는다.
    val isWithdrawing: Boolean get() = status == GoalIssueStatus.WITHDRAWN && issue.closedAt == null
}

enum class GoalIssueStatus {
    OPEN,

    // 병합했거나 바꿀 것이 없었다.
    DONE,

    // 하지 못한 채 바퀴가 끝났다. 다음 바퀴가 다시 정한다.
    DROPPED,

    // 지시가 바뀌어 하지 않기로 했다. 작업을 취소하고 PR을 닫는다(GoalWithdrawer).
    WITHDRAWN,
}

// 나누는 agent의 답(GoalPlanReader).
sealed interface GoalPlan {
    // 첫 바퀴에는 지시를 풀어 적은 것이 있고, 그 뒤에는 정해 둔 것을 따라 비어 있다.
    val requirements: List<String>
    val summary: String
    val findings: List<GoalFinding>

    // 앞의 바퀴에서 이어 온 이슈 가운데 하지 않기로 한 것.
    val stops: List<PlannedStop>

    class Issues(override val requirements: List<String>, override val summary: String, override val findings: List<GoalFinding>, override val stops: List<PlannedStop>, val issues: List<PlannedIssue>) : GoalPlan

    class Done(override val requirements: List<String>, override val summary: String, override val findings: List<GoalFinding>, override val stops: List<PlannedStop>) : GoalPlan

    class Ask(override val requirements: List<String>, override val summary: String, override val findings: List<GoalFinding>, override val stops: List<PlannedStop>, val question: Question) : GoalPlan
}

class PlannedStop(
    // GoalIssue의 number.
    val issue: Int,
    val reason: String,
)

class PlannedIssue(
    val title: String,
    // 끝에 완료 조건이 있다.
    val body: String,
    // 먼저 병합되어야 하는 이슈들의 번호. 이번 답에서 1부터 세고, 언제나 자기보다 앞이다. 없으면 비어 있다.
    val after: List<Int>,
)

class GoalNotFoundException : RuntimeException()

// 이미 끝났거나 멈춘 Goal에는 할 수 없다.
class GoalEndedException : RuntimeException()

// 비었거나 너무 긴 지시.
class InvalidGoalException : RuntimeException()

// 도중에 더한 지시가 너무 많다.
class GoalInstructionLimitException : RuntimeException()

// 시작한 Goal. created가 false면 같은 key로 이미 시작한 것이다.
class GoalSubmission(
    val goal: Goal,
    val created: Boolean,
)

// Goal의 작업을 지금 시작할 수 없다.
class GoalNotRunnableException : RuntimeException()
