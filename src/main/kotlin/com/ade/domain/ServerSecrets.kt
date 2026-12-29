package com.ade.domain

// 화면에 보여 줄 글에서 비밀 값을 가린다. 이 서버가 아는 값(agent에 넘기지 않는 것까지)과, 비밀 값에 흔히 쓰는 모양이다.
// 실수로 섞이는 것을 막는다. 저장소에 있던 값을 다른 모양으로 적었거나 여러 조각으로 나눠 적었으면 찾지 못한다.
class ServerSecrets(
    private val credentials: ResourceCredentials,
    others: Collection<String>,
) {
    private val traces: List<String> = ResourceCredentials.findTraces(others)

    fun mask(text: String): String = SHAPES.fold(maskPrivateKeys(traces.fold(credentials.mask(text)) { masked, trace -> masked.replace(trace, "***") })) { masked, shape ->
        // 앞의 이름은 남기고 값만 가린다.
        masked.replace(shape) { "${it.groupValues.getOrElse(1) { "" }}***" }
    }

    // PEM은 다른 모양보다 먼저 찾는다. 이름과 따옴표를 붙여 적은 것("private_key": "-----BEGIN...)의 시작이 먼저 가려지면 나머지를 알아보지 못한다.
    private fun maskPrivateKeys(text: String): String {
        // 시작하는 줄과 끝나는 줄을 설명하기만 한 글은 남긴다.
        val closed: String = text.replace(CLOSED_KEY) { if (HANGUL.containsMatchIn(it.value) && !KEY_PART.containsMatchIn(it.value)) it.value else "${it.groupValues[1]}***" }
        val open: MatchResult = OPEN_KEY.find(closed) ?: return closed
        // 끝이 없으면 시작하는 줄을 말하기만 한 글일 수 있다. 이어진 key의 줄과, 그 뒤에 있는 긴 조각만 가린다.
        return closed.take(open.range.first) + closed.drop(open.range.first).replace(OPEN_KEY_LINES) { "${it.groupValues[1]}***" }
            .replace(KEY_PIECE) { piece -> if (isKeyPiece(piece.value)) "***" else piece.value }
    }

    // 파일의 경로와 commit 번호는 key가 아니다. key에는 /와 숫자가 고루 있고, 경로에는 /가 많고 숫자가 드물다.
    private fun isKeyPiece(piece: String): Boolean {
        val digits: Int = piece.count { it.isDigit() }
        return digits > 0 && !piece.all { it.isDigit() || it in 'a'..'f' } && (digits >= 4 || piece.count { it == '/' } < 5)
    }

    companion object {
        // 비밀 값에 흔히 붙이는 이름의 끝. 앞에 다른 말이 붙어도 된다(DB_PASSWORD, dbPassword, spring.datasource.password). PWD=/home/ade는 지금의 폴더다.
        private const val NAME = """(?:token|secret|password|passwd|pwd(?!=/)|passphrase|(?:api|access|account|private|secret|signing|encryption)[_-]?key|비밀번호|암호)"""

        // 이름과 값 사이에 올 수 있는 장식. 따옴표, Markdown의 굵은 글씨와 code, JSON 안의 JSON(\")이다.
        private const val QUOTES = """["'`*\\]{0,4}"""

        // 값이 아니라 code나 설명인 것. 비교(==), 변수(${'$'}TOKEN), 이미 가린 것, 자리만 적은 것(<token>, {token}), 빈 값과 암호 방식의 이름이다. 이름으로 시작하는 값(HS512:9f8a...)은 값이다.
        private const val NOT_VALUE = """(?![=${'$'}*]|<[^\s<>]{1,60}>|\{\{|(?:\{[^\s{}]{0,60}}|null|nil|none|undefined|true|false|(?:SHA|AES|RSA|MD|HS|RS|ES)-?\d{1,4}(?:-(?:GCM|CBC|CTR|ECB))?)(?![!-~&&[^"'`,;)\]}<\\|.&?]]|\.[!-~])|classpath:|-----BEGIN )"""

        // 묶지 않은 값에서 뺄 것. 날짜와 파일의 줄(src/A.kt:3)이다.
        private const val NOT_PLAIN_VALUE = """(?!\d{4}-\d\d-\d\d(?:T[\d:.]{4,20}(?:Z|[+-][\d:]{4,5})?)?(?![A-Za-z0-9_-])|[A-Za-z0-9_./-]{1,200}\.[A-Za-z]{1,5}:\d{1,6}(?![A-Za-z0-9]))"""

        // 묶지 않은 값. 보통 문장과 닮아("token: 만료됨") 숫자가 든 것만 가린다. 첫 모양은 조각을 이은 것이다(admin:pass123, 123456789:AAHd..., 12|Zk3Q...). 시각(10:30:15)이나 port(localhost:8080)와 구분하려고 마지막 조각에 영문자도 있는지 본다.
        private const val VALUE_CHARACTER = """[A-Za-z0-9+/_.~!@#%^&=${'$'}*?-]"""
        private const val JOINED_VALUE = """(?:(?:$VALUE_CHARACTER{1,60}:(?!//)){1,8}|\d{1,12}\|)(?:(?=$VALUE_CHARACTER{0,200}\d)(?=$VALUE_CHARACTER{0,200}[A-Za-z])|(?=[A-Za-z0-9+/_=]{24}))$VALUE_CHARACTER{5,}"""
        private const val PLAIN_VALUE = """(?:$JOINED_VALUE|(?=$VALUE_CHARACTER{0,200}\d)$VALUE_CHARACTER{6,}(?::$VALUE_CHARACTER{1,200}){0,8})"""

        private const val PRIVATE_KEY = """PRIVATE KEY(?: BLOCK)?-----"""

        // key를 적은 줄. 줄바꿈을 \n으로 적은 것과 앞뒤에 따옴표나 인용 표시가 붙은 것도 받는다.
        private const val LINE_END = """(?:\n|\\n|\\r)"""
        private const val KEY_LINE = """(?:[ \t"'`+,>|]{0,9}$LINE_END)++[ \t"'`+,>|]{0,9}[A-Za-z0-9+/=]{4,}+(?=[ \t"'`+,;]{0,5}(?:$LINE_END|\z))"""

        // 지운 줄로 표시된 diff(-MII...)도 받는다. 다음 PEM의 시작에서 멈춰, 시작만 많은 글에서도 빨리 끝난다.
        private val CLOSED_KEY = Regex("""(-----BEGIN [A-Z ]{0,30}$PRIVATE_KEY)[^-]{0,20000}+(?:-(?!----(?:BEGIN|END) )[^-]{0,20000}+){0,200}+-----END [A-Z ]{0,30}$PRIVATE_KEY""", RegexOption.IGNORE_CASE)
        private val OPEN_KEY = Regex("""-----BEGIN [A-Z ]{0,30}$PRIVATE_KEY(?!\*{3})""", RegexOption.IGNORE_CASE)
        private val OPEN_KEY_LINES = Regex("""(-----BEGIN [A-Z ]{0,30}$PRIVATE_KEY)(?:$LINE_END(?:Proc-Type|DEK-Info|Version|Comment):[^\n\\]{0,200}+){0,5}+(?:$KEY_LINE){1,500}+""", RegexOption.IGNORE_CASE)
        private val KEY_PIECE = Regex("""[A-Za-z0-9+/=]{40,}""")
        private val KEY_PART = Regex("""[A-Za-z0-9+/=]{12,}""")
        private val HANGUL = Regex("""[가-힣]""")

        // 차례로 바꾼다. 첫 group은 남길 글이다.
        private val SHAPES: List<Regex> = listOf(
            // GitHub App의 token은 한 시간마다 바뀌어 값으로 견줄 수 없다. Markdown에서는 _ 앞에 \를 적기도 한다.
            """()(?:gh[opsur]\\?_|github\\?_pat\\?_)[A-Za-z0-9_.\\-]{20,}""",
            // 앞부분만 보고 알 수 있는 다른 서비스의 key. 차례로 Anthropic과 OpenAI, Stripe, AWS, Slack, Google, GitLab, npm, Hugging Face, SendGrid다.
            """()(?<![A-Za-z0-9])(?:sk-(?=[A-Za-z_-]{0,40}\d)[A-Za-z0-9_-]{20,}|(?:[sr]k_(?:live|test)|whsec)_[A-Za-z0-9+/=]{16,}|(?-i:(?:AKIA|ASIA)[0-9A-Z]{16})|xox[abeoprs]-[A-Za-z0-9-]{10,}|xapp-[A-Za-z0-9-]{20,}|AIza[A-Za-z0-9_-]{35}|GOCSPX-[A-Za-z0-9_-]{20,}|glpat-[A-Za-z0-9_-]{20,}|npm_[A-Za-z0-9]{30,}|hf_[A-Za-z0-9]{30,}|SG\.[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{16,})""",
            // 주소만 알면 글을 쓸 수 있는 webhook.
            """(hooks\.slack\.com/(?:services|workflows|triggers)/|discord(?:app)?\.com/api/webhooks/)[A-Za-z0-9/_-]{8,}""",
            // Authorization header. 방식(Bearer)을 적지 않은 것은 뒤에 :가 있을 때만 본다. code에는 이름만 적는 일이 많다(allowedHeaders("Authorization", "Accept")).
            """(authorization$QUOTES[ \t]{0,3}[:=,][ \t]{0,3}$QUOTES(?:bearer|basic|token)[ \t]{1,20})(?![${'$'}*<{])(?=[!-~])[^\s"'`\\]+""",
            """(authorization(?:\*{0,2}:\*{0,2}[ \t]{0,20}["'`]?|\\?["'`]:[ \t]{0,20}\\?["'`]))(?![${'$'}*<{]|(?:bearer|basic|token)(?![A-Za-z0-9]))(?=[!-~])[^\s"'`\\]+""",
            """(\bbearer[ \t]{1,20})(?=[A-Za-z0-9._~+/=-]{0,200}\d)[A-Za-z0-9._~+/=-]{16,}""",
            // 변수나 주소에 붙여 적은 것(DB_PASSWORD=...).
            """($NAME=\\?["'`]?)$NOT_VALUE(?=[!-~])[^\s"'`]*[^\s"'`\\]""",
            // 설정 파일이나 code에서 따옴표로 묶은 것(password = "...", "clientSecret": "...", val token: String = "..."). 뒤에 빈칸이 오면 문장이다.
            """($NAME$QUOTES(?:\s{0,3}:\s{0,3}[A-Za-z]{1,20}\??)?\s{0,5}(?::=|=>|[=!]=|[:=])\s{0,5}\\?["'`])$NOT_VALUE(?=[^\s"'`]{0,200}\d|[^\s"'`]{8})[!-~&&[^"'`]]{5,}[!-~&&[^"'`\\]](?=\\{0,3}(?:["'`]|[^ !-~]|\z))""",
            // 묶지 않은 것(password: ...). = 뒤에서 함수를 부르면(token = sha256(input)) code다.
            """($NAME$QUOTES[ \t]{0,5}(?::=|=)[ \t]{0,5}(?!["'`\\]{0,2}\*{3})$QUOTES)$NOT_VALUE$NOT_PLAIN_VALUE(?![A-Za-z_][A-Za-z0-9_.]{0,60}\()$PLAIN_VALUE""",
            """($NAME$QUOTES[ \t]{0,5}[:：][ \t]{0,5}(?!["'`\\]{0,2}\*{3})$QUOTES[ \t]{0,3})$NOT_VALUE$NOT_PLAIN_VALUE$PLAIN_VALUE""",
            // 값을 다음 줄에 적은 것. 들여 썼거나, 그 줄에 값만 있을 때다. 다음 줄이 다른 설정이면(DB_HOST: ...) 값이 아니다.
            """($NAME$QUOTES[ \t]{0,5}[:：]$QUOTES[ \t]{0,3}(?:[|>][-+]?)?[ \t]{0,3}\n{1,2}(?:[ \t]{1,20}|(?=[!-~]{6,500}[ \t]{0,9}(?:\n|\z)))["'`]{0,3})(?!(?!\d{1,12}:[!-~])[A-Za-z0-9_.-]{1,60}(?:[ \t]{0,3}:|[ \t]{1,3}=|=(?![=\s"'`,)]|\z))|- )$NOT_VALUE$NOT_PLAIN_VALUE$PLAIN_VALUE""",
            // 명령의 인자(--password ..., curl -u user:...).
            """((?<![A-Za-z0-9-])--?[a-z-]{0,30}(?:token|secret|password|passwd|api-key)[ \t]{1,3}["']?)(?![-${'$'}*<])(?=[!-~]{0,200}\d)[!-~&&[^"'`]]{6,}""",
            """(\bcurl (?:(?!\bcurl )(?:[^\n]|(?<=\\)\n)){0,500}?(?<![A-Za-z0-9-])(?:-u|--user)[ =]{1,3}["']?[A-Za-z0-9_.@-]{1,60}:)(?![${'$'}*<])[^\s"'`]+""",
            """((?<![A-Za-z0-9-])(?-i:-u|--user)[ =]{1,3}["']?[A-Za-z0-9_.@-]{1,60}:)(?![${'$'}*<]|//|\d{1,20}(?![A-Za-z0-9]))(?=[^\s"'`]{0,200}\d)[^\s"'`]{6,}""",
            // 주소에 적은 비밀번호(mysql://user:...@host).
            """(://[^\s/:@]{0,100}:)(?![${'$'}*])[^\s/@]+(?=@)""",
            // JWT. 다른 글자의 뒤에 붙은 것은 길이를 막아, 되풀이되는 글에서도 빨리 끝난다.
            """()(?:(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{10,}+|\beyJ[A-Za-z0-9_-]{10,300}+)\.[A-Za-z0-9_-]{10,}+\.[A-Za-z0-9_-]*""",
        ).map { Regex(it, RegexOption.IGNORE_CASE) }
    }
}
