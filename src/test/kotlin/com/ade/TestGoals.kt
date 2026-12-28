package com.ade

import com.ade.domain.Goal
import com.ade.domain.GoalId
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalLimits
import com.ade.domain.GoalStatus
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryStatus
import com.ade.domain.InquirySubject
import com.ade.domain.IssuePublication
import com.ade.domain.Project
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.jdbc.core.simple.JdbcClient

// 테스트에서 Goal과 나눈 이슈의 행을 바로 만든다. @Import로 넣는다.
@TestConfiguration
class TestGoals(
    private val jdbcClient: JdbcClient,
    private val goalRepository: GoalRepository,
    private val inquiryDesk: InquiryDesk,
) {
    fun create(viewer: Viewer, project: Project, status: GoalStatus = GoalStatus.ACTIVE, budgetUsd: BigDecimal = BigDecimal(30), issueNumber: Int? = 100, requirements: List<String> = emptyList(), round: Int = 0): Goal {
        val now: Instant = Instant.now()
        val goal = Goal(
            id = GoalId("gol_" + randomId()),
            projectId = project.id,
            instruction = "로그인에 실패하면 이유를 보여 준다",
            baseBranch = "main",
            status = status,
            round = round,
            limits = GoalLimits(5, 20, budgetUsd),
            requirements = requirements,
            issue = IssuePublication(issueNumber, null, 0, null),
            note = null,
            createdBy = viewer.userId,
            createdAt = now,
            updatedAt = now,
            endedAt = now.takeIf { status.isEnded },
        )
        goalRepository.append(goal)
        return checkNotNull(goalRepository.find(goal.id))
    }

    fun addIssue(goal: Goal, number: Int = 1, after: Int? = null, issueNumber: Int? = 100 + number, taskId: String? = null, round: Int = 1, status: GoalIssueStatus = GoalIssueStatus.OPEN): GoalIssue {
        val issue = GoalIssue(
            id = "gis_" + randomId(), goalId = goal.id, number = number, round = round, title = "이슈 $number", body = "본문 $number", after = listOfNotNull(after),
            issue = IssuePublication(issueNumber, null, 0, null), taskId = taskId?.let { TaskId(it) }, retries = 0, status = status, reason = null, createdAt = Instant.now(),
        )
        goalRepository.appendIssue(issue)
        return goalRepository.findIssues(goal.id).single { it.number == number }
    }

    // 열린 질문에 글로 답한다.
    fun answer(goal: Goal, text: String) {
        val open: Inquiry = inquiryDesk.findAll(InquirySubject.Goal(goal.id.value)).single { it.status == InquiryStatus.OPEN }
        inquiryDesk.answer(open.id, InquiryChoice.Text(text), "octocat")
    }

    // 열린 질문에서 선택지를 고르고 조건을 덧붙인다.
    fun choose(goal: Goal, option: String, addition: String) {
        val open: Inquiry = inquiryDesk.findAll(InquirySubject.Goal(goal.id.value)).single { it.status == InquiryStatus.OPEN }
        inquiryDesk.answer(open.id, InquiryChoice.Option(open.content.options.indexOf(option) + 1, addition), "octocat")
    }

    fun clean() = listOf("inquiry", "goal_instruction", "goal_issue", "goal_round", "goal").forEach { jdbcClient.sql("delete from $it").update() }

    private fun randomId(): String = UUID.randomUUID().toString().replace("-", "")
}
