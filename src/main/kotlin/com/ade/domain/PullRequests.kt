package com.ade.domain

// GitHub의 PR. 호출은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface PullRequests {
    // 작업의 branch로 연 PR의 주소. 닫혔거나 병합된 PR도 찾는다. 없으면 null이다.
    fun find(task: Task): String?

    // 작업의 branch에서 기준 branch로 PR을 열고 주소를 돌려준다. GitHub가 거절하면 PullRequestRejectedException이다. 다시 해도 같다.
    fun open(task: Task, title: String, body: String): String
}
