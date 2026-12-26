package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class GitHubSiteTest {
    private val site = GitHubSite("http://localhost:8091")

    @Test
    @DisplayName("이슈, PR, commit, 파일의 주소를 설정한 GitHub에서 만든다. 파일 이름의 특수한 글자는 바꿔 적는다")
    fun buildsAddresses() {
        assertEquals("http://localhost:8091/octo/sample/issues/12", site.issue("octo/sample", 12))
        assertEquals("http://localhost:8091/octo/sample/pull/3", site.pullRequest("octo/sample", 3))
        assertEquals("http://localhost:8091/octo/sample/commit/abc", site.commit("octo/sample", "abc"))
        assertEquals("http://localhost:8091/octo/sample/blob/abc/docs/a%23b.md", site.file("octo/sample", "abc", "docs/a#b.md"))
    }
}
