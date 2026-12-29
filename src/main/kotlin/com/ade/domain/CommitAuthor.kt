package com.ade.domain

// 서버가 만드는 커밋의 작성자. GitHub는 email로 계정을 찾아 표시한다.
class CommitAuthor(
    val name: String,
    val email: String,
) {
    companion object {
        // GitHub 계정에 연결되지 않는 작성자. 예전에는 모든 서버가 썼고, 그때 만든 커밋이 열린 PR에 남아 있을 수 있다.
        val UNLINKED = CommitAuthor("spring-ade", "ade@localhost")
    }
}

interface CommitAuthors {
    // 그 저장소에 커밋할 때 쓸 작성자. 언제나 isOurs가 true인 것을 돌려준다.
    fun find(repository: RepositoryRef): CommitAuthor

    // 서버가 만든 커밋의 email인지. 사람의 커밋과 구분할 때 쓴다. GitHub를 호출하지 않는다.
    fun isOurs(email: String?): Boolean
}

// GitHub App이 없는 서버(ade.mode=local)의 작성자. 연결할 봇 계정이 없다.
class UnlinkedCommitAuthors : CommitAuthors {
    override fun find(repository: RepositoryRef): CommitAuthor = CommitAuthor.UNLINKED

    override fun isOurs(email: String?): Boolean = email == CommitAuthor.UNLINKED.email
}
