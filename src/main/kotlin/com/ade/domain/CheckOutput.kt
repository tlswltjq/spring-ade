package com.ade.domain

// 통과하지 못한 검증의 출력. 무엇이 실패했는지 찾는다. 실패한 테스트는 Gradle과 Kotlin의 문구만 안다. 다른 도구의 출력은 끝부분을 그대로 쓴다.
// 출력은 agent가 고친 코드가 만든다. 아무리 길거나 이상해도 끝나도록, 전체에 정규식을 쓰지 않고 한 줄씩 본다.
class CheckOutput(text: String) {
    private val lines: List<String> = text.lines()
    private val failures: List<Failure> = findFailures()

    // 라이브러리나 Gradle을 받다가 연결이 끊기거나 받는 곳이 받아 주지 않았다. 고친 코드와 상관이 없고, 기다리면 된다.
    // 없는 버전(404)이나 proxy가 막은 주소(403)는 고친 코드의 잘못일 수 있어 넣지 않는다. 다른 실패가 함께 있으면 그것이 먼저다.
    val isDownloadFailure: Boolean by lazy { failures.isEmpty() && (isDependencyUnavailable() || isBuildToolUnavailable() || PackageInstallOutput(lines).isDownloadFailure) }

    // maxLength(500 이상)자까지 줄인다. 끝부분만 남기면 테스트가 끝난 뒤의 log에 밀려 실패한 테스트의 이름이 사라지므로, 그것을 앞에 붙인다.
    fun summary(maxLength: Int): String {
        val trimmed: String = withoutAdvice().joinToString("\n").trim()
        val tail: String = lastOf(trimmed, maxLength)
        if (failures.all { it.title in tail }) return tail

        val hidden: List<Failure> = trimmed.takeLast(maxLength / 2).let { sure -> failures.filter { it.title !in sure } }
        val head: String = describe(hidden, maxLength / 2 - SEPARATOR.length)
        return head + SEPARATOR + lastOf(trimmed, maxLength - head.length - SEPARATOR.length)
    }

    val hasFailures: Boolean get() = failures.isNotEmpty()

    // 실패마다의 이름과 이유. 이어 붙여 다시 읽어도 같은 실패를 찾는다. 뒤에 오는 글을 이유로 읽지 않게 한 줄을 비운다. 긴 것 하나가 나머지를 밀어내지 않게 줄마다 줄인다.
    fun describeFailures(maxLineLength: Int): List<String> = failures.map { failure ->
        val title: String = failure.title.takeIf { it.length <= maxLineLength }
            // 테스트의 이름은 끝의 말로 알아본다.
            ?: if (failure.title.endsWith(TITLE_END)) failure.title.take(maxLineLength - TITLE_END.length) + TITLE_END else failure.title.take(maxLineLength)
        listOfNotNull(title, failure.reason?.take(maxLineLength)).joinToString("\n", postfix = "\n\n")
    }

    // 글자 하나가 둘로 나뉘는 곳(이모지)에서 자르지 않는다.
    private fun lastOf(text: String, length: Int): String = text.takeLast(length).dropWhile { it.isLowSurrogate() }

    // 이유까지 적고, 다 들어가지 않으면 이름만, 그래도 넘치면 들어가는 만큼 적고 나머지를 센다.
    private fun describe(failures: List<Failure>, maxLength: Int): String {
        val full: String = failures.joinToString("\n") { listOfNotNull(it.title, it.reason).joinToString("\n") }
        if (full.length <= maxLength) return full
        // 긴 것 하나가 나머지를 밀어내지 않게 한다.
        val titles: List<String> = failures.map { if (it.title.length <= MAX_TITLE_LENGTH) it.title else it.title.take(MAX_TITLE_LENGTH).dropLastWhile(Char::isHighSurrogate) + "…" }
        val texts: Sequence<String> = (titles.size downTo 1).asSequence().map { count ->
            titles.take(count).joinToString("\n") + if (count < titles.size) "\n외 ${titles.size - count}개" else ""
        }
        return texts.first { it.length <= maxLength }
    }

    // "GatewayTest > 이름 FAILED"와 그 아래의 이유, "e: file:///..."로 시작하는 compile 오류. "> Task :test FAILED"는 세지 않는다.
    private fun findFailures(): List<Failure> = lines.mapIndexedNotNull { index, line ->
        when {
            line.startsWith("e: ") -> Failure(line.trimEnd(), reason = null)
            line.trimEnd().endsWith(TITLE_END) && " > " in line && !line.startsWith(">") && !line.first().isWhitespace() ->
                Failure(line.trimEnd(), lines.getOrNull(index + 1)?.takeIf { it.isNotBlank() && it.first().isWhitespace() }?.trimEnd())
            else -> null
        }
    }.distinctBy { it.title }.take(MAX_FAILURES)

    // Gradle이 적은 실패의 이유만 본다. 테스트하는 프로그램의 log에도 같은 말이 나올 수 있다. 실패가 여럿이면 모두 그래야 한다.
    private fun isDependencyUnavailable(): Boolean {
        val starts: List<Int> = lines.indices.filter { lines[it].startsWith(REASON) }
        val sections: List<List<String>> = starts.mapIndexed { index, start -> lines.subList(start, starts.getOrElse(index + 1) { lines.size }) }
        return sections.isNotEmpty() && sections.all { section ->
            // 받지 못한 파일의 바로 아래에 까닭이 있다.
            section.windowed(CAUSE_LINES, partialWindows = true).any { DOWNLOAD.containsMatchIn(it.first()) && it.drop(1).any(TEMPORARY::containsMatchIn) }
        }
    }

    // Gradle이나 Maven을 띄우기 전에 그것을 받는 프로그램(gradlew, mvnw)이 실패했다.
    private fun isBuildToolUnavailable(): Boolean =
        lines.none { it.startsWith(REASON) } && lines.any(WRAPPER::containsMatchIn) && lines.any { WRAPPER_FAILURE.containsMatchIn(it) && TEMPORARY.containsMatchIn(it) }

    // "* Try:"와 그 아래의 도움말은 어느 실패에나 같다.
    private fun withoutAdvice(): List<String> {
        var isAdvice = false
        return lines.filter { line ->
            isAdvice = line.startsWith("* Try:") || isAdvice && line.startsWith(">")
            !isAdvice
        }
    }

    private class Failure(val title: String, val reason: String?)

    companion object {
        private const val TITLE_END = " FAILED"
        private const val SEPARATOR = "\n…\n"
        private const val REASON = "* What went wrong:"
        private const val CAUSE_LINES = 4
        private const val MAX_FAILURES = 1000
        private const val MAX_TITLE_LENGTH = 200

        // mvnw는 버전에 따라 Java의 오류를 그대로 내거나 마지막 줄에 적는다. 옛 것은 Maven도 자기 안에서 돌려, 테스트가 실패했을 때의 오류에도 wrapper의 이름이 있다. 받는 class만 본다.
        private val WRAPPER = Regex("""^\s*at (?:org\.gradle\.wrapper\.|org\.apache\.maven\.wrapper\.(?:DefaultDownloader|Installer)\.)|^Failed to install the Maven distribution""")
        private val WRAPPER_FAILURE = Regex("""^(?:Exception in thread "main"|Caused by: |Error: )""")
        private val DOWNLOAD = Regex("""Could not (?:GET|HEAD|download|get resource) """)
        // proxy가 받는 곳의 이름을 풀지 못하거나 거기에 닿지 못하면 자기 인증서로 답해, 여기서는 인증서 오류(PKIX)로 보인다(docker/proxy/squid.conf).
        private val TEMPORARY = Regex(
            """[Ss]tatus code (?:429|5\d\d) |response code: (?:429|5\d\d) |: HTTP (?:429|5\d\d) |refused by proxy: HTTP/[\d.]+ 5\d\d|Proxy returns "HTTP/[\d.]+ 5\d\d""" +
                """|[Tt]imed out|SocketTimeoutException|Connection re(?:set|fused)|ConnectException|terminated the handshake""" +
                """|UnknownHostException|name resolution|Name or service not known|Premature end of|Network is unreachable|No route to host|PKIX path building failed|unrecognized SSL message|failed to respond|Unexpected end of file from server""",
        )
    }
}
