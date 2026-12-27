package com.ade

import com.ade.domain.Goal
import com.ade.domain.GoalAutoMerge
import com.ade.domain.GoalIssue
import com.ade.domain.GoalPlannerRegistrar
import com.ade.domain.GoalPublisher
import com.ade.domain.GoalSpending
import com.ade.domain.Publication
import com.ade.storage.GoalRepository
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import org.mockito.Mockito.mock
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

// Goal을 옮기는 것만 볼 때 둘레의 것을 바꿔 끼운다. @Import로 넣는다.
@TestConfiguration
class FakeGoalConfiguration(
    private val goalRepository: GoalRepository,
) {
    // 만든 이슈의 제목과 닫은 이슈의 번호.
    val published: MutableList<String> = CopyOnWriteArrayList()
    val closed: MutableList<Int> = CopyOnWriteArrayList()

    // 만들지 못하게 할 때 쓴다. null이면 만든다.
    @Volatile
    var refusal: Publication? = null

    @Volatile
    var spentUsd: BigDecimal = BigDecimal.ZERO

    @Volatile
    var plannerFailure: RuntimeException? = null

    fun reset() {
        published.clear()
        closed.clear()
        refusal = null
        spentUsd = BigDecimal.ZERO
        plannerFailure = null
    }

    @Bean
    @Primary
    fun fakeGoalPublisher(): GoalPublisher = mock(GoalPublisher::class.java) { call ->
        val goal: Goal = call.getArgument(0)
        val issue: GoalIssue? = if (call.arguments.size > 1) call.getArgument(1) else null
        if (call.method.name == "publish") publish(goal, issue) else close(goal, issue)
    }

    @Bean
    @Primary
    fun fakeGoalPlannerRegistrar(): GoalPlannerRegistrar = mock(GoalPlannerRegistrar::class.java) { plannerFailure?.let { throw it } ?: PLANNER }

    @Bean
    @Primary
    fun fakeGoalSpending(): GoalSpending = mock(GoalSpending::class.java) { call ->
        // GoalId는 value class라 이름 뒤에 글자가 붙는다.
        when {
            call.method.name.startsWith("spentUsd") -> spentUsd
            call.method.name.startsWith("remainingUsd") -> call.getArgument<Goal>(0).limits.budgetUsd - spentUsd
            else -> spentUsd >= call.getArgument<Goal>(0).limits.budgetUsd
        }
    }

    @Bean
    @Primary
    fun fakeGoalAutoMerge(): GoalAutoMerge = mock(GoalAutoMerge::class.java) { true }

    private fun publish(goal: Goal, issue: GoalIssue?): Publication {
        refusal?.let { return it }
        published += issue?.title ?: "Goal"
        // Goal의 이슈는 100, 나눈 이슈는 그 뒤의 번호다.
        val number: Int = NUMBER + (issue?.number ?: 0)
        if (issue == null) goalRepository.update(goal.copy(issue = goal.issue.copy(number = number))) else goalRepository.updateIssue(issue.copy(issue = issue.issue.copy(number = number)))
        return Publication.Published(number)
    }

    private fun close(goal: Goal, issue: GoalIssue?): Boolean {
        closed += checkNotNull(issue?.issue?.number ?: goal.issue.number)
        val now: Instant = Instant.now()
        if (issue == null) goalRepository.update(goal.copy(issue = goal.issue.copy(closedAt = now))) else goalRepository.updateIssue(issue.copy(issue = issue.issue.copy(closedAt = now)))
        return true
    }

    companion object {
        const val NUMBER = 100
        const val PLANNER = "goal-planner"
    }
}
