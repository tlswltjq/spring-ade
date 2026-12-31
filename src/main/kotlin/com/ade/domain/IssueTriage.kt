package com.ade.domain

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

// 프로젝트의 이슈를 어디까지 자동으로 처리할지.
enum class IssueFlowMode(val label: String) {
    // 이슈를 읽지 않는다.
    OFF("사용 안 함"),

    // 새 이슈를 분류한다. 저장소에 쓸 수 있는 사람이 `ade` 라벨을 붙인 이슈만 작업한다.
    TRIAGE("분류만"),

    // 새 이슈를 분류하고, 저장소에 쓸 수 있는 사람이나 ADE가 등록한 작은 이슈(T1, T2)는 바로 작업한다.
    AUTO("작은 이슈는 자동"),
}

// 프로젝트마다 하나. 저장한 적이 없으면 OFF다.
data class IssueFlowPolicy(
    val mode: IssueFlowMode,
    // 이때부터 등록한 이슈만 분류한다. OFF면 null이다. GitHub의 시각이다.
    val since: Instant? = null,
) {
    companion object {
        val OFF = IssueFlowPolicy(IssueFlowMode.OFF)
    }
}

@JvmInline
value class TriageId(val value: String) {
    companion object {
        fun next() = TriageId("tri_${UUID.randomUUID().toString().replace("-", "")}")
    }
}

// 이슈 하나의 분류. 이슈마다 하나다.
class IssueTriage(
    val id: TriageId,
    val repository: RepositoryRef,
    val issueNumber: Int,
    // 이슈를 등록한 사람의 GitHub 이름.
    val author: String,
    // 저장소에 권한이 있는 사람이나 ADE가 등록했다. 먼저 분류한다.
    val isTrusted: Boolean,
    val status: TriageStatus,
    // 지금까지 모델을 호출한 횟수.
    val attempts: Int,
    // 이때까지 기다렸다가 다시 한다. WAITING에만 있을 수 있다.
    val nextAttemptAt: Instant?,
    // DONE에만 있다.
    val result: TriageResult?,
    // FAILED, CLOSED, SKIPPED면 분류하지 못한 이유, 다시 기다리는 WAITING이면 직전에 하지 못한 이유다.
    val failureReason: String?,
    // GitHub에 라벨을 붙인 때. DONE이나 FAILED인데 null이면 아직 붙이지 않았다.
    val labeledAt: Instant?,
    val createdAt: Instant,
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
    val model: String? = null,
    val estimatedCostUsd: BigDecimal? = null,
    // 닫혀서 넘어갔다가 다시 열려 분류하기로 한 때.
    val revivedAt: Instant? = null,
) {
    // 사람이 확인하거나 답해야 진행할 수 있다.
    val needsPerson: Boolean get() = status == TriageStatus.FAILED || result?.decision?.needsPerson == true

    // 닫힌 사이에 이슈의 내용이 바뀌었을 수 있어, 그 전에 정한 완료 조건은 뺀다.
    fun dropStaleCriteria(asked: List<Inquiry>): List<Inquiry> =
        asked.filterNot { TriageCommentWriter.asksCriteria(it) && it.answer != null && revivedAt?.isAfter(it.answer.answeredAt) == true }

    companion object {
        const val TURNED_OFF = "이슈 자동 처리를 꺼서 분류하지 않았습니다."
        const val ARCHIVED = "답변을 기다리는 사이에 프로젝트를 보관했습니다."
    }
}

enum class TriageStatus(val label: String) {
    WAITING("대기 중"),
    RUNNING("분류 중"),
    DONE("분류 완료"),
    FAILED("분류 실패"),

    // 분류하기 전에 닫혔다. 다시 열면 분류한다.
    CLOSED("분류 안 함"),

    // 기다리는 사이에 이슈 자동 처리를 껐다.
    SKIPPED("분류 안 함"),
}

data class TriageResult(
    val kind: IssueLabel,
    val grade: MergeGrade,
    val decision: TriageDecision,
    // 이슈의 댓글과 화면에 보여 줄 이유. 멘션과 링크는 뺀 글이다.
    val reason: String,
    // 중복이면 그 이슈의 번호.
    val duplicateOf: Int? = null,
    // 사람이 답해야 할 때 고를 것. 첫 번째가 추천이다. 질문(Inquiry)에만 저장하므로, 저장한 분류를 읽으면 비어 있다.
    val options: List<String> = emptyList(),
    // 이슈에 사람이 쓰거나 승인한 완료 조건이 없는지. INTENT.md가 있는 저장소에서만 확인한다(CriteriaChecker).
    val lacksCriteria: Boolean = false,
    // 완료 조건이 없을 때 모델이 쓴 초안. 선택지처럼 저장하지 않는다.
    val criteria: List<String> = emptyList(),
) {
    init {
        require(kind in IssueLabel.KINDS) { "이슈의 종류가 아니다: $kind" }
        require((duplicateOf != null) == (decision == TriageDecision.DUPLICATE)) { "중복일 때만 이슈 번호가 있다" }
    }

    companion object {
        const val REPORT_TITLE = "### 분류 결과:"

        // 분류하다가 담당자에게 묻는 댓글에 적는 말.
        const val QUESTION_NOTICE = "답변을 받으면 이슈를 다시 분류합니다."

        // 분류한 결과를 알리거나 분류하다가 묻는 댓글인지. 서버가 단 댓글(Reply)에만 묻는다.
        fun isReportedIn(reply: String): Boolean = "\n$REPORT_TITLE" in reply || QUESTION_NOTICE in reply
    }
}

// 분류의 결론. 작업할 필요가 없다고 봐도 ADE가 이슈를 닫지는 않는다.
enum class TriageDecision(val label: String) {
    WORK("작업 필요"),
    DUPLICATE("중복된 이슈"),
    ALREADY_DONE("이미 처리됨"),
    OUT_OF_SCOPE("프로젝트의 범위 밖"),
    QUESTION("작업이 아닌 질문"),
    NEEDS_INFO("정보 부족"),
    NEEDS_DECISION("사람의 결정 필요"),

    // 할 일은 분명하지만 완료 조건이 없는 T2 이슈다. 모델이 고르지 않고 CriteriaChecker가 정한다.
    NEEDS_CRITERIA("완료 조건 확인 필요"),
    ;

    // 사람이 답하기 전에는 진행할 수 없다.
    val needsPerson: Boolean get() = this == NEEDS_INFO || this == NEEDS_DECISION || this == NEEDS_CRITERIA
}
