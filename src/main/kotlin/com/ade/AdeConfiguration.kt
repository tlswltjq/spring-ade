package com.ade

import com.ade.domain.AdeMode
import com.ade.domain.AgentResource
import com.ade.domain.AgentResources
import com.ade.domain.AgentRuntime
import com.ade.domain.AnalysisLimits
import com.ade.domain.AnthropicConnection
import com.ade.domain.BuiltInSetups
import com.ade.domain.Check
import com.ade.domain.CodexLoginSettings
import com.ade.domain.CommitAuthors
import com.ade.domain.ContainerSettings
import com.ade.domain.DefaultAgents
import com.ade.domain.DiskPolicy
import com.ade.domain.FixPolicy
import com.ade.domain.FixedCredentialProvider
import com.ade.domain.GitHubAppIdentity
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.GitHubEndpoint
import com.ade.domain.GitHubSite
import com.ade.domain.GoalLimits
import com.ade.domain.InquiryPolicy
import com.ade.domain.LocalProjectCatalog
import com.ade.domain.ModelPrice
import com.ade.domain.ModelPrices
import com.ade.domain.Notice
import com.ade.domain.ProjectCatalog
import com.ade.domain.RecoveryPolicy
import com.ade.domain.RequestPolicy
import com.ade.domain.ResourceCredentials
import com.ade.domain.ResourceType
import com.ade.domain.RotatingSecrets
import com.ade.domain.ServerSecrets
import com.ade.domain.SetupProfiles
import com.ade.domain.StarterAgents
import com.ade.domain.TargetRepository
import com.ade.domain.TaskBudgetPolicy
import com.ade.domain.TriageLimits
import com.ade.domain.UnlinkedCommitAuthors
import com.ade.domain.WebhookSecret
import com.ade.domain.WorkspaceRoot
import com.ade.domain.readPrivateKey
import java.nio.file.Path
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

// 설정값을 domain이 쓰는 값으로 바꿔 bean으로 올린다. 설정 class(AdeProperties)는 이 밖으로 넘기지 않는다.
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AdeProperties::class)
class AdeConfiguration {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Bean
    fun adeMode(properties: AdeProperties): AdeMode = properties.mode

    // DB의 프로젝트를 쓰면 DatabaseProjectCatalog다.
    @Bean
    @ConditionalOnLocalMode
    fun projectCatalog(properties: AdeProperties): ProjectCatalog =
        LocalProjectCatalog(
            properties.repositories.map { repository ->
                val checks: List<Check> = repository.checks.map { Check(it.paths, it.run, it.timeLimit, it.dependsOn) }
                TargetRepository(repository.name, repository.baseBranch, runtimeOf(repository, properties.container), checks)
            },
        )

    // 점검(preflight)도 같은 것을 쓴다.
    fun runtimeOf(repository: AdeProperties.Repository, container: AdeProperties.Container) =
        AgentRuntime(repository.image ?: container.image, repository.setup?.trim(), repository.allowedHosts?.toSet())

    // 프로젝트가 고를 수 있는 실행 환경. 설정에 적은 환경에서 적지 않은 것은 저장소(ade.repositories)와 같이 기본 image와 기본 주소다.
    @Bean
    @ConditionalOnAppMode
    fun setupProfiles(properties: AdeProperties): SetupProfiles = SetupProfiles(
        AgentRuntime(properties.container.image),
        properties.setupProfiles.mapValues { (name, profile) ->
            try {
                AgentRuntime(profile.image ?: properties.container.image, profile.setup?.trim(), profile.allowedHosts?.toSet())
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("ade.setup-profiles의 ${name}을 쓸 수 없습니다. ${e.message}", e)
            }
        },
        BuiltInSetups.on(properties.container.image),
    )

    @Bean
    fun recoveryPolicy(properties: AdeProperties): RecoveryPolicy = RecoveryPolicy(properties.worker.maxInterruptions, properties.worker.outageLimit)

    @Bean
    fun fixPolicy(properties: AdeProperties): FixPolicy = FixPolicy(properties.worker.maxFixes)

    @Bean
    fun inquiryPolicy(properties: AdeProperties): InquiryPolicy = InquiryPolicy(properties.worker.maxQuestions)

    @Bean
    fun taskBudgetPolicy(properties: AdeProperties): TaskBudgetPolicy = TaskBudgetPolicy(properties.worker.taskBudgetUsd)

    @Bean
    fun diskPolicy(properties: AdeProperties): DiskPolicy = DiskPolicy(properties.worker.minFreeDisk)

    // 작업을 실행하는 thread 말고도, 분석과 남은 PR을 여는 것과 연 PR을 따라가는 것과 충돌한 PR을 견주는 것과 이슈의 댓글을 읽는 것과 이슈의 제목을 읽는 것과 답을 다는 것과 버려진 작업을 정리하는 것과 지표를 내보내는 것이 하나씩 쓴다.
    // ade.mode=app이면 설치를 맞추는 것과 받아 둔 webhook을 처리하는 것과 프로젝트의 설정을 확인하는 것과 이슈를 등록하는 것과 새 이슈를 접수하는 것과 이슈를 분류하는 것과 needs-human 라벨을 확인하는 것이 더 있다.
    @Bean
    @ConditionalOnWorker
    fun schedulerThreads(properties: AdeProperties): ThreadPoolTaskSchedulerCustomizer {
        require(properties.worker.concurrency > 0) { "ade.worker.concurrency는 0보다 커야 합니다." }
        val others: Int = if (properties.mode == AdeMode.APP) 17 else 9
        return ThreadPoolTaskSchedulerCustomizer { it.poolSize = properties.worker.concurrency + others }
    }

    @Bean
    fun agentResources(properties: AdeProperties): AgentResources =
        AgentResources(properties.resources.map { AgentResource(it.name, it.type, it.concurrency, it.budgetUsd, it.maxUtilization) })

    // 자원의 설정이 맞지 않으면 DB의 모양을 바꾸기 전에 멈춘다. 새 버전이 전에 받던 설정을 받지 않아도, 설정만 고쳐 다시 켜면 된다.
    @Bean
    fun checkResourcesFirst(properties: AdeProperties, resources: AgentResources, credentials: ResourceCredentials): FlywayConfigurationCustomizer {
        properties.resources.filter { it.lastDay != null }.forEach { log.warn("자원 {}의 last-day는 더는 보지 않는다. {} 뒤에도 쓴다. 쓰지 않으려면 설정에서 자원을 지운다.", it.name, it.lastDay) }
        return FlywayConfigurationCustomizer { }
    }

    // rotating은 서버에서 로그인한 자원의 token이다(CodexLogins). 설정에 없고 갱신하면 바뀐다.
    @Bean
    fun resourceCredentials(properties: AdeProperties, rotating: List<RotatingSecrets>): ResourceCredentials =
        ResourceCredentials(configuredCredentials(properties)) { rotating.flatMap { it.find() } }

    // 설정에 적은 인증 정보. 로그인 폴더를 쓰는 자원에는 없다.
    fun configuredCredentials(properties: AdeProperties): Map<String, String> =
        properties.resources.filter { it.type != ResourceType.CODEX_SUBSCRIPTION }.associate { resource ->
            require(resource.loginDirectory == null) { "자원 ${resource.name}: login-directory는 codex-subscription에만 적습니다." }
            resource.name to requireNotNull(resource.credential) { "자원 ${resource.name}의 credential이 없습니다." }
        }

    @Bean
    fun codexLoginSettings(properties: AdeProperties): CodexLoginSettings = CodexLoginSettings(
        properties.resources.filter { it.type == ResourceType.CODEX_SUBSCRIPTION }.associate { resource ->
            // token은 설정이 아니라 로그인 폴더에 있다. 여기에 적어도 쓰지 않으므로, 잘못 적은 것을 알린다.
            require(resource.credential == null) { "자원 ${resource.name}: codex-subscription에는 credential을 적지 않습니다. 서버에서 로그인한 폴더를 login-directory에 적습니다." }
            val directory: Path = requireNotNull(resource.loginDirectory) { "자원 ${resource.name}: codex-subscription에는 서버에서 로그인한 폴더를 login-directory에 적어야 합니다." }
            require(directory.isAbsolute) { "자원 ${resource.name}의 login-directory는 /로 시작하는 전체 경로로 적습니다." }
            resource.name to directory.normalize()
        },
        properties.container.image,
    )

    // 화면에 보여 주거나 GitHub 이슈로 등록할 글에서 가릴 것. App이 받는 token은 바뀌므로 모양으로 찾는다.
    @Bean
    fun serverSecrets(properties: AdeProperties, credentials: ResourceCredentials): ServerSecrets =
        ServerSecrets(credentials, listOfNotNull(properties.github.token, properties.app.clientSecret, properties.app.webhookSecret).filter { it.isNotBlank() })

    @Bean
    fun modelPrices(properties: AdeProperties): ModelPrices =
        ModelPrices(properties.modelPrices.mapValues { (_, price) -> ModelPrice(price.input, price.output, price.cacheRead, price.cacheWrite) })

    @Bean
    fun analysisLimits(properties: AdeProperties): AnalysisLimits = AnalysisLimits(properties.analysis.maxModelCalls, properties.analysis.maxToolCalls)

    @Bean
    fun goalLimits(properties: AdeProperties): GoalLimits = GoalLimits(properties.goal.maxRounds, properties.goal.maxIssues, properties.goal.budgetUsd)

    @Bean
    fun triageLimits(properties: AdeProperties): TriageLimits = TriageLimits(properties.triage.perDay)

    @Bean
    fun anthropicConnection(properties: AdeProperties): AnthropicConnection = AnthropicConnection(properties.anthropic.apiUrl)

    // ade.mode=app이면 적지 않아도 이름이 있다. 그 이름의 에이전트가 없으면 서버가 등록한다(DefaultAgentRegistrar).
    @Bean
    fun defaultAgents(properties: AdeProperties): DefaultAgents = DefaultAgents(
        task = properties.defaultAgent?.ifBlank { null } ?: StarterAgents.TASK_NAME.takeIf { properties.mode == AdeMode.APP },
        // 분석은 Anthropic의 API key로만 한다. 없으면 분석을 쓰지 않는 서버다.
        analysis = properties.defaultAnalyst?.ifBlank { null }
            ?: StarterAgents.ANALYST_NAME.takeIf { properties.mode == AdeMode.APP && properties.resources.any { it.type == ResourceType.ANTHROPIC_API_KEY } },
        byRepository = properties.repositories.mapNotNull { repository -> repository.defaultAgent?.ifBlank { null }?.let { repository.name to it } }.toMap(),
        // 화면에서 등록하는 서버는 설정에 적힌 저장소로 정하지 않는다.
        repositories = if (properties.mode == AdeMode.APP) emptyList() else properties.repositories.map { it.name },
    )

    @Bean
    fun requestPolicy(properties: AdeProperties): RequestPolicy = RequestPolicy(properties.mode, properties.app.operatorId)

    @Bean
    fun gitHubSite(properties: AdeProperties): GitHubSite = GitHubSite(properties.github.gitUrl)

    @Bean
    fun notice(properties: AdeProperties): Notice = Notice(properties.notice?.ifBlank { null })

    // worker를 꺼도 ade.mode=app이면 로그인한 사람과 App으로서 GitHub를 부른다.
    @Bean
    fun gitHubEndpoint(properties: AdeProperties): GitHubEndpoint = GitHubEndpoint(properties.github.apiUrl, properties.github.gitUrl)

    @Bean
    @ConditionalOnLocalMode
    @ConditionalOnWorker
    fun gitHubCredentials(properties: AdeProperties): GitHubCredentialProvider =
        FixedCredentialProvider(requireNotNull(properties.github.token?.ifBlank { null }) { "ade.github.token을 적어야 합니다. $WITHOUT_WORKER" })

    // App이 있으면 AppCommitAuthors다.
    @Bean
    @ConditionalOnLocalMode
    fun commitAuthors(): CommitAuthors = UnlinkedCommitAuthors()

    @Bean
    @ConditionalOnAppMode
    fun gitHubAppIdentity(properties: AdeProperties): GitHubAppIdentity = GitHubAppIdentity(
        id = requireNotNull(properties.app.id) { "ade.app.id에 GitHub App의 숫자 id를 적어야 합니다." }.also { require(it > 0) { "ade.app.id는 0보다 커야 합니다." } },
        privateKey = readPrivateKey(requireNotNull(properties.app.privateKeyPath) { "ade.app.private-key-path에 GitHub App의 private key 파일을 적어야 합니다." }),
        slug = properties.app.slug?.ifBlank { null },
    )

    @Bean
    @ConditionalOnAppMode
    fun webhookSecret(properties: AdeProperties): WebhookSecret = WebhookSecret(properties.app.webhookSecret?.ifBlank { null })

    @Bean
    @ConditionalOnWorker
    fun workspaceRoot(properties: AdeProperties): WorkspaceRoot =
        WorkspaceRoot(requireNotNull(properties.workspace) { "ade.workspace.root를 적어야 합니다. $WITHOUT_WORKER" }.root)

    @Bean
    @ConditionalOnWorker
    fun containerSettings(properties: AdeProperties): ContainerSettings = with(properties.container) {
        ContainerSettings(network, proxyHost, proxyPort, gradleVolume, properties.worker.concurrency + verificationsOf(properties), memory, mavenCentralMirror?.ifBlank { null })
    }

    // 작업과 함께 도는 프로젝트의 확인. 작업의 자리를 빼앗지 않게 자리를 하나 더 둔다. container 하나의 memory가 더 든다.
    private fun verificationsOf(properties: AdeProperties): Int = if (properties.mode == AdeMode.APP) 1 else 0

    companion object {
        private const val WITHOUT_WORKER = "작업을 접수만 하려면 ade.worker.enabled를 false로 둡니다."
    }
}
