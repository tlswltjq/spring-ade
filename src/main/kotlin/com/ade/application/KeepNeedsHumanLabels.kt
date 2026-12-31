package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.NeedsHumanKeeper
import org.springframework.stereotype.Service

// 기능: 사람의 답을 기다리는 이슈와 PR에 needs-human 라벨을 붙이고, 사람이 라벨을 떼면 답을 받아 이어서 한다. 한 번에 thread 하나만 부른다.
// 트랜잭션을 열지 않는다. GitHub를 읽고 쓰므로, 저장하는 Implement가 저장할 때만 연다.
@Service
@ConditionalOnAppMode
@ConditionalOnWorker
class KeepNeedsHumanLabels(
    private val needsHumanKeeper: NeedsHumanKeeper,
) {
    fun execute() = needsHumanKeeper.keepAll()
}
