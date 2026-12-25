package com.ade.domain

// 작업을 맡길 수 있는 저장소의 목록. 설정에서 만든다(AdeConfiguration).
class TargetRepositories(
    repositories: List<TargetRepository>,
) {
    private val byName: Map<String, TargetRepository> = repositories.associateBy { it.name }

    init {
        require(byName.size == repositories.size) { "ade.repositories에 같은 저장소가 두 번 있습니다." }
    }

    val all: List<TargetRepository> = repositories.toList()

    // 모든 저장소의 image.
    val images: Set<String> = repositories.map { it.image }.toSet()

    fun find(name: String): TargetRepository? = byName[name]

    fun get(name: String): TargetRepository = byName[name] ?: throw RepositoryNotAllowedException()
}

// 작업을 맡길 수 있는 저장소 하나.
class TargetRepository(
    // GitHub의 "owner/name".
    val name: String,
    // 작업 branch를 따고 PR을 보낼 기준 branch.
    val baseBranch: String,
    // agent와 검증을 실행하는 Docker image.
    val image: String,
    // agent가 끝나면 서버가 실행하는 검증.
    val checks: List<Check>,
) {
    init {
        require(name.isNotBlank()) { "ade.repositories의 name이 비어 있습니다." }
        require(baseBranch.isNotBlank()) { "ade.repositories의 base-branch가 비어 있습니다." }
        require(image.isNotBlank()) { "ade.repositories의 image가 비어 있습니다." }
    }
}
