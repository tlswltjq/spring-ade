package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.GoalRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// 지시를 받아 Goal을 시작한다. 이슈를 만들고 나누는 것은 GoalAdvancer가 이어서 한다.
@Component
@ConditionalOnAppMode
class GoalStarter(
    private val goalRepository: GoalRepository,
    private val goalAutoMerge: GoalAutoMerge,
    private val limits: GoalLimits,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    // before에서 다른 접수를 기다린 뒤에는 그것이 저장한 것이 보여야 한다(TaskSubmitter와 같다).
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // before와 after는 Goal의 저장과 한 트랜잭션에서, 그 앞과 뒤에 한다. 여기서 예외가 나면 Goal도 저장하지 않는다.
    // issueNumber는 사람이 쓴 이슈에서 시작할 때 그 번호다. 없으면 이슈를 새로 만든다.
    fun start(viewer: Viewer, project: Project, repository: TargetRepository, instruction: String, issueNumber: Int? = null, before: () -> Unit = {}, after: (Goal) -> Unit): Goal {
        val text: String = instruction.trim()
        if (text.isEmpty() || text.length > TaskOrder.MAX_INSTRUCTION_LENGTH) throw InvalidGoalException()
        // Goal의 PR만 병합하게 켜므로, 켠 뒤에 시작하지 못해도 달라지는 것이 없다.
        goalAutoMerge.prepare(viewer, project)
        val now: Instant = Instant.now(clock)
        val goal = Goal(
            id = GoalId("gol_" + UUID.randomUUID().toString().replace("-", "")),
            projectId = project.id,
            instruction = text,
            baseBranch = repository.baseBranch,
            status = GoalStatus.ACTIVE,
            round = 0,
            limits = limits,
            requirements = emptyList(),
            issue = IssuePublication.NONE.copy(number = issueNumber),
            note = null,
            createdBy = viewer.userId,
            createdAt = now,
            updatedAt = now,
            endedAt = null,
            isIssueAdopted = issueNumber != null,
        )
        transactionTemplate.executeWithoutResult {
            before()
            goalRepository.append(goal)
            after(goal)
        }
        return goal
    }
}
