package com.ade.preflight

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import com.ade.LoginConfiguration
import com.ade.UnitlessSetting
import com.ade.UnitlessSettings
import com.ade.UnknownSettings
import com.ade.domain.AdeMode
import com.ade.domain.ResourceCredentials
import com.ade.domain.isReadableByOthers
import java.nio.file.Path
import kotlin.io.path.exists
import org.springframework.boot.convert.DurationStyle
import org.springframework.format.datetime.standard.DurationFormatterUtils

// ade-local.yml에 적은 것이 서버가 받는 모양인지 본다. 서버는 처음 것에서 멈추지만 여기서는 모두 모은다.
class SettingsCheck(
    private val settings: Settings,
    private val directory: Path,
) {
    private val properties: AdeProperties = settings.properties
    private val unitless: List<UnitlessSetting> = UnitlessSettings.find(settings.environment)

    fun run(): List<Finding> {
        if (settings.problem != null) return listOf(settings.problem)
        val findings: List<Finding> = file() + worker() + repositories() + resources() + gitHub() + login() + others() + unitless.map { fail("${it.name}에 단위를 적지 않았습니다.", "숫자 뒤에 단위를 붙입니다. 예: ${it.example}") } + unknown()
        return findings.ifEmpty { listOf(ok(if (properties.mode == AdeMode.APP) "GitHub로 로그인, 자원 ${properties.resources.size}개" else "저장소 ${properties.repositories.size}개, 자원 ${properties.resources.size}개")) }
    }

    private fun file(): List<Finding> {
        val file: Path = directory.resolve(Settings.LOCAL_SETTINGS)
        if (!file.exists()) return listOf(warn("$file 파일이 없습니다.", "cp ade-local.example.yml ade-local.yml && chmod 600 ade-local.yml"))
        return if (isReadableByOthers(file)) listOf(warn("token이 든 $file 파일을 이 컴퓨터의 다른 사용자도 읽을 수 있습니다.", "chmod 600 ade-local.yml")) else emptyList()
    }

    private fun worker(): List<Finding> =
        // 서버는 true가 아니면 모두 끈 것으로 본다(ConditionalOnWorker).
        if (settings.environment.getProperty("ade.worker.enabled", "true").equals("true", ignoreCase = true)) emptyList()
        else listOf(warn("worker가 꺼져 있습니다(ade.worker.enabled). 작업을 접수만 하고 실행하지 않습니다. 아래는 실행할 때를 기준으로 봅니다.", "실행하려면 그 줄을 지웁니다."))

    private fun repositories(): List<Finding> {
        // 화면에서 등록한다.
        if (properties.mode == AdeMode.APP) return emptyList()
        val fix = "ade-local.yml의 ade.repositories를 고칩니다."
        if (properties.repositories.isEmpty()) return listOf(fail("작업을 맡길 저장소가 없습니다.", fix))
        val each: List<Finding> = properties.repositories.mapNotNull { repository ->
            val problem: String? = problemOf { projectCatalog(AdeProperties(repositories = listOf(repository))) }
            when {
                problem != null -> fail(problem, fix)
                !NAME.matches(repository.name) -> fail("저장소의 이름이 owner/name 모양이 아닙니다: ${repository.name}", fix)
                repository.checks.isEmpty() -> warn("${repository.name}에 checks가 없습니다. 검증 없이 PR을 엽니다.", "docs/guide.md의 \"검증\"을 보고 그 저장소의 테스트 명령을 적습니다.")
                else -> null
            }
        }
        return each + together(each, problemOf { projectCatalog(properties) }, fix)
    }

    private fun resources(): List<Finding> {
        val fix = "ade-local.yml의 ade.resources를 고칩니다."
        if (properties.resources.isEmpty()) return listOf(fail("agent를 실행할 구독이나 API key가 없습니다.", fix))
        val each: List<Finding> = properties.resources.flatMap { resource ->
            val alone = AdeProperties(resources = listOf(resource))
            listOfNotNull(problemOf { agentResources(alone) }, problemOf { ResourceCredentials(configuredCredentials(alone)) }, problemOf { codexLoginSettings(alone) })
        }.map { fail(it, fix) }
        return each + together(each, problemOf { agentResources(properties) }, fix)
    }

    // 하나씩은 맞지만 함께 있으면 안 되는 것. 하나씩에서 실패한 것이 있으면 같은 말을 되풀이하게 되므로 그것부터 고친다.
    private fun together(each: List<Finding>, problem: String?, fix: String): List<Finding> =
        if (problem == null || each.any { it.level == Level.FAIL }) emptyList() else listOf(fail(problem, fix))

    private fun gitHub(): List<Finding> =
        if (properties.mode == AdeMode.APP) gitHubApp()
        else listOfNotNull(problemOf { gitHubCredentials(properties) }?.let { fail(it, "GitHub의 fine-grained token을 ade-local.yml의 ade.github.token에 적습니다.") })

    private fun gitHubApp(): List<Finding> {
        problemOf { gitHubAppIdentity(properties) }?.let { return listOf(fail(it, "GitHub의 App 설정 화면에서 App ID를 보고, private key를 만들어 받은 파일의 자리를 적습니다.")) }
        val key: Path = checkNotNull(properties.app.privateKeyPath)
        return if (isReadableByOthers(key)) listOf(warn("GitHub App의 private key 파일을 이 컴퓨터의 다른 사용자도 읽을 수 있습니다: $key", "chmod 600 $key")) else emptyList()
    }

    private fun login(): List<Finding> =
        if (properties.mode == AdeMode.APP) LoginConfiguration().problems(properties).map { fail(it, "docs/running.md의 \"GitHub App으로 켜기\"를 보고 ade-local.yml의 ade.app을 고칩니다.") } else emptyList()

    private fun others(): List<Finding> = listOfNotNull(
        problemOf { workspaceRoot(properties) }, problemOf { schedulerThreads(properties) }, problemOf { recoveryPolicy(properties) }, problemOf { fixPolicy(properties) }, problemOf { inquiryPolicy(properties) }, problemOf { taskBudgetPolicy(properties) }, problemOf { diskPolicy(properties) },
        problemOf { modelPrices(properties) }, problemOf { analysisLimits(properties) }, problemOf { anthropicConnection(properties) },
    ).plus((INTERVALS - unitless.map { it.name }.toSet()).filterNot(::isPositiveInterval).map { "${it}이 0보다 큰 시간이 아닙니다." }).map { fail(it, "ade-local.yml에서 그 설정을 고칩니다.") } +
        if (null in AdeConfiguration().defaultAgents(properties).repositoriesByTaskAgent) listOf(warn("ade.default-agent가 없습니다. 작업을 맡길 때마다 agent를 적어야 합니다.", "등록할 에이전트의 이름을 적습니다.")) else emptyList()

    // 적지 않았으면 기본값을 쓴다. 이 설정들은 AdeProperties에 없고, 서버가 읽는 방법이 달라 받는 모양도 다르다. 1m30s는 @Scheduled로 읽는 것만 받는다.
    private fun isPositiveInterval(name: String): Boolean {
        val text: String = settings.environment.getProperty(name) ?: return true
        return try {
            text.isNotBlank() && (if (name == WORKER_INTERVAL) DurationStyle.detectAndParse(text) else DurationFormatterUtils.detectAndParse(text)).isPositive
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    private fun unknown(): List<Finding> = UnknownSettings.find(settings.environment).map { fail("모르는 설정입니다: $it", "이름의 오타와 들여쓰기를 확인합니다. 쓰지 않는 설정이면 지웁니다.") }

    companion object {
        private const val WORKER_INTERVAL = "ade.worker.interval"
        private val INTERVALS = listOf(WORKER_INTERVAL, "ade.worker.pull-request-interval", "ade.metrics.interval")
        private val NAME = Regex("[A-Za-z0-9-]+/[A-Za-z0-9._-]+")
    }
}
