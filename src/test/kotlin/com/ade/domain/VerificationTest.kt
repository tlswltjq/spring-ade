package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class VerificationTest {
    @Test
    @DisplayName("파일이 있는지 보거나 글을 찍기만 하는 명령뿐일 때만 코드를 실행하지 않는 검증으로 본다")
    fun recognizesTrivialCommands() {
        val trivial: List<String> = listOf("test -f README.md", "test -s a.txt && test ! -e b.txt", "ls fake-*.txt", "[ -d docs ]; true", "[[ -f a ]] || echo 없다", "pwd\nls", ":", "  stat a  ", "test -f a > /dev/null 2>&1", "set -e; ! test -f a || exit 1", "grep -q x README.md && printf ok")
        val others: List<String> = listOf(
            "./gradlew test", "npm test", "test -f a && ./gradlew test", "ls | wc -l", "echo $(make test)", "echo `make test`", "test -f a & make", "echo a > b", "tests", "/usr/bin/test -f a", "",
            "CI=1 ls", "true; sh check.sh", "test -f a &&& make", "ls \\\nmake", "[ \"$(make)\" ]", "find . -exec make ';'", "test -f a >/dev/null/../x", "test -f a 2>&1 & make", "! make",
        )

        assertEquals(trivial, trivial.filter { CheckCommands.runsNoCode(it) })
        assertEquals(emptyList<String>(), others.filter { CheckCommands.runsNoCode(it) })
    }
}
