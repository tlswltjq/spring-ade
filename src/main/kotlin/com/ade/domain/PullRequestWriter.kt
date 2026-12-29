package com.ade.domain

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
            is FixCause.CiFailure -> "CI 실패를 고친다"
            is FixCause.ReviewRequest -> "댓글로 시킨 것을 고친다"
            is FixCause.MergeReview -> error("리뷰는 commit을 만들지 않는다")
            is FixCause.Findings -> "리뷰에서 지적받은 것을 고친다"
            is FixCause.Conflict -> "충돌을 푼다"
        }
        val merge: String = if (merged) "기준 브랜치(${history.task.baseBranch})를 합치고 " else ""
        return "$merge$subject (이슈 #${history.task.issueNumber})\n\n" + response.take(MAX_COMMIT_RESPONSE_LENGTH).dropLastWhile { it.isHighSurrogate() }
    }

    // 고치기가 끝난 뒤 PR에 다는 댓글.
    fun fixReport(fix: TaskFix, result: FixResult, response: String?): String {
        val changed: String = if (result == FixResult.PUSHED) "고쳐서 커밋을 하나 더했다" else "보았고, 파일은 고치지 않았다"
        return "${describe(fix)} $changed.\n\n${quote(response)}"
    }

    fun fixFailure(fix: TaskFix, reason: String?): String =
        "${describe(fix)} 고치지 못했다. PR은 그대로다. 다시 시키려면 `/ade`로 시작하는 댓글을 단다.\n\n${fenced(reason ?: "이유를 알 수 없다")}"

    fun fixCancellation(fix: TaskFix): String = "${describe(fix)} 취소했다. PR은 그대로다. 다시 시키려면 `/ade`로 시작하는 댓글을 단다."

    // 서버가 병합하지 않고 사람에게 넘기는 댓글. detail은 리뷰한 agent가 쓴 글이다.
    fun mergeHeld(reason: String, detail: String?): String =
        "이 PR은 스스로 병합하지 않고 사람에게 넘긴다. $reason" + detail?.let { "\n\n${quote(it)}" }.orEmpty()

    // 넘기는 댓글의 뒤에 붙인다. isFixed면 그것을 고친 commit이 있지만 그것을 다시 리뷰하지는 못했다.
    fun openFindings(review: TaskFix, isFixed: Boolean): String =
        "앞의 리뷰가 고칠 것을 적었다. ${if (isFixed) "그 뒤에 고친 커밋을 더했지만 다시 리뷰하지는 못했다." else "스스로 고치지는 않았다."}\n\n${quote(review.report, MAX_FINDINGS_LENGTH)}"

    // 서버가 병합한 뒤 PR에 다는 댓글.
    // review는 통과시킨 마지막 리뷰다. isFixed면 앞의 리뷰에서 지적받아 고친 것이 있다.
    fun merged(review: TaskFix?, isFixed: Boolean): String {
        val cause: FixCause.MergeReview? = review?.cause as? FixCause.MergeReview
        return listOfNotNull(
            "자동 병합의 규칙에 맞고, CI와 `${cause?.reviewer.orEmpty()}`의 리뷰를 통과해 병합했다.",
            review?.grade?.let { "등급은 ${it.description}이다." },
            cause?.deepFor?.let { "규칙에 걸린 것이 있어 깊은 리뷰를 한 번 더 했다. $it" },
            "앞의 리뷰에서 지적받은 것은 고치고 다시 리뷰했다.".takeIf { isFixed },
        ).joinToString(" ") + "\n\n${quote(review?.report)}"
    }

    // 서버가 병합한 commit. agent의 응답은 넣지 않는다.
    // 밖에서 연 PR이면 issueTitle은 PR의 제목이다.
    fun mergeTitle(task: Task, issueTitle: String?, number: Int): String =
        if (task.kind == TaskKind.REVIEW) "${subjectOf(issueTitle).ifEmpty { "밖에서 연 PR" }} (#$number)" else "${title(task, issueTitle)} (#$number)"

    fun mergeMessage(task: Task, reviewer: String): String = "ADE가 규칙에 따라 병합했다.\n\n작업: ${task.id.value}\n리뷰: $reviewer"

    // 밖에서 연 PR을 병합한 commit. question은 최종 결정권자가 병합한다고 답한 질문이다. 묻지 않고 병합했으면 없다.
    fun outsideMergeMessage(task: Task, reviewer: String?, question: Inquiry?): String = listOfNotNull(
        if (question == null) "ADE가 판정하고 규칙에 따라 병합했다.\n" else "ADE가 최종 결정권자의 답을 받아 병합했다.\n",
        "작업: ${task.id.value}",
        reviewer?.let { "리뷰: $it" },
        question?.let { "결정: ${approverOf(it)} (${it.id.label})" },
    ).joinToString("\n")

    // 로그인이 없는 서버의 화면에서 답하면 누구인지 적히지 않는다.
    private fun approverOf(question: Inquiry): String? = question.answer?.by ?: question.decider

    // 스스로 병합한 뒤 기준 branch의 CI가 실패했을 때 그 PR에 다는 댓글.
    fun mergeFailed(commit: String, revertUrl: String?, failure: String?): String =
        "병합한 뒤($commit) 기준 브랜치의 CI가 실패해 이 저장소의 자동 병합을 멈췄다. " +
            (revertUrl?.let { "되돌리는 PR을 열었다. $it" } ?: "되돌리는 PR은 열지 않았다. ${failure.orEmpty()}")

    fun revertTitle(task: Task, issueTitle: String?, number: Int): String = "되돌리기: ${mergeTitle(task, issueTitle, number)}"

    fun revertMessage(task: Task, issueTitle: String?, number: Int, commit: String): String = "${revertTitle(task, issueTitle, number)}\n\n$commit 을 되돌린다."

    // approval은 최종 결정권자가 병합한다고 답한 질문이다. ADE가 스스로 정해 병합했으면 없다.
    fun revertBody(task: Task, number: Int, commit: String, approval: Inquiry?): String =
        "ADE가 #$number PR을 병합한 뒤 `${task.baseBranch}`의 CI가 실패했다. 이 PR은 그 병합($commit)이 바꾼 것만 되돌린다." +
            approval?.let { " 병합은 `${approverOf(it)}`의 답(${it.id.label})을 받아 했다." }.orEmpty() + "\n\n" +
            "- 병합한 것 때문이면 이 PR을 병합한다. ADE가 스스로 병합하지는 않는다.\n" +
            "- CI가 우연히 실패한 것이면 CI를 다시 돌리고 이 PR을 닫는다.\n" +
            "- 어느 쪽이든 끝나면 ADE의 프로젝트에서 자동 병합을 다시 켠다."

    // 이슈의 댓글로 맡긴 일에 답하는 댓글.
    fun taskAccepted(task: Task, priors: List<PriorTask>, followers: List<Task>, diskShort: Boolean): String {
        // 앞의 작업을 기다리는 동안에는 디스크가 모자란지 아직 상관없다.
        val wait: String = priors.joinToString("") { waitingFor(it) } + (if (priors.count { !it.isDone } > 1) "이것이 모두 끝나야 시작한다. " else "") + waiting(diskShort && priors.all { it.isDone })
        val moved: String = if (followers.isEmpty()) "" else "멈춘 앞의 작업을 기다리던 ${followers.map { "#${it.issueNumber}" }.distinct().joinToString(", ")}의 작업도 이제 이 작업을 기다린다. "
        return "맡았다. $wait${moved}끝나면 여기에 답한다. (작업 `${task.id.value}`)"
    }

    private fun waitingFor(prior: PriorTask): String {
        val number = "#${prior.task.issueNumber}"
        val closed: Boolean = prior.pullRequestState == PullRequestState.CLOSED
        return when {
            prior.isDone -> "먼저 끝나야 할 ${number}의 작업은 이미 끝났다. "
            prior.isStopped -> "${number}의 작업이 연 PR이 병합된 뒤에 시작한다. 그런데 그 작업은 ${if (closed) "PR이 닫혀" else if (prior.task.isUndecided) "바꾼 것 없이 끝났고, 바꿀 것이 없는지 확인하지 못해" else if (prior.task.status == TaskStatus.CANCELED) "취소되어" else "실패해"} 멈춰 있다. " + when {
                prior.task.isUndecided -> "${continuing(prior.task)} "
                prior.task.scope == null -> "${number}에 `/ade`로 시작하는 댓글을 새로 쓰면, 새로 맡은 작업을 대신 기다린다. "
                closed -> "그 PR을 다시 열어 병합하면 시작한다. "
                else -> "서버를 켠 컴퓨터의 화면 `/ui/tasks/${prior.task.id.value}`에서 다시 맡기면 이어진다. "
            }
            else -> "${number}의 작업이 연 PR이 병합된 뒤에 시작한다.${prior.task.prUrl?.let { " $it" }.orEmpty()} "
        }
    }

    // 바꿀 것이 없는지 확인하지 못한 작업의 뒤를 이어 가려면 할 일.
    private fun continuing(task: Task, isShared: Boolean = false): String =
        "보고 끝난 것이 맞으면 ADE의 화면 `/ui/tasks/${task.id.value}`에서 \"완료로 처리\"를 누른다." + if (task.scope == null) " 아니면 #${task.issueNumber}에 ${if (isShared) "첫 줄이 `/ade 별도 작업`인" else "`/ade`로 시작하는"} 댓글을 새로 써 다시 맡긴다." else ""

    // 이슈만 보는 사람은 왜 시작하지 않는지 알 수 없다.
    private fun waiting(diskShort: Boolean): String = if (diskShort) "지금은 서버의 디스크가 모자라 시작하지 않고 기다린다. 자리가 나면 시작한다. " else ""

    fun goalStarted(goal: Goal, mergesByServer: Boolean, diskShort: Boolean): String {
        val merge: String = if (mergesByServer) "규칙에 맞는 PR은 ADE가 병합하고, 나머지는 사람에게 넘긴다" else "PR은 사람이 병합한다"
        return "이 이슈를 목표로 맡았다. ${waiting(diskShort)}코드를 보고 이슈로 나누어 차례로 PR을 연다. $merge. 이슈 ${goal.limits.issues}개나 예상 비용 ${goal.limits.budgetUsd.stripTrailingZeros().toPlainString()}달러에 닿으면 묻는다.\n\n" +
            "지금의 제목과 본문, 직접 쓴 댓글을 지시로 적어 두었다. 이 뒤에 본문을 고쳐도 하는 일은 바뀌지 않는다. 바꿀 것은 `/ade ` 뒤에 적고, 멈추려면 `/ade 중지`라고 쓴다. 다 하면 결과를 적고 이 이슈를 닫는다."
    }

    fun taskRefused(commentUrl: String, reason: String): String = "[댓글]($commentUrl)로 시킨 것을 맡지 못했다. $reason"

    // response는 agent의 마지막 응답이다. 바꿀 것이 없었으면 왜 그런지가 거기에 있다.
    // isShared면 이 이슈에 다른 일도 있어, `/ade`만으로는 다시 맡지 않는다(IssueRequestSubmitter).
    fun taskReport(task: Task, response: String?, isShared: Boolean): String = when (task.status) {
        TaskStatus.PR_OPENED -> "PR을 열었다. ${task.prUrl}"
        TaskStatus.NO_CHANGES -> noChangeReport(task, response, isShared)
        TaskStatus.CANCELED -> "작업을 취소했다. ${askAgain(isShared)}"
        TaskStatus.FAILED -> if (task.failureReason == RestorationSettler.UNKNOWN) forgotten(if (isShared) "첫 줄이 `/ade 별도 작업`인 댓글을" else "`/ade`로 시작하는 댓글을") else "끝내지 못했다. ${askAgain(isShared)}\n\n${fenced(task.failureReason ?: "이유를 알 수 없다")}"
        TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.ASKED, TaskStatus.PUSHED -> error("끝나지 않은 작업입니다: ${task.id.value}")
    }

    private fun askAgain(isShared: Boolean): String =
        if (isShared) "이 이슈에 맡긴 다른 일이 남아 있어, 다시 시키려면 첫 줄에 `/ade 별도 작업`만 적은 댓글을 새로 쓴다." else "다시 시키려면 `/ade`로 시작하는 댓글을 새로 쓴다."

    // 확인한 만큼만 말한다. agent의 말과 서버가 본 것을 가른다. agent의 글은 맨 뒤에 둔다.
    private fun noChangeReport(task: Task, response: String?, isShared: Boolean): String {
        val noChange: NoChange = task.noChange ?: return "보았고, 바꿀 것이 없었다.\n\n${quote(response)}"
        val result: String = when (noChange.result) {
            NoChangeResult.CONFIRMED -> "에이전트는 이미 되어 있다고 보아 바꾸지 않았다. 근거로 든 파일이 있고, 거기에 맞는 검증을 서버가 실행해 통과했다. 이슈가 시킨 것이 되어 있는지까지 확인한 것은 아니다."
            NoChangeResult.UNCHECKED -> "에이전트는 이미 되어 있다고 보아 바꾸지 않았다. 근거로 든 파일은 있지만, 맞는 검증이 없어 서버가 확인하지는 못했다."
            NoChangeResult.EXPLAINED -> "코드는 바꾸지 않고 글로만 답했다. 맞는지는 사람이 본다."
            NoChangeResult.UNCONFIRMED -> "바꾼 것 없이 끝났는데, 정말 바꿀 것이 없는지 확인하지 못했다."
            NoChangeResult.ACCEPTED -> "사람이 보고 끝난 것으로 했다."
        }
        val said: String? = AgentNoChange.remove(response)
        // 정한 모양 안에만 적었으면 위에서 함께 빠졌다.
        val reason: String? = noChange.reason?.takeUnless { it in said.orEmpty() }
        val report: String = listOfNotNull(
            result,
            "이 작업을 기다리는 작업이 있으면 시작하지 않는다. ${continuing(task, isShared)}".takeIf { task.isUndecided },
            fenced(noChange.note),
            noChange.evidence.ifEmpty { null }?.joinToString("\n", prefix = "에이전트가 든 근거:\n\n") { "- ${inOneLine(it)}" },
            reason?.let { "에이전트가 적은 이유: ${inOneLine(it)}" },
        ).joinToString("\n\n")
        return if (reason != null && said.isNullOrBlank()) report else "$report\n\n${quote(said, minOf(MAX_RESPONSE_LENGTH, MAX_REPORT_LENGTH - report.length))}"
    }

    fun analysisAccepted(submission: AnalysisSubmission, diskShort: Boolean): String {
        val id: String = submission.analysis.id.value
        return if (submission.created) "이슈를 분석한다. ${waiting(diskShort)}끝나면 여기에 답한다. (분석 `$id`)"
        else "이 이슈의 분석이 이미 진행 중이다. 끝나면 여기에 답한다. 그 분석이 시작된 뒤에 쓴 글은 읽지 않았을 수 있다. (분석 `$id`)"
    }

    fun analysisReport(record: AnalysisRecord): String = when (record.analysis.status) {
        AnalysisStatus.SUCCEEDED -> analysisResult(record)
        AnalysisStatus.CANCELED -> "분석을 취소했다. $ANALYZE_AGAIN"
        AnalysisStatus.FAILED, AnalysisStatus.INTERRUPTED -> if (record.failureReason == RestorationSettler.UNKNOWN) forgotten("`/ade 분석`이라고") else "분석을 끝내지 못했다. $ANALYZE_AGAIN\n\n${fenced(record.failureReason ?: "이유를 알 수 없다")}"
        AnalysisStatus.QUEUED, AnalysisStatus.RUNNING -> error("끝나지 않은 분석입니다: ${record.analysis.id.value}")
    }

    // 백업한 뒤에 끝내고 이미 답했을 수 있다. 그 답을 뒤집는 말로 들리지 않게 한다.
    private fun forgotten(command: String): String =
        "서버의 기록을 백업에서 되살려, 맡은 일이 어떻게 됐는지 알 수 없다. 위에 결과를 답한 것이 있으면 그대로 맞다. 없으면 $command 새로 쓴다."

    // 하는 법을 먼저 적는다. 모델이 쓴 글에 닫지 않은 code block이 있어도 가려지지 않는다.
    // mentions는 GitHub가 알려 줄 사람의 이름이다.
    fun inquiryAsked(inquiry: Inquiry, mentions: List<String> = emptyList()): String = buildString {
        val label: String = inquiry.id.label
        append(mention(mentions))
        append("**$label. 답이 필요하다.** 답이 올 때까지 이 일만 멈추고, 다른 일은 계속한다.\n\n")
        val recommended: Int = inquiry.content.recommended ?: 1
        if (inquiry.content.options.isNotEmpty()) append("- 고르려면 `/ade $label $recommended`처럼 번호를 적은 댓글을 여기에 쓴다. 번호 뒤에 말을 더 적으면 고른 것이 아니라 그 글이 답이 된다. 고른 것에 조건을 덧붙이려면 ADE의 화면에서 답한다.\n")
        append("- ${if (inquiry.content.options.isEmpty()) "답하려면" else "다르게 답하려면"} `/ade $label`에 이어서 하고 싶은 말을 적는다. 처음 온 답 하나만 받는다.${inquiry.decider?.let { " 여기에서는 `$it`의 답만 받는다." }.orEmpty()}\n- ADE의 화면에서도 답할 수 있다.\n\n")
        // 닫지 않은 주석이 뒤의 선택지를 가리지 않게 한다.
        append(quote(inquiryText(inquiry.content)).replace("<!--", "&lt;!--"))
    }

    // 댓글의 맨 앞에서 이름을 부른다. 부를 사람이 없으면 빈 글이다.
    fun mention(names: List<String>): String = if (names.isEmpty()) "" else names.joinToString(" ", postfix = " ") { "@$it" }

    // agent에게 넘길 때도 쓴다.
    fun inquiryText(content: InquiryContent): String = buildString {
        append("### ${content.question}")
        content.background?.let { append("\n\n$it") }
        if (content.options.isNotEmpty()) append("\n\n" + content.options.mapIndexed { index, option -> "${index + 1}. $option${if (index + 1 == content.recommended) " (추천)" else ""}" }.joinToString("\n"))
        content.reason?.let { append("\n\n${if (content.recommended != null) "추천하는 이유: " else ""}$it") }
    }

    // 어디에서 답했든 질문을 단 곳에 남긴다.
    fun inquiryAnswered(inquiry: Inquiry): String = "${inquiry.id.label}의 답을 받았다. 이어서 한다.\n\n${answerOf(inquiry)}"

    fun inquiryWithdrawn(inquiry: Inquiry): String =
        "${inquiry.id.label}에는 답하지 않아도 된다. " + if (inquiry.decider == null) "물은 일이 끝났거나 취소됐다." else "그사이 PR이나 맡은 일이 바뀌었다. 정할 것이 남아 있으면 새로 묻는다."

    private fun answerOf(inquiry: Inquiry): String {
        val answer: InquiryAnswer = checkNotNull(inquiry.answer)
        return quote(listOfNotNull(answer.option?.let { "$it." }, answer.text).joinToString(" "))
    }

    // 답을 받지 않은 댓글에 단다. answers가 시킨 것에 답한 것으로 보지 않게 다르게 적는다.
    fun answerRefused(commentUrl: String, reason: String): String = "[댓글]($commentUrl)의 답을 받지 않았다. $reason"

    // 답을 받지 않은 이유. 받았으면 부르지 않는다.
    fun answerRefusal(remark: InquiryRemark): String = when (remark) {
        is InquiryRemark.Answer -> error("받을 수 있는 답입니다: ${remark.inquiry.id.label}")
        is InquiryRemark.Closed -> with(remark.inquiry) {
            val refused: String = if (answer == null) "${id.label}에는 물은 일이 끝나거나 취소되어 더는 답이 필요 없다." else "${id.label}에는 먼저 온 답을 받았고, 답은 바꿀 수 없다. 받은 답은 이렇다.\n\n${answerOf(this)}"
            listOfNotNull(refused, openQuestions(remark.open)).joinToString("\n\n")
        }
        is InquiryRemark.Unusable -> with(remark.inquiry) {
            when (remark.problem) {
                AnswerProblem.EMPTY -> "답이 비어 있다. ${howToAnswer(this)}"
                AnswerProblem.NO_SUCH_OPTION -> "${id.label}의 선택지는 1번부터 ${content.options.size}번까지다. ${howToAnswer(this)}"
                AnswerProblem.TOO_LONG -> "답은 ${InquiryAnswer.MAX_LENGTH}자까지다. 줄여서 새로 쓴다."
            }
        }
        is InquiryRemark.NotHere -> listOfNotNull("그 번호의 질문이 여기에 없다.", openQuestions(remark.open)).joinToString(" ")
        is InquiryRemark.Unclear -> listOfNotNull("어느 질문의 답인지 알 수 없다.", openQuestions(remark.open)).joinToString(" ")
    }

    // 답을 기다리는 곳에 답이 아닌 것을 시킨 댓글에 단다. PR에 시킨 것은 뒤에 하므로(ReviewFixStarter) answers가 답한 것으로 보지 않게 적는다.
    fun answerNeeded(comment: PostedComment, open: List<Inquiry>): String =
        "[댓글](${comment.remark.url})은 질문의 답으로 받지 않았다. ${openQuestions(open)}\n\n" +
            if (comment.isPullRequest) if (open.all { it.decider != null }) "다시 리뷰하게 하려면 그 말을 답으로 적는다." else "댓글로 시킨 것은 묻고 멈춘 일이 끝난 뒤에 따로 한다." else "댓글로 시킨 것은 맡지 않았다. 답하지 않고 새로 시키려면 ADE의 화면에서 멈춘 일을 취소한 뒤에 새로 쓴다."

    private fun openQuestions(open: List<Inquiry>): String? {
        val first: Inquiry = open.firstOrNull() ?: return null
        return "여기에서 답을 기다리는 질문은 ${open.joinToString(", ") { it.id.label }}이다. ${howToAnswer(first)}"
    }

    private fun howToAnswer(inquiry: Inquiry): String {
        val label: String = inquiry.id.label
        return if (inquiry.content.options.isEmpty()) "`/ade $label`에 이어서 답을 적어 새로 쓴다." else "`/ade $label ${inquiry.content.recommended ?: 1}`처럼 번호를 적거나 `/ade $label`에 이어서 하고 싶은 말을 적어 새로 쓴다."
    }

    // 화면은 서버를 켠 컴퓨터에서만 열린다. 밖에서도 결과를 볼 수 있게 모두 적는다.
    private fun analysisResult(record: AnalysisRecord): String = buildString {
        val screen = "서버를 켠 컴퓨터의 화면 `/ui/analyses/${record.analysis.id.value}`"
        appendLine(
            when {
                record.proposals.isNotEmpty() && record.questions.isNotEmpty() ->
                    "분석을 마쳤다. 제안이 ${record.proposals.size}개, 먼저 정할 것이 ${record.questions.size}개 있다. 아직 시작한 작업은 없다. ${screen}에서 답하고 골라 맡긴다."
                record.proposals.isNotEmpty() -> "분석을 마쳤다. 제안이 ${record.proposals.size}개 있다. 아직 시작한 작업은 없다. ${screen}에서 골라 맡긴다."
                record.questions.isNotEmpty() -> "분석을 마쳤다. 먼저 정할 것에 따라 작업이 달라져 아직 나누지 않았다. 이슈에 답을 쓰고 `/ade 분석`을 새로 쓰거나, ${screen}에서 답하고 이어서 분석한다."
                else -> "분석을 마쳤다. 맡길 작업이 없다고 보았다."
            },
        )
        // 모델이 쓴 글은 하나로 이어 한 번에 다듬는다. 나눠서 하면 앞에서 닫지 않은 code block이 뒤의 글을 code로 만들거나, 뒤에서 닫힌다.
        append("\n${quote(analysisText(record))}")
    }

    private fun analysisText(record: AnalysisRecord): String = buildString {
        appendLine("${record.summary}\n")
        record.questions.forEach {
            val question: Question = it.question
            appendLine("### 정할 것 ${it.number}\n\n${question.text}\n")
            question.options.forEachIndexed { index, option -> appendLine("${index + 1}. $option${if (index + 1 == question.recommended) " (추천)" else ""}") }
            appendLine("\n추천하는 이유: ${question.reason}\n")
        }
        record.proposals.forEach {
            val proposal: Proposal = it.proposal
            appendLine("### 제안 ${it.number}: ${proposal.scope?.let { scope -> "`$scope`" } ?: "이슈 전체"}\n\n${proposal.instruction}\n\n이렇게 묶은 이유: ${proposal.reason}\n")
            if (proposal.after != null) appendLine("먼저 병합할 제안: ${proposal.after}번\n")
        }
    }.trim()

    private fun describe(fix: TaskFix): String = when (val cause: FixCause = fix.cause) {
        is FixCause.CiFailure -> "CI 실패(${cause.jobs.replace("`", "")})를"
        is FixCause.ReviewRequest -> requestedBy(cause.url)
        is FixCause.MergeReview -> "병합 전 리뷰를"
        is FixCause.Findings -> "병합 전 리뷰가 지적한 것을"
        is FixCause.Conflict -> "기준 브랜치와의 충돌을"
    }

    private fun requestedBy(url: String): String = "[댓글]($url)로 시킨 것을"

    // 서버가 단 글이 그 댓글로 시킨 것을 어떻게 했는지 답한 것인지.
    // 저장소의 이름이 바뀐 뒤에도 알아보게 주소에서 이름을 빼고 견준다.
    fun answers(reply: String, url: String): Boolean = REQUESTED_BY.findAll(reply).any { Remark.keyOf(it.groupValues[1]) == Remark.keyOf(url) }

    // answers가 답한 것으로 보지 않게 다르게 적는다.
    fun fixForgotten(urls: List<String>): String =
        "서버의 기록을 백업에서 되살려, 그전에 시킨 아래의 것을 했는지 알 수 없다. 하지 않은 것이 있으면 `/ade`로 시작하는 댓글을 새로 쓴다.\n\n" + urls.joinToString("\n") { "- $it" }

    private fun reasonForNoChecks(verification: Verification?): String = when {
        verification?.skip == CheckSkip.NONE_CONFIGURED -> "서버가 실행한 검증이 없다. 저장소의 설정에 검증 명령이 없다."
        verification?.skip == CheckSkip.NO_MATCH -> "서버가 실행한 검증이 없다. 바뀐 파일 ${verification.changedFiles}개에 맞는 검증 명령이 설정에 없다."
        verification?.checks?.isNotEmpty() == true -> "서버가 실행한 검증이 없다. 검증을 실행할 폴더가 지워졌다."
        else -> "서버가 실행한 검증이 없다."
    }

    fun body(history: TaskHistory): String {
        val task: Task = history.task
        val attempt: AttemptRecord = history.attempts.last()
        return buildString {
            append("이슈 #${task.issueNumber}")
            append(if (task.scope == null) "의" else "의 `${task.scope}` 범위를 맡은")
            appendLine(" 작업이다. 이 PR을 병합해도 이슈는 닫히지 않는다.\n")

            appendLine("## 검증\n")
            if (attempt.checks.isEmpty()) {
                appendLine("${reasonForNoChecks(attempt.verification)}\n")
            } else {
                appendLine("서버가 실행해 모두 통과했다.\n")
                attempt.checks.forEach { appendLine("- `${it.directory}`에서 `${it.command}`") }
                if (attempt.checks.all { CheckCommands.runsNoCode(it.command) }) appendLine("\n파일이 있는지만 본 것이다. 코드를 실행해 보지는 않았다.")
                appendLine()
            }

            appendLine("## 실행\n")
            appendLine("- 작업: `${task.id.value}`")
            appendLine("- 에이전트: ${attempt.agentName}${attempt.agentVersion?.let { " 버전 $it" }.orEmpty()} (`${attempt.model}`)")
            appendUsage(attempt.usage)
            val repairs: Int = history.attempts.count { it.checkFailure != null }
            if (repairs > 0) appendLine("- 검증에 실패해 ${repairs}번 이어서 고쳤다. 위의 토큰은 마지막 시도의 것이다")
            appendLine()

            val decided: List<Inquiry> = history.inquiries.filter { it.answer != null }
            if (decided.isNotEmpty()) {
                appendLine("## 사람이 정한 것\n")
                decided.forEach { appendLine("- ${it.id.label}. ${inOneLine(it.content.question)} → **${inOneLine(checkNotNull(it.answer).text.replace("\n${AnswerText.ADDED}", ", ${AnswerText.ADDED}"))}**${it.answer.by?.let { by -> " (`$by`)" }.orEmpty()}") }
                appendLine()
            }

            // agent가 쓴 글은 맨 뒤에 둔다. 닫지 않은 code block이 있어도 위의 내용이 깨지지 않는다.
            appendLine("## 에이전트의 마지막 응답\n")
            append(quote(AgentNoChange.remove(attempt.finalResponse)))
        }
    }

    private fun StringBuilder.appendUsage(usage: AgentUsage?) {
        if (usage == null) {
            appendLine("- 토큰: 읽지 못했다")
            return
        }
        usage.models.forEach {
            appendLine("- 토큰(`${it.model}`): 입력 ${it.inputTokens}, 출력 ${it.outputTokens}, 캐시 읽기 ${it.cacheReadTokens}, 캐시 쓰기 ${it.cacheWriteTokens}")
        }
        if (!usage.complete) appendLine("- 일부 값이 빠져 실제 토큰은 더 많을 수 있다")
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
        return if (safe.length <= limit) safe else safe.take(limit).dropLastWhile { it.isHighSurrogate() } + "\n\n(길어서 뒤를 잘랐다)"
    }

    // commit 메시지에 있으면 GitHub가 CI를 돌리지 않는 표시를 풀어 둔다. PR 본문도 병합할 때 commit 메시지가 될 수 있다.
    private fun allowCi(text: String): String = SKIP_CI.replace(text) { "${it.value.first()}$ZERO_WIDTH_SPACE${it.value.drop(1)}" }

    // 단어를 지우면 그 앞의 단어가 새로 이슈 번호 앞에 올 수 있다. 예: "fix: closes #12". 더 지울 것이 없을 때까지 한다.
    private tailrec fun removeClosingKeywords(text: String): String {
        val removed: String = CLOSING_KEYWORD.replace(text, "")
        return if (removed == text) text else removeClosingKeywords(removed)
    }

    companion object {
        private const val ANALYZE_AGAIN = "다시 하려면 `/ade 분석`이라고 새로 쓴다."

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

        // 앞에서 맡지 못했거나 했다고 답한 댓글. requestedBy의 글과 같아야 한다.
        private val REQUESTED_BY = Regex("""\[댓글]\(([^)\s]+)\)로 시킨 것을""")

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
