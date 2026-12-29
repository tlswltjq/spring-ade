package com.ade.domain

import com.ade.storage.IssueAssignmentRepository
import org.springframework.stereotype.Component

// 담당자가 정해야 하는 등급(T3, T4)의 변경을 사람이 이미 승인했는지 본다. 승인했으면 PR에서 다시 묻지 않는다.
@Component
class GradeApprovals(
    private val issueAssignmentRepository: IssueAssignmentRepository,
) {
    // 목표의 PR은 사람이 목표로 시킨 것이다. `ade` 라벨로 시작한 작업은 사람이 라벨을 붙였을 때만, 이슈의 등급까지만 승인한 것이다.
    fun covers(task: Task, grade: MergeGrade): Boolean = task.goalId != null || issueAssignmentRepository.findByTask(task.id)?.approves(grade) == true
}
