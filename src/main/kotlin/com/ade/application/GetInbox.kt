package com.ade.application

import com.ade.domain.Inbox
import com.ade.domain.InboxReader
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 보는 사람이 해야 다음으로 가는 것의 조회.
@Service
class GetInbox(
    private val recordAccess: RecordAccess,
    private val inboxReader: InboxReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer?): Inbox = inboxReader.read(recordAccess.scopeOf(viewer))
}
