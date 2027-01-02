package com.ade.domain

import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Component

// PR의 제목과 본문을 쓴다. 본문은 저장된 시도에서 만들어, 서버를 다시 켠 뒤에도 같은 내용을 쓸 수 있다.
@Component
class PullRequestWriter {
    // commit 메시지로도 쓴다. PR의 목록과 git log만 보고 무엇을 했는지 알 수 있게 이슈의 제목을 앞에 적는다. 예: 로그인 화면을 고친다 (이슈 #12)
    // issueTitle은 아직 읽지 않았으면 없다.
    fun title(task: Task, issueTitle: String?): String {
        val scope: String = task.scope?.let { " $it" }.orEmpty()
        val subject: String = subjectOf(issueTitle)
        // 번호 앞에 "이슈"를 적는다. 제목이 "fix"로 끝나도 이슈를 닫는 말이 되지 않는다.
        return if (subject.isEmpty()) "이슈 #${task.issueNumber}$scope 작업" else "$subject (이슈 #${task.issueNumber}$scope)"
    }

    // commit의 제목에 쓸 수 있게 고친 이슈나 PR의 제목.
    private fun subjectOf(title: String?): String {
        // 빈칸을 먼저 합친다. 나중에 합치면 "[skip  ci]"가 그때 "[skip ci]"가 된다.
        val line: String = title.orEmpty().replace(BLANKS, " ")
        // commit 메시지에서는 code 안의 것도 사용자를 부른다.
        return MENTION.replace(removeClosingKeywords(allowCi(line)), "@$ZERO_WIDTH_SPACE").trim().shorten(MAX_TITLE_LENGTH)
    }

    // PR을 고친 commit의 메시지. 왜 이렇게 고쳤는지 PR에서 볼 수 있게 agent의 응답을 넣는다. merged는 기준 branch를 합친 commit인지다.
    fun fixMessage(history: TaskHistory, fix: TaskFix, merged: Boolean): String {
        val response: String = quote(history.attempts.last().finalResponse)
        val subject: String = when (fix.cause) {
            is FixCause.CiFailure -> "CI 실패 수정"
            is FixCause.ReviewRequest -> "${if (REVIEW in fix.cause.url) "리뷰" else "댓글"} 요청 사항 반영"
            is FixCause.MergeReview -> error("리뷰는 commit을 만들지 않는다")
            is FixCause.Findings -> "리뷰 지적 사항 수정"
            is FixCause.Conflict -> "충돌 해결"
        }
        val merge: String = if (merged) "기준 브랜치(${history.task.baseBranch}) 병합 및 " else ""
        return "$merge$subject (이슈 #${history.task.issueNumber})\n\n" + response.take(MAX_COMMIT_RESPONSE_LENGTH).dropLastWhile { it.isHighSurrogate() }
    }

    // 고치기가 끝난 뒤 PR에 다는 댓글.
    fun fixReport(fix: TaskFix, result: FixResult, response: String?): String {
        val changed: String = if (result == FixResult.PUSHED) "${verbOf(fix)}하고 커밋을 추가했습니다." else "확인했습니다. 코드는 변경하지 않았습니다."
        return "${describe(fix)} $changed\n\n${quote(response)}"
    }

    fun fixFailure(fix: TaskFix, reason: String?): String =
        "${describe(fix)} ${verbOf(fix)}하지 못했습니다. PR은 변경되지 않았습니다. 다시 요청하려면 `/ade`로 시작하는 댓글이나 Request changes 리뷰를 작성해 주세요.\n\n${fenced(reason ?: UNKNOWN)}"

    fun fixCancellation(fix: TaskFix): String = "${describe(fix)} ${if (fix.cause is FixCause.ReviewRequest) "" else "${verbOf(fix)}하는 작업을 "}취소했습니다. PR은 변경되지 않았습니다. 다시 요청하려면 `/ade`로 시작하는 댓글이나 Request changes 리뷰를 작성해 주세요."

    // ADE가 연 PR을 병합하지 않고 사람에게 넘기는 댓글. 리뷰했으면 판정을 맨 앞에, 리뷰한 글(report)을 맨 뒤에 적는다.
    fun mergeHeld(reason: String, review: TaskFix?, mode: ReviewMode, report: String? = review?.report, guide: String? = null): String = listOfNotNull(
        "${verdictOf(review, mode)} 직접 확인해 주세요.",
        listOfNotNull(review?.grade?.let { "변경 등급: ${it.description}" }, "이유: $reason", guide).joinToString("\n") { "- $it" },
        report?.let { quote(it) },
    ).joinToString("\n\n")

    private fun verdictOf(review: TaskFix?, mode: ReviewMode): String = when {
        review == null || review.isReviewUnfinished -> if (mode == ReviewMode.MERGE) "자동 병합하지 않았습니다." else "판정하지 못했습니다."
        review.isReviewPassed -> "**판정: 병합 가능.**"
        review.result == FixResult.RETURNED -> "**판정: 수정 필요.**"
        else -> "**판정: 담당자 확인 필요.**"
    }

    // ADE가 연 PR을 넘기며, GitHub의 리뷰로 정하는 법을 알린다. 본인이 연 PR은 GitHub가 본인의 Approve를 막는다. 설정 파일에 적은 token으로 PR을 열면 그렇다.
    // mayRequest는 decider가 ADE에 일을 시킬 수 있는지다. unused는 이미 했지만 이 이유를 풀지 못한 Approve다.
    fun approvalGuide(decider: String, author: String?, mayRequest: Boolean, unused: MergeApproval? = null): String {
        val isOwn: Boolean = decider.equals(author, ignoreCase = true)
        val merging: String = if (isOwn) "현재 코드를 그대로 병합하려면 직접 병합해 주세요. 본인이 연 PR에는 GitHub에서 Approve를 남길 수 없습니다." else "현재 코드를 그대로 병합하려면 `$decider`가 이 PR에 Approve 리뷰를 남겨 주세요. ADE가 이어서 병합합니다."
        val fixing: String = when {
            !mayRequest -> "수정이 필요하면 ADE의 운영자가 `/ade`로 시작하는 댓글에 내용을 적어 주세요. ADE가 수정합니다."
            isOwn -> "수정이 필요하면 `/ade`로 시작하는 댓글에 내용을 적어 주세요."
            else -> "수정이 필요하면 Request changes 리뷰에 내용을 적어 주세요. ADE가 수정합니다."
        }
        return listOfNotNull(unused?.let { describeUnused(it) }, "$merging $fixing").joinToString("\n- ")
    }

    private fun describeUnused(approval: MergeApproval): String = "${approval.review.author.login}의 [Approve](${approval.review.url})는 " +
        if (approval.isCurrent) "이 내용을 알리기 전에 남긴 것이라 승인으로 처리하지 않았습니다. 내용을 확인한 뒤 다시 결정해 주세요."
        else "이전 커밋${approval.review.review?.commit?.let { "(${it.take(COMMIT_LENGTH)})" }.orEmpty()}에 남긴 것이라 현재 코드의 승인으로 처리하지 않았습니다."

    // 넘기는 댓글의 뒤에 붙인다. isFixed면 그것을 고친 commit이 있지만 그것을 다시 리뷰하지는 못했다.
    fun openFindings(review: TaskFix, isFixed: Boolean): String =
        "이전 리뷰에서 수정이 필요한 사항이 발견됐습니다. ${if (isFixed) "수정한 커밋을 추가했지만 다시 리뷰하지는 못했습니다." else "ADE가 자동으로 수정하지는 않았습니다."}\n\n${quote(review.report, MAX_FINDINGS_LENGTH)}"

    // 서버가 병합한 뒤 PR에 다는 댓글.
    // review는 통과시킨 마지막 리뷰다. isFixed면 앞의 리뷰에서 지적받아 고친 것이 있다.
    // approval은 최종 결정권자가 Approve해 병합했으면 그것을 적어 둔 질문이다.
    fun merged(review: TaskFix?, isFixed: Boolean, approval: Inquiry? = null): String {
        if (approval != null) return "${approverOf(approval)}의 [Approve](${approval.answer?.url})를 확인하고 병합했습니다."
        val cause: FixCause.MergeReview? = review?.cause as? FixCause.MergeReview
        return listOfNotNull(
            "자동 병합했습니다. 자동 병합 규칙을 충족했고, CI와 `${cause?.reviewer.orEmpty()}`의 리뷰를 통과했습니다.",
            review?.grade?.let { "변경 등급은 ${it.description}입니다." },
            cause?.deepFor?.let { "자동 병합 규칙을 벗어난 항목이 있어 심층 리뷰를 추가로 진행했습니다. $it" },
            "이전 리뷰의 지적 사항은 수정한 뒤 다시 리뷰했습니다.".takeIf { isFixed },
        ).joinToString(" ") + "\n\n${quote(review?.report)}"
    }

    // 서버가 병합한 commit. agent의 응답은 넣지 않는다.
    // 밖에서 연 PR이면 issueTitle은 PR의 제목이다.
    fun mergeTitle(task: Task, issueTitle: String?, number: Int): String =
        if (task.kind == TaskKind.REVIEW) "${subjectOf(issueTitle).ifEmpty { "외부 PR" }} (#$number)" else "${title(task, issueTitle)} (#$number)"

    // approval은 최종 결정권자가 Approve한 것을 적어 둔 질문이다. 규칙에 따라 스스로 병합했으면 없다. 리뷰하지 못한 채 Approve로 병합하면 reviewer가 없다.
    fun mergeMessage(task: Task, reviewer: String?, approval: Inquiry? = null): String =
        if (approval == null) "ADE가 자동 병합 규칙에 따라 병합했습니다.\n\n작업: ${task.id.value}\n리뷰: $reviewer" else outsideMergeMessage(task, reviewer, approval)

    // 밖에서 연 PR을 병합한 commit. question은 최종 결정권자가 병합한다고 답한 질문이다. 묻지 않고 병합했으면 없다.
    fun outsideMergeMessage(task: Task, reviewer: String?, question: Inquiry?): String = listOfNotNull(
        if (question == null) "ADE가 리뷰한 뒤 자동 병합 규칙에 따라 병합했습니다.\n" else "ADE가 최종 결정권자의 승인을 받아 병합했습니다.\n",
        "작업: ${task.id.value}",
        reviewer?.let { "리뷰: $it" },
        question?.let { "병합 승인자: ${approverOf(it)} (${it.id.label})" },
    ).joinToString("\n")

    // 로그인이 없는 서버의 화면에서 답하면 누구인지 적히지 않는다.
    private fun approverOf(question: Inquiry): String? = question.answer?.by ?: question.decider

    // 스스로 병합한 뒤 기준 branch의 CI가 실패했을 때 그 PR에 다는 댓글.
    fun mergeFailed(commit: String, revertUrl: String?, failure: String?): String =
        "이 PR을 병합한 뒤($commit) 기준 브랜치의 CI가 실패해 이 저장소의 자동 병합을 중단했습니다. " +
            (revertUrl?.let { "롤백 PR을 생성했습니다. $it" } ?: "롤백 PR은 생성하지 않았습니다. ${failure.orEmpty()}")

    fun revertTitle(task: Task, issueTitle: String?, number: Int): String = "롤백: ${mergeTitle(task, issueTitle, number)}"

    fun revertMessage(task: Task, issueTitle: String?, number: Int, commit: String): String = "${revertTitle(task, issueTitle, number)}\n\n$commit 커밋의 변경 사항을 되돌립니다."

    // approval은 최종 결정권자가 병합한다고 답한 질문이다. ADE가 스스로 정해 병합했으면 없다.
    fun revertBody(task: Task, number: Int, commit: String, approval: Inquiry?): String =
        "PR #$number 병합 후 `${task.baseBranch}` 브랜치의 CI가 실패했습니다. 해당 PR의 변경 사항($commit)만 되돌립니다.\n\n" +
            approval?.let { "- 병합 승인자: `${approverOf(it)}`\n- ${if (it.answer?.isReview == true) "승인한 리뷰: ${it.answer.url}" else "승인 요청: ${it.id.label}"}\n\n" }.orEmpty() +
            "### 확인이 필요한 사항\n\n" +
            "- #$number 때문에 CI가 실패했다면 이 PR을 병합해 주세요. ADE는 롤백 PR을 자동 병합하지 않습니다.\n" +
            "- 일시적인 실패라면 CI를 다시 실행하고 이 PR을 닫아 주세요.\n" +
            "- 처리가 끝나면 ADE의 프로젝트 화면에서 '판정하고 병합'을 다시 선택해 주세요."

    // 이슈의 댓글로 맡긴 일에 답하는 댓글.
    fun taskAccepted(task: Task, priors: List<PriorTask>, followers: List<Task>, diskShort: Boolean): String {
        // 앞의 작업을 기다리는 동안에는 디스크가 모자란지 아직 상관없다.
        val wait: String = priors.joinToString("") { waitingFor(it) } + (if (priors.count { !it.isDone } > 1) "모두 끝난 뒤에 시작합니다. " else "") + waiting(diskShort && priors.all { it.isDone })
        val moved: String = if (followers.isEmpty()) "" else "중단된 이전 작업을 기다리던 ${followers.map { "#${it.issueNumber}" }.distinct().joinToString(", ")}의 작업은 이제 이 작업이 끝나면 시작합니다. "
        return "작업을 접수했습니다. $wait${moved}완료되면 이 이슈에 결과를 남기겠습니다. (작업 `${task.id.value}`)"
    }

    private fun waitingFor(prior: PriorTask): String {
        val number = "#${prior.task.issueNumber}"
        val closed: Boolean = prior.pullRequestState == PullRequestState.CLOSED
        return when {
            prior.isDone -> "선행 작업인 ${number}의 작업은 이미 완료됐습니다. "
            prior.isStopped -> "${number}의 PR이 병합되면 시작합니다. 현재 ${number}의 작업은 ${if (closed) "PR이 닫혀" else if (prior.task.isUndecided) "변경 없이 끝났지만 정말 변경할 내용이 없는지 확인되지 않아" else if (prior.task.status == TaskStatus.CANCELED) "취소되어" else "실패해"} 중단된 상태입니다. " + when {
                prior.task.isUndecided -> "${continuing(prior.task)} "
                prior.task.scope == null -> "${number}에 `/ade`로 시작하는 댓글을 새로 작성하면, 새로 접수한 작업이 끝난 뒤에 시작합니다. "
                closed -> "해당 PR을 다시 열어 병합하면 시작합니다. "
                else -> "ADE 화면 `/ui/tasks/${prior.task.id.value}`에서 다시 시도하면 이어서 진행합니다. "
            }
            else -> "${number}의 PR이 병합되면 시작합니다.${prior.task.prUrl?.let { " $it" }.orEmpty()} "
        }
    }

    // 바꿀 것이 없는지 확인하지 못한 작업의 뒤를 이어 가려면 할 일.
    private fun continuing(task: Task, isShared: Boolean = false, isAssigned: Boolean = false): String =
        "완료된 것이 맞다면 ADE 화면 `/ui/tasks/${task.id.value}`에서 \"완료로 처리\"를 눌러 주세요." + if (isAssigned) " 작업이 더 필요하면 $LABEL_AGAIN" else if (task.scope == null) " 작업이 더 필요하면 #${task.issueNumber}에 ${if (isShared) "첫 줄이 `/ade 별도 작업`인" else "`/ade`로 시작하는"} 댓글을 새로 작성해 주세요." else ""

    // 이슈만 보는 사람은 왜 시작하지 않는지 알 수 없다.
    private fun waiting(diskShort: Boolean): String = if (diskShort) "현재 서버의 디스크 용량이 부족해 대기 중이며, 용량이 확보되면 시작합니다. " else ""

    fun goalStarted(goal: Goal, mergesByServer: Boolean, diskShort: Boolean): String {
        val merge: String = if (mergesByServer) "자동 병합 규칙을 충족한 PR은 ADE가 병합하고, 나머지는 직접 확인을 요청합니다" else "PR은 직접 병합해야 합니다"
        return "이 이슈를 목표로 접수했습니다. ${waiting(diskShort)}코드를 분석해 이슈로 나누고 순서대로 PR을 생성합니다. $merge. 이슈가 ${goal.limits.issues}개를 넘거나 예상 비용이 ${goal.limits.budgetUsd.stripTrailingZeros().toPlainString()}달러에 도달하면 계속 진행할지 확인을 요청합니다.\n\n" +
            "현재 이슈의 제목과 본문, 직접 작성하신 댓글을 작업 지시로 저장했습니다. 이후에 본문을 수정해도 작업에는 반영되지 않습니다. 지시를 변경하려면 `/ade ` 뒤에 내용을 적은 댓글을 작성하고, 중단하려면 `/ade 중지`라고 작성해 주세요. 목표를 완료하면 결과를 남기고 이 이슈를 닫습니다."
    }

    fun taskRefused(commentUrl: String, reason: String): String = "${requestedBy(commentUrl)} 접수하지 못했습니다. $reason"

    // response는 agent의 마지막 응답이다. 바꿀 것이 없었으면 왜 그런지가 거기에 있다.
    // isShared면 이 이슈에 다른 일도 있어, `/ade`만으로는 다시 맡지 않는다(IssueRequestSubmitter). isAssigned면 댓글이 아니라 `ade` 라벨로 맡긴 작업이다.
    fun taskReport(task: Task, response: String?, isShared: Boolean, isAssigned: Boolean = false): String = when (task.status) {
        TaskStatus.PR_OPENED -> "PR을 생성했습니다. ${task.prUrl}"
        TaskStatus.NO_CHANGES -> noChangeReport(task, response, isShared, isAssigned)
        TaskStatus.CANCELED -> "작업을 취소했습니다. ${askAgain(isShared, isAssigned)}"
        TaskStatus.FAILED -> if (task.failureReason == RestorationSettler.UNKNOWN) forgotten(if (isAssigned) LABEL_AGAIN else "${if (isShared) "첫 줄이 `/ade 별도 작업`인" else "`/ade`로 시작하는"} 댓글을 새로 작성해 주세요.") else "작업을 완료하지 못했습니다. ${askAgain(isShared, isAssigned)}\n\n${fenced(task.failureReason ?: UNKNOWN)}"
        TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.ASKED, TaskStatus.PUSHED -> error("끝나지 않은 작업입니다: ${task.id.value}")
    }

    // 구현 시간이 초과된 작업의 보관 결과. 이슈는 누구나 볼 수 있어 코드, 파일의 경로, 로그는 적지 않는다.
    fun unfinishedReport(change: UnfinishedChange): String {
        val state: String = when (change.status) {
            UnfinishedStatus.STORED -> "보관했습니다. 만료 시각: ${change.expiresAt?.truncatedTo(ChronoUnit.SECONDS)}"
            UnfinishedStatus.NO_CHANGES -> "변경한 내용이 없어 보관하지 않았습니다."
            UnfinishedStatus.REJECTED, UnfinishedStatus.FAILED -> "보관하지 못했습니다. ${change.reason.orEmpty()}"
            UnfinishedStatus.EXPIRED -> "만료되어 삭제했습니다."
            UnfinishedStatus.DELETED -> "삭제했습니다."
        }
        val next: String = if (change.status == UnfinishedStatus.STORED) {
            "프로젝트 관리자가 만료 전에 ADE 화면 `/ui/tasks/${change.taskId.value}/unfinished`에서 patch를 내려받아 검토한 뒤, 테스트를 다시 실행해 주세요."
        } else {
            "이어받을 코드가 없어 작업을 다시 요청해야 합니다."
        }
        return "### 미완성 변경분\n\n- 작업: `${change.taskId.value}`\n- 시도: `${change.attemptId.value}`\n- 보관 상태: $state\n- 테스트 결과: 미확인\n- 다음 조치: $next"
    }

    private fun askAgain(isShared: Boolean, isAssigned: Boolean): String =
        if (isAssigned) "${if (isShared) "이 이슈에 진행 중인 다른 작업이 있습니다. 다시 요청하려면 그 작업이 끝난 뒤" else "다시 요청하려면"} $LABEL_AGAIN"
        else if (isShared) "이 이슈에 진행 중인 다른 작업이 있습니다. 다시 요청하려면 첫 줄에 `/ade 별도 작업`만 적은 댓글을 새로 작성해 주세요." else "다시 요청하려면 `/ade`로 시작하는 댓글을 새로 작성해 주세요."

    // 확인한 만큼만 말한다. agent의 말과 서버가 본 것을 가른다. agent의 글은 맨 뒤에 둔다.
    private fun noChangeReport(task: Task, response: String?, isShared: Boolean, isAssigned: Boolean): String {
        val noChange: NoChange = task.noChange ?: return "확인한 결과 변경할 내용이 없었습니다.\n\n${quote(response)}"
        val result: String = when (noChange.result) {
            NoChangeResult.CONFIRMED -> "요청한 내용이 이미 구현되어 있다고 판단해 코드를 변경하지 않았습니다. 에이전트가 근거로 제시한 파일이 실제로 있고, 해당 파일의 검증 명령도 통과했습니다. 이슈의 요구 사항을 모두 충족하는지는 서버가 확인하지 않았습니다."
            NoChangeResult.UNCHECKED -> "요청한 내용이 이미 구현되어 있다고 판단해 코드를 변경하지 않았습니다. 에이전트가 근거로 제시한 파일은 있지만, 해당 파일에 맞는 검증 명령이 없어 동작을 확인하지는 못했습니다."
            NoChangeResult.EXPLAINED -> "코드를 변경하지 않고 답변만 작성했습니다. 답변이 맞는지는 직접 확인해 주세요."
            NoChangeResult.UNCONFIRMED -> "코드 변경 없이 작업이 끝났지만, 정말 변경할 내용이 없는지 확인하지 못했습니다."
            NoChangeResult.ACCEPTED -> "담당자가 확인하고 완료로 처리했습니다."
        }
        val said: String? = AgentNoChange.remove(response)
        // 정한 모양 안에만 적었으면 위에서 함께 빠졌다.
        val reason: String? = noChange.reason?.takeUnless { it in said.orEmpty() }
        val report: String = listOfNotNull(
            result,
            "이 작업이 끝나야 시작할 수 있는 후속 작업은 대기합니다. ${continuing(task, isShared, isAssigned)}".takeIf { task.isUndecided },
            fenced(noChange.note),
            noChange.evidence.ifEmpty { null }?.joinToString("\n", prefix = "에이전트가 제시한 근거:\n\n") { "- ${inOneLine(it)}" },
            reason?.let { "에이전트가 설명한 이유: ${inOneLine(it)}" },
        ).joinToString("\n\n")
        return if (reason != null && said.isNullOrBlank()) report else "$report\n\n${quote(said, minOf(MAX_RESPONSE_LENGTH, MAX_REPORT_LENGTH - report.length))}"
    }

    fun analysisAccepted(submission: AnalysisSubmission, diskShort: Boolean): String {
        val id: String = submission.analysis.id.value
        return if (submission.created) "이슈 분석을 접수했습니다. ${waiting(diskShort)}완료되면 이 이슈에 결과를 남기겠습니다. (분석 `$id`)"
        else "이 이슈는 이미 분석 중입니다. 완료되면 이 이슈에 결과를 남기겠습니다. 분석이 시작된 뒤에 작성한 내용은 반영되지 않을 수 있습니다. (분석 `$id`)"
    }

    fun analysisReport(record: AnalysisRecord): String = when (record.analysis.status) {
        AnalysisStatus.SUCCEEDED -> analysisResult(record)
        AnalysisStatus.CANCELED -> "분석을 취소했습니다. $ANALYZE_AGAIN"
        AnalysisStatus.FAILED, AnalysisStatus.INTERRUPTED -> if (record.failureReason == RestorationSettler.UNKNOWN) forgotten("`/ade 분석`이라고 새로 작성해 주세요.") else "분석을 완료하지 못했습니다. $ANALYZE_AGAIN\n\n${fenced(record.failureReason ?: UNKNOWN)}"
        AnalysisStatus.QUEUED, AnalysisStatus.RUNNING -> error("끝나지 않은 분석입니다: ${record.analysis.id.value}")
    }

    // 백업한 뒤에 끝내고 이미 답했을 수 있다. 그 답을 뒤집는 말로 들리지 않게 한다.
    private fun forgotten(again: String): String =
        "서버를 백업에서 복구해 이 작업의 결과를 확인할 수 없습니다. 위에 이미 결과를 남긴 댓글이 있다면 그 내용이 맞습니다. 없다면 $again"

    // 하는 법을 먼저 적는다. 모델이 쓴 글에 닫지 않은 code block이 있어도 가려지지 않는다.
    // mentions는 GitHub가 알려 줄 사람의 이름이다. note는 질문 뒤에 덧붙일 글이다.
    // removal은 답변 없이 needs-human 라벨만 떼면 무엇을 할지다. 여기에 알린 대로 한다(LabelAnswerer).
    fun inquiryAsked(inquiry: Inquiry, mentions: List<String> = emptyList(), note: String? = null, removal: UnansweredRemoval = UnansweredRemoval.HAND_OVER, guide: String? = null): String = buildString {
        val label: String = inquiry.id.label
        append(mention(mentions))
        append("**$label. 답변이 필요합니다.** ${if (inquiry.subject is InquirySubject.Triage) "${TriageResult.QUESTION_NOTICE} 그때까지 이 이슈의 작업은 시작하지 않고, 다른 이슈는 계속 진행합니다." else "답변을 받을 때까지 이 작업은 대기하고, 다른 작업은 계속 진행합니다."}\n\n")
        append(if (inquiry.isAnsweredByLabel) waysToAnswer(inquiry, removal) else commandsToAnswer(inquiry, guide))
        // 닫지 않은 주석이 뒤의 선택지를 가리지 않게 한다.
        append(quote(inquiryText(inquiry.content)).replace("<!--", "&lt;!--"))
        note?.let { append("\n\n$it") }
    }

    private fun waysToAnswer(inquiry: Inquiry, removal: UnansweredRemoval): String = with(inquiry.content) {
        val label: String = inquiry.id.label
        val choosing: String = if (options.isEmpty()) "" else " 선택지를 고르려면 번호를 적고, 조건이 있으면 다음 줄에 적어 주세요. (예: `${recommended ?: 1}`)"
        "1. 답변을 댓글로 작성해 주세요.$choosing 답변을 기다리는 질문이 여러 개면 `$label ${if (options.isEmpty()) "답변 내용" else "${recommended ?: 1}"}`처럼 질문의 번호를 앞에 적어 주세요.\n" +
            "2. 댓글을 작성한 뒤 $NEEDS_HUMAN 라벨을 떼 주세요. 라벨을 떼면 댓글을 읽고 이어서 진행합니다.\n\n" +
            "${unanswered(removal, recommended)} ADE 화면에서도 답변할 수 있습니다.\n\n"
    }

    private fun unanswered(removal: UnansweredRemoval, recommended: Int?): String = when (removal) {
        UnansweredRemoval.FOLLOW_RECOMMENDATION -> recommendation(checkNotNull(recommended))
        UnansweredRemoval.HAND_OVER -> HANDOVER
        UnansweredRemoval.ASK_AGAIN -> "목표의 질문은 댓글 없이 라벨만 떼면 라벨을 다시 붙입니다."
    }

    // 질문의 댓글에서, 라벨만 떼면 이 번호로 진행한다고 알렸는지.
    fun tellsRecommendation(body: String, number: Int): Boolean = tells(body, recommendation(number))

    private fun recommendation(number: Int): String = "댓글 없이 라벨만 떼면 추천한 ${number}번으로 진행합니다."

    // 질문의 댓글에서, 라벨만 떼면 그 사람에게 넘긴다고 알렸는지.
    fun tellsHandover(body: String): Boolean = tells(body, HANDOVER)

    // 답하는 방법은 질문의 제목(###)보다 앞에 적는다. 그 뒤는 모델이 쓴 글이라, 같은 문장이 있어도 서버가 알린 것이 아니다.
    private fun tells(body: String, sentence: String): Boolean = sentence in body.substringBefore("\n### ")

    // 댓글 없이 라벨을 뗀 사람에게 넘겼다. 작업을 취소했으면 다시 맡기는 방법은 그 작업을 취소했다는 댓글이 알린다.
    fun handedOver(login: String, questions: List<Inquiry>): String = buildString {
        val isTriage: Boolean = questions.all { it.subject is InquirySubject.Triage }
        append("`$login`님이 댓글 없이 $NEEDS_HUMAN 라벨을 떼어 `$login`님을 담당자로 지정했습니다. ADE는 질문(${questions.joinToString(", ") { it.id.label }})을 취소하고, ")
        append(if (isTriage) "이 이슈를 더 분류하거나 시작하지 않습니다." else "질문한 작업을 취소합니다.")
        if (isTriage) append("\n\nADE에 다시 맡기려면 담당자를 해제한 뒤 $LABEL_AGAIN")
    }

    // 댓글 없이 라벨을 뗐지만, 질문을 본 뒤에 붙인 `ade` 라벨이 있어 사람에게 넘기지 않았다.
    fun leftToAde(login: String, labeler: String, questions: List<Inquiry>): String =
        "`$login`님이 댓글 없이 $NEEDS_HUMAN 라벨을 뗐습니다. 질문한 뒤에 `$labeler`님이 붙인 `ade` 라벨이 있어 담당자로 지정하지 않았습니다. " +
            "질문(${questions.joinToString(", ") { it.id.label }})을 취소하고, 답변 없이 작업을 시작합니다."

    private fun commandsToAnswer(inquiry: Inquiry, guide: String?): String = buildString {
        val label: String = inquiry.id.label
        val recommended: Int = inquiry.content.recommended ?: 1
        guide?.let { append("- $it\n") }
        if (inquiry.content.options.isNotEmpty()) append("- 선택지를 고르려면 여기에 `/ade $label $recommended`처럼 번호만 적은 댓글을 작성해 주세요. 번호 뒤에 다른 내용을 적으면 선택이 아니라 직접 작성한 답변으로 처리합니다. 선택지에 조건을 덧붙이려면 ADE 화면에서 답변해 주세요.\n")
        append("- ${if (inquiry.content.options.isEmpty()) "답변하려면" else "다른 의견이 있으면"} `/ade $label` 뒤에 내용을 적어 주세요. 가장 먼저 받은 답변 하나만 반영합니다.${inquiry.decider?.let { " 여기에서는 `$it`의 답변만 받습니다." }.orEmpty()}\n- ADE 화면에서도 답변할 수 있습니다.\n\n")
    }

    // PR을 병합할지 GitHub의 리뷰로 정하는 법. 본인이 연 PR은 GitHub가 본인의 Approve와 Request changes를 막는다.
    fun reviewGuide(decider: String, author: String?): String =
        if (decider.equals(author, ignoreCase = true)) "본인이 연 PR에는 GitHub에서 Approve나 Request changes를 남길 수 없습니다. 아래 방법으로 답변하거나 PR을 직접 병합해 주세요."
        else "현재 코드를 병합하려면 이 PR에 Approve 리뷰를, 수정이 필요하면 Request changes 리뷰를 남겨 주세요. 조건이 있으면 Approve하지 말고 Request changes에 적어 주세요."

    // 묻기 전에 한 Approve를 승인으로 처리했다. 무엇을 확인한 것으로 보았는지 알 수 있게 이유를 적는다.
    fun approvalRecorded(inquiry: Inquiry): String {
        val answer: InquiryAnswer = checkNotNull(inquiry.answer)
        return "${answer.by}의 [Approve](${answer.url})를 병합 승인으로 처리했습니다. 순서가 되면 ADE가 병합합니다.\n\n승인이 필요했던 이유:\n\n${quote(inquiry.content.background)}".replace("<!--", "&lt;!--")
    }

    // 댓글의 맨 앞에서 이름을 부른다. 부를 사람이 없으면 빈 글이다.
    fun mention(names: List<String>): String = if (names.isEmpty()) "" else names.joinToString(" ", postfix = " ") { "@$it" }

    // agent에게 넘길 때도 쓴다.
    fun inquiryText(content: InquiryContent): String = buildString {
        append("### ${content.question}")
        content.background?.let { append("\n\n$it") }
        if (content.options.isNotEmpty()) append("\n\n" + content.options.mapIndexed { index, option -> "${index + 1}. $option${if (index + 1 == content.recommended) " (추천)" else ""}" }.joinToString("\n"))
        content.reason?.let { append("\n\n${if (content.recommended != null) "추천 이유: " else ""}$it") }
    }

    // 어디에서 답했든 질문을 단 곳에 남긴다. note는 어떻게 받은 답인지다.
    fun inquiryAnswered(inquiry: Inquiry, note: String? = null): String =
        "${note ?: "${inquiry.id.label}에 대한 답변을 확인했습니다."} ${if (inquiry.subject is InquirySubject.Triage) "답변을 반영해 이슈를 다시 분류합니다." else "이어서 진행합니다."}\n\n${answerOf(inquiry)}"

    fun inquiryWithdrawn(inquiry: Inquiry): String =
        if (inquiry.subject is InquirySubject.Triage) "${inquiry.id.label}에는 답변하지 않으셔도 됩니다. 이 이슈의 작업을 이미 접수했거나, 이슈를 닫았거나, 이슈 자동 처리를 껐습니다."
        else if (inquiry.decider == null) "${inquiry.id.label}에는 답변하지 않으셔도 됩니다. 질문했던 작업이 끝났거나 취소됐습니다." else "대기 중이던 승인 요청(${inquiry.id.label})을 취소했습니다. 요청한 뒤에 PR이나 작업의 상태가 바뀌었습니다. 결정이 필요한 사항이 남아 있으면 새로 요청합니다."

    private fun answerOf(inquiry: Inquiry): String {
        val answer: InquiryAnswer = checkNotNull(inquiry.answer)
        return quote(listOfNotNull(answer.option?.let { "$it." }, answer.text).joinToString(" "))
    }

    // 답을 받지 않은 댓글에 단다. answers가 시킨 것에 답한 것으로 보지 않게 다르게 적는다.
    fun answerRefused(commentUrl: String, reason: String): String = "[댓글]($commentUrl)의 답변을 반영하지 않았습니다. $reason"

    // 답을 받지 않은 이유. 받았으면 부르지 않는다.
    fun answerRefusal(remark: InquiryRemark): String = when (remark) {
        is InquiryRemark.Answer -> error("받을 수 있는 답입니다: ${remark.inquiry.id.label}")
        is InquiryRemark.Closed -> with(remark.inquiry) {
            val refused: String = if (answer == null) "${id.label}의 작업이 끝나거나 취소되어 답변하지 않으셔도 됩니다." else "${id.label}에는 이미 답변을 받았으며, 답변은 변경할 수 없습니다. 먼저 받은 답변은 다음과 같습니다.\n\n${answerOf(this)}"
            listOfNotNull(refused, openQuestions(remark.open)).joinToString("\n\n")
        }
        is InquiryRemark.Unusable -> with(remark.inquiry) {
            when (remark.problem) {
                AnswerProblem.EMPTY -> "답변 내용이 비어 있습니다. ${howToAnswer(this)}"
                AnswerProblem.NO_SUCH_OPTION -> "${id.label}의 선택지는 1번부터 ${content.options.size}번까지입니다. ${howToAnswer(this)}"
                AnswerProblem.TOO_LONG -> "답변은 ${InquiryAnswer.MAX_LENGTH}자까지 작성할 수 있습니다. 내용을 줄여서 다시 작성해 주세요."
            }
        }
        is InquiryRemark.NotHere -> listOfNotNull("해당 번호의 질문이 여기에 없습니다.", openQuestions(remark.open)).joinToString(" ")
        is InquiryRemark.Unclear -> listOfNotNull("어느 질문에 대한 답변인지 확인할 수 없습니다.", openQuestions(remark.open)).joinToString(" ")
    }

    // 답을 기다리는 곳에 답이 아닌 것을 시킨 댓글에 단다. PR에 시킨 것은 뒤에 하므로(ReviewFixStarter) answers가 답한 것으로 보지 않게 적는다.
    fun answerNeeded(comment: PostedComment, open: List<Inquiry>): String =
        "[댓글](${comment.remark.url})은 질문에 대한 답변으로 처리하지 않았습니다. ${openQuestions(open)}\n\n" +
            if (comment.isPullRequest) if (open.all { it.decider != null }) "GitHub의 Approve나 Request changes 리뷰로도 답변할 수 있습니다. 다시 리뷰를 요청하려면 그 내용을 답변으로 작성해 주세요." else "댓글로 요청한 작업은 답변을 기다리는 작업이 끝난 뒤에 진행합니다." else "댓글로 요청한 작업은 접수하지 않았습니다. 답변 없이 새로 요청하려면 ADE 화면에서 대기 중인 작업을 취소한 뒤 댓글을 다시 작성해 주세요."

    private fun openQuestions(open: List<Inquiry>): String? {
        val first: Inquiry = open.firstOrNull() ?: return null
        return "현재 답변을 기다리는 질문은 ${open.joinToString(", ") { it.id.label }}입니다. ${howToAnswer(first)}"
    }

    private fun howToAnswer(inquiry: Inquiry): String {
        val label: String = inquiry.id.label
        if (inquiry.isAnsweredByLabel) return "답변을 댓글로 새로 작성한 뒤 $NEEDS_HUMAN 라벨을 떼 주세요."
        return if (inquiry.content.options.isEmpty()) "`/ade $label` 뒤에 답변을 적은 댓글을 새로 작성해 주세요." else "`/ade $label ${inquiry.content.recommended ?: 1}`처럼 번호를 적거나 `/ade $label` 뒤에 내용을 적은 댓글을 새로 작성해 주세요."
    }

    // 화면은 서버를 켠 컴퓨터에서만 열린다. 밖에서도 결과를 볼 수 있게 모두 적는다.
    private fun analysisResult(record: AnalysisRecord): String = buildString {
        val screen = "ADE 화면 `/ui/analyses/${record.analysis.id.value}`"
        appendLine(
            when {
                record.proposals.isNotEmpty() && record.questions.isNotEmpty() ->
                    "분석을 완료했습니다. 작업 제안 ${record.proposals.size}개와 먼저 결정해야 할 사항 ${record.questions.size}개가 있습니다. 아직 시작한 작업은 없습니다. ${screen}에서 답변한 뒤 진행할 작업을 선택해 주세요."
                record.proposals.isNotEmpty() -> "분석을 완료했습니다. 작업 제안이 ${record.proposals.size}개 있습니다. 아직 시작한 작업은 없습니다. ${screen}에서 진행할 작업을 선택해 주세요."
                record.questions.isNotEmpty() -> "분석을 완료했습니다. 아래 사항이 어떻게 결정되는지에 따라 작업이 달라져 아직 작업으로 나누지 않았습니다. 이슈에 답변을 작성한 뒤 `/ade 분석`이라고 새로 작성하거나, ${screen}에서 답변하고 분석을 이어서 진행해 주세요."
                else -> "분석을 완료했습니다. 진행할 작업이 없다고 판단했습니다."
            },
        )
        // 모델이 쓴 글은 하나로 이어 한 번에 다듬는다. 나눠서 하면 앞에서 닫지 않은 code block이 뒤의 글을 code로 만들거나, 뒤에서 닫힌다.
        append("\n${quote(analysisText(record))}")
    }

    private fun analysisText(record: AnalysisRecord): String = buildString {
        appendLine("${record.summary}\n")
        record.questions.forEach {
            val question: Question = it.question
            appendLine("### 결정이 필요한 사항 ${it.number}\n\n${question.text}\n")
            question.options.forEachIndexed { index, option -> appendLine("${index + 1}. $option${if (index + 1 == question.recommended) " (추천)" else ""}") }
            appendLine("\n추천 이유: ${question.reason}\n")
        }
        record.proposals.forEach {
            val proposal: Proposal = it.proposal
            appendLine("### 작업 제안 ${it.number}: ${proposal.scope?.let { scope -> "`$scope`" } ?: "이슈 전체"}\n\n${proposal.instruction}\n\n이 단위로 나눈 이유: ${proposal.reason}\n")
            if (proposal.after != null) appendLine("선행 작업: 제안 ${proposal.after}번을 먼저 병합해야 합니다.\n")
        }
    }.trim()

    private fun describe(fix: TaskFix): String = when (val cause: FixCause = fix.cause) {
        is FixCause.CiFailure -> "CI 실패(${cause.jobs.replace("`", "")})를"
        is FixCause.ReviewRequest -> requestedBy(cause.url)
        is FixCause.MergeReview -> "병합 전 리뷰를"
        is FixCause.Findings -> "병합 전 리뷰의 지적 사항을"
        is FixCause.Conflict -> "기준 브랜치와의 충돌을"
    }

    private fun verbOf(fix: TaskFix): String = when (fix.cause) {
        is FixCause.CiFailure, is FixCause.Findings -> "수정"
        is FixCause.ReviewRequest -> "처리"
        is FixCause.MergeReview -> "진행"
        is FixCause.Conflict -> "해결"
    }

    private fun requestedBy(url: String): String = "[${if (REVIEW in url) "리뷰" else "댓글"}]($url)로 요청한 작업을"

    // 서버가 단 글이 그 댓글로 시킨 것을 어떻게 했는지 답한 것인지.
    // 저장소의 이름이 바뀐 뒤에도 알아보게 주소에서 이름을 빼고 견준다.
    fun answers(reply: String, url: String): Boolean = REQUESTED_BY.findAll(reply).any { Remark.keyOf(it.groupValues[1]) == Remark.keyOf(url) }

    // answers가 답한 것으로 보지 않게 다르게 적는다.
    fun fixForgotten(urls: List<String>): String =
        "서버를 백업에서 복구해 아래 댓글로 요청한 작업이 처리됐는지 확인할 수 없습니다. 처리되지 않은 작업이 있으면 `/ade`로 시작하는 댓글을 새로 작성해 주세요.\n\n" + urls.joinToString("\n") { "- $it" }

    private fun reasonForNoChecks(verification: Verification?): String = when {
        verification?.skip == CheckSkip.NONE_CONFIGURED -> "실행한 검증이 없습니다. 저장소 설정에 검증 명령이 등록되어 있지 않습니다."
        verification?.skip == CheckSkip.NO_MATCH -> "실행한 검증이 없습니다. 변경된 파일 ${verification.changedFiles}개에 해당하는 검증 명령이 저장소 설정에 없습니다."
        verification?.checks?.isNotEmpty() == true -> "실행한 검증이 없습니다. 검증을 실행할 폴더가 삭제됐습니다."
        else -> "실행한 검증이 없습니다."
    }

    // closesIssue면 이 PR을 병합할 때 GitHub가 이슈를 닫게 한다.
    fun body(history: TaskHistory, closesIssue: Boolean = false): String {
        val task: Task = history.task
        val attempt: AttemptRecord = history.attempts.last()
        return buildString {
            appendLine("이슈 #${task.issueNumber}${task.scope?.let { "의 `$it` 범위" }.orEmpty()}에 대한 PR입니다. ${if (closesIssue) "이 PR을 병합하면 이슈도 닫힙니다.\n\nCloses #${task.issueNumber}" else "이 PR을 병합해도 이슈는 자동으로 닫히지 않습니다."}\n")

            appendLine("### 자동 검증\n")
            if (attempt.checks.isEmpty()) {
                appendLine("${reasonForNoChecks(attempt.verification)}\n")
            } else {
                appendLine("ADE 서버가 다음 명령을 실행했고 모두 통과했습니다.\n")
                attempt.checks.forEach { appendLine("- `${it.directory}`: `${it.command}`") }
                if (attempt.checks.all { CheckCommands.runsNoCode(it.command) }) appendLine("\n파일이 있는지만 확인하는 명령입니다. 코드를 실행해 검증하지는 않았습니다.")
                appendLine()
            }

            val decided: List<Inquiry> = history.inquiries.filter { it.answer != null }
            if (decided.isNotEmpty()) {
                appendLine("### 담당자가 결정한 사항\n")
                decided.forEach { appendLine("- ${it.id.label}. ${inOneLine(it.content.question)} → **${inOneLine(checkNotNull(it.answer).text.replace("\n${AnswerText.ADDED}", ", ${AnswerText.ADDED}"))}**${it.answer.by?.let { by -> " (`$by`)" }.orEmpty()}") }
                appendLine()
            }

            // 리뷰할 때마다 볼 필요는 없어 접어 둔다. 접은 곳에 agent가 쓴 글은 넣지 않는다. 닫는 태그가 섞이면 뒤의 내용까지 가려진다.
            appendLine("<details>\n<summary>실행 정보</summary>\n")
            appendLine("- 작업: `${task.id.value}`")
            appendLine("- 에이전트: ${attempt.agentName}${attempt.agentVersion?.let { " 버전 $it" }.orEmpty()} (`${attempt.model}`)")
            appendUsage(attempt.usage)
            val repairs: Int = history.attempts.count { it.checkFailure != null }
            if (repairs > 0) appendLine("- 검증에 실패해 ${repairs}번 수정했습니다. 위 토큰은 마지막 시도의 사용량입니다.")
            appendLine("\n</details>\n")

            // agent가 쓴 글은 맨 뒤에 둔다. 닫지 않은 code block이 있어도 위의 내용이 깨지지 않는다.
            appendLine("---\n\n작업한 에이전트가 작성한 설명입니다.\n")
            append(quote(AgentNoChange.remove(attempt.finalResponse)))
        }
    }

    private fun StringBuilder.appendUsage(usage: AgentUsage?) {
        if (usage == null) {
            appendLine("- 토큰: 사용량을 확인하지 못했습니다.")
            return
        }
        usage.models.forEach {
            appendLine("- 토큰(`${it.model}`): 입력 ${it.inputTokens}, 출력 ${it.outputTokens}, 캐시 읽기 ${it.cacheReadTokens}, 캐시 쓰기 ${it.cacheWriteTokens}")
        }
        if (!usage.complete) appendLine("- 일부 사용량이 집계되지 않아 실제 토큰은 더 많을 수 있습니다.")
    }

    // 목록의 한 줄에 넣는다. 닫지 않은 표시가 그 뒤의 글을 깨뜨리지 않게 code와 강조의 표시를 뺀다. 끝난 Goal의 요구 사항(GoalIssueWriter)에도 쓴다.
    fun inOneLine(text: String): String = quote(text.replace(Regex("[`*\\s]+"), " ").trim())

    // agent나 사람이 쓴 글이 사용자를 부르거나, 이슈를 닫거나, CI를 건너뛰게 하지 않도록 고친다. 너무 길면 자른다. Goal의 이슈(GoalIssueWriter)에도 쓴다.
    fun quote(response: String?, limit: Int = MAX_RESPONSE_LENGTH): String {
        if (response.isNullOrBlank()) return "(없음)"
        val safe: String = MENTION_OR_CODE.replace(removeClosingKeywords(allowCi(response))) {
            // 닫지 않은 code block은 GitHub가 글의 끝보다 먼저 끝낼 수 있다. 예: 목록 안에서 열었으면 그 항목이 끝날 때. 그 뒤의 글이 사용자를 부르지 않게 한다.
            if (it.groups["open"] == null) if (it.value == "@") "@$ZERO_WIDTH_SPACE" else it.value
            else MENTION.replace(it.value, "@$ZERO_WIDTH_SPACE")
        }
        // 글자 하나(surrogate pair)의 가운데를 자르지 않는다. 반쪽이 남으면 GitHub가 요청을 거절한다.
        return if (safe.length <= limit) safe else safe.take(limit).dropLastWhile { it.isHighSurrogate() } + "\n\n(내용이 길어 이후는 생략했습니다)"
    }

    // commit 메시지에 있으면 GitHub가 CI를 돌리지 않는 표시를 풀어 둔다. PR 본문도 병합할 때 commit 메시지가 될 수 있다.
    private fun allowCi(text: String): String = SKIP_CI.replace(text) { "${it.value.first()}$ZERO_WIDTH_SPACE${it.value.drop(1)}" }

    // 단어를 지우면 그 앞의 단어가 새로 이슈 번호 앞에 올 수 있다. 예: "fix: closes #12". 더 지울 것이 없을 때까지 한다.
    private tailrec fun removeClosingKeywords(text: String): String {
        val removed: String = CLOSING_KEYWORD.replace(text, "")
        return if (removed == text) text else removeClosingKeywords(removed)
    }

    companion object {
        private const val COMMIT_LENGTH = 7
        private const val UNKNOWN = "원인을 확인하지 못했습니다."
        private val NEEDS_HUMAN = "`${IssueLabel.NEEDS_HUMAN.text}`"
        private const val HANDOVER = "댓글 없이 라벨만 떼면 라벨을 뗀 분을 담당자로 지정하고, ADE는 이 질문과 질문한 작업을 취소합니다."
        private const val LABEL_AGAIN = "이슈에 `ade` 라벨을 다시 붙여 주세요. 이미 붙어 있으면 뗐다가 다시 붙이면 됩니다. 이슈가 열려 있고 담당자가 없어야 하며, ADE의 '이슈 자동 처리'가 켜져 있어야 합니다."
        private const val ANALYZE_AGAIN = "다시 요청하려면 `/ade 분석`이라고 새로 작성해 주세요."

        // PR 본문과 댓글은 65536자까지다.
        private const val MAX_RESPONSE_LENGTH = 50_000

        // 다른 글의 뒤에 붙일 때. 둘을 더해도 GitHub의 한도(65,536자)를 넘지 않는다.
        private const val MAX_FINDINGS_LENGTH = 10_000

        // 서버가 본 것까지 더한 댓글. 앞에 붙는 표시(Reply)와 잘랐다는 말의 자리를 남긴다.
        private const val MAX_REPORT_LENGTH = 65_000
        private const val MAX_COMMIT_RESPONSE_LENGTH = 5_000

        // GitHub의 목록에서 한 줄에 보일 만큼. PR의 제목은 256자까지다.
        private const val MAX_TITLE_LENGTH = 100
        // 특수한 빈칸과 제어 문자도 센다. git은 NUL이 든 메시지를 받지 않는다.
        private val BLANKS = Regex("[\\s\\p{Z}\\p{Cc}]+")

        // "@Service"처럼 쓴 글이 같은 이름의 GitHub 사용자에게 알림을 보내지 않게 끼워 넣는다.
        private const val ZERO_WIDTH_SPACE = '\u200B'

        // 앞에서 맡지 못했거나 했다고 답한 댓글. requestedBy의 글과 같아야 한다. 뒤의 것은 전에 쓰던 글이다. 이미 PR에 달린 답을 알아보지 못하면 같은 작업을 다시 한다.
        // GitHub의 리뷰를 가리키는 주소에 있다.
        const val REVIEW = "#pullrequestreview-"

        private val REQUESTED_BY = Regex("""\[(?:댓글|리뷰)]\(([^)\s]+)\)로 (?:요청한 작업을|시킨 것을)""")

        private val SKIP_CI = Regex("""\[(?:skip ci|ci skip|no ci|skip actions|actions skip)]|skip-checks:\s*true""", RegexOption.IGNORE_CASE)

        // 이슈 번호 앞에서 이슈를 닫는 단어. 예: "Fixes #12", "closes: owner/name#12", "**Resolved** https://github.com/owner/name/issues/12"
        // code 안에 있어도 지운다. GitHub가 code로 보는 곳을 정확히 가려내기 어렵고, 지워도 잃는 것이 없다.
        private val CLOSING_KEYWORD = Regex(
            """(?<![A-Za-z0-9])(?:(?<mark>\*\*|__|\*|_)KEYWORD:?\k<mark>:?|KEYWORD:?)\s*"""
                .replace("KEYWORD", "(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)") +
                """(?=[*_\[(<]*(?:(?:[\w.-]+/[\w.-]+)?#|GH-|https?://github\.com/[\w.-]+/[\w.-]+/issues/)\d)""",
            RegexOption.IGNORE_CASE,
        )

        // code는 GitHub도 사용자를 부르지 않고 글자 그대로 두므로 먼저 찾아 건너뛴다. 여는 줄에 backtick이 더 있으면 code block이 아니다.
        private const val MENTION_PATTERN = "(?<![A-Za-z0-9])@(?=[A-Za-z0-9])"
        private val MENTION = Regex(MENTION_PATTERN)
        private val MENTION_OR_CODE = Regex(
            """^ {0,3}```[^`\n]*$[\s\S]*?(?:^ {0,3}```|(?<open>\z))|`[^`\n]+`|$MENTION_PATTERN""",
            RegexOption.MULTILINE,
        )
    }
}
