package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.GoalRepository
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant

// Goal의 상태를 바꾼다. 모두 부르는 쪽이 연 트랜잭션 안에서, 잠그고 읽은(GoalRepository.lock) Goal로 부른다.
@Component
@ConditionalOnAppMode
class GoalDesk(
    private val goalRepository: GoalRepository,
    private val goalQuestions: GoalQuestions,
    private val clock: Clock,
) {
    // 사람에게 묻고 답을 기다린다. 앞에 물어 둔 것이 있으면 거둔다. 이미 맡긴 작업은 계속한다. limited면 새로 실행하지도 않는다.
    fun ask(goal: Goal, ask: GoalAsk, limited: Boolean = false): Goal {
        val asking: Goal = change(goal, if (limited) GoalStatus.LIMITED else GoalStatus.ASKING, ask.question)
        goalQuestions.withdraw(goal.id)
        goalQuestions.ask(asking, ask)
        return asking
    }

    // 답을 받았거나 물을 까닭이 없어져 다시 한다.
    fun resume(goal: Goal): Goal {
        goalQuestions.withdraw(goal.id)
        return change(goal, GoalStatus.ACTIVE, null)
    }

    // DONE이나 STOPPED로 끝낸다. DONE으로 끝낼 때는 GoalFinisher를 부른다. 여기서 바로 끝내면 사용자에게 알리지 않는다.
    fun end(goal: Goal, status: GoalStatus, note: String?): Goal {
        goalQuestions.withdraw(goal.id)
        return change(goal, status, note)
    }

    private fun change(goal: Goal, status: GoalStatus, note: String?): Goal {
        if (goal.status.isEnded) throw GoalEndedException()
        val now: Instant = Instant.now(clock)
        return goal.copy(status = status, note = note, updatedAt = now, endedAt = now.takeIf { status.isEnded }).also { goalRepository.update(it) }
    }
}
