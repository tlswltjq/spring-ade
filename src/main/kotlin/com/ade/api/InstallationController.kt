package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.GetInstallations
import com.ade.application.GetRepositoryCandidates
import com.ade.domain.GitHubInstallation
import com.ade.domain.RepositoryCandidate
import com.ade.domain.RepositoryCandidates
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

// 로그인한 사람이 볼 수 있는 GitHub App의 설치와, 거기서 등록할 수 있는 저장소.
@RestController
@ConditionalOnAppMode
class InstallationController(
    private val getInstallations: GetInstallations,
    private val getRepositoryCandidates: GetRepositoryCandidates,
) {
    @GetMapping("/api/v1/installations")
    fun getAll(viewer: Viewer, token: UserToken): List<InstallationResponse> = getInstallations.execute(viewer, token).map { InstallationResponse.from(it) }

    // query는 이름의 일부, page는 1부터다.
    @GetMapping("/api/v1/installations/{id}/repositories")
    fun getRepositories(
        viewer: Viewer,
        token: UserToken,
        @PathVariable id: Long,
        @RequestParam(required = false) query: String?,
        @RequestParam(defaultValue = "1") page: Int,
    ): RepositoryPageResponse = RepositoryPageResponse.from(getRepositoryCandidates.execute(viewer, token, id, query, page))
}

class InstallationResponse(
    val id: Long,
    val account: String,
    // ACTIVE, SUSPENDED, REMOVED
    val status: String,
) {
    companion object {
        fun from(installation: GitHubInstallation) = InstallationResponse(installation.id, installation.accountLogin, installation.status.name)
    }
}

class RepositoryPageResponse(
    val items: List<RepositoryResponse>,
    val page: Int,
    // 마지막 쪽이면 null이다.
    val nextPage: Int?,
) {
    companion object {
        fun from(found: RepositoryCandidates) = RepositoryPageResponse(found.items.map { RepositoryResponse.from(it) }, found.page, if (found.hasNext) found.page + 1 else null)
    }
}

class RepositoryResponse(
    val githubRepoId: Long,
    val name: String,
    val defaultBranch: String,
    val isPrivate: Boolean,
    // 로그인한 사람이 관리자인지. 관리자만 등록할 수 있다.
    val isAdmin: Boolean,
    // 이미 등록했으면 그 프로젝트다.
    val projectId: String?,
    // 등록한 저장소다. projectId가 null이면 다른 곳에서 등록했다.
    val isRegistered: Boolean,
) {
    companion object {
        fun from(candidate: RepositoryCandidate) = with(candidate.repository) {
            RepositoryResponse(id, name, defaultBranch, isPrivate, candidate.isAdmin, candidate.projectId?.value, candidate.isTaken)
        }
    }
}
