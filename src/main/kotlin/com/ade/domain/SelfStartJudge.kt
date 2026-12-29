package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueFlowRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 사람이 `ade` 라벨을 붙이지 않아도 작업을 시작해도 되는 이슈인지 정한다. 저장소에 쓸 수 있는 사람이나 ADE가 등록한 작은 이슈(T1, T2)만이다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class SelfStartJudge(
    private val issueFlowRepository: IssueFlowRepository,
    private val taskRepository: TaskRepository,
    private val workOverlaps: WorkOverlaps,
    private val filedIssues: FiledIssues,
    private val issueTracker: IssueTracker,
) {
    // grade는 이슈의 등급이다. 사람이 붙인 등급이 있으면 그것이다.
    fun mayStart(repository: RepositoryRef, issue: OpenIssue, grade: MergeGrade): Boolean {
        if (grade.needsPerson || issue.assignees.isNotEmpty() || !issue.author.trusted) return false
        if (!isOn(repository)) return false
        val filed: FiledIssue? = filedIssues.find(repository, issue.number)
        // ADE가 만든 이슈의 작업에서 또 발견한 것은 사람이 정한다.
        if (filed?.mayStartAlone == false) return false
        // 분류하는 사이에 사람이 이미 맡겼거나 `ade` 라벨을 붙였다가 뗐으면 사람이 정한 대로 둔다.
        if (issue.has(IssueLabel.ADE) || taskRepository.findAll(repository, issue.number).isNotEmpty() || workOverlaps.findOpen(repository, issue.number).isNotEmpty()) return false
        if (issueTracker.wasRemoved(repository, issue.number, IssueLabel.ADE)) return false
        // 작업 중에 발견했으면 그 작업의 이슈를 쓴 사람을 본다. 쓰기 권한이 없는 사람의 글이 새 작업으로 이어지지 않게 한다.
        val origin: IssueSource.Work = filed?.source as? IssueSource.Work ?: return isWriter(repository, issue.author)
        return issueTracker.findAuthor(repository, origin.number)?.let { isWriter(repository, it) } == true
    }

    fun isOn(repository: RepositoryRef): Boolean = issueFlowRepository.findPolicy(checkNotNull(repository.projectId)).mode == IssueFlowMode.AUTO

    // author_association이 COLLABORATOR여도 읽기 권한만 있을 수 있다. ADE가 등록한 이슈는 묻지 않는다.
    private fun isWriter(repository: RepositoryRef, author: IssueAuthor): Boolean = author.isServer || (author.trusted && issueTracker.canWrite(repository, author.login))
}
