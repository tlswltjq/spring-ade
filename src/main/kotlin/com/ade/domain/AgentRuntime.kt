package com.ade.domain

// agent와 검증을 실행하는 환경. 저장소마다 하나다(ade.repositories).
data class AgentRuntime(
    val type: RuntimeType,
    // Docker image. 이름만 다를 수 있다. 밖으로 나가는 길과 받은 것을 남기는 곳은 type이 정한다.
    val image: String,
) {
    init {
        require(image.isNotBlank()) { "ade.repositories의 image가 비어 있습니다." }
    }
}

// 실행 환경의 종류. 저마다 image, 밖으로 나가는 길(network와 proxy), 받은 것을 남기는 volume이 다르다.
enum class RuntimeType(
    // 받은 것을 남기는 홈 폴더 안의 폴더. 앞은 volume의 이름 뒤에 붙인다. 홈 폴더의 나머지는 container와 함께 사라진다.
    val downloads: Map<String, String>,
    // agent에게 알려 줄 것.
    val guide: String,
) {
    JAVA(
        mapOf("caches" to ".gradle/caches", "wrapper" to ".gradle/wrapper"),
        "DB가 필요한 테스트도 여기서 돌릴 수 있다. Testcontainers가 띄우는 `mysql:8.4`만 된다. `docker` 명령과 다른 image는 쓸 수 없다.",
    ),
    NODE(
        mapOf("downloads" to DOWNLOADS),
        "Node와 npm이 있고, `packageManager`에 적힌 pnpm이나 yarn도 쓸 수 있다. 라이브러리는 npm registry에서만 받을 수 있다. git 주소의 것은 받을 수 없다. " +
            "`docker` 명령과 DB는 없다.",
    ),
    PYTHON(
        mapOf("downloads" to DOWNLOADS),
        "Python과 pip, uv가 있다. 라이브러리는 PyPI에서만 받을 수 있다. git 주소의 것은 받을 수 없다. " +
            "`docker` 명령과 DB는 없다.",
    ),
}

// docker/agent/Dockerfile의 native에서 만든 폴더. 도구마다의 cache를 이 안에 둔다.
private const val DOWNLOADS = ".downloads"
