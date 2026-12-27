package com.ade.domain

// 일을 맡길 수 있는 저장소. 설정 파일로 등록했으면 LocalProjectCatalog다. 서버를 켠 채로 바뀔 수 있으므로 돌려받은 것을 오래 들고 있지 않는다.
interface ProjectCatalog {
    // 등록한 저장소 모두. 지금은 일을 맡지 않는 것도 든다.
    fun findAll(): List<TargetRepository>

    // 지금 새 일을 맡는 저장소. 이슈의 댓글도 여기에 든 것만 읽는다.
    fun findReady(): List<TargetRepository>

    // 새 일을 맡길 저장소. 등록하지 않았거나 지금 맡지 않으면 RepositoryNotAllowedException이다.
    fun getReady(repository: RepositoryRef): TargetRepository

    // 이미 접수한 일이 따를 설정. 더 해서는 안 되는 저장소면 null이다.
    fun findFor(task: Task): TargetRepository?

    fun findFor(analysis: Analysis): TargetRepository?

    // 지우면 안 되는 실행 환경.
    fun findRuntimes(): Set<AgentRuntime>

    // 없으면 서버를 띄우지 않을 image.
    fun findRequiredImages(): Set<String>
}

// 이미 접수한 작업이 따를 설정. 더 해서는 안 되는 저장소면 RepositoryNotAllowedException이다.
fun ProjectCatalog.getFor(task: Task): TargetRepository = findFor(task) ?: throw RepositoryNotAllowedException()

// 설정(ade.repositories)에 적은 저장소. 서버를 켤 때 정해지고 바뀌지 않는다(AdeConfiguration).
class LocalProjectCatalog(
    repositories: List<TargetRepository>,
) : ProjectCatalog {
    private val all: List<TargetRepository> = repositories.toList()
    private val byName: Map<String, TargetRepository> = all.associateBy { it.name }

    init {
        require(byName.size == all.size) { "ade.repositories에 같은 저장소가 두 번 있습니다." }
    }

    override fun findAll(): List<TargetRepository> = all

    override fun findReady(): List<TargetRepository> = all

    override fun getReady(repository: RepositoryRef): TargetRepository = byName[repository.name] ?: throw RepositoryNotAllowedException()

    override fun findFor(task: Task): TargetRepository? = byName[task.repo]

    override fun findFor(analysis: Analysis): TargetRepository? = byName[analysis.repo]

    override fun findRuntimes(): Set<AgentRuntime> = all.map { it.runtime }.toSet()

    override fun findRequiredImages(): Set<String> = all.map { it.runtime.image }.toSet()
}
