package com.ade.domain

import com.ade.storage.ResourceRepository
import org.springframework.stereotype.Component

// 등록한 자원마다 쓴 양과 마지막으로 읽은 한도를 읽는다.
@Component
class ResourceReader(
    private val agentResources: AgentResources,
    private val resourceRepository: ResourceRepository,
) {
    fun readAll(): List<ResourceState> = agentResources.all.map { read(it) }

    fun read(resource: AgentResource) = ResourceState(
        resource,
        resourceRepository.readUsage(resource.name),
        resourceRepository.findLastQuotas(resource.name),
        resourceRepository.findLastLimit(resource.name),
    )
}
