package com.ade.storage

import java.lang.reflect.Method
import java.net.URLClassLoader
import java.nio.file.Path
import javax.tools.ToolProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper

// Codex의 container 안에서 허용 목록을 지키는 hook(docker/agent/codex/AllowTools.java). image에서 하듯 source를 바로 compile한다.
class AllowToolsTest(
    @TempDir classes: Path,
) {
    private val deny: Method = run {
        val source: Path = Path.of("docker/agent/codex/AllowTools.java")
        check(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()) == 0) { "compile하지 못했다" }
        URLClassLoader(arrayOf(classes.toUri().toURL())).loadClass("AllowTools")
            .getDeclaredMethod("deny", String::class.java, String::class.java).apply { isAccessible = true }
    }

    @Test
    @DisplayName("Read면 읽기만 하는 명령을 쓴다. 이어 쓰거나 pipe로 이을 수 있다")
    fun readsFiles() {
        listOf(
            "cat a.txt", "sed -n '1,120p' src/Main.kt", "sed -n '3p;10,\$p' a.txt b.txt", "ls -la && pwd", "cd src; ls\nwc -l a.txt",
            "rg -n \"fun \\\"run\\\"\" src | head -20", "rg --files -g '*.kt'", "find . -name '*.kt' -type f | sort -u | uniq -c",
            "grep -rn 'a\$' src 2>/dev/null || true", "grep -n \"end\$\" a.txt 2>&1", "ls src/*.kt", "echo 'a > b; rm c `d` \$(e)'", "ls ./*",
        ).forEach { assertNull(deny(it, "Read"), it) }
    }

    @Test
    @DisplayName("Read만으로는 파일을 바꾸거나 다른 명령을 실행하지 못한다")
    fun rejectsChanges() {
        listOf(
            // 읽기 명령이 아니다.
            "touch a", "rm -rf /", "./gradlew test", "/tmp/cat a", "PATH=/tmp cat a", "env cat a", "", "  ",
            // 읽기 명령의 option으로 쓰거나 실행한다.
            "sed -i s/a/b/ a", "sed -n 'w out' a", "sed -n '1e touch b' a", "sed -n 1p -i a", "sed 1p a", "find . -delete", "find . -exec rm {} +", "find . '-exec' rm",
            "rg --pre ./evil a", "rg --pre=./evil a", "rg -nz a", "sort -o out a", "sort --output=out a", "sort --compress-program=./evil a", "uniq a out", "printf -v PATH /tmp", "printf 'x%n' PATH; cat a",
            // 폴더에 있는 파일의 이름이 option이 될 수 있다.
            "find . *", "find . -del*", "find . \"\"*", "rg --pr? a", "find . -[d]elete",
            // bash와 dash가 다르게 읽는다. dash에서는 뒤가 따로 실행된다.
            "cat a &>/dev/null touch b", "cat a &> /dev/null",
            // 명령을 숨긴다.
            "cat a; touch b", "cat a && touch b", "cat a || touch b", "cat a | tee b", "cat a\ntouch b", "cat a & touch b", "cat a |& tee b",
            "cat \$(touch b)", "cat `touch b`", "cat \"\$(touch b)\"", "cat \"`touch b`\"", "cat <(touch b)", "(touch b)", "{ touch b; }", "cat \$HOME", "cat \"\${a:=b}\"", "cat \$'a'",
            "cat a > b", "cat a >> b", "cat a >/dev/null2", "cat a>b", "cat <<< b", "cat a 2>b", "cat a \\\ntouch b", "cat 'a", "cat \"a", "cat a\rtouch b",
        ).forEach { assertEquals("Bash: $it", deny(it, "Read")?.substringBefore("\n("), it) }
    }

    @Test
    @DisplayName("Bash(앞부분 *)은 낱말 단위로 앞이 같은 명령을, 끝에 *가 없으면 똑같은 명령만 허용한다")
    fun matchesPrefix() {
        val allowed = "Edit\nBash(./gradlew *)\nBash(git status)\nBash(git diff *)"

        listOf("./gradlew", "./gradlew unitTest --tests 'a b'", "git status", "git diff", "git diff -- a && ./gradlew test 2>&1").forEach { assertNull(deny(it, allowed), it) }
        listOf("./gradlew2", "git status -s", "git difftool", "git push", "./gradlew test; curl a", "./gradlew test | tail -5", "cat a", "\"./gradlew test\"").forEach {
            assertEquals("Bash: $it", deny(it, allowed), it)
        }
        assertNull(deny("./gradlew test | tail -5", "$allowed\nRead"))
        assertNull(deny("curl a > b &", "Bash"))
        assertEquals("Bash: cat a", deny("cat a", ""))
    }

    @Test
    @DisplayName("파일 고치기는 Edit이나 Write가 있어야 하고, 모르는 도구는 막는다")
    fun checksOtherTools() {
        val patch = """{"tool_name":"apply_patch","tool_input":{"command":"*** Begin Patch"}}"""
        assertNull(deny.invoke(null, patch, "Edit"))
        assertNull(deny.invoke(null, patch, "Read\nWrite"))
        assertEquals("apply_patch", deny.invoke(null, patch, "Read\nBash"))
        assertEquals("spawn_agent", deny.invoke(null, """{"tool_name":"spawn_agent","tool_input":{}}""", "Read\nEdit\nBash"))
    }

    private fun deny(command: String, allowed: String): String? {
        val input = mapOf("cwd" to "/workspace", "hook_event_name" to "PreToolUse", "tool_name" to "Bash", "tool_input" to mapOf("command" to command))
        return deny.invoke(null, JsonMapper.builder().build().writeValueAsString(input), allowed) as String?
    }
}
