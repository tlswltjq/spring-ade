package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.GetAutoMerge
import com.ade.application.SaveAutoMerge
import com.ade.application.TurnOffAutoMerge
import com.ade.domain.AutoMergePolicy
import com.ade.domain.MergeMethod
import com.ade.domain.ProjectId
import com.ade.domain.SettingsRejectedException
import com.ade.domain.Viewer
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
) {
    // 저장한 적이 없으면 version이 0이고 꺼져 있다.
    @GetMapping
    fun get(viewer: Viewer, @PathVariable id: String): AutoMergeResponse = AutoMergeResponse.from(getAutoMerge.execute(viewer, ProjectId(id)))

    @PutMapping
    fun save(viewer: Viewer, @PathVariable id: String, @RequestBody request: AutoMergeRequest): AutoMergeResponse = AutoMergeResponse.from(saveAutoMerge.execute(viewer, ProjectId(id), request.toPolicy()))

    // 지금의 version을 몰라도 끌 수 있다.
    @PostMapping("/off")
    fun turnOff(viewer: Viewer, @PathVariable id: String): AutoMergeResponse = AutoMergeResponse.from(turnOffAutoMerge.execute(viewer, ProjectId(id)))
}

// 모두 적는다. 끌 때는 reviewer를 적지 않아도 된다.
class AutoMergeRequest(
    val expectedVersion: Int?,
    val enabled: Boolean?,
    val reviewer: String?,
    val mergeMethod: String?,
    val maxFiles: Int?,
    val maxLines: Int?,
    val protectedPaths: List<String>?,
) {
    fun toPolicy(): AutoMergePolicy {
        if (expectedVersion == null || enabled == null || mergeMethod == null || maxFiles == null || maxLines == null || protectedPaths == null) throw InvalidProjectRequestException()
        val method: MergeMethod = MergeMethod.entries.find { it.name == mergeMethod } ?: throw SettingsRejectedException("mergeMethod는 ${MergeMethod.entries.joinToString()} 가운데 하나여야 합니다.")
        return AutoMergePolicy(enabled, reviewer?.ifBlank { null }, method, maxFiles, maxLines, protectedPaths.map { it.trim() }.filter { it.isNotEmpty() }, expectedVersion)
    }
}

class AutoMergeResponse(
    val version: Int,
    val enabled: Boolean,
    val reviewer: String?,
    val mergeMethod: String,
    val maxFiles: Int,
    val maxLines: Int,
    val protectedPaths: List<String>,
) {
    companion object {
        fun from(policy: AutoMergePolicy) = with(policy) { AutoMergeResponse(version, enabled, reviewer, method.name, maxFiles, maxLines, protectedPaths) }
    }
}
