package com.ade.storage

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

// DB가 계산하는 column active는 여기에 두지 않는다. 유일 제약에만 쓰이고 앱은 읽지 않는다.
@Entity
@Table(name = "task")
class TaskEntity(
    // 앱이 만든 값을 그대로 쓴다. DB가 번호를 매기지 않는다.
    // id가 미리 있어 JPA는 새 행인지 알 수 없다. 그래서 새 행은 TaskRepository가 EntityManager.persist로 넣는다.
    @Id
    @Column(name = "id", nullable = false, length = 36)
    val taskId: String,

    @Column(name = "kind", nullable = false, length = 20)
    val kind: String,

    @Column(name = "repo", nullable = false, length = 200)
    val repo: String,

    @Column(name = "issue_number", nullable = false)
    val issueNumber: Int,

    // 이슈 전체면 빈 문자열이다. null은 유일 제약에서 서로 겹치지 않아 쓰지 않는다.
    @Column(name = "scope", nullable = false, length = 50)
    val scope: String,

    @Column(name = "instruction", length = 4000)
    val instruction: String?,

    @Column(name = "agent_name", length = 50)
    val agentName: String?,

    @Column(name = "after_task_id", length = 36)
    val afterTaskId: String?,

    @Column(name = "base_branch", nullable = false, length = 200)
    val baseBranch: String,

    @Column(name = "status", nullable = false, length = 20)
    var status: String,

    // AVAILABLE, REQUESTED, CLOSED. 뜻은 V8__add_cancel.sql에 있다. TaskJpaRepository의 조건부 update로만 바꾼다.
    @Column(name = "cancel_state", nullable = false, length = 20)
    val cancelState: String,

    @Column(name = "failure_reason", length = 1000)
    var failureReason: String?,

    @Column(name = "failure_cause", length = 30)
    var failureCause: String?,

    @Column(name = "no_change_result", length = 20)
    val noChangeResult: String?,

    @Column(name = "no_change_note", columnDefinition = "text")
    val noChangeNote: String?,

    @Column(name = "no_change_reason", columnDefinition = "text")
    val noChangeReason: String?,

    @Column(name = "no_change_evidence", columnDefinition = "text")
    val noChangeEvidence: String?,

    @Column(name = "no_change_accepted_by", length = 100)
    val noChangeAcceptedBy: String?,

    @Column(name = "no_change_accepted_at")
    val noChangeAcceptedAt: Instant?,

    @Column(name = "pr_url", length = 500)
    var prUrl: String?,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant,

    @Column(name = "fix_number", nullable = false)
    var fixNumber: Int,

    @Column(name = "project_id", length = 36)
    val projectId: String?,

    @Column(name = "revision_id", length = 36)
    val revisionId: String?,

    @Column(name = "goal_id", length = 36)
    val goalId: String?,

    // 같은 저장소인지 가리는 값(RepositoryRef.key). DB가 계산한다. 새로 만든 Entity에는 없고 찾을 때만 쓴다.
    @Column(name = "repo_key", insertable = false, updatable = false)
    val repoKey: String? = null,
) {
    companion object {
        // V2__add_task_scope.sql의 유일 제약 이름. 제약 위반이 진행 중인 작업과의 겹침인지 알아보는 데 쓴다.
        const val UNIQUE_ACTIVE_CONSTRAINT = "uq_task_active"

        // failure_reason column의 길이. 넘는 이유는 잘라서 저장한다.
        const val MAX_FAILURE_REASON_LENGTH = 1000
    }
}
