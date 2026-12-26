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

    // 저장소들이 쓰는 실행 환경.
    val runtimes: Set<AgentRuntime> = repositories.map { it.runtime }.toSet()

    fun find(name: String): TargetRepository? = byName[name]

    fun get(name: String): TargetRepository = byName[name] ?: throw RepositoryNotAllowedException()
}

// 작업을 맡길 수 있는 저장소 하나.
class TargetRepository(
    // GitHub의 "owner/name".
    val name: String,
    // 작업 branch를 따고 PR을 보낼 기준 branch.
    val baseBranch: String,
    // agent와 검증을 실행하는 환경.
    val runtime: AgentRuntime,
    // agent가 끝나면 서버가 실행하는 검증.
    val checks: List<Check>,
) {
    init {
        require(name.isNotBlank()) { "ade.repositories의 name이 비어 있습니다." }
        require(baseBranch.isNotBlank()) { "ade.repositories의 base-branch가 비어 있습니다." }
    }

    // changedFiles에 맞는 검증. 설정에 적은 순서다. 영향받은 폴더에 기대는 검증도 이어서 찾는다. 예: library → 서비스 → e2e
    fun checkRunsFor(changedFiles: List<String>): List<CheckRun> {
        if (changedFiles.isEmpty()) return emptyList()
        var affected: Set<String> = emptySet()
        // 폴더가 늘기만 하므로, 서로 기대게 적었어도 끝난다.
        while (true) {
            val next: Set<String> = checks.filter { it.isDependencyChanged(changedFiles, affected) }.flatMap { it.paths }.toSet()
            if (next == affected) return checks.flatMap { it.runsFor(changedFiles, affected) }
            affected = next
        }
    }
}
