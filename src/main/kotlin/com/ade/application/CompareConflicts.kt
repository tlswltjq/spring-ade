package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.ConflictComparer
import org.springframework.stereotype.Service

// 기능: 기준 branch와 충돌한 PR을 견줘, 무엇이 부딪혔는지 화면에서 볼 수 있게 적어 둔다.
// 트랜잭션을 열지 않는다. 저장소를 받는 동안 DB 연결을 잡지 않는다.
@Service
@ConditionalOnWorker
class CompareConflicts(
    private val conflictComparer: ConflictComparer,
) {
    fun execute() = conflictComparer.compare()
}
