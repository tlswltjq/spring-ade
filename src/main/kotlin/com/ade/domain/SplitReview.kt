package com.ade.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration

// 각 호출은 같은 작업 공간을 읽고, 시도 하나의 시간과 비용을 공유합니다.
internal fun AgentRunner.runWithReviewParts(job: AgentJob): AgentResult {
    if (job.reviewParts.isEmpty()) return run(job)
    val started = System.nanoTime()
    val agent = job.assignment.agent
    val results = mutableListOf<AgentResult>()
    val reports = mutableListOf<MergeVerdict>()
    var budget = agent.profile.budgetUsd
    fun stop(outcome: AgentOutcome, reason: String) = combine(results + AgentResult(outcome, failureReason = reason, agentStarted = false))
    for (part in 0..job.reviewParts.size) {
        if (job.cancel.isReceived) return stop(AgentOutcome.CANCELED, "분할 리뷰를 취소했습니다.")
        val time = agent.profile.timeLimit.minus(Duration.ofNanos(System.nanoTime() - started))
        if (!time.isPositive) return stop(AgentOutcome.TIMED_OUT, "분할 리뷰의 제한 시간을 초과했습니다.")
        if (budget.signum() <= 0) return stop(AgentOutcome.BUDGET_EXCEEDED, "분할 리뷰에 사용할 예산이 남지 않았습니다.")
        val profile = agent.profile.copy(timeLimit = time, budgetUsd = budget)
        val assignment = AgentAssignment(RegisteredAgent(agent.version, profile, agent.registeredAt), job.assignment.reservation, job.assignment.budgetNote)
        val summary = part == job.reviewParts.size
        val prompt = if (summary) job.prompt + reports.mapIndexed { i, review ->
            "\n## 묶음 ${i + 1} 검토 결과 (${review.grade}, ${review.result})\n${fenced(review.report)}\n"
        }.joinToString("") else job.reviewParts[part]
        val result = try {
            run(AgentJob(job.attempt, assignment, job.workspace, job.runtime, prompt, job.cancel, job.onAction))
        } catch (e: AgentInterruptedException) {
            val interrupted = if (e.result.outcome == AgentOutcome.SUCCEEDED) {
                results.add(e.result)
                stop(AgentOutcome.INTERRUPTED, AgentResult.SERVER_STOPPED)
            } else combine(results + e.result)
            throw AgentInterruptedException(interrupted)
        } catch (e: AgentNotStartedException) {
            if (results.isEmpty()) throw e
            return stop(AgentOutcome.FAILED, "분할 리뷰를 이어서 실행하지 못했습니다.")
        }
        results.add(result)
        if (result.outcome != AgentOutcome.SUCCEEDED) return combine(results)
        val verdict = MergeVerdict.read(result.finalResponse)
        reports.add(verdict)
        if (summary) return combine(results).withResponse(combinedResponse(reports))
        if (reports.sumOf { it.report.length.toLong() } > AutoMergeRules.MAX_PATCH_LENGTH) {
            return stop(AgentOutcome.FAILED, "묶음별 보고서가 너무 길어 전체 결과를 종합할 수 없습니다.")
        }
        val usage = result.usage
        if (usage == null || !usage.complete || usage.models.isEmpty() || usage.models.any { it.estimatedCostUsd == null }) {
            return stop(AgentOutcome.FAILED, "사용한 비용을 확인할 수 없어 분할 리뷰를 중단했습니다.")
        }
        budget = (budget - usage.models.sumOf { checkNotNull(it.estimatedCostUsd) }).setScale(2, RoundingMode.DOWN)
    }
    error("종합 리뷰를 실행하지 못했습니다.")
}

private fun combinedResponse(reports: List<MergeVerdict>): String {
    val grade = reports.mapNotNull { it.grade }.maxOrNull()
    val verdict = when {
        reports.any { it.result == FixResult.HELD || it.grade == null } -> MergeVerdict.HELD
        reports.any { it.result == FixResult.RETURNED } -> MergeVerdict.RETURNED
        else -> MergeVerdict.APPROVED
    }
    return buildString {
        appendLine(reports.last().report)
        if (reports.last().grade == null) appendLine("종합 리뷰의 등급을 확인하지 못했습니다.")
        reports.dropLast(1).forEachIndexed { i, review ->
            if (review.result != FixResult.APPROVED || review.grade == null) {
                appendLine("\n### 묶음 ${i + 1} 검토 결과")
                if (review.grade == null) appendLine("등급을 확인하지 못했습니다.")
                appendLine(review.report)
            }
        }
        if (grade != null) appendLine(MergeVerdict.gradeLine(grade))
        append(verdict)
    }
}

// 저장소는 모델과 한도 종류마다 한 행을 저장합니다.
private fun combine(results: List<AgentResult>): AgentResult {
    val models = results.flatMap { it.usage?.models.orEmpty() }.groupBy { it.model }.map { (model, calls) ->
        val cost: BigDecimal? = if (calls.any { it.estimatedCostUsd == null }) null else calls.sumOf { checkNotNull(it.estimatedCostUsd) }
        ModelUsage(model, calls.sumOf { it.inputTokens }, calls.sumOf { it.outputTokens }, calls.sumOf { it.cacheReadTokens }, calls.sumOf { it.cacheWriteTokens }, cost)
    }
    val quotas = results.flatMap { it.quotas }.groupBy { it.window }.map { (window, calls) ->
        val last = calls.last()
        QuotaUsage(window, calls.first().firstUtilization, last.lastUtilization, last.status, last.resetsAt)
    }
    val usage = AgentUsage(models, results.all { !it.agentStarted || it.usage?.complete == true })
    return with(results.last()) {
        AgentResult(outcome, finalResponse, failureReason, sessionId, cliVersion, image, results.flatMap { it.deniedTools }.distinct(), usage, quotas, results.any { it.agentStarted })
    }
}
