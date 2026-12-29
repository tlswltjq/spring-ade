package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 프로젝트의 이슈를 어디까지 자동으로 처리할지 저장한다.
@Component
@ConditionalOnAppMode
class IssueFlowWriter(
    private val issueFlowRepository: IssueFlowRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val triageAgentChooser: TriageAgentChooser,
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // 켤 때는 지금부터 등록하는 이슈만 분류한다. 이미 켜져 있으면 분류를 시작하는 기준 시각을 그대로 둔다. 에이전트가 없어도 끌 수는 있다.
    fun choose(viewer: Viewer, project: Project, mode: IssueFlowMode): IssueFlowPolicy {
        if (mode == IssueFlowMode.AUTO && !AUTO_READY) throw SettingsRejectedException("'${mode.label}'은 아직 준비 중이라 선택할 수 없습니다.")
        if (mode != IssueFlowMode.OFF) triageAgentChooser.findObstacle(project)?.let { throw SettingsRejectedException(it.reason) }
        return checkNotNull(
            transactionTemplate.execute {
                // 처음 저장할 때는 잠글 설정의 행이 없어 프로젝트를 잠근다.
                val state: ProjectState = (projectRepository.lock(project.id) ?: throw ProjectNotFoundException()).state
                if (mode != IssueFlowMode.OFF && state == ProjectState.ARCHIVED) throw ProjectStateException(state)
                val current: IssueFlowPolicy = issueFlowRepository.findPolicy(project.id)
                val now: Instant = Instant.now(clock)
                val next = IssueFlowPolicy(mode, since = if (mode == IssueFlowMode.OFF) null else current.since ?: now)
                issueFlowRepository.savePolicy(project.id, next, now)
                // 끄면 기다리던 이슈는 분류하지 않는다. 끌 때 분류하던 것이 그 뒤에 다시 기다리게 됐을 수 있어 켤 때도 정리한다.
                if (mode == IssueFlowMode.OFF || current.mode == IssueFlowMode.OFF) issueTriageRepository.dropWaiting(project.id, IssueTriage.TURNED_OFF, before = now)
                auditRepository.append("ISSUE_FLOW", "${current.mode} -> $mode", now, viewer.userId, project.id)
                next
            },
        )
    }

    companion object {
        // 작은 이슈의 작업을 바로 시작하는 기능(#358)을 넣으면 true로 바꾼다. 그 전에는 화면과 API에서 AUTO를 선택할 수 없다.
        const val AUTO_READY = false
    }
}
