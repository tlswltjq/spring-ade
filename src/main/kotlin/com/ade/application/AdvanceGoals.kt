package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.GoalAdvancer
import com.ade.domain.GoalCleaner
import org.springframework.stereotype.Service

// 기능: 끝나지 않은 Goal을 다음으로 옮기고, 더 할 것이 없는 이슈를 닫는다. GitHub를 부르므로 트랜잭션을 열지 않는다.
@Service
@ConditionalOnAppMode
@ConditionalOnWorker
class AdvanceGoals(
    private val goalAdvancer: GoalAdvancer,
    private val goalCleaner: GoalCleaner,
) {
    fun execute() {
        goalAdvancer.advanceAll()
        goalCleaner.cleanAll()
    }
}
