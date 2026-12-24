package com.ade.api

import com.ade.application.GetAnalysis
import com.ade.application.SubmitAnalysis
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisRecord
import com.ade.domain.AnalysisSubmission
import java.math.BigDecimal
import java.net.URI
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class AnalysisController(
    private val submitAnalysis: SubmitAnalysis,
    private val getAnalysis: GetAnalysis,
) {
    // 분석을 접수한다. 새로 만들었으면 201, 같은 이슈의 분석이 진행 중이라 그것을 돌려주면 200이다. 그 분석의 에이전트가 다르면 409다.
    @PostMapping("/analyses")
    fun submit(@RequestBody request: AnalysisRequest): ResponseEntity<AnalysisResponse> {
        val repo: String = request.repo?.takeIf { TaskController.REPO.matches(it) } ?: throw InvalidAnalysisRequestException()
        val issue: Int = request.issue?.takeIf { it > 0 } ?: throw InvalidAnalysisRequestException()
        val agent: String = request.agent ?: throw InvalidAnalysisRequestException()

        val submission: AnalysisSubmission = submitAnalysis.execute(repo, issue, agent)

        val body: AnalysisResponse = AnalysisResponse.from(getAnalysis.execute(submission.analysis.id))
        if (!submission.created) return ResponseEntity.ok(body)
        return ResponseEntity.status(HttpStatus.CREATED).location(URI("/analyses/${body.id}")).body(body)
    }

    @GetMapping("/analyses/{id}")
    fun get(@PathVariable id: String): AnalysisResponse = AnalysisResponse.from(getAnalysis.execute(AnalysisId(id)))
}

class AnalysisRequest(
    val repo: String?,
    val issue: Int?,
    // 실행기가 SPRING_AI인 에이전트의 이름.
    val agent: String?,
)

// 아직 정해지지 않은 값은 null이다.
class AnalysisResponse(
    val id: String,
    val repo: String,
    val issue: Int,
    val agent: String,
    val status: String,
    // 이슈를 어떻게 이해했고 왜 이렇게 나눴는지. 바꿀 것이 없다고 보았으면 proposals가 비어 있고 여기에 이유가 있다.
    val summary: String?,
    val proposals: List<ProposalResponse>,
    val failureReason: String?,
    // 읽은 commit.
    val commit: String?,
    val agentVersion: Int?,
    val model: String?,
    val resource: String?,
    // 그 자원을 고른 이유.
    val resourceReason: String?,
    val modelCalls: Int?,
    val toolCalls: Int?,
    val usage: UsageResponse?,
    // 자원의 예산에서 뺀 금액. 쓴 양을 모르면 예약한 금액이다.
    val chargedUsd: BigDecimal?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
) {
    companion object {
        fun from(record: AnalysisRecord) = AnalysisResponse(
            id = record.analysis.id.value,
            repo = record.analysis.repo,
            issue = record.analysis.issueNumber,
            agent = record.analysis.agentName,
            status = record.analysis.status.name,
            summary = record.summary,
            proposals = record.proposals.mapIndexed { index, it -> ProposalResponse(index + 1, it.scope, it.instruction, it.reason, it.evidenceFiles) },
            failureReason = record.failureReason,
            commit = record.commit,
            agentVersion = record.agentVersion,
            model = record.model,
            resource = record.resourceName,
            resourceReason = record.resourceReason,
            modelCalls = record.modelCalls,
            toolCalls = record.toolCalls,
            usage = record.usage?.let { usage -> UsageResponse(usage.complete, usage.models.map { ModelUsageResponse.from(it) }) },
            chargedUsd = record.chargedUsd,
            createdAt = record.analysis.createdAt,
            startedAt = record.startedAt,
            finishedAt = record.finishedAt,
        )
    }
}

class ProposalResponse(
    val number: Int,
    // 이슈 전체를 작업 하나로 맡기자는 것이면 null이다.
    val scope: String?,
    val instruction: String,
    val reason: String,
    val evidenceFiles: List<String>,
)

// 요청 본문의 값이 올바르지 않다.
class InvalidAnalysisRequestException : RuntimeException()
