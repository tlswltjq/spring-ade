package com.ade.domain

// 프로젝트의 id. "prj_" + 16진수 32자.
@JvmInline
value class ProjectId(val value: String)

// 저장소 하나를 가리킨다. GitHub를 부르거나 clone을 쓰는 곳에는 이름 대신 이것을 넘긴다. 이름은 GitHub에서 바뀔 수 있다.
data class RepositoryRef(
    // GitHub의 "owner/name". projectId가 있으면 적어 둔 때의 이름이다. 지금의 이름은 GitHubCredentialProvider가 안다.
    val name: String,
    // 설정 파일(ade.repositories)로 등록한 저장소에는 없다. 그때는 이름이 저장소를 가린다.
    val projectId: ProjectId? = null,
) {
    // 같은 저장소인지 가리는 값. 프로젝트가 있으면 이름이 바뀌어도 같다. table의 repo_key와 같아야 한다.
    val key: String get() = projectId?.value ?: name
}
