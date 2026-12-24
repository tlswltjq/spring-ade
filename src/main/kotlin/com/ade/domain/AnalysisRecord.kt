package com.ade.domain

import java.math.BigDecimal
import java.time.Instant

// 분석의 id. "ana_" + 16진수 32자.
@JvmInline
value class AnalysisId(val value: String)

// 끊기거나 실패한 분석은 다시 실행하지 않는다. 다시 하려면 새로 맡긴다.
enum class AnalysisStatus {
    // 접수됐고 worker가 꺼내기를 기다린다.
    QUEUED,
    RUNNING,
    // 제안을 냈다. 바꿀 것이 없다는 결과도 여기에 든다.
    SUCCEEDED,
    FAILED,
    // 실행 중에 서버가 멈췄다.
    INTERRUPTED,
}

// 접수한 분석 하나.
class Analysis(
    val id: AnalysisId,
    val repo: String,
    val issueNumber: Int,
    val agentName: String,
    val status: AnalysisStatus,
    val createdAt: Instant,
)

// 저장한 분석과 그 결과. 아직 정해지지 않은 값은 없다.
class AnalysisRecord(
    val analysis: Analysis,
    val agentVersion: Int?,
    val model: String?,
    val resourceName: String?,
    // 그 자원을 고른 이유.
    val resourceReason: String?,
    val startedAt: Instant?,
    // 읽은 commit.
    val commit: String?,
    val summary: String?,
    val failureReason: String?,
    val modelCalls: Int?,
    val toolCalls: Int?,
    val usage: AgentUsage?,
    // 예산에서 뺀 금액.
    val chargedUsd: BigDecimal?,
    val finishedAt: Instant?,
    // 번호는 1부터고, 목록의 순서와 같다.
    val proposals: List<Proposal>,
)

// 꺼내서 RUNNING으로 바꾼 분석.
class ClaimedAnalysis(
    val analysis: Analysis,
    val repository: TargetRepository,
    val assignment: AgentAssignment,
)

class AnalysisSubmission(
    val analysis: Analysis,
    // false면 진행 중이던 분석이다.
    val created: Boolean,
)

// 그 id의 분석이 없다.
class AnalysisNotFoundException : RuntimeException()

// 같은 이슈의 분석이 이미 진행 중이다. 저장소(AnalysisRepository)가 유일 제약 위반을 이 예외로 바꾼다.
class ActiveAnalysisExistsException : RuntimeException()

// 같은 이슈의 분석을 다른 에이전트가 하고 있다. 새로 고른 에이전트를 조용히 버리지 않으려고 거절한다.
class DifferentAnalysisAgentException : RuntimeException()
