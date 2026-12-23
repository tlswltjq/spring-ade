package com.ade.storage

import org.springframework.data.jpa.repository.JpaRepository

interface TaskJpaRepository : JpaRepository<TaskEntity, String> {
    // 진행 중인 작업은 유일 제약(uq_task_active) 때문에 많아야 하나다.
    fun findByRepoAndIssueNumberAndStatusIn(repo: String, issueNumber: Int, statuses: Collection<String>): TaskEntity?
}
