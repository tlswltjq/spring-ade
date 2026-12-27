package com.ade.storage

import com.ade.domain.CheckOutcome
import com.ade.domain.CheckRecord
import jakarta.persistence.Column
import jakarta.persistence.Embeddable

// 시도의 결과를 확인하려던 검증 하나와 그 결과. table task_attempt_check. TaskAttemptEntity와 함께 저장한다.
@Embeddable
class TaskAttemptCheck(
    @Column(name = "directory", nullable = false, columnDefinition = "text")
    val directory: String,

    @Column(name = "command", nullable = false, columnDefinition = "text")
    val command: String,

    @Column(name = "outcome", nullable = false, length = 20)
    val outcome: String,

    @Column(name = "reason", length = 1000)
    val reason: String?,

    @Column(name = "output", columnDefinition = "text")
    val output: String?,
) {
    fun toRecord() = CheckRecord(directory, command, CheckOutcome.valueOf(outcome), reason, output)

    companion object {
        private const val MAX_REASON_LENGTH = 1000

        fun of(check: CheckRecord) = TaskAttemptCheck(check.directory, check.command, check.outcome.name, check.reason?.take(MAX_REASON_LENGTH), check.output)
    }
}
