package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 적어 둔 설치와 저장소를 GitHub의 지금 상태에 맞춘다. 무엇이 바뀌었다는 통지는 때를 알리는 데만 쓰므로, 순서가 바뀌거나 빠져도 결과가 같다.
// 권한을 잃은 프로젝트는 막는다. 되찾아도 풀지 않는다. GitHub에서 끝까지 읽지 못하면 아무것도 바꾸지 않는다.
@Component
@ConditionalOnAppMode
class InstallationSynchronizer(
    private val gitHubApp: GitHubApp,
    private val installationRepository: InstallationRepository,
    private val projectRepository: ProjectRepository,
    private val installationBlocker: InstallationBlocker,
    private val projectBlocker: ProjectBlocker,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 먼저 읽은 것을 나중에 적어 새것을 덮지 않게, 한 번에 하나만 읽고 적는다.
    private val lock = ReentrantLock()

    // 모두 맞추고, 맞추지 못한 설치의 수를 돌려준다. 하나가 안 돼도 나머지는 한다. 설치의 목록조차 읽지 못하면 던진다.
    fun synchronizeAll(): Int {
        val found: List<Long> = gitHubApp.findInstallations().map { it.id }
        val known: List<Long> = installationRepository.findAll().filter { it.status != InstallationStatus.REMOVED }.map { it.id }
        return (found + known).distinct().count { !trySynchronize(it) }
    }

    fun synchronize(installationId: Long) {
        lock.lockInterruptibly()
        try {
            val installation: GitHubInstallation = find(installationId) ?: return installationBlocker.remove(installationId)
            if (installation.status == InstallationStatus.SUSPENDED) {
                installationBlocker.suspend(installationId)
                return save(installation, emptyList())
            }
            val repositories: List<GitHubRepository> = gitHubApp.findRepositories(installationId)
            blockMoved(installationId, repositories)
            save(installation, repositories)
            blockLost(installationId, repositories)
        } finally {
            lock.unlock()
        }
    }

    private fun trySynchronize(installationId: Long): Boolean = try {
        synchronize(installationId)
        true
    } catch (e: Exception) {
        rethrowIfInterrupted(e)
        // 5분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
        log.warn("GitHub App의 설치를 맞추지 못했다. 나중에 다시 한다: installation={}, {}", installationId, e.toString())
        false
    }

    // 없다는 답 하나로 지운 것으로 보지 않는다. 목록에도 없어야 한다.
    private fun find(installationId: Long): GitHubInstallation? = gitHubApp.findInstallation(installationId) ?: run {
        if (gitHubApp.findInstallations().any { it.id == installationId }) throw GitHubUnavailableException("설치가 목록에는 있는데 하나만 읽으면 없다고 한다: $installationId")
        null
    }

    // 다른 계정으로 옮겨 갔거나, App을 지웠다가 다시 설치했다. 사람이 다시 확인할 때까지 새 설치의 권한으로 일하지 않는다.
    // 저장소를 새 설치의 것으로 적기 전에 한다. 적은 뒤에는 옮긴 것을 알 수 없다.
    private fun blockMoved(installationId: Long, repositories: List<GitHubRepository>) = repositories.forEach { repository ->
        val project: Project = projectRepository.findByRepository(repository.id) ?: return@forEach
        if (project.repository.installationId != installationId) projectBlocker.block(project.id, MOVED)
    }

    // 저장소는 숫자 id로 가린다. 이름만 바뀌었으면 이름만 바꾸고, 같은 이름을 다시 쓰는 저장소는 다른 것으로 적는다.
    private fun save(installation: GitHubInstallation, repositories: List<GitHubRepository>) = transactionTemplate.executeWithoutResult {
        val now: Instant = Instant.now(clock)
        installationRepository.save(installation, now)
        repositories.forEach { installationRepository.save(it, now) }
    }

    // 지난번에 막다가 멈춘 것도 다시 보도록, 바뀐 것이 아니라 지금 볼 수 없는 것을 모두 막는다.
    private fun blockLost(installationId: Long, repositories: List<GitHubRepository>) {
        val accessible: Set<Long> = repositories.map { it.id }.toSet()
        val known: List<Long> = installationRepository.findRepositories(installationId).map { it.id } +
            projectRepository.findAll().map { it.repository }.filter { it.installationId == installationId }.map { it.id }
        installationBlocker.loseRepositories(installationId, known.toSet() - accessible)
    }

    companion object {
        // 프로젝트를 막은 이유.
        const val MOVED = "저장소가 다른 계정으로 옮겨졌거나 GitHub App을 다시 설치했습니다."
    }
}
