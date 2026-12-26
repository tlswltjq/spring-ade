package com.ade.preflight

import com.ade.domain.RuntimeType

// 실행 환경마다 다르게 확인하는 것과, 준비하는 방법.
enum class RuntimeProbe(
    val type: RuntimeType,
    // 그 언어의 명령. image에 있어야 한다.
    val tool: String,
    // docker/compose.yml의 이름.
    val imageService: String,
    val proxyService: String,
    // docker/proxy의 파일.
    val allowedHosts: String,
    // proxy가 허용하는 주소와, 거기에 연결한 뒤 TLS에서만 대는 다른 이름. 둘이 같은 CDN에 있어, proxy가 TLS의 이름을 보지 않으면 뒤의 사이트가 답한다.
    val behind: String,
    val disguised: String,
) {
    JAVA(RuntimeType.JAVA, "java", "agent", "proxy", "allowed-hosts.txt", behind = "services.gradle.org", disguised = "https://www.cloudflare.com"),
    NODE(RuntimeType.NODE, "node", "agent-node", "proxy-node", "allowed-hosts-node.txt", behind = "registry.npmjs.org", disguised = "https://www.cloudflare.com"),
    PYTHON(RuntimeType.PYTHON, "python", "agent-python", "proxy-python", "allowed-hosts-python.txt", behind = "pypi.org", disguised = "https://www.python.org"),
    ;

    companion object {
        fun of(type: RuntimeType): RuntimeProbe = entries.single { it.type == type }

        // 그 실행 환경들의 image와 proxy를 만들고 띄우는 명령.
        fun prepare(types: Collection<RuntimeType>): String {
            val probes: List<RuntimeProbe> = types.map(::of).distinct().sorted()
            val profiles: List<String> = probes.filter { it != JAVA }.map { it.name.lowercase() }
            return listOfNotNull(
                "docker/.env에 COMPOSE_PROFILES=${profiles.joinToString(",")}라고 적습니다.".takeIf { profiles.isNotEmpty() },
                "docker compose -f docker/compose.yml build ${probes.joinToString(" ") { it.imageService }} proxy",
                "docker compose -f docker/compose.yml up -d --wait",
                "따로 만든 image를 쓰면 그 image도 다시 만듭니다.",
            ).joinToString("\n")
        }
    }
}
