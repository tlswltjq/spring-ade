package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.IssueFiler
import org.springframework.stereotype.Service

// 기능: 작업 중에 발견했거나 화면에서 적은 것 가운데 아직 등록하지 않은 이슈를 GitHub에 등록한다. GitHub를 부르므로 트랜잭션을 열지 않는다.
@Service
@ConditionalOnAppMode
@ConditionalOnWorker
class FileIssues(
    private val issueFiler: IssueFiler,
) {
    fun execute() = issueFiler.fileAll()
}
