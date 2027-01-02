package com.ade.api.ui

import com.ade.domain.QueueEntry
import com.ade.domain.QueueKind
import com.ade.domain.WorkQueue

class WorkQueuePage(queue: WorkQueue, times: Times) {
    val running = queue.running
    val waiting = queue.waiting
    val number = queue.page + 1
    val hasNext = number.toLong() * WorkQueue.SIZE < running + waiting
    val rows = queue.entries.map { Row(it, times) }

    class Row(entry: QueueEntry, times: Times) {
        val repo = entry.repo
        val target = entry.pull?.let { "PR #$it" } ?: "이슈 #${entry.issue}"
        val href = when (entry.kind) {
            QueueKind.TRIAGE -> "/ui/projects/${entry.project.value}/issues/${entry.issue}"
            QueueKind.ANALYSIS -> "/ui/analyses/${entry.id}"
            else -> "/ui/tasks/${entry.id}"
        }
        val kind = when (entry.kind) {
            QueueKind.TRIAGE -> "분류"
            QueueKind.ANALYSIS -> "분석"
            QueueKind.CHANGE -> "구현"
            QueueKind.PLAN -> "목표 계획"
            QueueKind.FIX -> "수정"
            QueueKind.REVIEW -> "병합 전 리뷰"
        }
        val status = if (entry.running) "실행 중" else "대기 중"
        val created = times.moment(entry.created)
        val retry = entry.retry?.takeIf { !entry.running && times.isAhead(it) }?.let { times.moment(it).full }
    }
}
