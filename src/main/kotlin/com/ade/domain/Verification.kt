package com.ade.domain

import java.time.Instant

// 서버가 시도의 결과를 확인한 기록. 실행하지 않은 것도 이유와 함께 남긴다. 하지 않은 것을 통과한 것으로 보이지 않게 한다.
class Verification(
    val verifiedAt: Instant,
    // 무엇을 실행할지 고를 때 본, 바뀐 파일의 수.
    val changedFiles: Int,
    // 실행할 것이 하나도 없었으면 그 이유. 있었으면 없다.
    val skip: CheckSkip?,
    // 실행하려던 순서다.
    val checks: List<CheckRecord>,
) {
    // 하나라도 통과하지 못했거나 실행하지 못했으면 false다.
    val isPassed: Boolean get() = checks.none { it.outcome == CheckOutcome.FAILED || it.outcome == CheckOutcome.NOT_RUN }
}

// 실행하려던 검증 하나와 그 결과.
class CheckRecord(
    val directory: String,
    val command: String,
    val outcome: CheckOutcome,
    // 통과하지 못했거나 실행하지 못한 이유. 예: exit 1
    val reason: String? = null,
    // 통과한 검증이 찍은 글의 끝부분. 실행하지 않았거나, 이것을 남기기 전의 기록이면 없다. 통과하지 못한 것의 출력은 시도에 있다(AttemptRecord.checkFailure).
    val output: String? = null,
)

enum class CheckOutcome {
    PASSED,
    FAILED,

    // 그 폴더가 없어져 실행하지 않았다.
    SKIPPED,

    // 앞의 것이 실패했거나, 실행하지 못했다.
    NOT_RUN,
}

// 검증을 하나도 실행하지 않은 이유.
enum class CheckSkip {
    // 저장소의 설정에 검증 명령이 없다.
    NONE_CONFIGURED,

    // 설정에는 있지만 바뀐 파일에 맞는 것이 없다.
    NO_MATCH,

    // 바뀐 파일이 없다.
    NO_CHANGES,
    ;

    companion object {
        fun of(repository: TargetRepository, changedFiles: List<String>): CheckSkip = when {
            changedFiles.isEmpty() -> NO_CHANGES
            repository.checks.isEmpty() -> NONE_CONFIGURED
            else -> NO_MATCH
        }
    }
}

// 검증하는 명령이 무엇을 보장하는지 가린다. 이름을 아는 것만 보고, 짐작하지 않는다.
object CheckCommands {
    // 파일을 보거나 글을 찍기만 하는 명령. find는 다른 명령을 부를 수 있어 넣지 않는다.
    private val HARMLESS: Set<String> = setOf("test", "[", "[[", "ls", "stat", "true", ":", "echo", "printf", "pwd", "cat", "head", "tail", "wc", "grep", "diff", "cmp", "exit", "set")
    private val SEPARATOR = Regex("""&&|\|\||;|\n""")

    // 다른 명령을 부르거나 이어 붙일 수 있는 글자.
    private val TRICKY = Regex("""[|&<>`$\\(){}\r]""")
    private val SPACES = Regex("""\s+""")

    // 출력을 버리거나 결과를 뒤집을 뿐이다.
    private val IGNORED = Regex("""\s*[12&]?>\s*/dev/null(?!\S)|^!\s+""")

    // 코드를 실행해 보지 않는 명령뿐이다. 예: test -f README.md. 조금이라도 다른 것이 섞였으면 false다.
    fun runsNoCode(command: String): Boolean {
        val parts: List<String> = command.replace("2>&1", "").split(SEPARATOR).map { it.trim().replace(IGNORED, "") }.filter { it.isNotEmpty() }
        return parts.isNotEmpty() && parts.all { part -> !TRICKY.containsMatchIn(part) && part.split(SPACES).first() in HARMLESS }
    }
}
