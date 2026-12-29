package com.ade.domain

import java.time.Instant
import java.util.UUID

@JvmInline
value class AssignmentId(val value: String) {
    companion object {
        fun next() = AssignmentId("asg_${UUID.randomUUID().toString().replace("-", "")}")
    }
}

// `ade` 라벨로 ADE에 맡긴 이슈. 라벨을 붙일 때마다 하나다.
class IssueAssignment(
    val id: AssignmentId,
    val repository: RepositoryRef,
    val issueNumber: Int,
    // 라벨을 붙인 때. GitHub의 시각이다.
    val labeledAt: Instant,
    // 라벨을 붙인 사람의 GitHub 이름. ADE가 스스로 붙였으면 null이다.
    val labeledBy: String?,
    // 라벨을 붙인 사람이 본 이슈의 등급. 등급 라벨이 없었거나 `ade`보다 나중에 붙었으면 null이다.
    val grade: MergeGrade?,
    // 저장소에 쓰기 권한이 없는 사람의 이슈에만 있다.
    val approved: ApprovedText?,
    // 시작한 작업. 시작하지 않았으면 null이고 refusal이 있다.
    val taskId: TaskId?,
    val refusal: String?,
    val createdAt: Instant,
    // 라벨을 떼어 취소했거나 사람이 화면에서 다시 시도한 작업이다. 이제 라벨과 상관없이 진행한다.
    val isReleased: Boolean = false,
) {
    // 이 등급의 변경까지는 사람이 이슈에서 이미 승인했다. PR에서 다시 묻지 않는다.
    fun approves(changed: MergeGrade): Boolean = labeledBy != null && !isReleased && grade != null && changed <= grade
}

// 쓰기 권한이 없는 사람의 이슈를 승인할 때의 제목과 본문. 승인한 뒤에 고친 글이 에이전트에 넘어가지 않게 한다.
class ApprovedText(val title: String, val body: String) {
    fun isSame(other: ApprovedText): Boolean = title == other.title && body == other.body
}
