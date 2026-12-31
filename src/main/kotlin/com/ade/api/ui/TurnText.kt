package com.ade.api.ui

import com.ade.domain.AnalysisEntry
import com.ade.domain.InboxCounts
import com.ade.domain.Mover
import com.ade.domain.ProjectStop
import com.ade.domain.PullRequestState
import com.ade.domain.Task
import com.ade.domain.TaskKind
import com.ade.domain.TaskStatus
import com.ade.domain.TaskSummary
import com.ade.domain.Turn

// 누구 차례인지(Turn)를 화면의 말로. 첫 화면, 할 일, 목록이 같은 말을 쓴다. 작업 상세의 문장은 NowDetail에 있다.

// 목록의 상태 옆에 붙이는 말. 끝난 작업이면 없다.
val Turn.who: String?
    get() = when (this) {
        Turn.LIMIT -> "목표 차례"
        else -> when (mover) {
            Mover.PERSON -> "내 차례"
            Mover.ADE -> "ADE 차례"
            Mover.AUTHOR -> "올린 쪽 차례"
            Mover.PRIOR -> "선행 작업 차례"
            Mover.PROJECT -> "프로젝트 멈춤"
            Mover.NONE -> null
        }
    }

// 사람이 할 일. 사람의 차례(Mover.PERSON)인 작업에만 부른다.
fun askOf(summary: TaskSummary): String = when (summary.turn.turn) {
    Turn.ANSWER -> ANSWER
    Turn.RETRY -> if (summary.turn.writable) "실패한 작업을 다시 시도하거나 그만두세요" else "프로젝트를 다시 쓸 수 있게 하거나 실패한 작업을 그만두세요"
    Turn.BLOCKS -> when {
        !summary.turn.writable -> "프로젝트를 다시 쓸 수 있게 하거나 기다리는 작업을 취소해 주세요"
        summary.pullRequest?.state == PullRequestState.CLOSED -> "닫은 PR을 다시 열거나 기다리는 작업을 취소해 주세요"
        // 그만둬도 기다리는 작업은 그대로다.
        summary.task.status == TaskStatus.FAILED -> "실패한 작업을 다시 시도하거나 기다리는 작업을 취소해 주세요"
        else -> "취소한 작업을 다시 시도하거나 기다리는 작업도 취소해 주세요"
    }
    Turn.CONFIRM -> if (summary.turn.writable) "바꿀 것이 없었는지 확인해 주세요" else "프로젝트를 다시 쓸 수 있게 하거나 기다리는 작업을 취소해 주세요"
    Turn.AGENT -> if (summary.missingAgent?.isAnalyst == true) "기본 에이전트를 바꾸거나 작업을 취소해 주세요" else "맡을 에이전트를 등록하거나 작업을 취소해 주세요"
    Turn.CONFLICT -> "충돌을 어떻게 풀지 정해 주세요"
    Turn.CI -> "PR의 CI를 확인해 주세요"
    Turn.BASE -> "기준 브랜치의 CI 문제를 해결해 주세요"
    Turn.BROKEN -> "병합한 뒤 실패한 CI를 고쳐 주세요"
    Turn.HELD -> if (summary.task.kind == TaskKind.REVIEW) "외부 PR의 처리 방법을 결정해 주세요" else "자동 병합되지 않은 PR을 확인해 주세요"
    Turn.UNREAD -> "GitHub에서 읽지 못한 PR을 확인해 주세요"
    else -> "PR을 검토하고 병합해 주세요"
}

const val ANSWER = "질문에 답해 주세요"

// 사람이 정할 것이 남은 분석에서 할 일. 제안을 냈으면 그것부터고, 질문만 냈으면 답한 뒤 다시 분석하게 해야 한다.
fun askOf(analysis: AnalysisEntry): String = when {
    analysis.undecided > 0 -> "제안 ${analysis.undecided}개를 검토해 주세요"
    analysis.unanswered > 0 -> ANSWER
    else -> "적은 답으로 다시 분석해 주세요"
}

fun askOf(stop: ProjectStop): String = when (stop) {
    ProjectStop.BLOCKED -> "저장소를 다시 볼 수 있는지 확인해 주세요"
    ProjectStop.AUTO_MERGE_HALTED -> "자동 병합을 다시 켤지 정해 주세요"
}

// 언제부터 기다리는지(TaskSummary.since)가 무엇의 때인지.
fun sinceOf(summary: TaskSummary): String = when (summary.turn.turn) {
    Turn.RETRY -> "실패한 지"
    Turn.BLOCKS -> if (summary.pullRequest?.state == PullRequestState.CLOSED) "PR을 닫은 지" else if (summary.task.status == TaskStatus.FAILED) "실패한 지" else "취소한 지"
    Turn.CONFIRM -> "끝난 지"
    Turn.AGENT -> "기다린 지"
    Turn.BROKEN -> "병합한 지"
    in Turn.REVIEWS -> "PR을 연 지"
    else -> "작업을 업데이트한 지"
}

// 이 작업이 막고 있는 것. 없으면 null이다.
fun blockingOf(count: Int): String? = if (count == 0) null else "이 작업 때문에 ${count}개가 시작하지 못합니다"

// 사람의 차례가 아닌 작업이 무엇을 기다리는지 한 줄로. 하고 있는 일이면 없다.
fun waitOf(summary: TaskSummary): String? = when (summary.turn.turn) {
    Turn.QUEUE -> "순서가 되면 시작합니다"
    Turn.AFTER -> namesOf(summary).let { "선행 작업(${it.joinToString()})이 ${if (it.size > 1) "모두 " else ""}끝나면 시작합니다" }
    Turn.STUCK -> summary.blockers.filter { it.isStopped }.ifEmpty { null }?.let { "${it.joinToString(". ") { blocker -> stopReasonOf(blocker) }}. 그대로 두면 시작하지 않습니다." }
    Turn.LIMIT -> "목표가 이어 가면 다시 합니다"
    Turn.PAUSED -> "프로젝트가 멈춰 있어 기다립니다"
    Turn.CHECK -> "CI가 끝나기를 기다립니다"
    Turn.MERGE -> "ADE가 병합 여부를 확인하고 있습니다"
    Turn.AUTHOR -> "PR을 올린 쪽이 고치기를 기다립니다"
    Turn.GOAL -> "목표에서 다시 진행하거나 화면에서 확인을 요청합니다"
    else -> null
}

private fun namesOf(summary: TaskSummary): List<String> = summary.blockers.map { "#${it.task.issueNumber}" }.distinct().ifEmpty { listOf("작업") }

// 할 일이 무엇인지 줄인 말과 저마다의 수. 하나도 없는 것은 나오지 않고, 모두 더하면 InboxCounts.total이다.
fun reasonsOf(counts: InboxCounts): List<Pair<String, Int>> =
    (listOf("답변" to counts.questions, ANALYSES to counts.undecided, "멈춤" to counts.projects) + (Turn.TASKS + Turn.REVIEWS).map { it.reason to (counts.turns[it] ?: 0) }).filter { it.second > 0 }

const val ANALYSES = "분석"

private val Turn.reason: String
    get() = when (this) {
        Turn.RETRY -> "실패"
        Turn.BLOCKS -> "뒤 작업 막힘"
        Turn.CONFIRM -> "변경 없음 확인"
        Turn.AGENT -> "에이전트 없음"
        Turn.CONFLICT -> "충돌"
        Turn.CI -> "CI"
        Turn.BASE -> "기준 브랜치 CI"
        Turn.BROKEN -> "병합 뒤 CI"
        Turn.HELD -> "직접 확인"
        Turn.UNREAD -> "읽지 못함"
        else -> "검토"
    }

fun cancelBlockedOf(count: Int): String = "기다리는 작업 ${count}개 취소"

// 같은 일을 새로 맡길 이슈의 화면. 나눠 맡긴 작업은 같은 범위를 다시 적어야 이어지므로 없고, 프로젝트가 없는 서버에도 없다.
fun reassignOf(task: Task): String? = task.projectId?.takeIf { task.scope == null && task.kind != TaskKind.REVIEW }?.let { "/ui/projects/${it.value}/issues/${task.issueNumber}" }

// 작업 상세의 맨 위에서 할 일이 있는지부터 말한다.
fun badgeOf(turn: Turn): Badge? = when (turn) {
    // 차례만 기다리는지, 자원이나 디스크를 기다리는지는 그 아래에서 말한다(WaitReader).
    Turn.QUEUE -> Badge("대기 중", "plain")
    Turn.GOAL -> Badge("목표가 맡고 있어 할 일이 없습니다", "plain")
    Turn.LIMIT -> Badge("목표를 기다리는 중", "plain")
    else -> when (turn.mover) {
        Mover.PERSON -> Badge("내 차례", "warning")
        Mover.ADE -> Badge("ADE가 하고 있어 할 일이 없습니다", "running")
        Mover.AUTHOR -> Badge("PR을 올린 쪽을 기다리는 중", "plain")
        Mover.PRIOR -> Badge("선행 작업을 기다리는 중", "plain")
        Mover.PROJECT -> Badge("프로젝트가 멈춰 있음", "plain")
        Mover.NONE -> null
    }
}
