package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AutoMergeRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.RestorationRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람이 정한 자동 병합의 규칙을 저장한다. 저장이 끝난 뒤의 병합은 모두 새 규칙을 따른다.
@Component
@ConditionalOnAppMode
class AutoMergeWriter(
    private val autoMergeRepository: AutoMergeRepository,
    private val autoMergeLock: AutoMergeLock,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val restorationRepository: RestorationRepository,
    private val agentReader: AgentReader,
    private val readOnlyAgentRegistrar: ReadOnlyAgentRegistrar,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // policy의 version은 화면을 열 때의 것이다. 그사이 바뀌었으면 ProjectChangedException이다. 켜면서 리뷰할 에이전트를 고르지 않았으면 만들어 채운다.
    fun write(viewer: Viewer, project: Project, policy: AutoMergePolicy): AutoMergePolicy {
        requireValid(policy)
        val next: AutoMergePolicy = if (policy.enabled) withReviewer(project, policy) else policy
        return save(viewer, project) { current ->
            if (current.version != policy.version) throw ProjectChangedException()
            next.copy(goalOnly = false)
        }
    }

    // Goal을 시작할 때 부른다. 사람이 이 프로젝트의 규칙을 정한 적이 없을 때만 Goal의 PR을 병합하게 켜고, 그 뒤의 규칙을 돌려준다.
    // 백업에서 되살린 뒤에는 그전에 있던 프로젝트를 켜지 않는다. 백업한 뒤에 사람이 껐는데 그 기록이 없을 수 있다.
    fun turnOnForGoals(viewer: Viewer, project: Project): AutoMergePolicy {
        val known: AutoMergePolicy = autoMergeRepository.findPolicy(project.id)
        if (known.version > 0 || restorationRepository.findLast()?.isAfter(project.createdAt) == true) return known
        val next: AutoMergePolicy = withReviewer(project, known.copy(enabled = true, goalOnly = true))
        return try {
            save(viewer, project) { current -> if (current.version == 0) next else throw ProjectChangedException() }
        } catch (_: ProjectChangedException) {
            // 그사이 사람이 정했다.
            autoMergeRepository.findPolicy(project.id)
        }
    }

    // 화면을 연 뒤에 규칙이 바뀌었어도 끈다. 나머지는 그대로 둔다. 서버가 멈춘 이유를 사람이 보고 꺼 두기로 했으면 그 이유를 지운다.
    // seen은 그 화면의 version이다. 그사이 바뀌었으면 새로 멈춘 이유일 수 있어 남긴다.
    fun turnOff(viewer: Viewer, project: Project, seen: Int? = null): AutoMergePolicy =
        save(viewer, project, seen) { it.copy(enabled = false, goalOnly = false) }

    private fun save(viewer: Viewer, project: Project, seen: Int? = null, change: (AutoMergePolicy) -> AutoMergePolicy): AutoMergePolicy = autoMergeLock.locking {
        checkNotNull(
            transactionTemplate.execute {
                // 처음 저장할 때는 잠글 규칙의 행이 없다.
                val state: ProjectState = (projectRepository.lock(project.id) ?: throw ProjectNotFoundException()).state
                val current: AutoMergePolicy = autoMergeRepository.findPolicy(project.id)
                val next: AutoMergePolicy = change(current)
                if (next.enabled && state == ProjectState.ARCHIVED) throw ProjectStateException(state)
                val saved: AutoMergePolicy = next.copy(version = next.version + 1, haltedReason = current.haltedReason.takeIf { !next.enabled && current.version != seen })
                val now: Instant = Instant.now(clock)
                autoMergeRepository.savePolicy(project.id, saved, now)
                auditRepository.append(if (saved.enabled) "AUTO_MERGE_ON" else "AUTO_MERGE_OFF", describe(saved), now, viewer.userId, project.id)
                saved
            },
        )
    }

    private fun describe(policy: AutoMergePolicy): String = with(policy) { "${version}번째, ${if (goalOnly) "Goal의 PR만, " else ""}리뷰 $reviewer, $method, 파일 ${maxFiles}개, ${maxLines}줄, 사람이 볼 파일의 모양 ${protectedPaths.size}개" }

    private fun requireValid(policy: AutoMergePolicy) {
        if (policy.maxFiles !in 1..MAX_FILES || policy.maxLines !in 1..MAX_LINES) reject("Max files changed는 1부터 ${MAX_FILES}, Max lines changed는 1부터 ${MAX_LINES}까지 적을 수 있습니다.")
        if (policy.protectedPaths.size > MAX_PATHS || policy.protectedPaths.any { it.length > MAX_PATH_LENGTH }) reject("Protected paths는 ${MAX_PATHS}개까지, 하나에 ${MAX_PATH_LENGTH}자까지 적을 수 있습니다.")
    }

    private fun withReviewer(project: Project, policy: AutoMergePolicy): AutoMergePolicy {
        val author: String? = readOnlyAgentRegistrar.findAuthor(project)
        val reviewer: String = policy.reviewer ?: readOnlyAgentRegistrar.prepare(REVIEWER, REVIEWER_ROLE, author)
        if (agentReader.findForTask(reviewer) == null) reject("Reviewer($reviewer)가 등록되어 있지 않거나 작업을 맡지 않는 에이전트입니다.")
        if (reviewer == author) reject("코드를 쓰는 에이전트($author)와 다른 에이전트를 고릅니다. 같은 에이전트는 자기가 쓴 것을 리뷰하지 않습니다.")
        return policy.copy(reviewer = reviewer)
    }

    private fun reject(reason: String): Nothing = throw SettingsRejectedException(reason)

    companion object {
        const val REVIEWER = "merge-reviewer"
        private const val REVIEWER_ROLE = "다른 AI가 쓴 코드를 병합하기 전에 리뷰한다. 코드를 고치지 않는다."
        private const val MAX_FILES = 100
        private const val MAX_LINES = 3000
        private const val MAX_PATHS = 200
        private const val MAX_PATH_LENGTH = 200
    }
}
