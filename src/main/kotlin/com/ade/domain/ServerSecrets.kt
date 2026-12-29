package com.ade.domain

// 화면에 보여 줄 글에서 비밀 값을 가린다. 이 서버가 아는 값(agent에 넘기지 않는 것까지)과, 비밀 값에 흔히 쓰는 모양이다.
// 실수로 섞이는 것을 막는다. 저장소에 있던 값을 다른 모양으로 적었거나 여러 조각으로 나눠 적었으면 찾지 못한다.
class ServerSecrets(
    private val credentials: ResourceCredentials,
    others: Collection<String>,
) {
    private val traces: List<String> = ResourceCredentials.findTraces(others)

    fun mask(text: String): String = traces.fold(credentials.mask(text)) { masked, trace -> masked.replace(trace, "***") }
        .replace(GITHUB_TOKEN, "***")
        .replace(SERVICE_KEYS, "***")
        .replace(SHAPES) { "${it.groupValues.drop(1).joinToString("")}***" }

    companion object {
        // GitHub App의 token은 한 시간마다 바뀌어 값으로 견줄 수 없다. 모양으로 찾는다.
        private val GITHUB_TOKEN = Regex("(gh[opsur]_|github_pat_)[A-Za-z0-9_.-]{20,}")

        // 앞부분만 보고 비밀 값인 것을 알 수 있는 다른 서비스의 key. 차례로 Anthropic과 OpenAI, AWS, Slack, Google, GitLab이다.
        private val SERVICE_KEYS = Regex("""(?<![A-Za-z0-9])(?:sk-[A-Za-z0-9_-]{20,}|(?:AKIA|ASIA)[0-9A-Z]{16}|xox[abeoprs]-[A-Za-z0-9-]{10,}|AIza[A-Za-z0-9_-]{35}|glpat-[A-Za-z0-9_-]{20,})""")

        // 앞의 이름은 남기고 값만 가린다. 이름은 길이를 막아, 긴 글에서도 빨리 끝난다.
        // 차례로 Authorization header, 이름이 비밀 값인 변수(DB_PASSWORD=...), 설정 파일의 비밀 값(password: ...), 주소에 적은 비밀번호(mysql://user:...@host), JWT, PEM이다. 변수로 넘긴 것(=$TOKEN)은 값이 아니다.
        // 설정 파일의 모양은 보통 문장과 닮아("token: 만료됨") 숫자가 든 8자 이상의 값만 가린다. PEM은 여러 줄일 수 있다.
        private val SHAPES = Regex(
            """(authorization: *+(?:(?:bearer|basic|token) ++)?+)(?![$*])[^\s"']+""" +
                """|((?<![A-Za-z0-9_])[A-Za-z0-9_]{0,60}(?:TOKEN|SECRET|PASSWORD|PASSWD|API_KEY|ACCESS_KEY|PRIVATE_KEY)=["']?)(?![$*])[^\s"']+""" +
                """|((?<![A-Za-z0-9])(?:password|passwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key)["']?\s{0,5}:\s{0,5}["']?)(?=[^\s"']{0,200}\d)[A-Za-z0-9+/_.~!@#%^&=-]{8,}""" +
                """|(://[^\s/:@]{0,100}:)(?![$*])[^\s/@]+(?=@)""" +
                """|()\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]*""" +
                """|(-----BEGIN [A-Z ]{0,30}PRIVATE KEY-----)(?s:.*?)(?:-----END [A-Z ]{0,30}PRIVATE KEY-----|\z)""",
            RegexOption.IGNORE_CASE,
        )
    }
}
