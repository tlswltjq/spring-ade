package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 진행 중인 Goal에 사람이 지시를 더한다. 앞의 지시는 고치지 않고, 나누는 agent가 때의 차례로 읽어 나중 것을 따른다.
// 더하면 새로 실행하거나 병합하는 것을 멈춘다(GoalGate). 코드를 다시 보고 하던 것 가운데 이어 갈 것과 그만둘 것을 정하는 것은 GoalAdvancer가 이어서 한다. 실행 중인 agent는 그대로 둔다.
@Component
@ConditionalOnAppMode
class GoalReviser(
    private val goalRepository: GoalRepository,
    private val goalQuestions: GoalQuestions,
    private val goalDesk: GoalDesk,
    private val goalIssueWriter: GoalIssueWriter,
    private val projectRepository: ProjectRepository,
    private val replyRepository: ReplyRepository,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // by는 더하는 사람의 GitHub 이름이다. 아직 보지 않은 마지막 지시와 같은 글이면 더하지 않는다. 버튼을 두 번 누른 것이다.
    // 받지 못했으면 그 이유를 돌려준다. 예외로 알리면 부르는 쪽의 트랜잭션까지 되돌아가, 댓글에 답할 수 없다(IssueRequestSubmitter).
    fun revise(id: GoalId, instruction: String, by: String): RevisionRefusal? {
        val text: String = instruction.trim()
        if (text.isEmpty() || text.length > TaskOrder.MAX_INSTRUCTION_LENGTH) throw InvalidGoalException()
        return transactionTemplate.execute {
            val goal: Goal = goalRepository.lock(id) ?: throw GoalNotFoundException()
            val answers: List<GoalAnswer> = goalQuestions.findAll(id)
            // 멈추라는 답을 받았으면 곧 멈춘다(GoalAdvancer). 받은 것으로 알지 않게 한다.
            if (goal.status.isEnded || answers.any { GoalObstacle.isStop(it) }) return@execute RevisionRefusal.ENDED
            val instructions: List<GoalInstruction> = goalRepository.findInstructions(id)
            if (instructions.lastOrNull()?.let { it.isPending && it.text == text } == true) return@execute null
            if (instructions.size >= MAX_INSTRUCTIONS) return@execute RevisionRefusal.TOO_MANY
            // Goal을 잠근 뒤의 때다. 나누는 작업도 Goal을 잠그고 시작하므로, 이보다 먼저 시작한 agent는 이것을 보지 못했을 수 있다.
            // DB에 적히는 자리까지만 쓴다.
            val now: Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
            goalRepository.appendInstruction(GoalInstruction(id, instructions.size + 1, text, by, now, round = null))
            val revised: Goal = goal.copy(revisingSince = now, updatedAt = now)
            // 물어 둔 것은 거둔다. 지시가 달라지면 물을 것도 달라진다. 이미 받은 답과, 답이 꼭 있어야 하는 것은 둔다.
            val isAnswered: Boolean = answers.lastOrNull()?.let { !it.isOpen && it.answer != null } == true
            if (goal.status == GoalStatus.ACTIVE || isAnswered || goal.note == GoalObstacle.RESTORED.question) goalRepository.update(revised) else goalDesk.resume(revised)
            val number: Int = goal.issue.number ?: return@execute null
            replyRepository.append(Reply.of(checkNotNull(projectRepository.find(goal.projectId)).ref, number, goalIssueWriter.revised(text, by), now))
            null
        }
    }

    companion object {
        // 나누는 agent가 모두 읽는다. 이보다 많이 바꾸면 새로 시작하는 쪽이 낫다.
        const val MAX_INSTRUCTIONS = 20
    }
}

enum class RevisionRefusal {
    // 이미 끝났거나 멈췄다.
    ENDED,

    // 정해 둔 횟수(GoalReviser.MAX_INSTRUCTIONS)만큼 더했다.
    TOO_MANY,
    ;

    fun toException(): RuntimeException = when (this) {
        ENDED -> GoalEndedException()
        TOO_MANY -> GoalInstructionLimitException()
    }
}
