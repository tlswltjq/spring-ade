package com.ade.domain

import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReviewGateTest {
    private val time = Instant.parse("2026-01-01T10:00:00Z")
    private val policy = AutoMergePolicy.DEFAULT.copy(mode = ReviewMode.MERGE, reviewer = "other", scope = MergeScope.SMALL_CHANGES)
    private val docs = listOf(ChangedFile("docs/guide.md", null, false, 1, "+text"))
    private fun review(result: FixResult = FixResult.APPROVED, grade: MergeGrade? = MergeGrade.T1, deep: Boolean = false) =
        TaskFix(TaskId("tsk_1"), if (deep) 2 else 1, "head", FixCause.MergeReview("other", deepFor = if (deep) "크기" else null), time, result, time, "확인", grade)

    @Test
    fun approvalCannotReplaceReview() {
        for (fix in listOf(null, review(FixResult.HELD), review(FixResult.RETURNED), review(grade = null))) {
            assertFalse(ReviewDecision.of(policy, docs, listOfNotNull(fix), true).allowed)
        }
    }

    @Test
    fun onlySafeDocumentsAreAutomatic() {
        assertTrue(ReviewDecision.of(policy, docs, listOf(review()), false).allowed)
        for (path in listOf("INTENT.md", "src/A.kt", "docs/login.md")) {
            val files = listOf(ChangedFile(path, null, false, 1, "+x"))
            assertFalse(ReviewDecision.of(policy, files, listOf(review()), false).allowed, path)
            assertTrue(ReviewDecision.of(policy, files, listOf(review()), true).allowed, path)
        }
        assertFalse(ReviewDecision.of(policy, docs, listOf(review(grade = MergeGrade.T2)), false).allowed)
    }

    @Test
    fun requiresBothReviewsAndHighestGrade() {
        val strict = policy.copy(maxLines = 0)
        val first = review(grade = MergeGrade.T3)
        assertFalse(ReviewDecision.of(strict, docs, listOf(first), true).allowed)
        val both = listOf(first, review(deep = true))
        assertFalse(ReviewDecision.of(strict, docs, both, false).allowed)
        assertTrue(ReviewDecision.of(strict, docs, both, true).allowed)
        assertFalse(ReviewDecision.of(strict, docs, listOf(first, review(FixResult.RETURNED, deep = true)), true).allowed)
    }
}
