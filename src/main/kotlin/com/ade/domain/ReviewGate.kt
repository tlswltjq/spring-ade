package com.ade.domain

import java.time.Instant

enum class GateMode { OBSERVE, ENFORCE }

// 저장소 이름은 바뀔 수 있다. 설정은 프로젝트와 GitHub 숫자 ID에 고정한다.
data class ReviewGate(
    val project: String,
    val mode: GateMode = GateMode.OBSERVE,
    val branch: String = "main",
    val approverId: Long,
    val workflow: String = "ci.yml",
    val jobs: Set<String> = setOf("ci", "test-core", "demo", "container", "fault"),
    val actionsAppId: Long = 15368,
    val allowOwnerApproval: Boolean = false,
) {
    init {
        require(project.isNotBlank() && branch.isNotBlank() && approverId > 0 && actionsAppId > 0)
        require(workflow.matches(Regex("[a-zA-Z0-9_.-]+[.]ya?ml")) && jobs.isNotEmpty() && jobs.none { it.isBlank() })
    }
}

enum class GateStatus { QUEUED, IN_PROGRESS, SUCCESS, FAILURE, ACTION_REQUIRED, CANCELLED }

data class ReviewDecision(
    val review: GateStatus,
    val policy: GateStatus,
    val reason: String,
    val needsApproval: Boolean = false,
    val deepFor: String? = null,
    val startReview: Boolean = false,
) {
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    val allowed: Boolean get() = review == GateStatus.SUCCESS && policy == GateStatus.SUCCESS

    companion object {
        fun blocked(reason: String) = ReviewDecision(GateStatus.FAILURE, GateStatus.ACTION_REQUIRED, reason)
        fun waiting(reason: String) = ReviewDecision(GateStatus.QUEUED, GateStatus.QUEUED, reason)

        // reviews는 같은 평가에서 수행한 순서다. 재검토가 시작되면 그 전의 통과를 쓰지 않는다.
        fun of(policy: AutoMergePolicy, files: List<ChangedFile>, reviews: List<TaskFix>, approved: Boolean, manual: Boolean = false): ReviewDecision {
            val rules = AutoMergeRules(policy.copy(scope = MergeScope.DOCUMENTS, protectedPaths = policy.protectedPaths + policy.missingPaths))
            if (files.any { it.patch == null }) return blocked("변경 내용을 읽을 수 없는 파일이 있습니다.")
            rules.findUnreadable(files)?.let { return blocked(it) }
            val first = reviews.indexOfLast { !it.isDeepReview }
            if (first < 0) return waiting("독립 리뷰를 기다립니다.").copy(startReview = true)
            val current = reviews.drop(first)
            val last = current.last()
            if (last.result == null) return ReviewDecision(GateStatus.IN_PROGRESS, GateStatus.QUEUED, "독립 리뷰를 진행합니다.")
            if (current.any { it.result == FixResult.RETURNED }) return blocked("수정 요청이 남았습니다. 수정한 커밋을 올려 주세요.")
            if (current.any { it.isReviewUnfinished || it.grade == null }) return blocked("리뷰 결과나 등급을 확인하지 못했습니다.")
            if (current.any { !it.isReviewPassed }) return ReviewDecision(GateStatus.ACTION_REQUIRED, GateStatus.ACTION_REQUIRED, "결정한 내용을 PR에 남기고 다시 리뷰해야 합니다.")
            val doubt = rules.findDoubt(files)
            if (doubt != null && !last.isDeepReview) return waiting("심층 리뷰를 기다립니다.").copy(deepFor = doubt, startReview = true)
            val grade = current.maxOf { checkNotNull(it.grade) }
            val needs = manual || grade != MergeGrade.T1 || rules.findOutOfScope(files) != null || rules.findBlocker(files) != null
            return when {
                needs && !approved -> ReviewDecision(GateStatus.SUCCESS, GateStatus.ACTION_REQUIRED, "독립 리뷰를 통과했습니다. 최종 결정권자의 병합 승인이 필요합니다.", true)
                else -> ReviewDecision(GateStatus.SUCCESS, GateStatus.SUCCESS, if (needs) "독립 리뷰와 병합 승인을 확인했습니다." else "문서 변경이 독립 리뷰를 통과했습니다.")
            }
        }
    }
}

data class GateContext(
    val repositoryId: Long, val number: Int, val head: String, val branch: String, val base: String,
    val version: Int, val settings: ReviewGate, val appId: Long,
)

data class GateDecision(val actor: Long, val approved: Boolean, val reason: String, val at: Instant)

data class GateDismissal(val actor: Long?, val login: String?, val priorState: String?, val reason: String?, val at: Instant?)

data class GateReview(
    val url: String, val actor: Long?, val login: String, val reason: String, val at: Instant,
    val state: ReviewState, val dismissal: GateDismissal?, val reviewId: Long? = null, val commit: String? = null,
) {
    companion object {
        fun from(remark: Remark, dismissals: Map<Long, GateDismissal>): GateReview {
            val review = checkNotNull(remark.review)
            val dismissal = if (review.state == ReviewState.DISMISSED) dismissals[review.id] else null
            return GateReview(remark.url, remark.author.id, remark.author.login, remark.body.take(1000), remark.writtenAt, review.state, dismissal, review.id, review.commit)
        }
    }
}

data class GateRecord(
    val context: GateContext, val since: Instant, val afterFix: Int, val result: ReviewDecision,
    val reviewNumber: Int? = null, val ci: String? = null, val approval: String? = null,
    val githubReviews: List<GateReview> = emptyList(),
    val owner: Long? = null, val decision: GateDecision? = null, val closed: Boolean = false,
)

data class GateEntry(val id: String, val record: GateRecord, val published: Boolean, val error: String?)
data class GateRun(val id: Long, val name: String, val external: String, val status: String, val conclusion: String?)
data class GateCi(val run: String, val passed: Boolean, val complete: Boolean)

interface GateChecks {
    fun dismissals(repo: RepositoryRef, number: Int): Map<Long, GateDismissal>
    fun ci(repo: RepositoryRef, context: GateContext): GateCi?
    fun protectedByRules(repo: RepositoryRef, context: GateContext): Boolean
    fun shared(repo: RepositoryRef, context: GateContext): Boolean
    fun publish(repo: RepositoryRef, entry: GateEntry)
    fun confirmed(repo: RepositoryRef, entry: GateEntry): Boolean
}
