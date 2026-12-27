package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.IssueTitleCollector
import org.springframework.stereotype.Service

// 기능: 작업을 맡긴 이슈의 제목을 채운다.
// 트랜잭션을 열지 않는다. GitHub를 부르는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class CollectIssueTitles(
    private val issueTitleCollector: IssueTitleCollector,
) {
    fun execute() = issueTitleCollector.collectAll()
}
