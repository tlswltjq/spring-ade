package com.ade.api.ui

import com.ade.domain.AttemptActivity
import com.ade.domain.CheckProgress
import com.ade.domain.GitHubSite
import com.ade.domain.Goal
import com.ade.domain.GoalBoard
import com.ade.domain.GoalDetail
import com.ade.domain.GoalFinding
import com.ade.domain.GoalId
import com.ade.domain.GoalInstruction
import com.ade.domain.GoalIssueState
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalIssueView
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalReviser
import com.ade.domain.GoalRoundView
import com.ade.domain.GoalStatus
import com.ade.domain.GoalView
import com.ade.domain.InquiryStatus
import com.ade.domain.MergeScope
import com.ade.domain.ProjectId
import com.ade.domain.ProjectOverview
import com.ade.domain.PullRequestState
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskStatus
import com.ade.domain.TaskWait
import com.ade.domain.shorten
import java.util.UUID

// 지시를 적는 칸에 보낸 것. 거절되면 적은 그대로 다시 보여 준다.
class GoalInput(
    val instruction: String = "",
    val key: String = UUID.randomUUID().toString(),
    val unsent: Boolean = false,
)

// 프로젝트의 첫 화면 맨 위의, 지시 하나를 적는 칸.
class GoalForm(
    val instruction: String,
    val key: String,
    val unsent: Boolean,
    // 지금 맡길 수 없으면 그 이유.
    val blocked: String?,
    val isPublic: Boolean,
    // 서버가 스스로 병합하는 PR. 없으면 사람이 모두 병합해야 나아간다.
    val merging: String?,
    val isHalted: Boolean,
    val budget: String,
) {
    val maxLength: Int get() = TaskOrder.MAX_INSTRUCTION_LENGTH

    companion object {
        fun of(overview: ProjectOverview, board: GoalBoard, input: GoalInput) = GoalForm(
            input.instruction, input.key, input.unsent,
            blocked = overview.tasks.obstacle?.let { messageOf(it, overview.summary.project.state, "작업") }
                ?: "코드를 쓸 기본 에이전트를 정하지 않았습니다. 설정에서 고르면 맡길 수 있습니다.".takeIf { overview.tasks.defaultAgent == null },
            isPublic = !overview.summary.project.repository.isPrivate,
            merging = board.merging?.let { if (it == MergeScope.DOCUMENTS) "문서만 변경한 PR은 자동 병합하고, 나머지는 리뷰한 뒤 승인을 요청합니다." else "안전한 PR은 자동 병합하고, 나머지는 검토를 요청합니다." }, isHalted = board.isHalted, budget = usd(board.limits.budgetUsd).removeSuffix(".00"),
        )
    }
}

class GoalLink(
    val id: String,
    val href: String,
    // 지시의 첫 줄.
    val title: String,
    val badge: Badge,
) {
    companion object {
        private const val MAX_TITLE = 120

        fun of(goal: Goal) = GoalLink(goal.id.value, href(goal.projectId, goal.id), titleOf(goal.instruction), goal.status.badge)

        fun href(project: ProjectId, goal: GoalId): String = "/ui/projects/${project.value}/goals/${goal.value}"

        private fun titleOf(instruction: String): String =
            instruction.lineSequence().first { it.isNotBlank() }.trim().shorten(MAX_TITLE)
    }
}

val GoalStatus.badge: Badge
    get() = when (this) {
        GoalStatus.ACTIVE -> Badge("실행 중", "running")
        GoalStatus.ASKING -> Badge("답변 필요", "warning")
        GoalStatus.LIMITED -> Badge("한도 도달", "warning")
        GoalStatus.DONE -> Badge("완료", "good")
        GoalStatus.STOPPED -> Badge("중지됨", "plain")
    }

// 프로젝트의 첫 화면에 보여 줄 Goal 하나.
class GoalRow(
    val link: GoalLink,
    val progress: String,
    val cost: String,
    val waitsForAnswer: Boolean,
    val started: Moment,
) {
    companion object {
        fun of(view: GoalView, times: Times) = GoalRow(GoalLink.of(view.goal), progressOf(view), usd(view.spentUsd), waitsForAnswer = view.question != null, times.moment(view.goal.createdAt))

        fun progressOf(view: GoalView): String {
            val counted: List<GoalIssueView> = countedOf(view)
            return if (counted.isEmpty()) (if (view.goal.status.isEnded) "이슈 없음" else "계획 중") else "이슈 ${counted.size}개 중 ${doneOf(counted)}개 완료"
        }

        // 진행 막대의 길이. 아직 나눈 이슈가 없으면 없다.
        fun percentOf(view: GoalView): Int? = countedOf(view).ifEmpty { null }?.let { doneOf(it) * 100 / it.size }

        // 하지 못해 다음 차례에 다시 나눈 이슈는 세지 않는다. 같은 일을 두 번 세게 된다. 하지 않기로 한 것도 세지 않는다.
        private fun countedOf(view: GoalView): List<GoalIssueView> = view.issues.filter { it.progress.issue.status != GoalIssueStatus.DROPPED && it.progress.state != GoalIssueState.WITHDRAWN }

        private fun doneOf(issues: List<GoalIssueView>): Int = issues.count { it.progress.state == GoalIssueState.DONE }
    }
}

// Goal 하나의 화면. 화면은 여기의 글을 그대로 쓴다.
class GoalPage(
    val link: GoalLink,
    val projectName: String,
    val projectHref: String,
    // 제목에 다 보이지 않으면 있다.
    val instruction: String?,
    // 도중에 더한 지시. 더한 차례다.
    val addedInstructions: List<GoalInstructionRow>,
    // 지시를 더할 수 있는지.
    val revisable: Boolean,
    val stoppable: Boolean,
    val question: InquiryCard?,
    // 답하거나 거둔 질문. 새 것부터다.
    val pastQuestions: List<InquiryCard>,
    // 지금 하는 일이나, 나아가지 못하는 이유. 질문이 있으면 그것이 이유다. 다만 프로젝트를 멈췄으면 답해도 움직이지 않으므로 함께 알린다.
    val notes: List<String>,
    // 할 일을 나누는 agent가 돌고 있으면 마지막으로 한 일.
    val activity: ActivityLine?,
    // 사람이 병합해야 나아가면 자동 병합의 화면.
    val autoMergeHref: String?,
    val progress: String,
    val percent: Int?,
    val round: String,
    val cost: String,
    val issueNumber: Int?,
    val issueHref: String?,
    val started: Moment,
    // 끝났을 때만 있다.
    val results: GoalOutcomeFacts?,
    val requirements: List<GoalRequirementRow>,
    val issues: List<GoalIssueRow>,
    // 새 것부터다.
    val rounds: List<GoalRoundRow>,
) {
    val maxLength: Int get() = TaskOrder.MAX_INSTRUCTION_LENGTH

    companion object {
        fun of(detail: GoalDetail, site: GitHubSite, times: Times): GoalPage = with(detail.view.goal) {
            val view: GoalView = detail.view
            val repository: String = view.project.repository.name
            val link: GoalLink = GoalLink.of(this)
            // 요구 사항을 본 마지막 차례의 것이다.
            val findings: Map<Int, GoalFinding> = view.rounds.lastOrNull { it.round.findings.isNotEmpty() }?.round?.findings.orEmpty().associateBy { it.requirement }
            GoalPage(
                link = link,
                projectName = repository,
                projectHref = "/ui/projects/${projectId.value}",
                instruction = instruction.takeIf { it != link.title },
                addedInstructions = view.instructions.map { GoalInstructionRow.of(it, status.isEnded, times) },
                revisable = !status.isEnded && view.instructions.size < GoalReviser.MAX_INSTRUCTIONS,
                stoppable = !status.isEnded,
                question = view.question?.let { InquiryCard.of(it, link.href, site, times) },
                pastQuestions = view.questions.filter { it.status != InquiryStatus.OPEN }.reversed().map { InquiryCard.of(it, link.href, site, times) },
                notes = notesOf(detail, times),
                activity = view.rounds.lastOrNull()?.let { detail.activities[it.plan.task.id] }?.let { ActivityLine.of(it, times) },
                autoMergeHref = "/ui/projects/${projectId.value}/auto-merge".takeIf { !status.isEnded && !view.willMerge && detail.hold == null },
                progress = GoalRow.progressOf(view),
                percent = GoalRow.percentOf(view),
                round = if (round == 0) "시작 전" else "${round}차 / 최대 ${limits.rounds}차",
                cost = "${usd(view.spentUsd)} / 최대 ${usd(limits.budgetUsd)}",
                issueNumber = issue.number,
                issueHref = issue.number?.let { site.issue(repository, it) },
                started = times.moment(createdAt),
                results = endedAt?.let { GoalOutcomeFacts.of(view, times.took(createdAt, it)) },
                requirements = requirements.mapIndexed { index, text -> GoalRequirementRow.of(text, findings[index + 1]) },
                issues = view.issues.map { issue ->
                    val task: TaskId? = issue.task?.task?.id
                    GoalIssueRow.of(issue, view, detail.waits[task], detail.activities[task], detail.checks[task], site, times)
                },
                rounds = view.rounds.reversed().map { GoalRoundRow.of(it, view, times) },
            )
        }

        private fun notesOf(detail: GoalDetail, times: Times): List<String> {
            val goal: Goal = detail.view.goal
            val plan: GoalRoundView? = detail.view.rounds.lastOrNull()?.takeIf { it.round.awaitsPlan }
            return when {
                detail.hold != null && !goal.status.isEnded -> listOf(messageOf(detail.hold))
                detail.view.question != null -> emptyList()
                // 답한 뒤에도 Goal을 옮길 때까지 note에 물은 글이 남아 있다. 그것을 보여 주면 답이 가지 않은 것처럼 보인다.
                !goal.status.isEnded && goal.status != GoalStatus.ACTIVE && detail.view.questions.lastOrNull()?.status == InquiryStatus.ANSWERED -> listOf("답을 받았습니다. 곧 반영합니다.")
                goal.note != null -> listOf(goal.note)
                goal.status.isEnded -> emptyList()
                goal.revisingSince != null -> listOfNotNull(REVISING, closingOf(detail.view)) + planningOf(plan, detail, times)
                goal.round == 0 -> listOf("시작했습니다. 곧 GitHub 이슈를 만들고 할 일을 나눕니다.")
                else -> planningOf(plan, detail, times)
            }
        }

        // GitHub가 닫지 못하게 하면 여기서 멈춰 있다. 사람이 닫으면 이어 간다.
        private fun closingOf(view: GoalView): String? = view.issues.map { it.progress }.filter { it.issue.isWithdrawing && it.pullRequest?.state == PullRequestState.OPEN }.mapNotNull { it.pullRequest?.number }.ifEmpty { null }
            ?.let { numbers -> "그만두기로 한 PR을 닫고 있습니다: ${numbers.joinToString { "#$it" }}. 오래 걸리면 GitHub에서 직접 닫습니다." }

        private fun planningOf(plan: GoalRoundView?, detail: GoalDetail, times: Times): List<String> = when (plan?.plan?.task?.status) {
            TaskStatus.QUEUED -> listOf("할 일을 나누려고 기다립니다.") + waitsOf(detail.waits[plan.plan.task.id], times)
            TaskStatus.RUNNING -> listOf("코드를 읽고 할 일을 나누고 있습니다. 몇 분 걸립니다.")
            else -> emptyList()
        }

        private const val REVISING = "바뀐 지시에 맞추고 있습니다. 이어 갈 것과 그만둘 것을 정할 때까지 새로 시작하거나 병합하지 않습니다."
    }
}

class GoalInstructionRow(
    val text: String,
    val by: String,
    val at: Moment,
    val badge: Badge,
) {
    companion object {
        fun of(instruction: GoalInstruction, isEnded: Boolean, times: Times) = with(instruction) {
            GoalInstructionRow(text, by, times.moment(createdAt), if (round != null) Badge("${round}차에 반영", "good") else if (isEnded) Badge("반영 안 됨", "plain") else Badge("반영 중", "running"))
        }
    }
}

// 끝난 뒤에 돌아볼 수.
class GoalOutcomeFacts(
    val issues: Int,
    val mergedByServer: Int,
    val mergedByPerson: Int,
    val answers: Int,
    val requests: Int,
    val failedAttempts: Int,
    val took: String,
) {
    companion object {
        fun of(view: GoalView, took: String) = with(view.results) { GoalOutcomeFacts(issues, mergedByServer, merged - mergedByServer, answers, requests, failedAttempts, took) }
    }
}

class GoalRequirementRow(
    val text: String,
    val badge: Badge,
    // agent가 적은 근거.
    val evidence: List<String>,
) {
    companion object {
        fun of(text: String, finding: GoalFinding?) = GoalRequirementRow(
            text, if (finding == null) Badge("미확인", "plain") else if (finding.isMet) Badge("충족", "good") else Badge("미충족", "warning"), finding?.evidence.orEmpty(),
        )
    }
}

class GoalIssueRow(
    val id: String,
    // GitHub 이슈의 번호. 아직 만들지 않았으면 없다.
    val number: Int?,
    val title: String,
    // 작업의 화면. 아직 맡기지 않았으면 GitHub의 이슈다. 그것도 없으면 없다.
    val href: String?,
    val issueHref: String?,
    // 아직 끝나지 않은 앞의 이슈들. 예: 앞 이슈 #12, #13
    val after: String?,
    val badge: Badge,
    // 실패했거나, 사람이 봐야 하거나, 기다리는 이유.
    val reasons: List<String>,
    // 이 이슈를 맡은 agent가 돌고 있으면 마지막으로 한 일.
    val activity: ActivityLine?,
    // 서버가 이 이슈의 결과를 검증하고 있으면 지금 실행하는 것.
    val check: CheckLine?,
    val pullRequest: PullRequestLink?,
) {
    companion object {
        fun of(view: GoalIssueView, goal: GoalView, wait: TaskWait?, activity: AttemptActivity?, check: CheckProgress?, site: GitHubSite, times: Times): GoalIssueRow = with(view.progress) {
            val repository: String = goal.project.repository.name
            val issueHref: String? = issue.issue.number?.let { site.issue(repository, it) }
            val priors: List<GoalIssueView> = if (state == GoalIssueState.DONE) emptyList() else goal.issues.filter { it.progress.issue.number in issue.after && it.progress.state != GoalIssueState.DONE }
            GoalIssueRow(
                // 작업의 상세에서 이 줄로 돌아온다(ReturnLink).
                id = task?.id?.value ?: issue.id,
                number = issue.issue.number,
                title = issue.title,
                href = task?.let { "/ui/tasks/${it.id.value}" } ?: issueHref,
                issueHref = issueHref,
                after = priors.map { it.progress.issue }.ifEmpty { null }?.joinToString(prefix = "앞 이슈 ") { before -> before.issue.number?.let { "#$it" } ?: before.title },
                badge = badgeOf(view, goal.goal.status.isEnded),
                // 앞의 이슈를 기다리는 것은 after에 있다. 끝난 Goal에서는 다시 하지 않으므로 기다리는 이유가 뜻이 없다.
                reasons = listOfNotNull(reason?.replace("`", "")).ifEmpty { if (wait == null || wait.after.isNotEmpty() || goal.goal.status.isEnded) emptyList() else waitsOf(wait, times) },
                activity = activity?.let { ActivityLine.of(it, times, MAX_TARGET) },
                check = check?.let { CheckLine.of(it, times) },
                pullRequest = view.task?.pullRequest?.let { PullRequestLink.of(it, repository, site) },
            )
        }

        // 두 줄까지만 보이는 칸이라, 명령이 길어도 그 뒤의 때가 보이게 줄인다.
        private const val MAX_TARGET = 60

        private fun badgeOf(view: GoalIssueView, isEnded: Boolean): Badge {
            val task: Badge? = view.task?.let { Badge.of(it.task, it.pullRequest?.state) }
            return when (view.progress.state) {
                // 끝난 Goal의 것은 더 맡기지도, 다시 하지도 않는다.
                GoalIssueState.TODO -> Badge(if (isEnded) "시작 안 함" else "대기 중", "plain")
                GoalIssueState.RUNNING -> task ?: Badge("실행 중", "running")
                // 끝난 뒤에 사람이 같은 이슈에 다시 맡겼을 수 있어 지금의 작업이 아니라 이슈를 본다.
                GoalIssueState.DONE -> task?.takeIf { view.task.task.status.isEnded && view.progress.isMerged } ?: Badge("완료", "good")
                GoalIssueState.RETRY -> task?.takeIf { isEnded } ?: Badge("재시도 중", "warning")
                GoalIssueState.PERSON -> if (view.progress.reason == null) task ?: Badge("대기 중", "plain") else Badge("확인 필요", "warning")
                GoalIssueState.STOPPED -> Badge("중지됨", "plain")
                GoalIssueState.FAILED -> Badge("실패", "critical")
                GoalIssueState.BLOCKED -> Badge("막힘", "critical")
                GoalIssueState.WITHDRAWN -> Badge("제외됨", "plain")
            }
        }
    }
}

class GoalRoundRow(
    val number: Int,
    val badge: Badge,
    // 나누는 agent가 쓴 글.
    val summary: RenderedText?,
    // 나누지 못했으면 그 이유.
    val failure: String?,
    val taskHref: String,
    val started: Moment,
) {
    companion object {
        fun of(view: GoalRoundView, goal: GoalView, times: Times) = with(view.round) {
            val planned: Int = goal.issues.count { it.progress.issue.round == number }
            GoalRoundRow(
                number,
                when (outcome) {
                    GoalOutcome.ISSUES -> Badge("이슈 ${planned}개", "plain")
                    GoalOutcome.QUESTION -> Badge("질문함", "warning")
                    GoalOutcome.DONE -> Badge("모두 충족", "good")
                    null -> Badge.of(view.plan.task, null)
                },
                summary?.let { RenderedText.of(it) }, view.plan.task.failureReason, "/ui/tasks/${taskId.value}", times.moment(createdAt),
            )
        }
    }
}
