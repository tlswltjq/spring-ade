package com.ade.domain

// npm, pnpm, yarn, pip, uv, go, Maven이 라이브러리를 받지 못하고 끝난 출력인지 본다. 문구는 도구마다 받는 곳을 끊거나 429와 503을 답하게 해 얻은 것이다.
// 검증은 실패한 줄에서 멈추므로 설치가 실패했으면 그 도구의 말이 출력의 끝이다. 테스트하는 프로그램의 log에 있는 같은 말은 세지 않는다.
class PackageInstallOutput(lines: List<String>) {
    // 한 줄이 아주 길면 정규식이 끝나지 않는다. 까닭은 줄의 앞에 있다.
    private val tail: List<String> = lines.takeLast(MAX_LINES).map { it.take(MAX_LINE_LENGTH) }.dropLastWhile { it.isBlank() }

    // 연결이 끊기거나 받는 곳이 받아 주지 않아, 기다리면 되는 실패.
    // pip은 429와 503에도 그런 라이브러리가 없다고만 적을 때가 있어 가리지 못한다.
    val isDownloadFailure: Boolean = TOOLS.any { it.isDownloadFailure(tail) }

    // 도구가 실패를 적기 시작하는 줄, 그 뒤로 이어지는 줄, 그 가운데 기다리면 되는 까닭. 다른 까닭이 함께 있으면 그것이 먼저다.
    private class Tool(private val start: Regex, private val rest: Regex, private val temporary: Regex, private val lasting: Regex? = null) {
        fun isDownloadFailure(lines: List<String>): Boolean {
            val first: Int = lines.indices.reversed().takeWhile { index -> lines[index].isBlank() || start.containsMatchIn(lines[index]) || rest.containsMatchIn(lines[index]) }
                .lastOrNull { start.containsMatchIn(lines[it]) } ?: return false
            val failure: List<String> = lines.drop(first)
            return failure.any(temporary::containsMatchIn) && (lasting == null || failure.none(lasting::containsMatchIn))
        }
    }

    companion object {
        private const val MAX_LINES = 200
        private const val MAX_LINE_LENGTH = 1000

        // Node의 오류 이름. npm, pnpm, yarn이 그대로 적는다. 끝의 둘은 proxy가 받는 곳에 닿지 못해 TLS가 아닌 것으로 답했을 때다(docker/proxy/squid.conf).
        private const val NODE_NETWORK = "ECONNRESET|ECONNREFUSED|ETIMEDOUT|ESOCKETTIMEDOUT|ENOTFOUND|EAI_AGAIN|ENETUNREACH|EHOSTUNREACH|ERR_SOCKET_TIMEOUT|socket hang up|[Ss]ocket timeout|EPROTO|ERR_SSL_WRONG_VERSION_NUMBER"
        private const val BUSY = """(?:429|5\d\d)\b"""

        private const val MAVEN_STATUS = """(?:status code:|HTTP Status:|[Tt]ransfer failed for \S+?(?:, status:)?)"""

        private val TOOLS: List<Tool> = listOf(
            // npm
            Tool(
                start = Regex("""^npm (?:error|ERR!) code """),
                rest = Regex("""^npm (?:error|ERR!|notice|warn|WARN)"""),
                temporary = Regex("""^npm \S+ code (?:E$BUSY|FETCH_ERROR|$NODE_NETWORK)"""),
            ),
            // pnpm. 앞에 폭이 좁은 빈칸이 있다.
            Tool(
                start = Regex("""^\W*ERR_PNPM_"""),
                rest = Regex("""^\s|^This error happened |^Progress: """),
                temporary = Regex("""^\W*ERR_PNPM_(?:FETCH_$BUSY|\w+\W.*(?:$NODE_NETWORK))"""),
            ),
            // corepack이 저장소가 정한 버전의 pnpm이나 yarn을 받다가 실패했다.
            Tool(
                start = Regex("""^Error: .*when performing the request to """),
                rest = Regex("""^\s|^}$|^Node\.js v"""),
                temporary = Regex("""answered with HTTP $BUSY|$NODE_NETWORK|UND_ERR_\w*TIMEOUT|Proxy response \($BUSY"""),
            ),
            // yarn 1
            Tool(
                start = Regex("""^error Error: """),
                rest = Regex("""^\s|^info """),
                temporary = Regex("""returned a $BUSY|statusCode=$BUSY|$NODE_NETWORK"""),
            ),
            // yarn 1이 503을 받으면 오류를 잡지 않고 죽는다. 다른 프로그램에도 같은 이름의 오류가 있다.
            Tool(
                start = Regex("""^ResponseError: Request failed """),
                rest = Regex("""^\s|^}$|^Node\.js v"""),
                temporary = Regex("""^ {2}responseCode: $BUSY"""),
            ),
            // yarn 2부터
            Tool(
                start = Regex("""^➤ YN(?!0000)\d{4}: """),
                rest = Regex("""^➤ YN\d{4}: |^\s+at """),
                temporary = Regex("""Response Code: $BUSY|RequestError: (?:Bad response: $BUSY|Timeout awaiting|.*(?:$NODE_NETWORK))"""),
                lasting = Regex("""Response Code: 4(?!29)\d\d|RequestError: Bad response: 4(?!29)\d\d"""),
            ),
            // pip. 마지막으로 다시 해 본 것(total=0)의 까닭을 본다.
            Tool(
                start = Regex("""^WARNING: Retrying \(Retry\(total=0,|^\s*ERROR: """),
                rest = Regex("""^WARNING: |^Could not fetch URL """),
                temporary = Regex("""total=0,.* connection broken by |HTTP error $BUSY|too many $BUSY error responses|due to an OSError: .*(?:timed out|Connection reset|Connection refused|Max retries exceeded)"""),
                lasting = Regex("""Tunnel connection failed: 4|too many 4(?!29)\d\d error"""),
            ),
            // uv
            Tool(
                start = Regex("""^error: Failed to (?:fetch|download)"""),
                rest = Regex("""^\s|^hint: """),
                temporary = Regex("""status \w+ error \($BUSY|timed out|connection closed|Connection (?:reset|refused)|dns error|InvalidContentType"""),
            ),
            // go. 받는 줄마다 주소와 까닭을 함께 적고, 받는 곳의 말이 있으면 아래에 잇는다. go test는 그 뒤에 package마다의 결과를 적는다.
            Tool(
                start = Regex("""^(?:go: |\S+\.go:\d+:\d+: |\t)\S.*(?:reading |Get "|Post ")https?://"""),
                rest = Regex("""^FAIL(?:$|\t.*\[(?:setup|build) failed]$)|^(?:ok|\?) |^# |^go: |^\t"""),
                temporary = Regex("""https?://\S+: (?:$BUSY|Too Many Requests|Internal Server Error|Bad Gateway|Service Unavailable|Gateway Timeout|EOF$|http: server gave HTTP response|.*(?:connection reset|connection refused|no such host|i/o timeout|[Tt]imeout|deadline exceeded|unexpected EOF|TLS handshake))"""),
                lasting = Regex("""https?://\S+: (?:4(?!29)\d\d |Forbidden|Not Found)"""),
            ),
            // Maven 3.6부터 4까지. 버전마다 상태 번호를 적는 모양이 다르다. 실패를 모두 이 모양으로 적으므로, 테스트나 compile도 실패했으면 그것이 먼저다.
            Tool(
                start = Regex("""^\[(?:ERROR|FATAL)]"""),
                rest = Regex("""^\[(?:INFO|WARNING)]|^\s"""),
                temporary = Regex("""^\[(?:ERROR|FATAL)].* Could not transfer artifact .* from/to \S+ \(\S+\): (?:$MAVEN_STATUS $BUSY|.*(?:Connection to \S+ refused|timed out|Connection re(?:set|fused)|terminated the handshake|Name or service not known|name resolution|unrecognized SSL message|PKIX path building failed|Premature end of|failed to respond|No route to host|Network is unreachable))"""),
                lasting = Regex("""^\[ERROR] (?:Tests run: |COMPILATION ERROR|.*There (?:are|were) test failures)|Could not find artifact |$MAVEN_STATUS 4(?!29)\d\d"""),
            ),
        )
    }
}
