package com.ade.domain

import com.ade.storage.ResourceRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 설정에 적은 자원의 이름을 DB에 둔다. 예약할 때 이 행을 잠근다. 설정에서 뺀 자원의 행은 그대로 둔다.
@Component
class ResourceRegistrar(
    private val agentResources: AgentResources,
    private val resourceRepository: ResourceRepository,
    private val clock: Clock,
) {
    @Transactional
    fun register() {
        val now: Instant = Instant.now(clock)
        agentResources.all.forEach { resourceRepository.register(it.name, now) }
    }
}
