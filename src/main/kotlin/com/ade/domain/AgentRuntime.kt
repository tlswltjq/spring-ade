package com.ade.domain

// agent와 검증을 실행하는 환경. 저장소마다 하나다(ade.repositories). setup과 allowedHosts가 없으면 docker/compose.yml에 있는 것만 쓴다.
data class AgentRuntime(
    // 바탕이 되는 Docker image.
    val image: String,
    // image에 더 설치하는 명령. 작업보다 먼저 한 번 실행하고, 그 결과를 다음부터 다시 쓴다.
    val setup: String? = null,
    // 모델 API 말고 연결할 수 있는 주소. 없으면 docker/proxy/allowed-hosts.txt의 것이다.
    val allowedHosts: Set<String>? = null,
) {
    init {
        require(image.isNotBlank()) { "ade.repositories의 image가 비어 있습니다." }
        require(setup == null || setup.isNotBlank()) { "ade.repositories의 setup이 비어 있습니다." }
        // proxy의 설정 파일에 그대로 들어간다. port는 443만 연다.
        val wrong: List<String> = allowedHosts.orEmpty().filterNot(HOST::matches)
        require(wrong.isEmpty()) { "ade.repositories의 allowed-hosts에는 registry.npmjs.org처럼 주소의 이름만 적습니다: ${wrong.joinToString()}" }
    }

    // 받은 라이브러리를 다른 저장소와 함께 쓰지 않는다. 쓰는 언어와 버전이 다르다.
    val isShared: Boolean get() = setup == null && allowedHosts == null

    companion object {
        private val HOST = Regex("""[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+""")
    }
}
