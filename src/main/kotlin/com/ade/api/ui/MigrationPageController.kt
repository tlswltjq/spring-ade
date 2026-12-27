package com.ade.api.ui

import com.ade.ConditionalOnAppMode
import com.ade.application.ApplyMigration
import com.ade.application.GetProjectBoard
import com.ade.application.PreviewMigration
import com.ade.domain.MappingPreview
import com.ade.domain.MigrationMapping
import com.ade.domain.OldRecords
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes

// 설정 파일로 쓰던 때의 기록을 프로젝트로 옮기는 화면. 저장소 이름 하나씩 옮긴다.
@Controller
@ConditionalOnAppMode
class MigrationPageController(
    private val previewMigration: PreviewMigration,
    private val applyMigration: ApplyMigration,
    private val getProjectBoard: GetProjectBoard,
) {
    // name과 project를 고르면 옮겼을 때 어떻게 되는지 미리 보여 준다. 아무것도 바꾸지 않는다.
    @GetMapping("/ui/migration")
    fun show(
        viewer: Viewer, @RequestParam(required = false) name: String?, @RequestParam(required = false) project: String?,
        @RequestParam(required = false) error: String?, model: Model,
    ): String {
        val old: List<OldRecords> = previewMigration.execute(viewer, emptyList()).unmapped
        val chosen: MappingPreview? = if (project == null || old.none { it.name == name }) null else previewMigration.execute(viewer, listOf(MigrationMapping(name!!, ProjectId(project)))).mappings.single()
        model.addAttribute("page", MigrationPage.of(old, getProjectBoard.execute(viewer).map { it.project }, chosen))
        model.addAttribute("error", ProjectRejection.find(error))
        return "ui/migration"
    }

    @PostMapping("/ui/migration")
    fun apply(viewer: Viewer, @RequestParam name: String, @RequestParam project: String, redirect: RedirectAttributes): String {
        try {
            applyMigration.execute(viewer, listOf(MigrationMapping(name, ProjectId(project))))
        } catch (e: RuntimeException) {
            redirect.addAttribute("error", ProjectRejection.codeOf(e).code)
        }
        return "redirect:/ui/migration"
    }
}
