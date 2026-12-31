package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.ChooseOutsideReview
import com.ade.application.GetAutoMerge
import com.ade.application.GetAutoMergeResults
import com.ade.application.SaveAutoMerge
import com.ade.application.TurnOffAutoMerge
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeRecord
import com.ade.domain.AutoMergeResults
import com.ade.domain.MergeMethod
import com.ade.domain.MergeScope
import com.ade.domain.OutsideReview
import com.ade.domain.ProjectId
import com.ade.domain.SettingsRejectedException
import com.ade.domain.Viewer
import java.time.Instant
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

// 프로젝트의 자동 병합 규칙.
@RestController
@ConditionalOnAppMode
@RequestMapping("/api/v1/projects/{id}/auto-merge")
class AutoMergeController(
    private val getAutoMerge: GetAutoMerge,
    private val saveAutoMerge: SaveAutoMerge,
    private val turnOffAutoMerge: TurnOffAutoMerge,
    private val chooseOutsideReview: ChooseOutsideReview,
    private val getAutoMergeResults: GetAutoMergeResults,
) {
    // 저장한 적이 없으면 version이 0이고 꺼져 있다.
    @GetMapping
    fun get(viewer: Viewer, @PathVariable id: String): AutoMergeResponse = AutoMergeResponse.from(getAutoMerge.execute(viewer, ProjectId(id)))

    @PutMapping
    fun save(viewer: Viewer, @PathVariable id: String, @RequestBody request: AutoMergeRequest): AutoMergeResponse =
        AutoMergeResponse.from(saveAutoMerge.execute(viewer, ProjectId(id), request.toPolicy(), keepsGoalOnly = request.goalOnly == null, keepsScope = request.scope == null))

    // 밖에서 연 PR을 어디까지 맡을지. 나머지 규칙과 version은 그대로다.
    @PutMapping("/outside")
    fun chooseOutside(viewer: Viewer, @PathVariable id: String, @RequestBody request: OutsideRequest): AutoMergeResponse =
        AutoMergeResponse.from(chooseOutsideReview.execute(viewer, ProjectId(id), request.toReview(), request.decisionMaker))

    // 스스로 병합한 것과 넘긴 것. 켜 둔 동안 살펴본 PR만 센다.
    @GetMapping("/results")
    fun getResults(viewer: Viewer, @PathVariable id: String): AutoMergeResultsResponse = AutoMergeResultsResponse.from(getAutoMergeResults.execute(viewer, ProjectId(id)))

    // 지금의 version을 몰라도 끌 수 있다.
    @PostMapping("/off")
    fun turnOff(viewer: Viewer, @PathVariable id: String): AutoMergeResponse = AutoMergeResponse.from(turnOffAutoMerge.execute(viewer, ProjectId(id)))
}

// 모두 적는다. 끌 때는 reviewer를 적지 않아도 된다. goalOnly와 scope는 적지 않으면 그대로다.
class AutoMergeRequest(
    val expectedVersion: Int?,
    val enabled: Boolean?,
    val goalOnly: Boolean?,
    val scope: String?,
    val reviewer: String?,
    val mergeMethod: String?,
    val maxFiles: Int?,
    val maxLines: Int?,
    val protectedPaths: List<String>?,
) {
    fun toPolicy(): AutoMergePolicy {
        if (expectedVersion == null || enabled == null || mergeMethod == null || maxFiles == null || maxLines == null || protectedPaths == null) throw InvalidProjectRequestException()
        val method: MergeMethod = MergeMethod.entries.find { it.name == mergeMethod } ?: throw SettingsRejectedException("mergeMethod는 ${MergeMethod.entries.joinToString()} 가운데 하나여야 합니다.")
        val chosen: MergeScope = if (scope == null) AutoMergePolicy.DEFAULT.scope else MergeScope.entries.find { it.name == scope } ?: throw SettingsRejectedException("scope는 ${MergeScope.entries.joinToString()} 가운데 하나여야 합니다.")
        return AutoMergePolicy(enabled, reviewer?.ifBlank { null }, method, maxFiles, maxLines, protectedPaths.map { it.trim() }.filter { it.isNotEmpty() }, expectedVersion, goalOnly = goalOnly ?: false, scope = chosen)
    }
}

// OFF면 맡지 않고, REVIEW면 판정과 이유를 댓글로 달고, MERGE면 통과한 PR을 병합까지 한다. decisionMaker는 적지 않으면 그대로고, 비워 보내면 기본으로 돌아간다.
class OutsideRequest(
    val outside: String?,
    val decisionMaker: String?,
) {
    fun toReview(): OutsideReview = OutsideReview.entries.find { it.name == outside } ?: throw SettingsRejectedException("outside는 ${OutsideReview.entries.joinToString()} 가운데 하나여야 합니다.")
}

class AutoMergeResponse(
    val version: Int,
    val enabled: Boolean,
    // 서버가 멈췄으면 그 이유.
    val haltedReason: String?,
    // true면 Goal의 PR만 병합한다.
    val goalOnly: Boolean,
    // 사람의 승인 없이 병합할 범위. DOCUMENTS, SMALL_CHANGES 가운데 하나다.
    val scope: String,
    val reviewer: String?,
    val mergeMethod: String,
    val maxFiles: Int,
    val maxLines: Int,
    val protectedPaths: List<String>,
    // 밖에서 연 PR을 어디까지 맡는지. OFF, REVIEW, MERGE 가운데 하나다.
    val outside: String,
    // 정해 둔 최종 결정권자의 GitHub 이름. 정하지 않았으면 null이고, 저장소의 주인을 부른다.
    val decisionMaker: String?,
) {
    companion object {
        fun from(policy: AutoMergePolicy) = with(policy) { AutoMergeResponse(version, enabled, haltedReason, goalOnly, scope.name, reviewer, method.name, maxFiles, maxLines, protectedPaths, outside.name, decisionMaker) }
    }
}

class AutoMergeResultsResponse(
    // 병합된 PR과, 그 가운데 스스로 병합한 것, 그 뒤 기준 branch의 CI가 통과한 것, 실패한 것, 알 수 없는 것. 나머지는 아직 보고 있다.
    val merged: Int,
    val mergedByServer: Int,
    val passedAfterMerge: Int,
    val failedAfterMerge: Int,
    val unknownAfterMerge: Int,
    // 사람을 기다리는 PR과 스스로 병합한 PR. 30개까지다.
    val held: List<AutoMergeRecordResponse>,
    val recent: List<AutoMergeRecordResponse>,
) {
    companion object {
        fun from(results: AutoMergeResults) = with(results) {
            AutoMergeResultsResponse(counts.merged, counts.mergedByServer, counts.passedAfter, counts.failedAfter, counts.unknownAfter, held.map { AutoMergeRecordResponse.from(it) }, merged.map { AutoMergeRecordResponse.from(it) })
        }
    }
}

class AutoMergeRecordResponse(
    val taskId: String,
    val issueNumber: Int,
    val pullRequestNumber: Int,
    // 넘긴 이유. 병합한 것이면 null이다.
    val reason: String?,
    val report: String?,
    val mergeCommit: String?,
    // WATCHING, PASSED, FAILED, UNKNOWN 가운데 하나. 병합한 것에만 있다.
    val afterMerge: String?,
    // 되돌리는 PR의 주소나, 만들지 못한 이유. FAILED인데 둘 다 없으면 아직 만드는 중이다.
    val revertUrl: String?,
    val revertFailure: String?,
    // 병합했거나 마지막으로 본 때.
    val at: Instant,
) {
    companion object {
        fun from(record: AutoMergeRecord) = with(record) {
            AutoMergeRecordResponse(task.id.value, task.issueNumber, pullRequest.number, state.reason, report, state.mergeCommit, state.after?.name, state.revertUrl, state.revertFailure, state.updatedAt)
        }
    }
}
