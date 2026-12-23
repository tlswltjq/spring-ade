package com.ade.domain

// agent가 고친 파일을 PR로 내보낸다. 구현은 storage에 둔다(#6).
interface ChangePublisher {
    // 바뀐 파일을 commit하고 작업의 branch에 push한다. 바뀐 파일이 없으면 아무것도 하지 않고 false다.
    fun push(task: Task): Boolean

    // 작업의 branch로 PR을 열고 주소를 돌려준다. checks는 통과한 검증이다. 비어 있으면 검증 없이 넘어온 것이고, 그 사실을 PR 본문에 적는다.
    fun openPullRequest(task: Task, agentResponse: String?, checks: List<CheckRun>): String
}
