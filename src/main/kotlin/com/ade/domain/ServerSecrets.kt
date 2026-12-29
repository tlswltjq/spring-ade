package com.ade.domain

// 화면에 보여 줄 글에서 비밀 값을 가린다. 이 서버가 아는 값(agent에 넘기지 않는 것까지)과, 비밀 값에 흔히 쓰는 모양이다.
// 실수로 섞이는 것을 막는다. 저장소에 있던 값을 다른 모양으로 적었거나 여러 조각으로 나눠 적었으면 찾지 못한다.
class ServerSecrets(
    private val credentials: ResourceCredentials,
    others: Collection<String>,
) {
    private val traces: List<String> = ResourceCredentials.findTraces(others)

    fun mask(text: String): String = SHAPES.fold(traces.fold(credentials.mask(text)) { masked, trace -> masked.replace(trace, "***") }) { masked, shape ->
        // 앞의 이름은 남기고 값만 가린다.
        masked.replace(shape) { "${it.groupValues.getOrElse(1) { "" }}***" }
    }

    companion object {
        // 비밀 값에 흔히 붙이는 이름. 앞에 다른 말이 붙어도 된다(DB_PASSWORD, dbPassword, spring.datasource.password). 길이를 막아, 긴 글에서도 빨리 끝난다.
        private const val NAME = """(?<![A-Za-z0-9_.-])[A-Za-z0-9_.-]{0,60}(?:token|secret|password|passwd|pwd|passphrase|(?:api|access|account|private|secret|signing|encryption)[_-]?key|비밀번호|암호)"""

        // 이름과 값 사이에 올 수 있는 장식. 따옴표, Markdown의 굵은 글씨와 code, JSON 안의 JSON(\")이다.
        private const val QUOTES = """["'`*\\]{0,4}"""

        // 값이 아니라 code나 설명인 것. 비교(==), 변수(${'$'}TOKEN), 이미 가린 것, 자리만 적은 것(<token>), 폴더(PWD=/home/ade)다.
        private const val NOT_VALUE = """(?![=${'$'}*<{(]|(?:null|nil|none|undefined|true|false)\b|/(?:home|users|var|etc|opt|tmp|usr|mnt|root)\b)"""

        private const val PRIVATE_KEY = """PRIVATE KEY(?: BLOCK)?-----"""

        // PEM의 안에 오는 글자. -는 따로 본다. 다음 PEM의 시작에서 멈춰, 시작만 많은 글에서도 빨리 끝난다.
        private const val ASCII = """[\x00-\x7F&&[^-]]"""

        // 차례로 바꾼다. 첫 group은 남길 글이다.
        private val SHAPES: List<Regex> = listOf(
            // GitHub App의 token은 한 시간마다 바뀌어 값으로 견줄 수 없다. Markdown에서는 _ 앞에 \를 적기도 한다.
            """()(?:gh[opsur]\\?_|github\\?_pat\\?_)[A-Za-z0-9_.\\-]{20,}""",
            // 앞부분만 보고 알 수 있는 다른 서비스의 key. 차례로 Anthropic과 OpenAI, Stripe, AWS, Slack, Google, GitLab, npm, Hugging Face, SendGrid다.
            """()(?<![A-Za-z0-9])(?:sk-(?=[A-Za-z_-]{0,40}\d)[A-Za-z0-9_-]{20,}|(?:[sr]k_(?:live|test)|whsec)_[A-Za-z0-9+/=]{16,}|(?-i:(?:AKIA|ASIA)[0-9A-Z]{16})|xox[abeoprs]-[A-Za-z0-9-]{10,}|xapp-[A-Za-z0-9-]{20,}|AIza[A-Za-z0-9_-]{35}|GOCSPX-[A-Za-z0-9_-]{20,}|glpat-[A-Za-z0-9_-]{20,}|npm_[A-Za-z0-9]{30,}|hf_[A-Za-z0-9]{30,}|SG\.[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{16,})""",
            // 주소만 알면 글을 쓸 수 있는 webhook.
            """(hooks\.slack\.com/(?:services|workflows|triggers)/|discord(?:app)?\.com/api/webhooks/)[A-Za-z0-9/_-]{8,}""",
            """(authorization$QUOTES\s{0,3}[:=,]\s{0,3}$QUOTES(?:(?:bearer|basic|token)\s{1,3})?+)(?![${'$'}*<{]|(?:bearer|basic|token)\b)(?=[!-~])[^\s"'`\\]+""",
            """(\bbearer\s{1,3})(?=[A-Za-z0-9._~+/=-]{0,200}\d)[A-Za-z0-9._~+/=-]{16,}""",
            // 변수나 주소에 붙여 적은 것(DB_PASSWORD=...).
            """($NAME=["'`]?)$NOT_VALUE(?=[!-~])[^\s"'`]+""",
            // 설정 파일이나 code에서 따옴표로 묶은 것(password = "...", "clientSecret": "...", val token: String = "...").
            """($NAME$QUOTES(?:\s{0,3}:\s{0,3}[A-Za-z]{1,20}\??)?\s{0,5}(?::=|[=!]=|[:=])\s{0,5}\\?["'`])$NOT_VALUE(?=[^\s"'`\\]{0,200}\d|[^\s"'`\\]{8})[!-~&&[^\s"'`\\]]{6,}""",
            // 묶지 않은 것(password: ...). 보통 문장과 닮아("token: 만료됨") 숫자가 든 것만 가린다. 날짜와 파일의 줄(src/A.kt:3)은 값이 아니다.
            """($NAME$QUOTES\s{0,5}(?::=|[:=：])\s{0,5}(?:[|>][-+]?\s{1,20})?$QUOTES\s{0,3})$NOT_VALUE(?!\d{4}-\d\d-\d\d|[A-Za-z0-9_./-]{1,200}\.[A-Za-z]{1,5}:\d)(?=[A-Za-z0-9+/_.~!@#%^&=-]{0,200}\d)[A-Za-z0-9+/_.~!@#%^&=-]{6,}""",
            // 명령의 인자(--password ..., curl -u user:...).
            """((?<![A-Za-z0-9-])--?[a-z-]{0,30}(?:token|secret|password|passwd|api-key)\s{1,3}["']?)(?![-${'$'}*<])(?=[!-~]{0,200}\d)[!-~&&[^"'`]]{6,}""",
            """((?<![A-Za-z0-9-])(?:-u|--user)[\s=]{1,3}["']?[A-Za-z0-9_.@-]{1,60}:)(?![${'$'}*<]|\d{1,6}\b)[^\s"'`]+""",
            // 주소에 적은 비밀번호(mysql://user:...@host).
            """(://[^\s/:@]{0,100}:)(?![${'$'}*])[^\s/@]+(?=@)""",
            // JWT.
            """()\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]*""",
            // PEM. 끝이 있으면 거기까지, 없으면 key로 보이는 줄까지만 가린다. 시작하는 줄을 말하기만 한 글의 뒤를 지우지 않는다.
            """(-----BEGIN [A-Z ]{0,30}$PRIVATE_KEY)(?:$ASCII{0,20000}+(?:-(?!----)$ASCII{0,20000}+){0,50}+-----END [A-Z ]{0,30}$PRIVATE_KEY|[ \t]{0,3}[A-Za-z0-9+/=]{40,}|(?:[ \t"'`+,>|]{0,9}(?:\n|\\n|\\r))++[ \t"'`+,>|]{0,9}[A-Za-z0-9+/=]{4,}+(?=[ \t"'`+,;]{0,5}(?:\n|\\n|\\r|\z)))(?:(?:[ \t"'`+,>|]{0,9}(?:\n|\\n|\\r))++[ \t"'`+,>|]{0,9}[A-Za-z0-9+/=]{4,}+(?=[ \t"'`+,;]{0,5}(?:\n|\\n|\\r|\z))){0,500}+""",
        ).map { Regex(it, RegexOption.IGNORE_CASE) }
    }
}
