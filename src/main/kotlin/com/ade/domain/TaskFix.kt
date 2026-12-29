package com.ade.domain

import java.time.Instant

// 이미 연 PR을 고치는 일. CI가 실패했거나, 병합 전 리뷰가 고칠 것을 적었거나, Goal의 PR이 충돌하거나, 사람이 댓글로 시켰을 때 한다. 새 작업을 만들지 않고 PR을 연 작업이 다시 한다.
class TaskFix(
    val taskId: TaskId,
    // 이 작업의 몇 번째 고치기인지. 1부터 센다.
    val number: Int,
    // 고치기 시작한 commit. CI 실패면 실패한 commit이다. PR의 마지막 commit이 이것일 때만 고친다.
    val headCommit: String,
    val cause: FixCause,
    val createdAt: Instant,
    // 아직 끝나지 않았거나, 작업이 FAILED나 CANCELED로 끝났으면 없다.
    val result: FixResult?,
    val finishedAt: Instant?,
    // 병합 전 리뷰에서 agent가 쓴 글이나, 끝내지 못한 이유. 다른 고치기에는 없다.
    val report: String? = null,
    // 병합 전 리뷰어가 매긴 등급. 적지 않았거나 등급을 매기기 전의 리뷰면 없다.
    val grade: MergeGrade? = null,
) {
    // 규칙에 걸려 한 번 더 하는 깊은 리뷰다.
    val isDeepReview: Boolean get() = (cause as? FixCause.MergeReview)?.deepFor != null

    // 병합 전 리뷰를 끝내지 못했다. 리뷰어가 넘긴 것과 다르다. 검증을 통과하지 못했으면 리뷰어를 띄우지도 않는다.
    val isReviewUnfinished: Boolean get() = result == FixResult.HELD && report?.startsWith(FixResult.REVIEW_UNFINISHED) == true

    // 리뷰를 가리는 값. 번호만으로는 모자란다. 백업에서 되살리면 번호가 되감겨, 다른 리뷰의 판정을 이미 알린 것으로 본다.
    val reviewKey: String get() = "review $number $createdAt"

    // 병합 전 리뷰어가 코드는 맞다고 했지만 등급이 높아 사람에게 넘겼다. 이슈에서 승인한 등급이면 묻지 않던 때의 리뷰는 APPROVED로 남아 있다.
    val isReviewEscalated: Boolean get() = cause is FixCause.MergeReview && (result == FixResult.ESCALATED || (result == FixResult.APPROVED && grade?.needsPerson == true))

    // 병합 전 리뷰를 끝내고 사람에게 넘겼다. 리뷰어가 넘긴 것과, 코드는 맞지만 등급이 높은 것이다.
    val isReviewHeld: Boolean get() = isReviewEscalated || (cause is FixCause.MergeReview && result == FixResult.HELD && !isReviewUnfinished)

    // 병합 전 리뷰어가 코드는 맞다고 했다. 등급이 높아 사람에게 넘긴 것도 든다. 등급을 매기기 전의 통과는 치지 않는다.
    val isReviewPassed: Boolean get() = (result == FixResult.APPROVED || result == FixResult.ESCALATED) && grade != null

    // 끝내지 못했지만 다시 리뷰하면 될 수 있다(TaskMover). 리뷰어의 답은 다시 묻지 않는다. 표시가 없는 옛 기록은 까닭을 몰라 다시 하지 않는다.
    val isReviewRepeatable: Boolean get() = result == FixResult.HELD && report?.startsWith(FixResult.REVIEW_REPEATABLE) == true

    // 사람이 댓글로 시켰다. 실패했거나 바꾼 것 없이 끝난 것도 든다.
    val isRequested: Boolean get() = cause is FixCause.ReviewRequest && result != FixResult.DROPPED

    // 사람이 댓글로 시켜 고친 commit을 더했다.
    val isRequestedChange: Boolean get() = cause is FixCause.ReviewRequest && result == FixResult.PUSHED

    // 리뷰어가 통과시켰지만 등급을 알아볼 수 없어 다시 리뷰한다.
    val isReviewUngraded: Boolean get() = result == FixResult.HELD && report?.startsWith("${FixResult.REVIEW_REPEATABLE} ${FixResult.REVIEW_UNGRADED}") == true

    // 리뷰어를 띄우기 전에 서버가 한 검증이 실패했다.
    val isReviewCheckFailed: Boolean get() = result == FixResult.HELD && report?.startsWith("${FixResult.REVIEW_REPEATABLE} ${FixResult.REVIEW_CHECK_FAILED}") == true
}

// 마지막으로 PR의 코드를 고친 뒤의 것. 서버가 기준 branch를 합치거나 충돌을 풀어도 PR의 commit은 바뀌지만, 고친 것은 아니라 앞의 일을 이어서 본다.
// 사람이 더한 commit은 여기서 가리지 않는다. 그런 PR은 스스로 병합하지 않는다(AutoMergeJudge).
fun List<TaskFix>.afterLastChange(): List<TaskFix> = takeLastWhile { it.result != FixResult.PUSHED || it.cause is FixCause.Conflict }

// 왜 고치는지.
sealed class FixCause(
    val kind: FixKind,
) {
    class CiFailure(
        // 실패한 job의 이름. 여럿이면 쉼표로 잇는다.
        val jobs: String,
        // 실패한 job의 로그. 줄인 것이다(FailedJob).
        val log: String,
    ) : FixCause(FixKind.CI) {
        companion object {
            fun of(jobs: List<FailedJob>) = CiFailure(
                jobs = jobs.joinToString { it.name },
                log = jobs.joinToString("\n\n") { "[${it.name}${it.step?.let { step -> " / $step" }.orEmpty()}]\n${it.log ?: "(로그가 없다. CI를 돌리던 컴퓨터가 도중에 멈췄거나, 오래되어 지워졌을 수 있다)"}" },
            )
        }
    }

    // 한꺼번에 여럿을 시켰으면 주소와 쓴 사람은 마지막 것이다.
    class ReviewRequest(
        val url: String,
        val author: String,
        // 이번에 처음 넘기는 글의 주소.
        val remarks: List<String>,
        // agent에 넘길 대화.
        val text: String,
    ) : FixCause(FixKind.REVIEW)

    // 서버가 PR을 병합하기 전에 하는 리뷰(AutoMerger). PR을 고치지 않는다. agent가 파일을 바꿨어도 버린다.
    class MergeReview(
        // 리뷰할 에이전트. 다른 고치기와 달리 작업을 맡은 에이전트가 아니다.
        val reviewer: String,
        // 견준 기준 branch. 밖에서 연 PR에만 적는다. ADE가 연 PR의 기준 branch는 바뀌지 않는다.
        val baseBranch: String? = null,
        // 첫 리뷰를 통과했지만 규칙에 걸려(AutoMergeRules.findDoubt) 더 깊이 보게 된 까닭. 첫 리뷰면 없다.
        val deepFor: String? = null,
    ) : FixCause(FixKind.MERGE_REVIEW) {
        // 지금의 기준 branch와 견준 것인지.
        fun isAgainst(task: Task): Boolean = baseBranch == null || baseBranch == task.baseBranch
    }

    // 병합 전 리뷰어가 고치면 된다고 한 것(FixResult.RETURNED)을 코드를 쓴 에이전트가 고친다. 사람이 시키지 않아도 한 번만 한다(AutoMergeJudge.findUnfixable).
    class Findings(
        // 리뷰한 글.
        val text: String,
    ) : FixCause(FixKind.FINDINGS)

    // Goal의 PR이 기준 branch와 충돌한다. 사람이 시키지 않아도 기준 branch를 합치고 푼다.
    data object Conflict : FixCause(FixKind.CONFLICT)
}

enum class FixKind {
    CI,
    REVIEW,
    MERGE_REVIEW,
    FINDINGS,
    CONFLICT,
}

enum class FixResult {
    // 고친 commit을 PR에 더했다.
    PUSHED,
    // agent가 고칠 것이 없다고 보았다. 예: 가끔 실패하는 테스트였다. 댓글로 물어본 것에 답만 했다.
    NO_CHANGES,
    // 고치기 전에 PR이 끝났거나, 사람이 commit을 더했다.
    DROPPED,
    // 병합 전 리뷰가 병합해도 된다고 보았다.
    APPROVED,
    // 병합 전 리뷰가 코드는 맞다고 보았지만, 매긴 등급이 높아 사람에게 넘겼다(MergeGrade.needsPerson).
    ESCALATED,
    // 병합 전 리뷰가 고치면 병합해도 된다고 보고 고칠 것을 적었다.
    RETURNED,
    // 병합 전 리뷰가 사람에게 넘겼거나, 끝나지 못했다. 끝나지 못한 것의 report는 REVIEW_UNFINISHED로 시작한다.
    HELD,
    ;

    companion object {
        const val REVIEW_UNFINISHED = "리뷰를 완료하지 못했습니다."

        // 다시 하면 될 수 있는 까닭과, 다시 해도 같은 까닭의 처음. 까닭을 따로 저장하지 않아 이 글로 가린다.
        const val REVIEW_REPEATABLE = "$REVIEW_UNFINISHED 다시 시도하면 완료될 수 있습니다."
        const val REVIEW_NOT_REPEATED = "$REVIEW_UNFINISHED 자동으로 다시 시도하지 않습니다."

        // 통과시켰지만 등급을 알아볼 수 없다는 이유의 처음.
        const val REVIEW_UNGRADED = "리뷰어가 병합 가능하다고 판정했지만 변경 등급을 정해진 형식으로 작성하지 않았습니다."

        // 검증을 통과하지 못한 이유의 처음.
        const val REVIEW_CHECK_FAILED = "병합할 커밋이 검증을 통과하지 못했습니다."
    }
}

// 사람이 댓글로 시켜 마지막으로 고친 뒤의 것. 묻기만 했거나 하지 못한 것은 PR을 바꾸지 않아 앞의 일을 이어서 본다.
fun List<TaskFix>.afterRequestedChange(): List<TaskFix> = takeLastWhile { !it.isRequestedChange }

// 리뷰어가 마지막으로 준 답이 고치라는 것이면 그 리뷰. 고쳤어도 다시 리뷰를 마치지 못했으면 남아 있다.
fun List<TaskFix>.findOpenFindings(): TaskFix? =
    lastOrNull { it.cause is FixCause.MergeReview && (it.result == FixResult.APPROVED || it.result == FixResult.RETURNED || it.isReviewHeld) }?.takeIf { it.result == FixResult.RETURNED }

// 그 리뷰가 지적한 것을 보고 고친 commit을 더했는지. CI 실패나 충돌을 고친 것은 아니다.
fun List<TaskFix>.isFixedAfter(review: TaskFix): Boolean = any { it.number > review.number && it.result == FixResult.PUSHED && (it.cause as? FixCause.Findings)?.text == review.report }

// 설정 ade.worker에서 만든다(AdeConfiguration).
class FixPolicy(
    // 작업 하나에서 실패한 것을 스스로 고치는 횟수. PR을 열기 전의 검증(FailedCheckRecorder), 연 뒤의 CI(CiFixStarter), 충돌(ConflictFixStarter)을 따로 센다.
    // 사람이 댓글로 시키면 그 뒤부터 다시 센다. 다 쓰면 사람을 기다린다. 0이면 고치지 않는다. 병합 전 리뷰의 지적은 0이 아니면 한 번 고친다.
    val maxFixes: Int,
) {
    init {
        require(maxFixes >= 0) { "ade.worker.max-fixes는 0 이상이어야 합니다." }
    }
}

// PR이 끝났거나 PR의 마지막 commit이 바뀌어, 하려던 고치기가 필요 없어졌다. reason은 시도의 이유로 남는다.
class FixDroppedException(val reason: String) : RuntimeException(reason)
