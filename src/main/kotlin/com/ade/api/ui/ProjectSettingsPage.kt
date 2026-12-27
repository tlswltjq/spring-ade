package com.ade.api.ui

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.DefaultAgents
import com.ade.domain.GitHubSite
import com.ade.domain.Project
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectSetup
import com.ade.domain.ProjectState
import com.ade.domain.ProjectVerification
import com.ade.domain.SettingsRejectedException
import com.ade.domain.SettingsSuggestion
import com.ade.domain.VerificationStatus
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration

// 프로젝트의 설정에 보여 줄 것.
class ProjectSettingsPage(
    val head: ProjectHead,
    // 지금 고칠 수 없으면 그 이유.
    val locked: String?,
    // 어느 설정으로 일하는지.
    val status: String,
    val form: SettingsForm,
    // 거절되어 다시 보여 주는 것이다.
    val unsent: Boolean,
    // 저장소를 읽어 채운 제안의 요약. 제안을 보여 주는 화면이 아니면 없다.
    val proposal: SettingsProposal?,
    // 아직 설정을 저장한 적이 없는 새 프로젝트의 저장하는 버튼. 그 밖에는 "저장하고 ..."이다.
    val saveLabel: String,
    val editedLabel: String,
    val agents: List<Choice>,
    val analysts: List<Choice>,
    val profiles: List<Choice>,
    // 고를 수 있는 준비 방법의 내용.
    val runtimes: List<RuntimeDetail>,
    // 저장한 설정. 아직 저장한 적이 없으면 없다.
    val plan: VerificationPlan?,
    val archivable: Boolean,
) {
    companion object {
        // form이 없으면 마지막으로 저장한 설정을, 그것도 없으면 저장소의 기본 branch만 채운다.
        fun of(setup: ProjectSetup, defaults: DefaultAgents, form: SettingsForm?, suggestion: SettingsSuggestion?, site: GitHubSite, times: Times): ProjectSettingsPage {
            val project: Project = setup.project
            val proposed: SettingsForm? = suggestion?.let { SettingsForm.of(it.settings, setup.latest?.settings) }
            val shown: SettingsForm = form ?: proposed ?: setup.latest?.let { SettingsForm.of(it.settings) } ?: SettingsForm(baseBranch = project.repository.defaultBranch)
            return ProjectSettingsPage(
                head = ProjectHead.of(project, ProjectSection.SETTINGS, site),
                locked = when (project.state) {
                    ProjectState.VERIFYING -> "설정을 확인하고 있어 고칠 수 없습니다. 고치려면 먼저 Cancel을 누릅니다."
                    ProjectState.BLOCKED -> "저장소를 볼 권한이 없어 고칠 수 없습니다. Overview에서 이유를 봅니다."
                    ProjectState.ARCHIVED -> "보관한 프로젝트라 고칠 수 없습니다. Overview에서 Restore를 누릅니다."
                    else -> null
                },
                status = statusOf(setup),
                form = shown.withBlanks(),
                unsent = form != null,
                proposal = suggestion?.takeIf { form == null }?.let { SettingsProposal.of(it) },
                saveLabel = when (project.state) {
                    ProjectState.DRAFT -> "Start"
                    ProjectState.PAUSED -> "Save & verify"
                    else -> "Save & apply"
                },
                editedLabel = when (project.state) {
                    ProjectState.DRAFT -> "Start with edits"
                    ProjectState.PAUSED -> "Verify edits"
                    else -> "Apply edits"
                },
                agents = choices(shown.agent, setup.taskAgents, defaults.taskFor(project.repository.name)),
                analysts = choices(shown.analyst, setup.analysisAgents, defaults.analysis),
                profiles = (listOf("") + (setup.profiles.keys + shown.setupProfile).filter { it.isNotEmpty() }).map { Choice(it, it.ifEmpty { "None (default image)" }, it == shown.setupProfile) },
                runtimes = setup.profiles.map { (name, runtime) -> RuntimeDetail.of(name, runtime) },
                plan = setup.latest?.let { VerificationPlan.of(setup, it, site, times) },
                archivable = project.state != ProjectState.ARCHIVED && project.state != ProjectState.VERIFYING,
            )
        }

        private fun statusOf(setup: ProjectSetup): String = when {
            setup.latest == null -> "아직 시작하지 않은 프로젝트입니다."
            setup.active == null -> "v${setup.latest.number} 설정을 저장했습니다. 확인을 통과하면 일을 맡길 수 있습니다."
            setup.active.id == setup.latest.id -> "지금 v${setup.active.number} 설정으로 일합니다."
            else -> "지금 v${setup.active.number} 설정으로 일합니다. 새로 저장한 v${setup.latest.number} 설정은 확인하고 바꾸기 전까지 쓰지 않습니다."
        }

        // 등록하지 않은 에이전트가 적혀 있어도 저장할 때 조용히 바뀌지 않게 목록에 남긴다.
        private fun choices(selected: String, agents: List<String>, default: String?): List<Choice> =
            listOf(Choice("", "Server default (${default ?: "none"})", selected.isEmpty())) + (agents + selected).filter { it.isNotEmpty() }.distinct().map { Choice(it, it, it == selected) }
    }
}

// 화면에 적은 설정. 거절됐을 때 그대로 다시 보여 주려고 적은 글을 그대로 둔다.
class SettingsForm(
    val baseBranch: String,
    // 비우면 서버의 기본 에이전트다.
    val agent: String = "",
    val analyst: String = "",
    val setupProfile: String = "",
    val checks: List<CheckForm> = emptyList(),
    // 검증 명령이 없어도 되는지. 골라야만 비울 수 있다. 저장소를 읽지 못해 빈 채로 시작하는 일을 막는다.
    val unverified: Boolean = false,
) {
    // 새 검증을 적을 빈 칸을 뒤에 둔다. JavaScript 없이 더 적으려면 저장한 뒤에 새로 생긴 빈 칸을 쓴다.
    fun withBlanks() = SettingsForm(baseBranch, agent, analyst, setupProfile, (checks.filterNot { it.isEmpty } + List(BLANKS) { CheckForm() }).take(MAX_CHECKS), unverified)

    // 값이 올바르지 않으면 SettingsRejectedException이다. 비워 둔 검증은 저장하지 않는다.
    fun toSettings(): ProjectSettings {
        val branch: String = baseBranch.trim().ifEmpty { throw SettingsRejectedException("Base branch를 적습니다.") }
        if (checks.all { it.isEmpty } && !unverified) throw SettingsRejectedException("검증 명령을 적습니다. 실행할 테스트가 없는 저장소면 \"Open PRs without checks\"를 고릅니다.")
        return ProjectSettings(branch, agent.ifEmpty { null }, analyst.ifEmpty { null }, setupProfile.ifEmpty { null }, checks.filterNot { it.isEmpty }.mapIndexed { index, check -> check.toCheck(index + 1) })
    }

    companion object {
        private const val BLANKS = 2
        private const val MAX_CHECKS = 30

        fun of(settings: ProjectSettings) = with(settings) { SettingsForm(baseBranch, agent.orEmpty(), analyst.orEmpty(), setupProfile.orEmpty(), checks.map { CheckForm.of(it) }, unverified = checks.isEmpty()) }

        // 저장소를 읽어 채운 제안. 저장소의 파일로는 알 수 없는 에이전트는 전에 저장한 것을 둔다.
        fun of(suggested: ProjectSettings, saved: ProjectSettings?): SettingsForm {
            val form: SettingsForm = of(suggested)
            return if (saved == null) form else SettingsForm(form.baseBranch, saved.agent.orEmpty(), saved.analyst.orEmpty(), form.setupProfile, form.checks, form.unverified)
        }

        // 검증의 칸 이름은 check-<번호>-paths 같은 모양이다. 번호는 0부터 센다.
        fun read(fields: Map<String, String>) = SettingsForm(
            fields["baseBranch"].orEmpty(), fields["agent"].orEmpty(), fields["analyst"].orEmpty(), fields["setupProfile"].orEmpty(),
            List(MAX_CHECKS) { number ->
                fun field(name: String): String = fields["check-$number-$name"].orEmpty()
                CheckForm(field("paths"), field("command"), field("minutes"), field("dependsOn"))
            }.filterNot { it.isEmpty },
            unverified = "unverified" in fields,
        )
    }
}

class CheckForm(
    // 한 줄에 하나.
    val paths: String = "",
    val command: String = "",
    // 비우면 15분.
    val minutes: String = "",
    // 한 줄에 하나.
    val dependsOn: String = "",
) {
    // 시간만 적은 것도 비운 것으로 본다. 지우려면 폴더와 명령을 비우면 된다.
    val isEmpty: Boolean get() = paths.isBlank() && command.isBlank() && dependsOn.isBlank()

    fun toCheck(number: Int): Check {
        fun reject(reason: String): Nothing = throw SettingsRejectedException("Check $number: $reason")
        if (paths.isBlank()) reject("Paths를 적습니다. 저장소 전체면 점(.)을 적습니다.")
        if (command.isBlank()) reject("Command를 적습니다.")
        val limit: Duration = if (minutes.isBlank()) DEFAULT_LIMIT else limitOf(minutes) ?: reject("Timeout은 0보다 큰 분으로 적습니다.")
        return try {
            Check(lines(paths), checkNotNull(fromTextarea(command)), limit, lines(dependsOn))
        } catch (_: IllegalArgumentException) {
            reject("폴더는 저장소 안의 경로로 한 줄에 하나씩 적습니다. 예: auth, services/order. /로 시작하거나 끝나지 않고 *와 ..은 쓸 수 없습니다. 저장소 전체를 뜻하는 .은 Paths에만 적습니다.")
        }
    }

    companion object {
        private val DEFAULT_LIMIT: Duration = Duration.ofMinutes(15)
        private val MAX_LIMIT: Duration = Duration.ofDays(1)

        fun of(check: Check) = CheckForm(check.paths.joinToString("\n"), check.command, minutesOf(check.timeLimit), check.dependsOn.joinToString("\n"))

        // 분으로 떨어지지 않는 상한도 그대로 다시 보낼 수 있게 소수로 적는다. 예: 1.5
        private fun minutesOf(limit: Duration): String = BigDecimal(limit.toSeconds()).divide(BigDecimal(60), 4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

        private fun limitOf(minutes: String): Duration? = minutes.trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 && it <= BigDecimal(MAX_LIMIT.toMinutes()) }
            ?.let { Duration.ofSeconds((it * BigDecimal(60)).setScale(0, RoundingMode.HALF_UP).toLong()) }?.takeIf { it.isPositive }

        private fun lines(value: String): List<String> = value.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }
}

// 저장소를 읽어 채운 제안의 요약. 고칠 것이 없으면 이것만 보고 시작한다.
class SettingsProposal(
    val baseBranch: String,
    val commands: List<PlannedCommand>,
    val runtime: RuntimeDetail,
    // 제안의 이유와 확인할 것.
    val notes: List<String>,
) {
    companion object {
        fun of(suggestion: SettingsSuggestion) = with(suggestion) {
            SettingsProposal(settings.baseBranch, settings.checks.map { PlannedCommand.of(it) }, RuntimeDetail.of(settings.setupProfile ?: "Default image", runtime), notes)
        }
    }
}

// 준비 방법 하나의 내용.
class RuntimeDetail(
    val name: String,
    val image: String,
    // 먼저 한 번 실행하는 설치 명령.
    val setup: String?,
    // 모델 API 말고 연결할 수 있는 주소.
    val hosts: String,
) {
    companion object {
        fun of(name: String, runtime: AgentRuntime) = RuntimeDetail(
            name, runtime.image, runtime.setup,
            runtime.allowedHosts?.let { if (it.isEmpty()) "None" else it.sorted().joinToString() } ?: "서버의 기본 목록(docker/proxy/allowed-hosts.txt)",
        )
    }
}

// 저장한 설정을 확인하는 것. 무엇을 실행하고 어디에 연결하는지 누르기 전에 보여 준다.
class VerificationPlan(
    val revisionId: String,
    val number: Int,
    val baseBranch: String,
    val runtime: RuntimeDetail,
    val commands: List<PlannedCommand>,
    // 아직 확인하지 않았으면 없다.
    val result: VerificationDetail?,
    // 확인을 시작하는 버튼의 글. 지금 시작할 수 없으면 없다.
    val startLabel: String?,
    // 이 설정으로 일하기 시작하는 버튼의 글. 아직 할 수 없으면 없다.
    val activateLabel: String?,
    // 확인이 통과하면 할 일. 할 일이 없으면 없다.
    val next: String?,
) {
    companion object {
        fun of(setup: ProjectSetup, revision: ProjectRevision, site: GitHubSite, times: Times): VerificationPlan {
            val state: ProjectState = setup.project.state
            val verification: ProjectVerification? = setup.verification
            // 되살린 프로젝트는 전에 쓰던 설정이어도 다시 확인한다.
            val isUsed: Boolean = setup.active?.id == revision.id && state != ProjectState.DRAFT
            val changeable: Boolean = state == ProjectState.DRAFT || state == ProjectState.READY || state == ProjectState.PAUSED
            return VerificationPlan(
                revisionId = revision.id.value,
                number = revision.number,
                baseBranch = revision.settings.baseBranch,
                runtime = RuntimeDetail.of(revision.settings.setupProfile ?: "Default image", revision.runtime),
                commands = revision.settings.checks.map { PlannedCommand.of(it) },
                result = verification?.let { VerificationDetail.of(it, setup.project, site, times) },
                startLabel = if (!changeable || isUsed || verification?.status?.isEnded == false) null else when (state) {
                    // PAUSED면 통과해도 일하기 시작하지 않는다. 나머지는 통과하면 바로 이 설정을 쓴다.
                    ProjectState.PAUSED -> "Verify"
                    ProjectState.READY -> "Verify & apply"
                    else -> "Verify & start"
                },
                activateLabel = if (!changeable || isUsed || verification?.status != VerificationStatus.SUCCEEDED) null else if (state == ProjectState.READY) "Apply" else "Activate",
                next = if (verification?.status?.isEnded != false || verification.activateBy == null || state == ProjectState.PAUSED) null else "통과하면 바로 이 설정으로 일하기 시작합니다. 이 화면을 닫아도 됩니다.",
            )
        }
    }
}

class PlannedCommand(
    // 실행할 곳. 예: 저장소 전체, 폴더 auth, order
    val place: String,
    val command: String,
    val timeLimit: String,
) {
    companion object {
        fun of(check: Check) = PlannedCommand(placeOf(check), check.command, "${CheckForm.of(check).minutes} min")
    }
}

// 설정에는 저장소 전체를 점 하나로 적는다. 글 가운데 두면 문장 부호로 보인다.
fun placeOf(check: Check): String = if (check.paths == listOf(".")) "Entire repository" else "${check.paths.joinToString()}"

class VerificationDetail(
    val id: String,
    val badge: Badge,
    val running: Boolean,
    // 통과하지 못한 이유와 출력의 끝.
    val reason: String?,
    // 확인한 commit. 시작하기 전이면 없다.
    val commit: String?,
    val commitHref: String?,
    val requested: Moment,
    val took: String?,
) {
    companion object {
        fun of(verification: ProjectVerification, project: Project, site: GitHubSite, times: Times) = with(verification) {
            VerificationDetail(
                id = id.value,
                badge = when (status) {
                    VerificationStatus.QUEUED -> Badge("Queued", "plain")
                    VerificationStatus.RUNNING -> Badge("Running", "running")
                    VerificationStatus.SUCCEEDED -> Badge("Passed", "good")
                    VerificationStatus.FAILED -> Badge("Failed", "critical")
                    VerificationStatus.CANCELED -> Badge("Canceled", "plain")
                    VerificationStatus.INTERRUPTED -> Badge("Interrupted", "warning")
                },
                running = !status.isEnded,
                reason = reason,
                commit = baseCommit?.take(7),
                commitHref = baseCommit?.let { site.commit(project.repository.name, it) },
                requested = times.moment(createdAt),
                took = startedAt?.let { times.took(it, endedAt) },
            )
        }
    }
}
