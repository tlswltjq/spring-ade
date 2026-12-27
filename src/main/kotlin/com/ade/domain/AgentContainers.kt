package com.ade.domain

// agent를 실행하는 container의 준비와 정리. 구현은 storage에 둔다. container를 띄우는 것은 AgentRunner의 구현이 한다.
interface AgentContainers {
    // image와 network, 그 안의 proxy가 있는지 확인한다. 없거나 network가 밖으로 열려 있으면 IllegalStateException이다.
    fun verifyEnvironment()

    // 저장소가 적은 것을 설치하고 허용한 주소로만 나가는 길을 만든다. 이미 있으면 그대로 쓴다. 처음에는 몇 분 걸릴 수 있다.
    // 설치하지 못하면 TaskPreparationException이다. 기다리는 중에 취소를 받으면 만들지 않고 돌아온다.
    fun prepare(runtime: AgentRuntime, cancel: CancelSignal)

    // 설정에서 빠진 저장소를 위해 만들었던 것을 지운다.
    fun removeUnused()

    // 이 서버가 띄웠던 container를 모두 지우고 그 수를 돌려준다. 다른 서버의 것은 건드리지 않는다.
    fun removeAll(): Int
}

// container를 띄운 일. container의 이름과 label에 적어, 서버를 다시 켠 뒤에도 무엇을 하던 것인지 안다.
interface ContainerOwner {
    // container의 이름은 "ade-" 뒤에 이것을 붙인다.
    val containerId: String

    // 첫 label이 같은 container는 함께 돌지 않는다. 새로 띄울 때 남은 것을 지운다.
    val containerLabels: List<String>
}

// container를 띄우는 설정. ade.container에서 만든다(AdeConfiguration).
class ContainerSettings(
    // agent의 container만 연결하는 Docker network. 밖으로 나가는 길이 없어야 한다.
    val network: String,
    // 허용한 주소로만 이어 주는 proxy. container의 이름과 port다.
    val proxyHost: String,
    val proxyPort: Int,
    // 받은 Gradle과 의존성을 남겨 두는 volume의 이름. 뒤에 -caches, -wrapper, -downloads를 붙여 셋을 만든다. 둘째 container부터는 번호도 붙인다.
    // setup이나 allowed-hosts를 적은 저장소의 것은 이름에 그 값의 hash도 붙인다. network와 proxyHost도 그렇다.
    val gradleVolume: String,
    // 함께 띄우는 container의 수.
    val concurrency: Int,
    // docker run --memory의 값.
    val memory: String,
    // Maven Central 대신 쓸 주소. 없으면 바꾸지 않는다.
    val mavenCentralMirror: String?,
)
