package com.ade.domain

// Goal이 다음에 할 한 걸음(GoalStepChooser). 하는 것은 GoalAdvancer다.
sealed interface GoalStep {
    // 작업이나 CI가 끝나기를 기다린다.
    data object Wait : GoalStep

    // Goal 자신의 GitHub 이슈를 만든다.
    data object PublishGoal : GoalStep

    // 다음 바퀴를 시작한다. planner는 나눌 에이전트의 이름이다.
    class StartRound(val planner: String) : GoalStep

    // 끝난 바퀴에 남은 작업을 취소한다.
    class CancelLeftovers(val tasks: List<TaskId>) : GoalStep

    // 작업의 문제가 아닌 까닭으로 실패한 것을 다시 시킨다. issue가 없으면 나누는 작업이다.
    class Retry(val task: TaskId, val issue: GoalIssue?) : GoalStep

    class PublishIssue(val issue: GoalIssue) : GoalStep

    // 사람이 이미 맡긴 작업을 그 이슈의 작업으로 삼는다.
    class Adopt(val issue: GoalIssue, val task: TaskId) : GoalStep

    class Submit(val issue: GoalIssue, val after: List<TaskId>, val agent: String) : GoalStep

    // 끝난 이슈를 DONE으로 적는다.
    class Settle(val done: List<GoalIssue>) : GoalStep

    // 바뀐 지시를 보고 다시 나눴다. 하지 않기로 한 이슈의 작업을 취소하고 PR을 닫은 뒤, 멈춰 둔 실행과 병합을 다시 하게 한다. issues가 비어 있으면 다시 하게 하기만 한다.
    class Withdraw(val issues: List<GoalIssueProgress>) : GoalStep

    // 바퀴를 끝낸다. 하지 못한 이슈는 다음 바퀴가 다시 정한다. 지시가 바뀌어 끝내는 것이면 아직 할 수 있는 이슈는 다음 바퀴로 이어 간다.
    data object CloseRound : GoalStep

    // 사람에게 묻는다. ask가 없으면 이미 물어 둔 것(GoalPlanRecorder)이다.
    class Ask(val obstacle: GoalObstacle, val ask: GoalAsk?) : GoalStep

    // 요구 사항을 모두 채웠다. isChecked는 기준 branch의 CI로도 확인했는지다.
    class Finish(val isChecked: Boolean) : GoalStep
}

// Goal이 사람 없이 나아가지 못하는 까닭. question은 바꾸지 않는다. 지금 물어 둔 것과 같은지 이것으로 견준다(Goal.note). 바꿔야 하면 적어 둔 것도 함께 바꾼다(V41).
enum class GoalObstacle(
    val question: String,
    // 계속하라는 선택지.
    val carryOn: String,
    val reason: String,
    // 상한이라 답을 받을 때까지 새로 실행하지 않는다.
    val isLimit: Boolean = false,
) {
    // 나누는 agent가 물었다. 질문과 선택지는 agent가 정한다.
    QUESTION("", "", ""),
    BASE_BRANCH("프로젝트의 기준 브랜치가 바뀌었습니다. 새 기준 브랜치에서 계속할까요?", "새 기준 브랜치에서 다시 나눠 계속한다", "기준 브랜치가 다르면 이전 작업이 새 브랜치에 없을 수 있어, 코드를 다시 확인하고 남은 작업을 나눕니다."),
    PUBLICATION("GitHub가 이슈를 만들지 못하게 합니다. 고쳤나요?", "고쳤으니 다시 만든다", "이슈가 있어야 작업을 맡길 수 있습니다."),
    AGENT("일을 맡을 에이전트를 쓸 수 없습니다. 고쳤나요?", "고쳤으니 계속한다", "에이전트가 있어야 나누고 고칠 수 있습니다."),
    PLAN_STOPPED("지시를 나누는 작업이 취소됐습니다. 다시 할까요?", "다시 나눈다", "지시를 이슈로 나누어야 작업을 진행할 수 있습니다."),
    PERSON("사람이 볼 것만 남았습니다. 어떻게 할까요?", "남은 것은 두고, 코드를 다시 보고 계속한다", "PR을 병합하면 답변하지 않아도 이어서 진행합니다. 직접 확인할 시간이 없으면 남은 작업부터 진행할 수 있습니다."),
    STUCK("두 회차 동안 병합한 것이 없습니다. 더 해 볼까요?", "다시 나눠 한 번 더 한다", "실패한 이유를 반영해 다른 방식으로 나눕니다. 지시가 모호했다면 중단하고 더 구체적인 지시로 새로 시작하는 편이 좋습니다."),
    BASE_CI("요구 사항은 모두 채웠다고 보았지만, 기준 브랜치의 CI가 통과하지 않았습니다. 어떻게 할까요?", "CI를 고치는 일을 나눠 계속한다", "CI가 통과해야 목표가 완료됐다고 볼 수 있습니다. GitHub에서 CI를 다시 실행해 통과하면 답변하지 않아도 완료됩니다."),
    RESTORED("서버의 기록을 백업에서 되살렸습니다. 이 지시를 이어서 할까요?", "코드를 다시 보고 이어서 한다", "기준 브랜치의 현재 코드를 다시 읽고 남은 작업만 나눕니다. 이미 병합한 작업은 다시 진행하지 않습니다."),
    ROUND_LIMIT("정해 둔 횟수만큼 나눠 했지만 끝나지 않았습니다. 더 할까요?", "더 한다", "지금까지 병합한 것은 그대로 있습니다.", isLimit = true),
    ISSUE_LIMIT("이슈를 정해 둔 수만큼 만들었습니다. 더 만들까요?", "더 만든다", "지금까지 만든 이슈와 병합한 것은 그대로 있습니다.", isLimit = true),
    BUDGET("정해 둔 비용을 거의 다 썼습니다. 더 쓸까요?", "더 쓴다", "지금까지 병합한 것은 그대로 있습니다.", isLimit = true),
    ;

    fun ask(background: String, carryOn: String = this.carryOn, recommended: Int? = 1, reason: String = this.reason): GoalStep.Ask =
        GoalStep.Ask(this, GoalAsk(question, background, listOfNotNull(carryOn, FINISH.takeIf { this == BASE_CI }, STOP), recommended, reason))

    companion object {
        // 이대로 답하면 멈추거나 끝낸다. 그 밖의 답은 계속하라는 것이고, 다음 바퀴의 나누는 agent가 읽는다.
        const val STOP = "여기서 멈춘다"
        const val FINISH = "끝난 것으로 한다"

        // 자동 병합이 스스로 멈췄을 때 PERSON의 이유. 병합한 뒤 CI가 실패했으면, 열린 PR을 병합할 때 깨진 것 위에 더 쌓인다.
        const val HALTED = "자동 병합이 중단된 원인을 먼저 해결하고 '판정하고 병합'을 다시 선택해 주세요. 이후 남은 PR이 병합되면 답변하지 않아도 이어서 진행합니다."

        // 나눈 이슈가 상한을 넘었을 때의 계속하라는 선택지(GoalPlanRecorder).
        const val MORE_ISSUES = "계속한다. 처음에 정한 상한만큼 더 한다"

        // 직접 쓴 답도 뜻이 뚜렷하면 멈춘다. 그대로 넘기면 계속하라는 답이 된다. 고른 것이면 STOP만 본다. 나누는 agent가 낸 선택지가 "취소"일 수 있다.
        fun isStop(answer: GoalAnswer): Boolean = answer.chosen == STOP || (answer.chosen == null && answer.answer?.let { isStopWord(it) } == true)

        // 글 전체가 멈추라는 말 하나인지.
        fun isStopWord(text: String): Boolean = text.trim().trimEnd('.', '!', '~') in STOPS

        // 서버가 물은 것인지. 나누는 agent가 물었으면 false다. 서버가 물은 것은 선택지로 정한다. 글로 답하면 무슨 뜻이든 계속하라는 답이 된다.
        fun isAskedByServer(question: String): Boolean = entries.any { it != QUESTION && it.question == question }

        // "/ade" 뒤에 쓴 말이 목표를 멈추라는 것뿐인지. 질문의 답보다 넓게 본다. 답에서 "취소해 주세요"는 물은 것을 취소하라는 말일 수 있고, 멈추면 되돌릴 수 없다.
        // 긴 글에서는 정규식이 stack을 다 쓴다. 멈추라고만 한 말은 짧다.
        fun isStopCommand(text: String): Boolean = text.length <= MAX_STOP_LENGTH && text.trim().trimEnd('.', '!', '~').let { it in STOPS || STOP_COMMAND.matches(it) }

        // 더 하라고만 한 답이라 시킨 일은 달라지지 않았다. 조건을 덧붙였으면 달라졌을 수 있다.
        fun isOnlyMore(answer: String?): Boolean = answer in ONLY_MORE

        private const val MAX_STOP_LENGTH = 100
        private val STOPS: Set<String> = setOf(STOP, "멈춘다", "멈춰", "멈춰줘", "멈춰 줘", "그만", "그만해", "그만둬", "중단", "중단해", "취소", "stop", "Stop")

        // "중지해 주세요", "이제 그만", "목표를 멈춰 줘"처럼 멈추라고만 한 말.
        private val STOP_COMMAND = Regex(
            """(?:(?:이제|여기서|이|목표를?|작업을?)\s+)*(?:(?:중지|중단|정지|취소|종료|그만)(?:\s*(?:해요?|해라|하자|하세요|하십시오|한다|합니다))?|멈춰요?|멈춰라|멈추자|멈추세요|멈추십시오|멈춘다|멈춤|그만둬요?|그만두자|그만두세요|그만둔다|stop|cancel)(?:\s*(?:줘요?|주세요|주십시오))?""",
            RegexOption.IGNORE_CASE,
        )
        private val ONLY_MORE: Set<String> = setOf(ROUND_LIMIT, ISSUE_LIMIT, BUDGET, PUBLICATION, AGENT, PLAN_STOPPED, STUCK, RESTORED).map { it.carryOn }.toSet() + MORE_ISSUES
    }
}
