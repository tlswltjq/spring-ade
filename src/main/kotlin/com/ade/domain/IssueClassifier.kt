package com.ade.domain

// 이슈를 분류하는 모델을 한 번 호출한다. 구현은 storage에 둔다.
// 도구를 하나도 주지 않고, 저장소도 연결하지 않는다. 공개 저장소에는 누구나 이슈를 쓸 수 있어, 이슈에 숨은 지시를 따르더라도 할 수 있는 일이 없게 한다.
// 서버가 멈추는 중이면 AgentInterruptedException이나 InterruptedException, container를 띄우지 못했으면 AgentNotStartedException이다.
interface IssueClassifier {
    fun classify(job: TriageJob): AgentResult
}

class TriageJob(
    val id: TriageId,
    val assignment: AgentAssignment,
    // Claude Code가 있는 Docker image.
    val image: String,
    val prompt: String,
) : ContainerOwner {
    override val containerId: String get() = id.value
    override val containerLabels: List<String> get() = listOf("ade.triage=${id.value}")
}
