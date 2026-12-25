package com.ade.application

import com.ade.ConditionalOnWorker
import com.ade.domain.ReplySender
import org.springframework.stereotype.Service

// 기능: 댓글로 시킨 사람에게 할 답을 GitHub의 이슈나 PR에 단다.
@Service
@ConditionalOnWorker
class SendReplies(
    private val replySender: ReplySender,
) {
    fun execute() = replySender.sendPending()
}
