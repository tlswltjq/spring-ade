package com.ade.api.ui

import com.ade.domain.NoChange
import com.ade.domain.NoChangeResult
import com.ade.domain.ProjectHold
import com.ade.domain.Task

// 바꾼 것 없이 끝난 작업의 화면에서, 바꿀 것이 없다는 말을 서버가 어디까지 확인했는지 보여 주는 칸. HTML은 ui/no-change.html에 있다.
class NoChangePanel(
    val id: String,
    val badge: Badge,
    val summary: String,
    // 서버가 확인한 것.
    val note: String,
    // 에이전트가 적은 이유.
    val reason: String?,
    // 저장소에 있는 근거만이다.
    val evidence: List<String>,
    // 뒤의 작업이 어떻게 되는지. 기다리는 것도 없고 할 일도 없으면 없다.
    val next: String?,
    val accepted: String?,
    val acceptable: Boolean,
) {
    companion object {
        // waiting은 이 작업 때문에 시작하지 못하는 작업의 수다(TaskTurn.blocking). 같은 목표의 것은 들지 않는다. hold는 프로젝트가 일을 맡지 않는 이유다.
        fun of(task: Task, noChange: NoChange, waiting: Int, hold: ProjectHold?, times: Times) = NoChangePanel(
            id = task.id.value,
            badge = when (noChange.result) {
                NoChangeResult.CONFIRMED -> Badge("확인됨", "good")
                NoChangeResult.UNCHECKED -> Badge("검증 없음", "plain")
                NoChangeResult.EXPLAINED -> Badge("답변만 함", "warning")
                NoChangeResult.UNCONFIRMED -> Badge("확인 필요", "warning")
                NoChangeResult.ACCEPTED -> Badge("사람이 확인함", "good")
            },
            summary = NoChange.describe(noChange.result),
            note = noChange.note,
            reason = noChange.reason,
            evidence = noChange.evidence,
            next = if (task.isUndecided) nextOf(task, waiting, hold) else null,
            accepted = noChange.acceptedAt?.let { "${times.moment(it).adverb} 완료로 처리했습니다${noChange.acceptedBy?.let { by -> "($by)" }.orEmpty()}." },
            acceptable = task.isUndecided && hold?.isWritable != false,
        )

        // 범위를 정한 작업은 이슈의 댓글로 다시 맡겨도 다른 일이라, 기다리는 작업이 새 작업을 기다리지 않는다(PullRequestWriter.continuing).
        private fun nextOf(task: Task, waiting: Int, hold: ProjectHold?): String = listOfNotNull(
            if (waiting == 0 && task.goalId != null) null else if (waiting == 0) "지금 이 작업을 기다리는 작업은 없습니다." else "작업 ${waiting}개가 이 작업을 기다리느라 시작하지 못하고 있습니다.",
            "이 작업이 속한 목표가 진행 중이면 누르지 않아도 다음 회차에서 다시 정합니다.".takeIf { task.goalId != null },
            if (hold?.isWritable != false) "내용을 보고 맞으면 \"완료로 처리\"를 눌러 주세요. ${if (waiting == 0) "이 작업을 기다리는 작업이 생겨도 바로 시작할 수 있습니다." else if (hold == null) "기다리던 작업을 이어서 시작합니다." else "프로젝트를 다시 시작하면 기다리던 작업을 이어서 합니다."}${if (task.scope == null) " 아니면 이슈에 /ade로 다시 맡겨 주세요." else ""}"
            else "프로젝트가 일을 맡지 않아 지금은 바꿀 수 없습니다.",
        ).joinToString(" ")
    }
}
