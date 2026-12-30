package com.ade.domain

import com.ade.testAssignment
import com.ade.testAttempt
import com.ade.testRuntime
import java.math.BigDecimal
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SplitReviewTest {
    private val job = AgentJob(
        testAttempt(), testAssignment(), Workspace(Path.of("."), "branch", Path.of(".")), testRuntime(),
        "종합", CancelSignal(), reviewParts = listOf("구현", "테스트"),
    )
    private val pass = "확인했습니다.\nGRADE: T1\nVERDICT: MERGE"
    private val usage = AgentUsage(listOf(ModelUsage("model", 1, 2, 3, 4, BigDecimal.ONE)), true)

    private fun run(answer: (AgentJob) -> AgentResult) = object : AgentRunner {
        override fun run(job: AgentJob) = answer(job)
    }.runWithReviewParts(job)

    @Test
    fun groupsWithoutLosingFiles() {
        val files = listOf("A.kt", "B.kt", "ATest.kt").map { ChangedFile(it, null, false, 1, "x".repeat(50_000)) }
        assertEquals(listOf(files.take(2)), reviewGroups(files.take(2)))
        assertEquals(listOf(listOf(files[0], files[2]), listOf(files[1])), reviewGroups(files))
    }

    @Test
    fun combinesAllAndKeepsHighestGrade() {
        val calls = mutableListOf<AgentJob>()
        val result = run {
            calls.add(it)
            AgentResult(AgentOutcome.SUCCEEDED, if (it.prompt == "구현") "구현 확인\nGRADE: T3\nVERDICT: MERGE" else pass, usage = usage)
        }
        assertEquals(listOf(5, 4, 3), calls.map { it.assignment.agent.profile.budgetUsd.toInt() })
        assertTrue("구현 확인" in calls.last().prompt && "확인했습니다." in calls.last().prompt)
        assertEquals(3L, result.usage!!.models.single().inputTokens)
        assertEquals(BigDecimal(3), result.usage.models.single().estimatedCostUsd)
        assertEquals(MergeGrade.T3, MergeVerdict.read(result.finalResponse).grade)
        assertEquals(FixResult.APPROVED, MergeVerdict.read(result.finalResponse).result)
    }

    @Test
    fun neverOverridesProblems() {
        for ((answer, expected) in listOf(
            "문제\nGRADE: T2\nVERDICT: FIX" to FixResult.RETURNED,
            "문제\nGRADE: T3\nVERDICT: HOLD" to FixResult.HELD,
            "문제\nVERDICT: MERGE" to FixResult.HELD,
            "" to FixResult.HELD,
        )) {
            val result = run { AgentResult(AgentOutcome.SUCCEEDED, if (it.prompt == "구현") answer else pass, usage = usage) }
            assertEquals(expected, MergeVerdict.read(result.finalResponse).result)
        }
    }

    @Test
    fun neverRecordsPartialSuccessOnShutdown() {
        val error = assertThrows(AgentInterruptedException::class.java) {
            run { throw AgentInterruptedException(AgentResult(AgentOutcome.SUCCEEDED, pass, usage = usage)) }
        }
        assertEquals(AgentOutcome.INTERRUPTED, error.result.outcome)
        assertEquals(1L, error.result.usage!!.models.single().inputTokens)
    }

    @Test
    fun stopsBeforeExceedingBudget() {
        val spent = AgentUsage(listOf(ModelUsage("model", 1, 2, 0, 0, BigDecimal(5))), true)
        val result = run {
            assertEquals("구현", it.prompt)
            AgentResult(AgentOutcome.SUCCEEDED, pass, usage = spent)
        }
        assertEquals(AgentOutcome.BUDGET_EXCEEDED, result.outcome)
    }

    @Test
    fun requiresSuccessfulSummary() {
        val result = run {
            if (it.prompt.startsWith("종합")) AgentResult(AgentOutcome.TIMED_OUT)
            else AgentResult(AgentOutcome.SUCCEEDED, pass, usage = usage)
        }
        assertEquals(AgentOutcome.TIMED_OUT, result.outcome)
        assertEquals(2L, result.usage!!.models.single().inputTokens)
    }

    @Test
    fun respectsCancellationBetweenParts() {
        val result = run {
            assertEquals("구현", it.prompt)
            it.cancel.send()
            AgentResult(AgentOutcome.SUCCEEDED, pass, usage = usage)
        }
        assertEquals(AgentOutcome.CANCELED, result.outcome)
    }

    @Test
    fun stopsOnFailureOrUnknownSpend() {
        val result = run {
            if (it.prompt == "구현") AgentResult(AgentOutcome.SUCCEEDED, pass, usage = usage)
            else {
                assertEquals("테스트", it.prompt)
                AgentResult(AgentOutcome.LIMIT_EXCEEDED)
            }
        }
        assertEquals(AgentOutcome.LIMIT_EXCEEDED, result.outcome)
        assertEquals(false, result.usage!!.complete)
        assertEquals(AgentOutcome.FAILED, run { AgentResult(AgentOutcome.SUCCEEDED, pass) }.outcome)
    }
}
