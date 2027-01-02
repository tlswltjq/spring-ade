package com.ade.domain

import java.time.Instant

// 실행기가 맡기 전이거나 맡고 있는 일만 센다. 같은 작업의 이전 회차와 CI를 기다리는 PR은 제외한다.
class WorkQueue(val entries: List<QueueEntry>, val page: Int, val running: Long, val waiting: Long) {
    companion object {
        const val SIZE = 30
    }
}

enum class QueueKind { TRIAGE, ANALYSIS, CHANGE, PLAN, FIX, REVIEW }

class QueueEntry(
    val id: String,
    val project: ProjectId,
    val repo: String,
    val kind: QueueKind,
    val issue: Int,
    val pull: Int?,
    val running: Boolean,
    val created: Instant,
    val retry: Instant?,
)
