package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AutoMergeRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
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
    private val autoMergeReader: AutoMergeReader,
    private val mergeReviewerChooser: MergeReviewerChooser,
    private val inquiryDesk: InquiryDesk,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
    private val retryingTransaction: RetryingTransaction,
) {
    // policy의 version은 화면을 열 때의 것이다. 그사이 바뀌었으면 ProjectChangedException이다. 켜면서 리뷰할 에이전트를 고르지 않았으면 만들어 채운다.
    // keepsGoalOnly면 policy의 goalOnly를 보지 않고 지금의 값을 지킨다. policy의 outside는 보지 않는다. 따로 정한다(chooseOutside).
    fun write(viewer: Viewer, project: Project, policy: AutoMergePolicy, keepsGoalOnly: Boolean = false): AutoMergePolicy {
        requireValid(policy)
        val asked: AutoMergePolicy = policy.copy(outside = autoMergeRepository.findPolicy(project.id).outside)
        val next: AutoMergePolicy = if (asked.needsReviewer) mergeReviewerChooser.choose(project, asked) else asked
        return save(viewer, project) { current ->
            // 에이전트를 고르는 사이에 밖에서 연 PR을 맡기로 했으면, 리뷰할 에이전트가 비어 있을 수 있다.
            if (current.version != policy.version || current.outside != next.outside) throw ProjectChangedException()
            if (keepsGoalOnly) next.copy(goalOnly = current.goalOnly) else next
        }
    }

    // Goal을 시작할 때 부른다. 사람이 이 프로젝트의 규칙을 정한 적이 없을 때만 Goal의 PR을 병합하게 켜고, 그 뒤의 규칙을 돌려준다.
    fun turnOnForGoals(viewer: Viewer, project: Project): AutoMergePolicy {
        val known: AutoMergePolicy = autoMergeRepository.findPolicy(project.id)
        if (!autoMergeReader.turnsOnForGoals(project, known)) return known
        val next: AutoMergePolicy = mergeReviewerChooser.choose(project, known.copy(enabled = true, goalOnly = true))
        return try {
            save(viewer, project) { current -> if (current.version == 0) next.copy(outside = current.outside) else throw ProjectChangedException() }
        } catch (_: ProjectChangedException) {
            // 그사이 사람이 정했다.
            autoMergeRepository.findPolicy(project.id)
        }
    }

    // 화면을 연 뒤에 규칙이 바뀌었어도 끈다. 나머지는 그대로 둔다. 서버가 멈춘 이유를 사람이 보고 꺼 두기로 했으면 그 이유를 지운다.
    // seen은 그 화면의 version이다. 그사이 바뀌었으면 새로 멈춘 이유일 수 있어 남긴다.
    fun turnOff(viewer: Viewer, project: Project, seen: Int? = null): AutoMergePolicy =
        save(viewer, project, seen) { it.copy(enabled = false) }

    // 밖에서 연 PR을 어디까지 맡을지 정한다. 스스로 병합하는 규칙은 그대로 두고 version도 올리지 않는다. 맡기로 했는데 리뷰할 에이전트가 없으면 만들어 채운다.
    // decisionMaker는 최종 결정권자의 GitHub 이름이다. null이면 그대로 두고, 비어 있으면 기본(DecisionMakers)으로 되돌린다. 저장소에 권한이 있는 사람인지는 답할 때 본다.
    fun chooseOutside(viewer: Viewer, project: Project, outside: OutsideReview, decisionMaker: String? = null): AutoMergePolicy {
        val named: String? = decisionMaker?.trim()?.removePrefix("@")
        if (!named.isNullOrEmpty() && !GITHUB_LOGIN.matches(named)) reject("최종 결정권자에는 GitHub 이름 하나를 적습니다.")
        val known: AutoMergePolicy = autoMergeRepository.findPolicy(project.id)
        val reviewer: String? = if (outside == OutsideReview.OFF) known.reviewer else mergeReviewerChooser.choose(project, known).reviewer
        return autoMergeLock.locking {
            // 승인 요청을 취소하거나 응답을 저장하는 쪽은 승인 요청을 먼저 잠그고 프로젝트를 기다린다. 순서가 반대라 deadlock이 생길 수 있다.
            retryingTransaction.execute {
                val state: ProjectState = (projectRepository.lock(project.id) ?: throw ProjectNotFoundException()).state
                if (outside != OutsideReview.OFF && state == ProjectState.ARCHIVED) throw ProjectStateException(state)
                val current: AutoMergePolicy = autoMergeRepository.findPolicy(project.id)
                // 서버가 멈춘 뒤에 사람이 병합까지 다시 맡겼으면 그 이유를 본 것이다.
                val saved: AutoMergePolicy = current.copy(
                    outside = outside, reviewer = current.reviewer ?: reviewer, decisionMaker = if (named == null) current.decisionMaker else named.ifEmpty { null },
                    haltedReason = current.haltedReason.takeUnless { outside == OutsideReview.MERGE },
                )
                val now: Instant = Instant.now(clock)
                autoMergeRepository.savePolicy(project.id, saved, now)
                // 사람을 바꿨으면 옛 사람이 답하기 전에 거둔다. 다음에 PR을 볼 때 새 사람에게 묻는다.
                if (outside != OutsideReview.MERGE || saved.decisionMaker != current.decisionMaker) inquiryDesk.withdrawMergeQuestions(project.id)
                autoMergeRepository.forgetNotifiedOutside(project.id)
                auditRepository.append("OUTSIDE_PULL_REQUESTS", "$outside, 리뷰 ${saved.reviewer}, 최종 결정권자 ${saved.decisionMaker ?: "기본"}", now, viewer.userId, project.id)
                saved
            }
        }
    }

    private fun save(viewer: Viewer, project: Project, seen: Int? = null, change: (AutoMergePolicy) -> AutoMergePolicy): AutoMergePolicy = autoMergeLock.locking {
        checkNotNull(
            transactionTemplate.execute {
                // 처음 저장할 때는 잠글 규칙의 행이 없다.
                val state: ProjectState = (projectRepository.lock(project.id) ?: throw ProjectNotFoundException()).state
                val current: AutoMergePolicy = autoMergeRepository.findPolicy(project.id)
                // 최종 결정권자는 따로 정한다(chooseOutside). 규칙을 저장하는 쪽은 모를 수 있다.
                val next: AutoMergePolicy = change(current).copy(decisionMaker = current.decisionMaker)
                if (next.enabled && state == ProjectState.ARCHIVED) throw ProjectStateException(state)
                val saved: AutoMergePolicy = next.copy(version = next.version + 1, haltedReason = current.haltedReason.takeIf { !next.enabled && current.version != seen })
                val now: Instant = Instant.now(clock)
                autoMergeRepository.savePolicy(project.id, saved, now)
                auditRepository.append(if (saved.enabled) "AUTO_MERGE_ON" else "AUTO_MERGE_OFF", describe(saved), now, viewer.userId, project.id)
                saved
            },
        )
    }

    private fun describe(policy: AutoMergePolicy): String = with(policy) { "${version}번째, ${if (goalOnly) "목표의 PR만, " else ""}리뷰 $reviewer, $method, 파일 ${maxFiles}개, ${maxLines}줄, 사람이 볼 파일의 모양 ${protectedPaths.size}개" }

    private fun requireValid(policy: AutoMergePolicy) {
        if (policy.maxFiles !in 1..MAX_FILES || policy.maxLines !in 1..MAX_LINES) reject("최대 변경 파일 수는 1부터 ${MAX_FILES}, 최대 변경 줄 수는 1부터 ${MAX_LINES}까지 적을 수 있습니다.")
        if (policy.protectedPaths.size > MAX_PATHS || policy.protectedPaths.any { it.length > MAX_PATH_LENGTH }) reject("보호 경로는 ${MAX_PATHS}개까지, 하나에 ${MAX_PATH_LENGTH}자까지 적을 수 있습니다.")
    }

    private fun reject(reason: String): Nothing = throw SettingsRejectedException(reason)

    companion object {
        private const val MAX_FILES = 100
        private const val MAX_LINES = 3000
        private const val MAX_PATHS = 200
        private const val MAX_PATH_LENGTH = 200
        private val GITHUB_LOGIN = Regex("[A-Za-z0-9](?:[-_]?[A-Za-z0-9]){0,38}")
    }
}
