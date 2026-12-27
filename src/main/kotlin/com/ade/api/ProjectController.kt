package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.ActivateProject
import com.ade.application.ArchiveProject
import com.ade.application.CancelVerification
import com.ade.application.GetProjectSetup
import com.ade.application.GetVerification
import com.ade.application.PauseProject
import com.ade.application.RecheckProject
import com.ade.application.RegisterProject
import com.ade.application.RestoreProject
import com.ade.application.ResumeProject
import com.ade.application.SaveProjectSettings
import com.ade.application.StartVerification
import com.ade.application.SuggestProjectSettings
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRegistration
import com.ade.domain.ProjectVerification
import com.ade.domain.RevisionId
import com.ade.domain.UserToken
import com.ade.domain.VerificationId
import com.ade.domain.Viewer
import java.net.URI
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

// 저장소를 프로젝트로 등록하고, 설정을 확인하고, 일을 맡기거나 멈춘다. 화면과 같은 기능을 부른다.
// 바꾸는 요청에는 화면을 연 때의 version(expectedVersion)을 적는다. 그사이 바뀌었으면 409다. 상태를 바꾼 뒤에는 바뀐 프로젝트를 돌려준다.
@RestController
@ConditionalOnAppMode
@RequestMapping("/api/v1/projects")
class ProjectController(
    private val registerProject: RegisterProject,
    private val getProjectSetup: GetProjectSetup,
    private val suggestProjectSettings: SuggestProjectSettings,
    private val saveProjectSettings: SaveProjectSettings,
    private val startVerification: StartVerification,
    private val getVerification: GetVerification,
    private val cancelVerification: CancelVerification,
    private val activateProject: ActivateProject,
    private val pauseProject: PauseProject,
    private val resumeProject: ResumeProject,
    private val archiveProject: ArchiveProject,
    private val restoreProject: RestoreProject,
    private val recheckProject: RecheckProject,
) {
    // 새로 등록했으면 201, 이미 등록한 저장소면 그 프로젝트와 200이다. 보관한 것이면 되살린다.
    @PostMapping
    fun register(viewer: Viewer, token: UserToken, @RequestBody request: RegisterRequest): ResponseEntity<ProjectResponse> {
        val registration: ProjectRegistration = registerProject.execute(viewer, token, required(request.installationId), required(request.githubRepoId))
        val body: ProjectResponse = read(viewer, registration.project.id.value)
        if (!registration.created) return ResponseEntity.ok(body)
        return ResponseEntity.created(URI("/api/v1/projects/${body.id}")).body(body)
    }

    @GetMapping("/{id}")
    fun get(viewer: Viewer, @PathVariable id: String): ProjectResponse = read(viewer, id)

    // 저장소의 파일을 읽어 만든 설정의 제안. 저장하지 않는다. branch가 없으면 저장한 설정의 기준 branch, 그것도 없으면 기본 branch를 읽는다.
    @GetMapping("/{id}/suggestion")
    fun suggest(viewer: Viewer, @PathVariable id: String, @RequestParam(required = false) branch: String?): SuggestionResponse =
        SuggestionResponse.from(suggestProjectSettings.execute(viewer, ProjectId(id), branch))

    // 새 설정을 저장한다. 확인하고 활성화하기 전까지는 전의 설정을 쓴다.
    @PostMapping("/{id}/revisions")
    fun saveSettings(viewer: Viewer, @PathVariable id: String, @RequestBody request: SettingsRequest): ResponseEntity<RevisionResponse> {
        val expectedVersion: Int = required(request.expectedVersion)
        return ResponseEntity.status(HttpStatus.CREATED).body(RevisionResponse.from(saveProjectSettings.execute(viewer, ProjectId(id), request.toSettings(), expectedVersion)))
    }

    // 저장소의 검증 명령을 container에서 실행해 본다. 접수만 하고 202다. 결과는 아래의 GET으로 본다.
    @PostMapping("/{id}/verifications")
    fun verify(viewer: Viewer, @PathVariable id: String, @RequestBody request: VerificationRequest): ResponseEntity<VerificationResponse> {
        val verification: ProjectVerification = startVerification.execute(viewer, ProjectId(id), RevisionId(required(request.revisionId)), request.activate == true)
        val body: VerificationResponse = VerificationResponse.from(verification)
        return ResponseEntity.accepted().location(URI("/api/v1/projects/$id/verifications/${body.verificationId}")).body(body)
    }

    @GetMapping("/{id}/verifications/{verificationId}")
    fun getVerification(viewer: Viewer, @PathVariable id: String, @PathVariable verificationId: String): VerificationResponse =
        VerificationResponse.from(getVerification.execute(viewer, ProjectId(id), VerificationId(verificationId)))

    // 이미 끝났으면 그대로 200이다.
    @PostMapping("/{id}/verifications/{verificationId}/cancel")
    fun cancelVerification(viewer: Viewer, @PathVariable id: String, @PathVariable verificationId: String): VerificationResponse {
        cancelVerification.execute(viewer, ProjectId(id), VerificationId(verificationId))
        return getVerification(viewer, id, verificationId)
    }

    @PostMapping("/{id}/activate")
    fun activate(viewer: Viewer, @PathVariable id: String, @RequestBody request: ActivateRequest): ProjectResponse {
        activateProject.execute(viewer, ProjectId(id), RevisionId(required(request.revisionId)), required(request.expectedVersion))
        return read(viewer, id)
    }

    @PostMapping("/{id}/pause")
    fun pause(viewer: Viewer, @PathVariable id: String, @RequestBody request: VersionRequest): ProjectResponse {
        pauseProject.execute(viewer, ProjectId(id), required(request.expectedVersion))
        return read(viewer, id)
    }

    @PostMapping("/{id}/resume")
    fun resume(viewer: Viewer, @PathVariable id: String, @RequestBody request: VersionRequest): ProjectResponse {
        resumeProject.execute(viewer, ProjectId(id), required(request.expectedVersion))
        return read(viewer, id)
    }

    // 진행 중인 작업이나 분석, 끝나지 않은 Goal이 있으면 409다.
    @PostMapping("/{id}/archive")
    fun archive(viewer: Viewer, @PathVariable id: String, @RequestBody request: VersionRequest): ProjectResponse {
        archiveProject.execute(viewer, ProjectId(id), required(request.expectedVersion))
        return read(viewer, id)
    }

    @PostMapping("/{id}/restore")
    fun restore(viewer: Viewer, @PathVariable id: String): ProjectResponse {
        restoreProject.execute(viewer, ProjectId(id))
        return read(viewer, id)
    }

    // 저장소를 볼 수 있는지 GitHub에 다시 묻는다. 여전히 볼 수 없으면 state가 BLOCKED인 채로 200이다.
    @PostMapping("/{id}/recheck")
    fun recheck(viewer: Viewer, @PathVariable id: String): ProjectResponse {
        recheckProject.execute(viewer, ProjectId(id))
        return read(viewer, id)
    }

    private fun read(viewer: Viewer, id: String): ProjectResponse = ProjectResponse.from(getProjectSetup.execute(viewer, ProjectId(id)))

    private fun <T : Any> required(value: T?): T = value ?: throw InvalidProjectRequestException()
}
