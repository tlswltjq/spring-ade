package com.ade.api.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ReturnLinkTest {
    @Test
    @DisplayName("작업을 연 화면의 상태와 쪽을 지키고 그 줄로 돌아간다. 거절된 이유는 가져오지 않는다")
    fun remembersList() {
        assertEquals("검토 중 목록으로 /ui/tasks?repo=octo%2Fshop&stage=REVIEW&page=2#tsk_1", before("/ui/tasks?repo=octo%2Fshop&stage=REVIEW&page=2"))
        assertEquals("작업 목록으로 /ui/projects/prj_1/tasks?page=3#tsk_1", before("/ui/projects/prj_1/tasks?page=3"))
        assertEquals("프로젝트 목록으로 /ui/projects#tsk_1", before("/ui/projects"))
        assertEquals("할 일로 /ui/inbox#tsk_1", before("/ui/inbox?error=ADE-007"))
        assertEquals("프로젝트 개요로 /ui/projects/prj_1#tsk_1", before("/ui/projects/prj_1"))
        assertEquals("PR 목록으로 /ui/projects/prj_1/pulls#tsk_1", before("/ui/projects/prj_1/pulls"))
        assertEquals("이슈로 /ui/projects/prj_1/issues/12#tsk_1", before("/ui/projects/prj_1/issues/12"))
        assertEquals("목표로 /ui/projects/prj_1/goals/goal_1#tsk_1", before("/ui/projects/prj_1/goals/goal_1"))
    }

    @Test
    @DisplayName("거절된 화면은 주소로 다시 열 수 없으므로 그 앞의 화면으로 돌아간다")
    fun skipsRejectedScreens() {
        assertEquals("이슈로 /ui/projects/prj_1/issues/12#tsk_1", before("/ui/projects/prj_1/issues/12/tasks"))
        assertEquals("질문으로 /ui/inquiries/3#tsk_1", before("/ui/inquiries/3/answer"))
        assertEquals("분석으로 /ui/analyses/ana_1#tsk_1", before("/ui/analyses/ana_1/proposals/1/accept"))
    }

    @Test
    @DisplayName("다른 작업의 상세에서 건너오면 처음 떠난 목록과 거기서 누른 줄을 이어받는다")
    fun inheritsFromDetail() {
        val first: ReturnLink = checkNotNull(ReturnLink.of("/ui/tasks?repo=octo%2Fshop&stage=WAITING#tsk_9"))
        assertEquals("대기 중 목록으로 /ui/tasks?repo=octo%2Fshop&stage=WAITING#tsk_9", before(first.detailOf("tsk_9")))
        assertNull(before("/ui/tasks/tsk_9"))
        assertNull(before("/ui/tasks/tsk_9?back=https%3A%2F%2Fevil.example%2Fui%2Ftasks"))
    }

    @Test
    @DisplayName("다른 사이트에서 왔거나 읽을 수 없는 Referer는 보지 않는다")
    fun ignoresOtherSites() {
        listOf(null, "", "https://evil.example/ui/tasks", "http://ade.example:81/ui/tasks", "http://ade.example@evil.example/ui/tasks", "http://ade.example/ui/{x}", "about:blank", "http://ade.example").forEach {
            assertNull(ReturnLink.before(it, HOST, "tsk_1"), it)
        }
        assertNull(ReturnLink.before("http://ade.example/ui/tasks", host = null, "tsk_1"))
    }

    @Test
    @DisplayName("돌아갈 주소로 밖의 주소와 /ui 밖의 주소, 숨긴 글자, 작업의 목록이 아닌 화면을 받지 않는다")
    fun rejectsUnknownAddresses() {
        listOf(
            "https://evil.example/ui/tasks", "//evil.example/ui/tasks", "/\\evil.example", "/ui/\\evil.example", "javascript:alert(1)", " /ui/tasks", "/ui/tasks\n", "/ui/tasks\r\nX: 1", "/ui/ta\tsks", "/ui/tasks\u0000",
            "/ui//evil.example", "/ui/../logout", "/ui/./tasks", "/ui/tasks/..", "/ui/%2e%2e/logout", "/ui/..%2Flogout", "/ui/%2F%2Fevil.example", "/ui/tasks?x=%0d%0aX", "/ui/tasks?x=%5C", "/ui/tasks?x=%", "/ui/tasks?{x}",
            "/logout", "/tasks", "/ui", "/uix/tasks", "", "/ui/tasks?x=" + "a".repeat(1000), "/ui/tasks?" + "%2F".repeat(100_000),
        ).forEach {
            assertNull(ScreenPath.of(it), it.take(60))
            assertNull(ReturnLink.of(it), it.take(60))
        }
        listOf(null, "/ui/agents", "/ui/tasks/tsk_1", "/ui/tasks/tsk_1/retry", "/ui/projects/prj_1/settings").forEach { assertNull(ReturnLink.of(it), it) }
    }

    private fun before(path: String): String? = ReturnLink.before("http://$HOST$path", HOST, "tsk_1")?.let { "${it.label} ${it.href}" }

    companion object {
        private const val HOST = "ade.example"
    }
}
