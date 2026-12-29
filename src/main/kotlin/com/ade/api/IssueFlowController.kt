package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.ChooseIssueFlow
import com.ade.application.GetIssueFlow
import com.ade.domain.IssueFlowMode
import com.ade.domain.IssueFlowPolicy
import com.ade.domain.ProjectId
import com.ade.domain.SettingsRejectedException
import com.ade.domain.Viewer
import java.time.Instant
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

// 프로젝트의 이슈 자동 처리 설정.
@RestController
@ConditionalOnAppMode
@RequestMapping("/api/v1/projects/{id}/issue-flow")
class IssueFlowController(
    private val getIssueFlow: GetIssueFlow,
    private val chooseIssueFlow: ChooseIssueFlow,
) {
    // 저장한 적이 없으면 OFF다.
    @GetMapping
    fun get(viewer: Viewer, @PathVariable id: String): IssueFlowResponse = IssueFlowResponse.from(getIssueFlow.execute(viewer, ProjectId(id)).policy)

    @PutMapping
    fun choose(viewer: Viewer, @PathVariable id: String, @RequestBody request: IssueFlowRequest): IssueFlowResponse =
        IssueFlowResponse.from(chooseIssueFlow.execute(viewer, ProjectId(id), request.toMode()))
}

// OFF면 이슈를 읽지 않고, TRIAGE면 새 이슈를 분류만 하고, AUTO면 작은 이슈의 작업까지 바로 시작한다.
class IssueFlowRequest(
    val mode: String?,
) {
    fun toMode(): IssueFlowMode = IssueFlowMode.entries.find { it.name == mode } ?: throw SettingsRejectedException("mode는 ${IssueFlowMode.entries.joinToString()} 가운데 하나여야 합니다.")
}

class IssueFlowResponse(
    val mode: String,
    // 이때부터 등록한 이슈만 분류한다. OFF면 null이다.
    val since: Instant?,
) {
    companion object {
        fun from(policy: IssueFlowPolicy) = IssueFlowResponse(policy.mode.name, policy.since)
    }
}
