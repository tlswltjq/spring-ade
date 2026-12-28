package com.ade.storage

import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestProjects
import com.ade.domain.Goal
import com.ade.domain.GoalFinding
import com.ade.domain.GoalId
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalLimits
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalRound
import com.ade.domain.GoalStatus
import com.ade.domain.IssuePublication
import com.ade.domain.Project
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class, TestGoals::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7"])
class GoalRepositoryTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val goalRepository: GoalRepository,
) {
    private val viewer: Viewer = testProjects.viewer()
    private val project: Project = testProjects.create(viewer)

    @BeforeEach
    @AfterEach
    fun clean() = testGoals.clean()

    @Test
    @DisplayName("Goal과 바퀴, 나눈 이슈를 고친 대로 다시 읽는다")
    fun readsBackWhatItWrote() {
        val created: Goal = testGoals.create(viewer, project, issueNumber = null)
        assertEquals(emptyList<Any>(), created.requirements)
        assertEquals(IssuePublication.NONE, created.issue)

        val changed: Goal = created.copy(
            status = GoalStatus.STOPPED, round = 2, limits = GoalLimits(10, 40, BigDecimal(60)), requirements = listOf("이유를 보여 준다", "\"따옴표\"와\n줄바꿈"),
            issue = IssuePublication(12, NOW, 1, NOW), note = "멈췄다", updatedAt = NOW, endedAt = NOW,
        )
        goalRepository.update(changed)
        val read: Goal = checkNotNull(goalRepository.find(created.id))
        assertEquals(changed.copy(limits = read.limits), read)
        assertEquals(listOf(10, 40), listOf(read.limits.rounds, read.limits.issues))
        assertEquals(0, BigDecimal(60).compareTo(read.limits.budgetUsd))
        assertEquals(created.id, goalRepository.findByIssue(project.id, 12)?.id)
        assertEquals(listOf(created.id), goalRepository.findAll(project.id, 10).map { it.id })
        assertEquals(emptyList<Any>(), goalRepository.findUnended())
        assertNull(goalRepository.find(GoalId("gol_none")))

        val round = GoalRound(created.id, 1, TaskId("tsk_1"), null, null, emptyList(), null, NOW, null, null)
        goalRepository.appendRound(round)
        assertEquals(round, goalRepository.findRound(TaskId("tsk_1")))
        val planned: GoalRound = round.copy(outcome = GoalOutcome.ISSUES, summary = "둘로 나눴다", findings = listOf(GoalFinding(1, false, listOf("src/A.kt:3 이유가 없다"))), baseCommit = "abc", plannedAt = NOW, closedAt = NOW)
        goalRepository.updateRound(planned)
        assertEquals(listOf(planned), goalRepository.findRounds(created.id))

        val issue: GoalIssue = testGoals.addIssue(created, number = 1, issueNumber = null)
        testGoals.addIssue(created, number = 2, after = 1)
        val done: GoalIssue = issue.copy(issue = IssuePublication(13, NOW, 2, NOW), taskId = TaskId("tsk_2"), retries = 1, status = GoalIssueStatus.DROPPED, reason = "닫혔다")
        goalRepository.updateIssue(done)
        assertEquals(done, goalRepository.findIssue(project.id, 13))
        assertEquals(listOf(emptyList(), listOf(1)), goalRepository.findIssues(created.id).map { it.after })
        assertNull(goalRepository.findIssue(testProjects.create(viewer).id, 13))
    }

    companion object {
        private val NOW: Instant = Instant.parse("2026-12-27T08:00:00Z")
    }
}
