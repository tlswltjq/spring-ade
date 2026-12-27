package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component

// 저장소를 볼 권한을 잃은 프로젝트를 막는다. 권한을 되찾아도 저절로 풀지 않는다. 여러 번 불러도 된다.
@Component
@ConditionalOnAppMode
class AccessLossHandler(
    private val projectMover: ProjectMover,
) {
    // reason은 화면에 그대로 보여 준다. 이미 막혔거나 보관한 것이면 false다.
    fun block(id: ProjectId, reason: String): Boolean = projectMover.block(id, reason)
}
