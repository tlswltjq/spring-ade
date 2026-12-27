package com.ade.api.ui

import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubSite
import com.ade.domain.InstallationStatus
import com.ade.domain.RepositoryCandidate
import com.ade.domain.RepositoryCandidates
import org.springframework.web.util.UriComponentsBuilder

// 저장소를 가져오는 화면에 보여 줄 것.
class ProjectImportPage(
    val installations: List<InstallationTab>,
    // 고른 설치. 볼 수 있는 설치가 없으면 없다.
    val installationId: Long?,
    // 고른 설치에서 저장소를 볼 수 없으면 그 이유.
    val problem: String?,
    val query: String,
    val repositories: List<RepositoryRow>,
    // 없으면 처음이거나 마지막 쪽이다.
    val previousHref: String?,
    val nextHref: String?,
) {
    companion object {
        // candidates는 저장소를 읽지 못했거나 읽을 설치가 없으면 없다.
        fun of(installations: List<GitHubInstallation>, chosen: GitHubInstallation?, query: String, candidates: RepositoryCandidates?, failure: String?, site: GitHubSite) = ProjectImportPage(
            installations = installations.map { InstallationTab(it.id, it.accountLogin, href(it.id, "", 1), it.id == chosen?.id) },
            installationId = chosen?.id,
            problem = failure ?: "이 계정에 설치한 App이 멈춰 있습니다. GitHub에서 다시 켠 뒤 엽니다.".takeIf { chosen != null && chosen.status != InstallationStatus.ACTIVE },
            query = query,
            repositories = candidates?.items.orEmpty().map { RepositoryRow.of(it, site) },
            previousHref = candidates?.takeIf { it.page > 1 }?.let { href(checkNotNull(chosen).id, query, it.page - 1) },
            nextHref = candidates?.takeIf { it.hasNext }?.let { href(checkNotNull(chosen).id, query, it.page + 1) },
        )

        // page는 1부터 센다.
        private fun href(installationId: Long, query: String, page: Int): String = UriComponentsBuilder.fromPath("/ui/projects/import").queryParam("installation", installationId).apply {
            if (query.isNotEmpty()) queryParam("q", "{query}")
            if (page > 1) queryParam("page", page)
        }.encode().buildAndExpand(mapOf("query" to query)).toUriString()
    }
}

class InstallationTab(
    val id: Long,
    val login: String,
    val href: String,
    val selected: Boolean,
)

class RepositoryRow(
    val id: Long,
    val name: String,
    // 공개나 비공개.
    val visibility: String,
    val defaultBranch: String,
    // 이미 등록했으면 그 프로젝트의 주소.
    val projectHref: String?,
    // 가져올 수 없으면 그 이유.
    val blocked: String?,
    // 그 이유가 권한이면 GitHub에서 고칠 곳.
    val settingsHref: String?,
) {
    val importable: Boolean get() = projectHref == null && blocked == null

    companion object {
        fun of(candidate: RepositoryCandidate, site: GitHubSite): RepositoryRow = with(candidate) {
            val blocked: String? = when {
                projectId != null -> null
                isTaken -> "다른 곳에서 이미 등록했습니다."
                !isAdmin -> "저장소의 관리자만 가져올 수 있습니다."
                else -> null
            }
            RepositoryRow(
                repository.id, repository.name, repository.visibility, repository.defaultBranch, projectId?.let { "/ui/projects/${it.value}" }, blocked,
                settingsHref = site.repositorySettings(repository.name).takeIf { projectId == null && !isTaken && !isAdmin },
            )
        }
    }
}
