package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.PushedTaskSettler
import org.springframework.stereotype.Service

// 기능: push했지만 PR의 주소가 없는 작업을 GitHub에서 찾아 끝낸다.
// 트랜잭션을 열지 않는다. GitHub를 부르는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class SettlePushedTasks(
    private val pushedTaskSettler: PushedTaskSettler,
) {
    fun execute() = pushedTaskSettler.settle()
}
