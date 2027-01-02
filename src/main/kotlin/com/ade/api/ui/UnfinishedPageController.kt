package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.application.DeleteUnfinished
import com.ade.application.GetKeepUnfinished
import com.ade.application.GetUnfinished
import com.ade.application.HandOverUnfinished
import com.ade.application.SetKeepUnfinished
import com.ade.domain.AttemptId
import com.ade.domain.ProjectId
import com.ade.domain.TaskId
import com.ade.domain.UnfinishedChange
import com.ade.domain.UnfinishedStatus
import com.ade.domain.UnfinishedUnavailableException
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import java.time.Clock
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes

// 보관한 미완성 변경분의 화면과 프로젝트의 보관 설정.
@Controller
@ConditionalOnAppMode
class UnfinishedPageController(
    private val getUnfinished: GetUnfinished,
    private val handOverUnfinished: HandOverUnfinished,
    private val deleteUnfinished: DeleteUnfinished,
    private val getKeepUnfinished: GetKeepUnfinished,
    private val setKeepUnfinished: SetKeepUnfinished,
    private val clock: Clock,
) {
    class Row(val attemptId: String, val state: String, val baseCommit: String?, val isStored: Boolean)

    @GetMapping("/ui/tasks/{id}/unfinished")
    fun show(viewer: Viewer, @PathVariable id: String, model: Model): String {
        val now: Instant = Instant.now(clock)
        model.addAttribute("taskId", id)
        model.addAttribute("rows", getUnfinished.execute(viewer, TaskId(id)).map { rowOf(it, now) })
        return "ui/unfinished"
    }

    // 내려받는 것도 기록을 남기므로 POST다. 거절하면 이유를 화면에 보여 준다.
    @PostMapping("/ui/tasks/{id}/unfinished/{attemptId}/download")
    fun download(viewer: Viewer, token: UserToken, @PathVariable id: String, @PathVariable attemptId: String, redirect: RedirectAttributes): Any = try {
        val patch: ByteArray = handOverUnfinished.execute(viewer, token, TaskId(id), AttemptId(attemptId))
        ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("unfinished.patch").build().toString())
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .body(patch)
    } catch (e: UnfinishedUnavailableException) {
        redirect.addFlashAttribute("error", e.reason)
        "redirect:/ui/tasks/{id}/unfinished"
    }

    @PostMapping("/ui/tasks/{id}/unfinished/{attemptId}/delete")
    fun delete(viewer: Viewer, token: UserToken, @PathVariable id: String, @PathVariable attemptId: String, redirect: RedirectAttributes): String {
        try {
            deleteUnfinished.execute(viewer, token, TaskId(id), AttemptId(attemptId))
        } catch (e: UnfinishedUnavailableException) {
            redirect.addFlashAttribute("error", e.reason)
        }
        return "redirect:/ui/tasks/{id}/unfinished"
    }

    @GetMapping("/ui/projects/{id}/unfinished")
    fun setting(viewer: Viewer, @PathVariable id: String, model: Model): String {
        model.addAttribute("projectId", id)
        model.addAttribute("kept", getKeepUnfinished.execute(viewer, ProjectId(id)))
        return "ui/unfinished-setting"
    }

    @PostMapping("/ui/projects/{id}/unfinished")
    fun change(viewer: Viewer, token: UserToken, @PathVariable id: String, @RequestParam kept: Boolean, redirect: RedirectAttributes): String {
        try {
            setKeepUnfinished.execute(viewer, token, ProjectId(id), kept)
        } catch (e: UnfinishedUnavailableException) {
            redirect.addFlashAttribute("error", e.reason)
        }
        return "redirect:/ui/projects/{id}/unfinished"
    }

    private fun rowOf(change: UnfinishedChange, now: Instant): Row {
        val status: UnfinishedStatus = change.statusAt(now)
        val state: String = when (status) {
            UnfinishedStatus.STORED -> "보관 중 (만료: ${change.expiresAt})"
            UnfinishedStatus.NO_CHANGES -> "변경 없음"
            UnfinishedStatus.REJECTED -> "보관 불가: ${change.reason}"
            UnfinishedStatus.FAILED -> "보관 실패: ${change.reason}"
            UnfinishedStatus.EXPIRED -> "만료"
            UnfinishedStatus.DELETED -> "삭제됨"
        }
        return Row(change.attemptId.value, state, change.baseCommit, status == UnfinishedStatus.STORED)
    }
}
