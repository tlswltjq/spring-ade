package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.UnfinishedDesk
import org.springframework.stereotype.Service

// 기능: 기한이 지난 미완성 변경분을 지운다.
@Service
@ConditionalOnAppMode
class ExpireUnfinished(
    private val unfinishedDesk: UnfinishedDesk,
) {
    fun execute() = unfinishedDesk.expire()
}
