package com.ade.api.ui

import com.ade.domain.NoChange
import com.ade.domain.NoChangeResult
import com.ade.domain.Task

// 바꾼 것 없이 끝난 작업의 화면에서, 바꿀 것이 없다는 말을 서버가 어디까지 확인했는지 보여 주는 칸. HTML은 ui/no-change.html에 있다.
class NoChangePanel(
    val id: String,
    val badge: Badge,
    val summary: String,
    // 서버가 확인한 것.
    val note: String,
    // agent가 적은 까닭.
    val reason: String?,
    // 저장소에 있는 근거만이다.
    val evidence: List<String>,
    // 뒤의 작업이 어떻게 되는지. 기다리는 것도 없고 할 일도 없으면 없다.
    val next: String?,
    val accepted: String?,
    val acceptable: Boolean,
) {
    companion object {
        // waiting은 이 작업이 끝나기를 기다리는 작업의 수다. canAccept는 프로젝트가 바꾸는 것을 받는지다.
        fun of(task: Task, noChange: NoChange, waiting: Int, canAccept: Boolean, times: Times) = NoChangePanel(
            id = task.id.value,
            badge = when (noChange.result) {
                NoChangeResult.CONFIRMED -> Badge("Verified", "good")
                NoChangeResult.UNCHECKED -> Badge("Not checked", "plain")
                NoChangeResult.EXPLAINED -> Badge("Answer only", "warning")
                NoChangeResult.UNCONFIRMED -> Badge("Unconfirmed", "warning")
                NoChangeResult.ACCEPTED -> Badge("Marked as done", "good")
            },
            summary = NoChange.describe(noChange.result),
            note = noChange.note,
            reason = noChange.reason,
            evidence = noChange.evidence,
            next = if (task.isUndecided) nextOf(task, waiting, canAccept) else null,
            accepted = noChange.acceptedAt?.let { "${times.moment(it).adverb} ${noChange.acceptedBy?.let { by -> "${by}이(가) " }.orEmpty()}끝난 것으로 했습니다." },
            acceptable = task.isUndecided && canAccept,
        )

        private fun nextOf(task: Task, waiting: Int, canAccept: Boolean): String = listOfNotNull(
            if (waiting == 0) "지금 이 작업을 기다리는 작업은 없습니다." else "작업 ${waiting}개가 이 작업을 기다리느라 시작하지 못하고 있습니다.",
            "이 작업이 속한 Goal이 진행 중이면 누르지 않아도 다음 바퀴에서 다시 정합니다.".takeIf { task.goalId != null },
            if (canAccept) "내용을 보고 맞으면 Mark as done을 눌러 주세요. ${if (waiting == 0) "이 작업을 기다리는 작업이 생겨도 바로 시작할 수 있습니다." else "기다리던 작업이 시작합니다."} 아니면 이슈에 /ade로 다시 맡겨 주세요."
            else "프로젝트가 일을 맡지 않아 지금은 바꿀 수 없습니다.",
        ).joinToString(" ")
    }
}
