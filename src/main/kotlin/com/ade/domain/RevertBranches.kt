package com.ade.domain

// 병합한 것을 되돌리는 branch를 만든다.
interface RevertBranches {
    // 기준 branch의 지금에서 mergeCommit이 바꾼 것만 되돌린 commit을 만들어 branch에 push한다. 서버만 쓰는 branch라 이미 있으면 덮어쓴다.
    // GitHub에 닿지 않으면 GitHubUnavailableException이다.
    fun push(repository: RepositoryRef, baseBranch: String, mergeCommit: String, branch: String, message: String): RevertPush
}

sealed interface RevertPush {
    data object Pushed : RevertPush

    // 다시 해도 같다. 예: 그 뒤의 commit과 충돌한다.
    class Failed(val reason: String) : RevertPush
}
