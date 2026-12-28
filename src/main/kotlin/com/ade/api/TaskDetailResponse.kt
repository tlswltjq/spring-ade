package com.ade.api

import com.ade.domain.AttemptActivity
import com.ade.domain.AttemptRecord
import com.ade.domain.CheckProgress
import com.ade.domain.FixCause
import com.ade.domain.ModelUsage
import com.ade.domain.PriorTask
import com.ade.domain.PullRequest
import com.ade.domain.QuotaUsage
import com.ade.domain.TaskDetail
import com.ade.domain.TaskFix
import com.ade.domain.TaskWait
import com.ade.domain.Verification
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonUnwrapped
import java.math.BigDecimal
import java.time.Instant

// 작업 하나와 그 시도들. 작업의 값은 TaskResponse와 같은 자리에 싣는다.
class TaskDetailResponse(
    @get:JsonUnwrapped
    val task: TaskResponse,
    // 기다리는 작업이 지금 실행될 수 없는 이유. 차례만 기다리거나 기다리는 작업이 아니면 null이다.
    val waiting: WaitResponse?,
    // 아직 PR을 열지 않았으면 null이다.
    val pullRequest: PullRequestResponse?,
    // 연 PR을 고친 기록.
    val fixes: List<FixResponse>,
    val attempts: List<AttemptResponse>,
    // 자동 병합의 진행. 켜지 않았거나 아직 보지 않았으면 null이다.
    val autoMerge: AutoMergeStateResponse?,
    // 사람에게 물은 것. 물은 차례다.
    val inquiries: List<InquiryResponse>,
    // 지금 도는 agent가 마지막으로 한 일. agent가 돌고 있지 않거나 아직 한 일이 없으면 null이다.
    val activity: ActivityResponse?,
    // 서버가 지금 실행하는 검증. 검증하고 있지 않으면 null이다.
    val check: CheckProgressResponse?,
) {
    companion object {
        fun from(detail: TaskDetail) = TaskDetailResponse(
            TaskResponse.from(detail.history.task),
            detail.wait?.let { WaitResponse.from(it) },
            detail.pullRequest?.let { PullRequestResponse.from(it) },
            detail.fixes.map { FixResponse.from(it) },
            detail.history.attempts.map { AttemptResponse.from(it) },
            detail.autoMerge?.let { AutoMergeStateResponse(it.status.name, it.reason, it.headCommit, it.mergeCommit, it.after?.name, it.revertUrl, it.revertFailure, it.updatedAt) },
            detail.history.inquiries.map { InquiryResponse.from(it) },
            detail.activity?.let { ActivityResponse.from(it) },
            detail.check?.let { CheckProgressResponse.from(it) },
        )
    }
}

class CheckProgressResponse(
    // 몇 번째인지. 1부터 센다.
    val number: Int,
    val total: Int,
    val directory: String,
    val startedAt: Instant,
) {
    companion object {
        fun from(progress: CheckProgress) = with(progress) { CheckProgressResponse(number, total, directory, startedAt) }
    }
}

class ActivityResponse(
    // READ, EDIT, WRITE, SEARCH, COMMAND, OTHER 가운데 하나.
    val kind: String,
    // 파일의 경로, 찾은 말, 명령. OTHER면 도구의 이름이다. 한 줄로 줄이고 비밀 값을 가린 것이다. 알 수 없으면 null이다.
    val target: String?,
    // 이 시도에서 지금까지 한 일의 수.
    val count: Int,
    // 그 일을 시작한 때.
    val at: Instant,
) {
    companion object {
        fun from(activity: AttemptActivity) = with(activity) { ActivityResponse(kind.name, target, count, at) }
    }
}

class AutoMergeStateResponse(
    // WAITING, ACTIVE, HELD, MERGING, MERGED 가운데 하나. HELD면 사람을 기다린다.
    val status: String,
    val reason: String?,
    val headCommit: String,
    val mergeCommit: String?,
    // 스스로 병합한 뒤의 CI. WATCHING, PASSED, FAILED, UNKNOWN 가운데 하나다.
    val afterMerge: String?,
    // 되돌리는 PR의 주소나, 만들지 못한 이유.
    val revertUrl: String?,
    val revertFailure: String?,
    val updatedAt: Instant,
)

// 서버가 1분마다 GitHub에서 읽은 것이다.
class PullRequestResponse(
    val number: Int,
    val state: String,
    // 아직 읽지 않았으면 null이다.
    val headCommit: String?,
    // 마지막 commit의 CI. 아직 없으면 null이다.
    val ciStatus: String?,
    // 기준 branch와 충돌해 병합할 수 없다.
    val conflicted: Boolean,
    // 서버가 만들지 않은 commit의 수.
    val personCommits: Int,
    val openedAt: Instant,
    // 병합했거나 닫은 때.
    val endedAt: Instant?,
    // 병합한 commit이 기준 branch에서 돈 CI. WATCHING, PASSED, FAILED, UNKNOWN(없거나 취소돼 알 수 없다). null이면 확인하지 않은 것이다.
    val afterMergeStatus: String?,
    // FAILED인데 그 뒤 기준 branch의 CI가 다시 통과했다.
    val afterMergeRecovered: Boolean,
) {
    companion object {
        fun from(pullRequest: PullRequest) = with(pullRequest) { PullRequestResponse(number, state.name, headCommit, ciStatus?.name, conflicted, personCommits, openedAt, endedAt, baseCi?.status?.name, baseCi?.isRecovered == true) }
    }
}

class FixResponse(
    val number: Int,
    // CI가 실패했으면 CI, 사람이 댓글로 시켰으면 REVIEW, 서버가 병합하기 전에 한 리뷰면 MERGE_REVIEW, 그 리뷰가 지적한 것을 고치면 FINDINGS, Goal의 PR이 충돌해 서버가 풀기 시작했으면 CONFLICT다.
    val kind: String,
    // 고치기 시작한 commit.
    val headCommit: String,
    // CI일 때만 있다.
    val failedJobs: String?,
    // 시킨 댓글의 주소와 쓴 사람. REVIEW일 때만 있다.
    val requestUrl: String?,
    val requestedBy: String?,
    // 리뷰를 맡은 에이전트와 그 답. MERGE_REVIEW일 때만 있다. 답은 끝나야 있다.
    val reviewer: String?,
    val report: String?,
    // 리뷰를 맡은 에이전트가 매긴 등급. T1, T2, T3, T4 가운데 하나다. 매기지 않았으면 null이다.
    val grade: String?,
    // 규칙에 걸려 한 번 더 한 깊은 리뷰면 걸린 까닭이다.
    val deepFor: String?,
    val createdAt: Instant,
    // 아직 끝나지 않았거나 작업이 FAILED나 CANCELED로 끝났으면 null이다.
    val result: String?,
    val finishedAt: Instant?,
) {
    companion object {
        fun from(fix: TaskFix): FixResponse {
            val request: FixCause.ReviewRequest? = fix.cause as? FixCause.ReviewRequest
            return FixResponse(
                number = fix.number,
                kind = fix.cause.kind.name,
                headCommit = fix.headCommit,
                failedJobs = (fix.cause as? FixCause.CiFailure)?.jobs,
                requestUrl = request?.url,
                requestedBy = request?.author,
                reviewer = (fix.cause as? FixCause.MergeReview)?.reviewer,
                report = fix.report,
                grade = fix.grade?.name,
                deepFor = (fix.cause as? FixCause.MergeReview)?.deepFor,
                createdAt = fix.createdAt,
                result = fix.result?.name,
                finishedAt = fix.finishedAt,
            )
        }
    }
}

class AttemptResponse(
    val id: String,
    val number: Int,
    // 0이면 이슈를 맡은 첫 일, 아니면 그 번호의 fixes를 한 시도다.
    val fixNumber: Int,
    val status: String,
    val agent: String,
    // 에이전트를 설정 파일에 적던 때의 시도면 null이다.
    val agentVersion: Int?,
    val model: String,
    val resource: String,
    // 앞의 에이전트 대신 이어 맡았으면 그 이유.
    val resourceReason: String?,
    val billing: String,
    val image: String?,
    val cliVersion: String?,
    val sessionId: String?,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val failureReason: String?,
    // agent의 마지막 응답.
    val finalResponse: String?,
    // 읽지 못했으면 null이다.
    val usage: UsageResponse?,
    val quotas: List<QuotaResponse>,
    // 서버가 실행해 통과한 검증. 하나라도 통과하지 못했으면 비어 있다.
    val checks: List<CheckResponse>,
    // 서버가 검증한 기록. 아직 검증하지 않았거나 이 기록을 남기기 전의 시도면 null이다.
    val verification: AttemptVerificationResponse?,
) {
    companion object {
        fun from(attempt: AttemptRecord) = AttemptResponse(
            id = attempt.id.value,
            number = attempt.number,
            fixNumber = attempt.fixNumber,
            status = attempt.status.name,
            agent = attempt.agentName,
            agentVersion = attempt.agentVersion,
            model = attempt.model,
            resource = attempt.resourceName,
            resourceReason = attempt.resourceReason,
            billing = attempt.billing.name,
            image = attempt.image,
            cliVersion = attempt.cliVersion,
            sessionId = attempt.sessionId,
            startedAt = attempt.startedAt,
            finishedAt = attempt.finishedAt,
            failureReason = attempt.failureReason,
            finalResponse = attempt.finalResponse,
            usage = attempt.usage?.let { usage -> UsageResponse(usage.complete, usage.models.map { ModelUsageResponse.from(it) }) },
            quotas = attempt.quotas.map { QuotaResponse.from(it) },
            checks = attempt.checks.map { CheckResponse(it.directory, it.command) },
            verification = attempt.verification?.let { AttemptVerificationResponse.from(it) },
        )
    }
}

class WaitResponse(
    // false면 맡을 에이전트를 등록할 때까지 기다린다.
    val agentRegistered: Boolean,
    // 에이전트가 쓸 수 있는 자원과, 저마다 지금 쓸 수 없는 이유.
    val resources: List<UnavailableResourceResponse>,
    // 먼저 끝나야 하는데 아직 끝나지 않은 작업. 모두 끝났거나 없으면 비어 있다.
    val after: List<PriorTaskResponse>,
    // 앞의 작업이나 그 앞의 작업 가운데 실패하거나 PR이 닫혀 멈춰 있는 것. 하나라도 있으면 저절로는 풀리지 않는다.
    val stoppedBy: List<PriorTaskResponse>,
    // true면 백업에서 되살린 작업이라, 이미 연 PR이 있는지 GitHub에서 확인하기를 기다린다.
    val restored: Boolean,
    // 디스크가 모자라 새로 시작하지 않는다. 모자라지 않으면 null이다.
    val disk: DiskShortageResponse?,
    // 프로젝트가 일을 맡지 않는 이유(ProjectHold). 이것이 있으면 나머지는 아직 보지 않는다. 설정 파일에 적은 저장소에는 없다.
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val project: String?,
    // 속한 Goal이 끝났거나 멈췄으면 ENDED, 상한에 닿았으면 LIMITED다. 이것이 있으면 나머지는 아직 보지 않는다.
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val goal: String?,
) {
    companion object {
        fun from(wait: TaskWait) =
            WaitResponse(
                wait.agentRegistered,
                wait.resources.map { UnavailableResourceResponse(it.resource.name, it.reason.name, it.until) },
                wait.after.map { PriorTaskResponse.from(it) },
                wait.stoppedBy.map { PriorTaskResponse.from(it) },
                wait.isRestored,
                wait.disk?.let { DiskShortageResponse(it.free.toMegabytes(), it.required.toMegabytes()) },
                wait.hold?.name,
                wait.goal?.name,
            )
    }
}

class DiskShortageResponse(
    val freeMb: Long,
    // 이만큼 남을 때까지 기다린다.
    val requiredMb: Long,
)

class PriorTaskResponse(
    val id: String,
    val status: String,
    // 아직 열지 않았으면 null이다.
    val pullRequestState: String?,
    val prUrl: String?,
) {
    companion object {
        fun from(prior: PriorTask) = with(prior) { PriorTaskResponse(task.id.value, task.status.name, pullRequestState?.name, task.prUrl) }
    }
}

class UnavailableResourceResponse(
    val name: String,
    val reason: String,
    // 다시 쓸 수 있을 것으로 보는 시각. 알 수 없으면 null이다.
    val until: Instant?,
)

class CheckResponse(
    val directory: String,
    val command: String,
)

class AttemptVerificationResponse(
    val verifiedAt: Instant,
    val changedFiles: Int,
    // 실행할 검증이 하나도 없었으면 그 이유. NONE_CONFIGURED, NO_MATCH, NO_CHANGES 가운데 하나다.
    val skip: String?,
    // 실행하려던 것 모두다. 실행하려던 순서다.
    val checks: List<CheckRecordResponse>,
) {
    companion object {
        fun from(verification: Verification) = with(verification) {
            AttemptVerificationResponse(verifiedAt, changedFiles, skip?.name, checks.map { CheckRecordResponse(it.directory, it.command, it.outcome.name, it.reason) })
        }
    }
}

class CheckRecordResponse(
    val directory: String,
    val command: String,
    // PASSED, FAILED, SKIPPED, NOT_RUN 가운데 하나.
    val outcome: String,
    val reason: String?,
)

class UsageResponse(
    // false면 실행이 도중에 끊겨 일부만 셌다. 실제로는 더 썼을 수 있다.
    val complete: Boolean,
    val models: List<ModelUsageResponse>,
)

class ModelUsageResponse(
    val model: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    // 가격표로 계산한 추정이다. 구독으로 실행하면 실제 청구액이 아니다.
    val estimatedCostUsd: BigDecimal?,
) {
    companion object {
        fun from(usage: ModelUsage) = with(usage) {
            ModelUsageResponse(model, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, estimatedCostUsd)
        }
    }
}

class QuotaResponse(
    val window: String,
    val firstUtilization: BigDecimal?,
    val lastUtilization: BigDecimal?,
    val status: String?,
    val resetsAt: Instant?,
) {
    companion object {
        fun from(quota: QuotaUsage) = with(quota) { QuotaResponse(window, firstUtilization, lastUtilization, status, resetsAt) }
    }
}
