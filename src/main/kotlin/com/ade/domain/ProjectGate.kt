package com.ade.domain

import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// 지금 저장소의 일을 시작하거나 GitHub에 써도 되는지 본다. 접수할 때가 아니라 하기 직전에 묻는다.
// 설정 파일에 적은 저장소(ade.mode=local)에는 상태가 없어 언제나 된다. app에서 프로젝트가 없는 기록은 옮기기 전의 것(RecordMigrator)이라 보기만 한다.
@Component
class ProjectGate(
    private val mode: AdeMode,
    private val projectRepository: ProjectRepository,
) {
    // 기다리는 일을 시작할 수 없는 이유. 시작해도 되면 null이다.
    fun findHold(repository: RepositoryRef): ProjectHold? {
        if (mode == AdeMode.LOCAL) return null
        val standing: ProjectStanding = repository.projectId?.let { projectRepository.findStanding(it) } ?: return ProjectHold.NOT_MIGRATED
        return standing.hold
    }

    // 일을 맡는 프로젝트면 true다. 부르는 쪽의 트랜잭션이 끝날 때까지 상태가 바뀌지 않는다. 막는 쪽(ProjectBlocker)은 그것을 기다렸다가 새로 시작한 것까지 멈춘다.
    fun lockReady(repository: RepositoryRef): Boolean = mode == AdeMode.LOCAL || lock(repository)?.isReady == true

    // 멈춰 두었어도 하던 일은 끝낼 수 있다. 막혔거나 보관했으면 false다. 잠그는 것은 위와 같다.
    fun lockWritable(repository: RepositoryRef): Boolean = mode == AdeMode.LOCAL || lock(repository)?.isWritable == true

    // GitHub에 써도 되는지. push, PR 열기, 댓글 달기 바로 앞에서 본다.
    fun isWritable(repository: RepositoryRef): Boolean = mode == AdeMode.LOCAL || repository.projectId?.let { projectRepository.findStanding(it) }?.isWritable == true

    // 끊긴 일을 저절로 이어 가면 안 되는지.
    fun isBlocked(repository: RepositoryRef): Boolean = findHold(repository) == ProjectHold.BLOCKED

    // 이 프로젝트에 작업을 접수하는 다른 트랜잭션이 끝나기를 기다린다. 서로 저장한 것을 못 보고 겹치는 작업을 함께 만들지 않게 한다. 다른 것을 잠그기 전에 부른다.
    // 트랜잭션이 READ COMMITTED여야 한다. 기본 격리 수준에서는 기다린 뒤에도 기다리기 전의 것을 읽는다.
    fun lockSubmissions(repository: RepositoryRef) {
        if (mode == AdeMode.APP) repository.projectId?.let { projectRepository.lockSubmissions(it) }
    }

    private fun lock(repository: RepositoryRef): ProjectStanding? = repository.projectId?.let { projectRepository.lockStanding(it) }
}

// 일을 해도 되는지 정하는 프로젝트의 지금.
class ProjectStanding(
    val state: ProjectState,
    // 설치가 살아 있고 저장소를 볼 수 있는지. 마지막으로 GitHub에서 읽은 것이다.
    val accessible: Boolean,
) {
    val isReady: Boolean get() = state == ProjectState.READY && accessible

    val isWritable: Boolean get() = (state == ProjectState.READY || state == ProjectState.PAUSED) && accessible

    val hold: ProjectHold?
        get() = when {
            state == ProjectState.BLOCKED || state == ProjectState.ARCHIVED || !accessible -> ProjectHold.BLOCKED
            state == ProjectState.PAUSED -> ProjectHold.PAUSED
            state == ProjectState.READY -> null
            else -> ProjectHold.NOT_ACTIVE
        }
}

// 프로젝트 때문에 일을 시작하지 않는 이유.
enum class ProjectHold {
    // 사람이 멈췄다.
    PAUSED,
    // 저장소를 볼 권한을 잃었거나 보관했다.
    BLOCKED,
    // 등록만 하고 아직 활성화하지 않았다.
    NOT_ACTIVE,
    // 설정 파일로 쓰던 때의 기록이고 아직 프로젝트로 옮기지 않았다.
    NOT_MIGRATED,
}

// 저장소에 써도 되는지 확인되지 않아 멈췄다. reason은 작업의 실패 이유로 그대로 보여 준다.
class ProjectBlockedException : RuntimeException(REASON) {
    companion object {
        const val REASON = "저장소를 볼 권한을 잃었거나 프로젝트를 보관해 멈췄습니다. 권한을 되찾은 뒤 다시 맡기면 이어서 합니다."
    }
}
