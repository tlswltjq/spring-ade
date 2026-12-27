package com.ade.application

import com.ade.domain.InboxCounts
import com.ade.domain.InboxReader
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 보는 사람이 할 일의 수. 모든 화면의 메뉴에 보인다.
@Service
class GetInboxCount(
    private val recordAccess: RecordAccess,
    private val inboxReader: InboxReader,
) {
    fun execute(viewer: Viewer?): InboxCounts = inboxReader.count(recordAccess.scopeOf(viewer))
}
