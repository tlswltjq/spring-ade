package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.domain.IssueAssigner
import org.springframework.stereotype.Service

// 기능: `ade` 라벨로 맡긴 이슈의 작업을 시작한다. 라벨을 뗐거나 닫은 이슈의 작업은 멈춘다.
@Service
@ConditionalOnAppMode
@ConditionalOnWorker
class StartAssignedIssues(
    private val issueAssigner: IssueAssigner,
) {
    fun execute() = issueAssigner.assignAll()
}
