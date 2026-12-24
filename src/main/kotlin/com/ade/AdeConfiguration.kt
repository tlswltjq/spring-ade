package com.ade

import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AgentResources
import com.ade.domain.Check
import com.ade.domain.ContainerSettings
import com.ade.domain.GitHubConnection
import com.ade.domain.RecoveryPolicy
import com.ade.domain.ResourceCredentials
import com.ade.domain.TargetRepositories
import com.ade.domain.TargetRepository
import com.ade.domain.WorkspaceRoot
import java.time.ZoneId
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

// 설정값을 domain이 쓰는 값으로 바꿔 bean으로 올린다. 설정 class(AdeProperties)는 이 밖으로 넘기지 않는다.
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AdeProperties::class)
class AdeConfiguration {
    @Bean
    fun targetRepositories(properties: AdeProperties): TargetRepositories =
        TargetRepositories(
            properties.repositories.map { repository ->
                val checks: List<Check> = repository.checks.map { Check(it.paths, it.run, it.timeLimit) }
                TargetRepository(repository.name, repository.baseBranch, repository.image ?: properties.container.image, checks)
            },
        )

    @Bean
    fun recoveryPolicy(properties: AdeProperties): RecoveryPolicy = RecoveryPolicy(properties.worker.maxInterruptions)

    @Bean
    fun agentResources(properties: AdeProperties): AgentResources =
        AgentResources(
            properties.resources.map {
                AgentResource(it.name, it.type, it.concurrency, it.lastDay?.plusDays(1)?.atStartOfDay(ZoneId.systemDefault())?.toInstant(), it.budgetUsd)
            },
        )

    @Bean
    fun resourceCredentials(properties: AdeProperties): ResourceCredentials =
        ResourceCredentials(properties.resources.associate { it.name to it.credential })

    @Bean
    @ConditionalOnWorker
    fun agentProfile(properties: AdeProperties, agentResources: AgentResources): AgentProfile =
        with(requireNotNull(properties.agent) { "ade.agent를 적어야 합니다. $WITHOUT_WORKER" }) {
            AgentProfile(name, executor, model, resource, role?.ifBlank { null }, allowedTools, timeLimit, budgetUsd)
        }.also { agentResources.get(it) }

    @Bean
    @ConditionalOnWorker
    fun gitHubConnection(properties: AdeProperties): GitHubConnection =
        with(properties.github) {
            GitHubConnection(apiUrl, gitUrl, requireNotNull(token?.ifBlank { null }) { "ade.github.token을 적어야 합니다. $WITHOUT_WORKER" })
        }

    @Bean
    @ConditionalOnWorker
    fun workspaceRoot(properties: AdeProperties): WorkspaceRoot =
        WorkspaceRoot(requireNotNull(properties.workspace) { "ade.workspace.root를 적어야 합니다. $WITHOUT_WORKER" }.root)

    @Bean
    @ConditionalOnWorker
    fun containerSettings(properties: AdeProperties): ContainerSettings = with(properties.container) {
        ContainerSettings(network, proxyHost, proxyPort, gradleVolume, memory, mavenCentralMirror?.ifBlank { null })
    }

    companion object {
        private const val WITHOUT_WORKER = "작업을 접수만 하려면 ade.worker.enabled를 false로 둡니다."
    }
}
