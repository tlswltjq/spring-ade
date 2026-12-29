package com.ade.domain

// 서버에 들어 있는 실행 환경. 자주 쓰는 언어는 서버의 설정(ade.setup-profiles)에 적지 않아도 쓸 수 있다. 버전을 바꾸려면 설정에 같은 이름으로 적는다.
// 명령은 ADE에서 돌려 본 것만 둔다(DockerEnvironmentsTest, docs/guide.md의 "실행 환경").
object BuiltInSetups {
    // 고른 환경에 주소를 적으면 기본 목록은 쓰지 않는다. Java와 다른 언어를 함께 쓰는 저장소도 되게 docker/proxy/allowed-hosts.txt의 것을 함께 연다.
    val DEFAULT_HOSTS: Set<String> = setOf(
        "services.gradle.org", "downloads.gradle.org", "github.com", "release-assets.githubusercontent.com",
        "repo.maven.apache.org", "repo1.maven.org", "plugins.gradle.org", "plugins-artifacts.gradle.org",
    )

    fun on(image: String): Map<String, AgentRuntime> = mapOf(
        "node-24" to AgentRuntime(image, "mise use --global node@24", DEFAULT_HOSTS + setOf("registry.npmjs.org", "registry.yarnpkg.com")),
        "python-3.14" to AgentRuntime(image, "mise use --global python@3.14 uv", DEFAULT_HOSTS + setOf("pypi.org", "files.pythonhosted.org")),
        "go-1.25" to AgentRuntime(image, "mise use --global go@1.25", DEFAULT_HOSTS + setOf("proxy.golang.org", "sum.golang.org")),
        "java-17" to AgentRuntime(image, "mise use --global java@temurin-17"),
        "java-25" to AgentRuntime(image, "mise use --global java@temurin-25"),
        // Gradle은 JDK 21로 돌고 toolchain만 그 버전을 쓴다. Gradle 8은 Java 25에서 돌지 못한다. 폴더마다 Java의 버전이 달라도 된다.
        "gradle-java-17" to AgentRuntime(image, toolchain(17)),
        "gradle-java-25" to AgentRuntime(image, toolchain(25)),
        "maven-3.9" to AgentRuntime(image, "mise use --global maven@3.9.11"),
    )

    private fun toolchain(version: Int): String = "mise install java@temurin-$version\nmkdir -p /usr/lib/jvm\nln -s \"$(mise where java@temurin-$version)\" /usr/lib/jvm/$version"

    // 모두 설치하고 모든 주소를 연다. image는 같다.
    fun join(runtimes: List<AgentRuntime>): AgentRuntime = AgentRuntime(
        image = runtimes.first().image,
        setup = runtimes.mapNotNull { it.setup }.joinToString("\n"),
        allowedHosts = if (runtimes.all { it.allowedHosts == null }) null else runtimes.flatMap { it.allowedHosts ?: DEFAULT_HOSTS }.toSet(),
    )
}
