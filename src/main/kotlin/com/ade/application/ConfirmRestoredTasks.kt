package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.RestoredTaskChecker
import org.springframework.stereotype.Service

// 기능: 백업에서 되살린 작업이 이미 PR을 열었는지 확인한다.
// 트랜잭션을 열지 않는다. GitHub를 부르는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class ConfirmRestoredTasks(
    private val restoredTaskChecker: RestoredTaskChecker,
) {
    fun execute() = restoredTaskChecker.check()
}
