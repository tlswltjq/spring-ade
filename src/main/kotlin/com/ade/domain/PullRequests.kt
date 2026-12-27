package com.ade.domain

// GitHub의 PR. 호출은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface PullRequests {
    // 작업의 branch로 연 PR의 주소. 닫혔거나 병합된 PR도 찾는다. 없으면 null이다.
    fun find(task: Task): String?

    // 작업의 branch에서 기준 branch로 PR을 열고 주소를 돌려준다. GitHub가 거절하면 PullRequestRejectedException이다. 다시 해도 같다.
    fun open(task: Task, title: String, body: String): String

    // 지금의 PR을 읽는다.
    fun read(repository: RepositoryRef, number: Int): PullRequestSnapshot

    // PR의 commit 가운데 서버가 만들지 않은 것의 수. 기준 branch를 합친 commit은 세지 않는다.
    fun countPersonCommits(repository: RepositoryRef, number: Int): Int
}
