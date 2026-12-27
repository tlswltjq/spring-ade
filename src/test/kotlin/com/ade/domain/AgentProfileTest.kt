package com.ade.domain

import com.ade.testAgent
import com.ade.testAnalyst
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class AgentProfileTest {
    @Test
    @DisplayName("읽기만 한다고 아는 도구뿐이면 작업을 맡지 못한다. 하나라도 모르는 도구가 있으면 맡는다")
    fun takesTaskWithWritingTools() {
        val reading: List<String> = listOf("Read", "Read(src/**)", "Grep", "Bash(git diff *)", "Bash(git log:*)", "Bash(ls)", "Bash(grep -rn *)", "Bash(git diff*)", "Read(a\u2028b)")
        assertFalse(testAgent(allowedTools = reading).takes(AgentWork.TASK))
        listOf(
            "Edit", "Edit(src/**)", "Write", "Bash", "Bash(*)", "Bash(./gradlew *)", "Bash(git commit *)", "Bash(git *)", "Bash(sed *)", "Bash(find *)", "Bash(cat * > *)", "Bash(ls; rm *)",
            "Bash(lsof *)", "Bash(git difftool *)", "mcp__files__write",
        ).forEach { assertTrue(testAgent(allowedTools = reading + it).takes(AgentWork.TASK), it) }
        AgentExecutor.entries.filter { it.work == AgentWork.TASK }.forEach { assertTrue(it.canChangeCode(it.defaultTools), it.name) }
    }

    @Test
    @DisplayName("코드를 쓰는 실행기의 기본 도구에는 읽기만 하는 git 명령이 있고, 그 실행기가 모두 알아듣는다")
    fun readsWithGitByDefault() {
        AgentExecutor.entries.filter { it.work == AgentWork.TASK }.forEach { executor ->
            assertTrue(executor.defaultTools.containsAll(listOf("log", "show", "ls-files", "blame").map { "Bash(git $it *)" }), executor.name)
            assertEquals(emptyList<String>(), executor.defaultTools.filterNot { executor.supports(it) }, executor.name)
        }
    }

    @Test
    @DisplayName("분석하는 에이전트는 도구와 상관없이 분석만 맡는다")
    fun takesAnalysis() {
        assertEquals(listOf(AgentWork.ANALYSIS), AgentWork.entries.filter { testAnalyst().takes(it) })
        assertEquals(listOf(AgentWork.TASK), AgentWork.entries.filter { testAgent().takes(it) })
    }
}
