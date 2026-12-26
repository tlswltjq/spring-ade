package com.ade.domain

// agent를 실행하는 container의 준비와 정리. 구현은 storage에 둔다. container를 띄우는 것은 AgentRunner의 구현이 한다.
interface AgentContainers {
    // 저장소가 쓰는 실행 환경마다 image와 network, 그 안의 proxy가 있는지 확인한다. 없거나 network가 밖으로 열려 있으면 IllegalStateException이다.
    fun verifyEnvironment()

    // 이 서버가 띄웠던 container를 모두 지우고 그 수를 돌려준다. 다른 서버의 것은 건드리지 않는다.
    fun removeAll(): Int
}

// container를 띄우는 설정. ade.container에서 만든다(AdeConfiguration).
class ContainerSettings(
    // 실행 환경마다 하나다.
    val places: Map<RuntimeType, ContainerPlace>,
    val proxyPort: Int,
    // 함께 띄우는 container의 수.
    val concurrency: Int,
    // docker run --memory의 값.
    val memory: String,
    // Maven Central 대신 쓸 주소. 없으면 바꾸지 않는다.
    val mavenCentralMirror: String?,
)

// 실행 환경 하나의 container를 두는 곳.
class ContainerPlace(
    // 그 실행 환경의 container만 연결하는 Docker network. 밖으로 나가는 길이 없어야 한다.
    val network: String,
    // 그 실행 환경에 허용한 주소로만 이어 주는 proxy. container의 이름이다.
    val proxyHost: String,
    // 받은 것을 남겨 두는 volume의 이름. 뒤에 RuntimeType.downloads의 이름을 붙인다. 둘째 container부터는 번호도 붙인다.
    val volume: String,
)
