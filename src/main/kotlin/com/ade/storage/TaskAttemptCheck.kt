package com.ade.storage

import com.ade.domain.PassedCheck
import jakarta.persistence.Column
import jakarta.persistence.Embeddable

// 시도의 결과를 확인해 통과한 검증. table task_attempt_check. TaskAttemptEntity와 함께 저장한다.
@Embeddable
class TaskAttemptCheck(
    @Column(name = "directory", nullable = false, columnDefinition = "text")
    val directory: String,

    @Column(name = "command", nullable = false, columnDefinition = "text")
    val command: String,
) {
    fun toPassedCheck() = PassedCheck(directory, command)
}
