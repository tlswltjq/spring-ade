package com.ade.application

import com.ade.domain.ResourceReader
import com.ade.domain.ResourceState
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 등록한 자원과 남은 몫 조회.
@Service
class GetResources(
    private val resourceReader: ResourceReader,
) {
    @Transactional(readOnly = true)
    fun execute(): List<ResourceState> = resourceReader.readAll()
}
