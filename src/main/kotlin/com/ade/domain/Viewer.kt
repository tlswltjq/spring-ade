package com.ade.domain

// 로그인한 사람(ade.mode=app). 화면과 API가 application에 넘긴다.
class Viewer(
    val userId: UserId,
    val workspaceId: WorkspaceId,
    val gitHubUserId: Long,
    // GitHub의 이름. 바뀔 수 있어 보여 주는 데만 쓴다.
    val login: String,
)

@JvmInline
value class UserId(val value: String)

// 로그인한 사람의 GitHub token. 그 사람이 볼 수 있는 것을 확인하는 데만 쓴다. session에만 두고 DB와 로그에 남기지 않는다.
class UserToken(val value: String) {
    override fun toString(): String = "UserToken"
}
