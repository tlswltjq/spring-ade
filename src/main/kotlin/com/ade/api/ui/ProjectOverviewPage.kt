package com.ade.api.ui

import com.ade.domain.GitHubSite
import com.ade.domain.GoalBoard
import com.ade.domain.Project
import com.ade.domain.ProjectOverview
import com.ade.domain.ProjectSetup
import com.ade.domain.ProjectState
import com.ade.domain.TaskStage
import com.ade.domain.VerificationStatus
import com.ade.domain.WorkObstacle
import com.ade.domain.WorkReadiness

// 프로젝트의 첫 화면에 보여 줄 것. 사람이 다음에 할 일을 맨 위에 둔다.
class ProjectOverviewPage(
    val head: ProjectHead,
    // 지시를 적는 칸. 일을 맡는 프로젝트가 아니면 없다. 다만 적은 것이 거절됐으면 남긴다.
    val goalForm: GoalForm?,
    val goals: List<GoalRow>,
    // 끝난 것 몇 개.
    val endedGoals: List<GoalRow>,
    val steps: List<NextStep>,
    val pausable: Boolean,
    val cells: List<StageCell>,
    val tasks: ProjectTaskTable,
    val analyses: List<AnalysisRow>,
    // 고를 제안이 남은 분석이 여기에 다 보이지 않는지.
    val hasMoreAnalyses: Boolean,
    val settings: ProjectFacts?,
) {
    companion object {
        fun of(overview: ProjectOverview, setup: ProjectSetup, goals: GoalBoard, input: GoalInput, site: GitHubSite, times: Times): ProjectOverviewPage {
            val project: Project = overview.summary.project
            return ProjectOverviewPage(
                head = ProjectHead.of(project, ProjectSection.OVERVIEW, site),
                goalForm = if (project.state == ProjectState.READY || input.unsent) GoalForm.of(overview, goals, input) else null,
                goals = goals.ongoing.map { GoalRow.of(it, times) },
                endedGoals = goals.ended.map { GoalRow.of(it, times) },
                steps = stepsOf(overview, setup),
                pausable = project.state == ProjectState.READY,
                cells = ProjectCard.cellsOf(overview.summary),
                tasks = ProjectTaskTable(project.repository.name, overview.recentTasks.map { TaskRow.of(it, site, times) }),
                analyses = overview.undecided.map { AnalysisRow.of(it, times) },
                hasMoreAnalyses = overview.summary.undecided > overview.undecided.size,
                settings = setup.active?.let {
                    ProjectFacts(it.settings.baseBranch, overview.tasks.defaultAgent, overview.analyses.defaultAgent, it.settings.checks.map { check -> CheckFact(check.command, placeOf(check)) })
                },
            )
        }

        private fun stepsOf(overview: ProjectOverview, setup: ProjectSetup): List<NextStep> {
            val project: Project = overview.summary.project
            val base = "/ui/projects/${project.id.value}"
            return when (project.state) {
                ProjectState.DRAFT -> listOf(draftStep(setup, "$base/settings"))
                ProjectState.VERIFYING -> listOf(NextStep("검증이 도는지 확인하고 있습니다.", "통과하면 이슈를 맡길 수 있습니다. 라이브러리를 처음 받느라 몇 분 걸립니다.", link = StepLink("View progress", "$base/settings#verification")))
                ProjectState.PAUSED -> listOf(NextStep("일을 멈춰 두었습니다. 멈춘 사이에 이슈에 쓴 댓글에는 다시 시작해도 움직이지 않습니다.", button = StepButton("Resume", "$base/resume"))) + newSettings(setup, base)
                ProjectState.BLOCKED -> listOf(
                    NextStep(
                        "저장소를 볼 권한을 잃어 멈췄습니다. ${project.blockedReason.orEmpty()}".trim(),
                        "GitHub에서 App의 설치와 저장소의 권한을 되돌린 뒤 다시 확인합니다. " + if (project.activeRevisionId == null) "되찾으면 설정을 이어서 합니다." else "되찾으면 Paused가 되고, Resume을 눌러야 일을 맡습니다.",
                        StepLink("GitHub App settings", INSTALLATION), StepButton("Recheck access", "$base/recheck"),
                        note = overview.recheckScope?.let { RecheckNotice.describe(it) },
                    ),
                )
                ProjectState.ARCHIVED -> listOf(NextStep("보관한 프로젝트입니다. 기록만 볼 수 있습니다.", "되살리면 설정을 다시 확인해야 일을 맡습니다.", button = StepButton("Restore", "$base/restore")))
                ProjectState.READY -> readySteps(overview, base) + newSettings(setup, base)
            }
        }

        // 첫 설정을 저장하고, 확인하고, 일을 맡기기 시작하는 차례다.
        private fun draftStep(setup: ProjectSetup, settings: String): NextStep = when (setup.latest?.let { setup.verification?.status ?: VerificationStatus.CANCELED }) {
            null -> NextStep("아직 시작하지 않았습니다.", "저장소를 읽어 설정을 채워 줍니다. 보고 시작하면 됩니다.", StepLink("Set up", settings))
            VerificationStatus.QUEUED, VerificationStatus.RUNNING -> NextStep("검증이 도는지 확인하고 있습니다.", "통과하면 이슈를 맡길 수 있습니다.", link = StepLink("View progress", "$settings#verification"))
            VerificationStatus.SUCCEEDED -> NextStep("설정을 확인했습니다. 이제 일을 맡기기 시작할 수 있습니다.", link = StepLink("Review & activate", "$settings#verification"))
            VerificationStatus.FAILED -> NextStep("저장한 설정으로 검증이 통과하지 못했습니다.", link = StepLink("View failure", "$settings#verification"))
            VerificationStatus.CANCELED, VerificationStatus.INTERRUPTED -> NextStep("설정을 저장했습니다. 검증이 통과하면 시작합니다.", link = StepLink("Continue setup", "$settings#verification"))
        }

        private fun readySteps(overview: ProjectOverview, base: String): List<NextStep> {
            val steps: MutableList<NextStep> = mutableListOf()
            listOf(overview.tasks to "작업", overview.analyses to "분석").forEach { (readiness, work) -> obstacleStep(readiness, overview.summary.project.state, work)?.let { steps += it } }
            if (overview.tasks.obstacle == null && overview.tasks.defaultAgent == null) {
                steps += NextStep("기본 에이전트를 정하지 않아 이슈의 /ade 댓글은 맡을 수 없습니다.", "화면에서는 에이전트를 골라 맡길 수 있습니다.", StepLink("Choose agent", "$base/settings"))
            }
            fun count(stage: TaskStage): Int = overview.summary.counts[stage] ?: 0
            if (count(TaskStage.QUESTION) > 0) {
                steps += NextStep("답을 기다리는 작업이 ${count(TaskStage.QUESTION)}개 있습니다.", "답하면 멈춘 일을 이어서 합니다.", StepLink("Questions", ProjectTasksPage.href(overview.summary.project.id.value, TaskStage.QUESTION)))
            }
            if (count(TaskStage.REVIEW) > 0) steps += NextStep("검토할 PR이 ${count(TaskStage.REVIEW)}개 있습니다.", link = StepLink("Pull requests", "$base/pulls"))
            if (count(TaskStage.FAILED) > 0) {
                steps += NextStep("실패한 작업이 ${count(TaskStage.FAILED)}개 있습니다.", link = StepLink("Failed tasks", ProjectTasksPage.href(overview.summary.project.id.value, TaskStage.FAILED)))
            }
            if (overview.summary.undecided > 0) steps += NextStep("고를 제안이 남은 분석이 ${overview.summary.undecided}개 있습니다.", link = StepLink("Proposals", "#undecided"))
            if (overview.tasks.obstacle == null) steps += NextStep("이슈를 골라 작업이나 분석을 맡깁니다.", link = StepLink("Issues", "$base/issues"))
            return steps
        }

        // 분석을 맡을 에이전트가 없는 것은 쓰지 않는 것일 수 있어 알리지 않는다. 이슈의 화면에는 이유가 보인다.
        private fun obstacleStep(readiness: WorkReadiness, state: ProjectState, work: String): NextStep? {
            val obstacle: WorkObstacle = readiness.obstacle ?: return null
            if (work == "분석" && obstacle == WorkObstacle.NO_AGENT) return null
            return NextStep(messageOf(obstacle, state, work), link = if (obstacle == WorkObstacle.NO_AGENT) StepLink("New agent", "/ui/agents/new") else StepLink("Agents", "/ui/agents"))
        }

        private fun newSettings(setup: ProjectSetup, base: String): List<NextStep> =
            if (setup.latest == null || setup.latest.id == setup.active?.id) emptyList()
            else listOf(NextStep("저장했지만 아직 쓰지 않는 설정이 있습니다. 확인하고 바꾸기 전까지는 전의 설정으로 일합니다.", link = StepLink("View settings", "$base/settings#verification")))

        // App을 설치하거나 볼 수 있는 저장소를 바꾸러 GitHub로 가는 주소.
        const val INSTALLATION = "/ui/installations/new"
    }
}

// 사람이 다음에 할 일 하나.
class NextStep(
    val text: String,
    val detail: String? = null,
    val link: StepLink? = null,
    // 바로 상태를 바꾸는 버튼.
    val button: StepButton? = null,
    // 버튼을 누르면 어디까지 미치는지.
    val note: String? = null,
)

class StepLink(val label: String, val href: String)

class StepButton(val label: String, val action: String)

// 지금 따르는 설정.
class ProjectFacts(
    val baseBranch: String,
    // 정하지 않았거나 등록하지 않았으면 없다.
    val agent: String?,
    val analyst: String?,
    val checks: List<CheckFact>,
)

class CheckFact(
    val command: String,
    // 실행할 곳.
    val place: String,
)

// 작업 현황의 표(tasks.html)에 넘길 것. 저장소의 이름이 있으면 줄마다 적지 않는다.
class ProjectTaskTable(
    val repo: String,
    val tasks: List<TaskRow>,
)
