package com.ade.domain

// 서버가 만드는 커밋의 작성자. GitHub는 email로 계정을 찾아 표시한다.
class CommitAuthor(
    val name: String,
    val email: String,
) {
    companion object {
        // GitHub 계정에 연결되지 않는 작성자. GitHub App이 없는 서버가 쓰고, 예전에는 모든 서버가 썼다. 그때 만든 커밋이 열린 PR에 남아 있을 수 있다.
        val UNLINKED = CommitAuthor("spring-ade", "ade@localhost")
    }
}

fun interface CommitAuthors {
    // 그 저장소에 커밋할 때 쓸 작성자. GitHub에 연결할 수 없으면 GitHubUnavailableException을 던진다.
    fun find(repository: RepositoryRef): CommitAuthor

    // 서버가 만든 커밋의 email 전부. 사람의 커밋과 구분할 때 쓴다.
    fun findEmails(repository: RepositoryRef): Set<String> = setOf(CommitAuthor.UNLINKED.email, find(repository).email)
}
