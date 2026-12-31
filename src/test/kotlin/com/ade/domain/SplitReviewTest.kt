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
    fun keepsRequestsEvenWhenSummaryUsesWrongSection() {
        val fix = "### 수정이 필요한 사항\n1. 실패를 반환해야 한다 | A.kt:8 성공을 반환한다\nGRADE: T2\nVERDICT: FIX"
        val summary = "### 확인 결과\n- [1,999] 테스트 통과\n### 확인하지 못한 범위\n- 운영 DB\nGRADE: T1\nVERDICT: MERGE"
        val verdict = MergeVerdict.read(review(fix, pass, summary).finalResponse)
        assertEquals(FixResult.RETURNED, verdict.result)
        assertTrue("### 수정이 필요한 사항\n- 실패를 반환해야 한다\n  - A.kt:8 성공을 반환한다" in verdict.report)
        assertTrue("### 확인 결과\n- 테스트 통과\n\n### 확인하지 못한 범위\n- 운영 DB" in verdict.report)
    }

    @Test
    fun keepsUnstructuredReasonAndMissingGrade() {
        val verdict = MergeVerdict.read(review("결제 권한을 확인해 주세요.\nVERDICT: HOLD", pass, pass).finalResponse)
        assertEquals(FixResult.HELD, verdict.result)
        assertTrue("결제 권한을 확인해 주세요." in verdict.report && "등급을 확인하지 못해" in verdict.report)
    }

    @Test
    fun keepsUnrelatedIssueBlockIntact() {
        val summary = "### 확인 결과\n- 정상 동작\n${AgentFinding.EXAMPLE}\nGRADE: T2\nVERDICT: MERGE"
        val result = review(pass, pass, summary)
        assertTrue(AgentFinding.EXAMPLE in checkNotNull(result.finalResponse))
        assertEquals("묶음 1\n$pass\n\n묶음 2\n$pass", result.withResponse("종합").reviewParts)
    }

    private fun review(first: String, second: String, summary: String): AgentResult {
        val answers = listOf(first, second, summary).iterator()
        return run { AgentResult(AgentOutcome.SUCCEEDED, answers.next(), usage = usage) }
    }

    @Test
    fun showsEachQuestionOnce() {
        val questions = listOf("승인 방식은?", "DB 이전 순서는?", "문서 경로는?")
        val report = "### 담당자가 결정할 사항\n" + questions.joinToString("\n") { "- $it" } + "\nGRADE: T3\nVERDICT: HOLD"
        val text = checkNotNull(review(report, report, report).finalResponse)
        questions.forEach { assertEquals(1, text.split(it).size - 1, text) }
        assertTrue("묶음" !in text, text)
    }

    @Test
    fun keepsEvidenceWhenOnlyOneDuplicateIsCited() {
        val part = "### 수정이 필요한 사항\n- 잠금 누락 | A.kt:1\nGRADE: T2\nVERDICT: FIX"
        val summary = "### 수정이 필요한 사항\n- [1] 잠금을 추가해야 합니다.\nGRADE: T2\nVERDICT: FIX"
        val text = checkNotNull(review(part, part.replace("A.kt", "B.kt"), summary).finalResponse)
        assertTrue("잠금 누락" !in text && "잠금을 추가해야 합니다." in text && "A.kt:1" in text && "B.kt:1" in text, text)
    }

    @Test
    fun combinesEvidenceAndRestoresOmittedFindings() {
        val first = "### 변경 내용\n묶음 설명\n### 담당자가 결정할 사항\n- 승인 방식은? | A.kt:1 자동 승인\nGRADE: T4\nVERDICT: HOLD"
        val second = "### 담당자가 결정할 사항\n- 누가 승인하나? | B.kt:3 수동 승인\n### 수정이 필요한 사항\n- 잠금 누락 | C.kt:8 동시 실행\nGRADE: T2\nVERDICT: FIX"
        val summary = "### 담당자가 결정할 사항\n- [1,2] 승인 주체는?\n### 수정이 필요한 사항\n- D.kt:5 시간 초과\nGRADE: T1\nVERDICT: MERGE"
        val verdict = MergeVerdict.read(review(first, second, summary).finalResponse)
        assertEquals(MergeGrade.T4, verdict.grade)
        assertEquals(FixResult.HELD, verdict.result)
        listOf("승인 주체는?", "A.kt:1 자동 승인", "B.kt:3 수동 승인", "잠금 누락", "C.kt:8 동시 실행", "D.kt:5 시간 초과").forEach {
            assertEquals(1, verdict.report.split(it).size - 1, verdict.report)
        }
        listOf("[1,2]", "묶음 설명", "누가 승인하나?").forEach { assertTrue(it !in verdict.report, verdict.report) }
    }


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
