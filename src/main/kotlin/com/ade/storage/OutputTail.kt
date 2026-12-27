package com.ade.storage

import com.ade.domain.CheckOutput

// 테스트를 돌린 명령의 긴 출력에서 끝부분만 남긴다. 앞을 버릴 때는 거기에 나온 실패한 테스트를 골라 남긴다. 테스트의 출력을 모두 보이는 저장소는 실패한 뒤에도 수십만 자를 쓴다.
class OutputTail {
    private val text = StringBuilder()
    private val failures = StringBuilder()

    fun append(added: CharSequence) {
        text.append(added)
        // 조금씩 자주 버리면 그때마다 남은 것을 모두 옮긴다.
        if (text.length > MAX_LENGTH * 2) drop()
    }

    fun text(): String {
        if (text.length > MAX_LENGTH) drop()
        return "$failures$text".trim()
    }

    private fun drop() {
        val end: Int = findCut(text.length - MAX_LENGTH)
        CheckOutput(text.substring(0, end)).describeFailures(MAX_FAILURE_LINE_LENGTH)
            .forEach { if (failures.length + it.length <= MAX_FAILURES_LENGTH) failures.append(it) }
        text.delete(0, end)
    }

    // 실패한 테스트의 이름과 그 아래의 이유가 나뉘지 않게 자른다.
    private fun findCut(from: Int): Int {
        val end: Int = nextLine(from)
        val lastLine: String = text.substring(text.lastIndexOf("\n", end - 2) + 1, end)
        return if (CheckOutput(lastLine).hasFailures) nextLine(end) else end
    }

    // 한 줄이 아주 길면 그 가운데를 자른다.
    private fun nextLine(from: Int): Int = text.indexOf("\n", from).let { if (it in from..from + MAX_LINE_LENGTH) it + 1 else from }

    companion object {
        private const val MAX_LENGTH = 200_000
        private const val MAX_LINE_LENGTH = 10_000
        private const val MAX_FAILURE_LINE_LENGTH = 1_000
        private const val MAX_FAILURES_LENGTH = 50_000
    }
}
