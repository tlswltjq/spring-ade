package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.GoalRepository
import org.springframework.stereotype.Component

// Goal의 이슈에 "/ade"로 쓴 댓글이 시킨 것을 한다. "/ade 중지"면 멈추고, 그 밖의 말이면 지시를 더한다. 질문의 답인지는 부르는 쪽(IssueRequestSubmitter)이 먼저 가린다.
@Component
@ConditionalOnAppMode
class GoalCommander(
    private val goalRepository: GoalRepository,
    private val goalStopper: GoalStopper,
    private val goalReviser: GoalReviser,
) {
    // 그 이슈가 Goal의 것이 아니면 null이다. 사람이 쓴 이슈에서 시작한 Goal은 끝나거나 멈추면 없다.
    fun find(repository: RepositoryRef, issueNumber: Int): Goal? = repository.projectId?.let { goalRepository.findByIssue(it, issueNumber) }

    // 사람이 쓴 이슈에서 시작한 Goal이 끝났거나 멈췄으면 거기에 다시 멈추라고 쓴 것에 답할 말. 그 밖이면 null이다.
    fun refuseLateStop(repository: RepositoryRef, issueNumber: Int, remark: Remark): String? =
        ENDED_ADOPTED.takeIf { isOnlyStop(read(remark)) && repository.projectId?.let { goalRepository.hasEndedOn(it, issueNumber) } == true }

    // 시킨 말. email로 답해 뒤에 붙은 남의 글은 뺀다. 두면 다른 사람이나 agent가 쓴 것이 사람의 지시가 되고, 멈추라는 말도 알아보지 못한다.
    fun read(remark: Remark): String = QuotedMail.remove(remark.instruction)

    // 첫 줄이 멈추라는 말뿐이면 true다. "중지 버튼을 고친다"처럼 말이 이어지면 지시다.
    // 다음 줄부터는 대개 까닭이나 서명이다. 지시로 읽으면 나누는 agent가 하던 것을 모두 그만두고, 목표가 끝난 것으로 적고 이슈를 닫는다.
    fun isStop(text: String): Boolean = GoalObstacle.isStopCommand(text.trim().lineSequence().first())

    // 서명 말고는 멈추라는 말뿐인지. 멈출 목표가 없는 이슈에서는 "취소" 다음 줄에 적은 것이 새로 맡기는 일일 수 있다.
    fun isOnlyStop(text: String): Boolean = GoalObstacle.isStopCommand(SIGNATURE.split(text.trim(), limit = 2).first())

    // 작업을 취소하므로 트랜잭션 밖에서 부른다. 이미 멈췄으면 그대로다. 하지 못했으면 그 이유를 돌려준다.
    fun stop(goal: Goal): String? = try {
        goalStopper.stop(goal.id)
        null
    } catch (_: GoalEndedException) {
        ENDED
    }

    // 부르는 쪽의 트랜잭션 안에서 부른다. 받았으면 그 답까지 적는다. 받지 못했으면 이유를 돌려준다.
    fun revise(goal: Goal, instruction: String, by: String): String? = when {
        instruction.isBlank() -> "더할 지시가 없다. `/ade ` 뒤에 바꿀 것을 적거나, 멈추려면 `/ade 중지`라고 쓴다."
        instruction.length > TaskOrder.MAX_INSTRUCTION_LENGTH -> "지시는 ${TaskOrder.MAX_INSTRUCTION_LENGTH}자까지다. 줄여서 새로 쓴다."
        else -> when (goalReviser.revise(goal.id, instruction, by)) {
            null -> null
            RevisionRefusal.ENDED -> ENDED
            RevisionRefusal.TOO_MANY -> "지시를 ${GoalReviser.MAX_INSTRUCTIONS}번 더해 더는 받지 않는다. 이 목표를 멈추고, 모두 모아 새로 시작한다."
        }
    }

    companion object {
        // "---"나 "--"만 있는 줄부터.
        private val SIGNATURE = Regex("""\n---?[ \t]*\r?(?=\n|$)""")
        private const val ENDED = "이미 끝났거나 멈춘 목표다. 더 할 것이 있으면 새 이슈에 적고 거기에 `/ade 목표`라고 쓰거나, ADE의 화면에서 새로 시작한다."
        private const val ENDED_ADOPTED = "이미 끝났거나 멈춘 목표다. 다시 하려면 이슈를 고치고 `/ade 목표`라고 새로 쓴다."
    }
}
