package com.ade.domain

import com.ade.ConditionalOnWorker
import org.springframework.stereotype.Component
import org.springframework.util.unit.DataSize

// 디스크가 차기 전에 새 작업과 분석을 멈춘다. 가득 차면 DB도 멈춰 하던 일의 결과까지 잃는다. 이미 시작한 것은 끝까지 한다.
@Component
@ConditionalOnWorker
class DiskGuard(
    private val workspaceManager: WorkspaceManager,
    private val policy: DiskPolicy,
) {
    // 새로 시작해도 되면 null이다.
    fun findShortage(): DiskShortage? {
        if (policy.minFree.toBytes() == 0L) return null
        val free: DataSize = workspaceManager.freeSpace()
        return if (free < policy.minFree) DiskShortage(free, policy.minFree) else null
    }
}

// 설정 ade.worker에서 만든다(AdeConfiguration).
class DiskPolicy(
    // 작업 공간이 있는 디스크에 이보다 적게 남으면 새로 시작하지 않는다. 0이면 보지 않는다.
    val minFree: DataSize,
) {
    init {
        require(!minFree.isNegative) { "ade.worker.min-free-disk는 0보다 작을 수 없습니다." }
    }
}

class DiskShortage(
    val free: DataSize,
    val required: DataSize,
)
