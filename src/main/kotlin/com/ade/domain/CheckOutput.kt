package com.ade.domain

// 통과하지 못한 검증의 출력. 무엇이 실패했는지 찾는다. Gradle과 Kotlin의 문구만 안다. 다른 도구의 출력은 끝부분을 그대로 쓴다.
class CheckOutput(private val text: String) {
    // 실패한 테스트와 compile 오류의 줄. 테스트는 그 아래의 이유까지다.
    private val failures: List<String> = FAILURE.findAll(text).map { it.value.trimEnd() }.distinct().toList()

    // 라이브러리나 Gradle을 받다가 연결이 끊기거나 받는 곳이 받아 주지 않았다. 고친 코드와 상관이 없고, 기다리면 된다.
    // 없는 버전(404)이나 proxy가 막은 주소(403)는 고친 코드의 잘못일 수 있어 넣지 않는다. 실패한 테스트가 있으면 그것이 먼저다.
    val isDownloadFailure: Boolean = failures.isEmpty() && DOWNLOAD.containsMatchIn(text) && TEMPORARY.containsMatchIn(text)

    // maxLength자까지 줄인다. 끝부분만 남기면 테스트가 끝난 뒤의 log에 밀려 실패한 테스트의 이름이 사라지므로, 그것을 앞에 붙인다.
    fun summary(maxLength: Int): String {
        val trimmed: String = ADVICE.replace(text, "").trim()
        val tail: String = trimmed.takeLast(maxLength)
        val hidden: String = failures.filter { it !in tail }.joinToString("\n")
        if (hidden.isEmpty()) return tail

        val head: String = if (hidden.length <= maxLength / 2) hidden else hidden.take(maxLength / 2) + "…"
        return "$head\n…\n" + trimmed.takeLast(maxLength - head.length - 3)
    }

    companion object {
        // "GatewayTest > 이름 FAILED"와 "e: file:///...". "> Task :test FAILED"는 줄이 ">"로 시작해 맞지 않는다.
        private val FAILURE = Regex("""^(?:[^\s>].* > .* FAILED(?:\n[ \t]+\S.*)*|e: .+)$""", RegexOption.MULTILINE)

        // 실패할 때마다 붙는 도움말. 어느 실패에나 같다.
        private val ADVICE = Regex("""^\* Try:\n(?:>.*\n?)*""", RegexOption.MULTILINE)

        private val DOWNLOAD = Regex("""Could not (?:GET|HEAD|download|get resource) |at org\.gradle\.wrapper\.""")
        private val TEMPORARY = Regex(
            """Received status code (?:429|5\d\d) |response code: (?:429|5\d\d) |refused by proxy: HTTP/\S+ 5\d\d|Proxy returns "HTTP/\S+ 5\d\d""" +
                """|[Tt]imed out|SocketTimeoutException|Connection re(?:set|fused)|terminated the handshake|UnknownHostException|name resolution|Name or service not known""",
        )
    }
}
