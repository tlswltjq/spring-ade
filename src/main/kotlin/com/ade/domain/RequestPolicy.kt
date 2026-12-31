package com.ade.domain

// 댓글("/ade")로 일을 시킬 수 있는 사람. 설정에서 만든다(AdeConfiguration).
class RequestPolicy(
    private val mode: AdeMode,
    // ade.mode=app에서 로그인할 수 있는 한 사람. GitHub의 숫자 id다.
    private val operatorId: Long? = null,
) {
    // 저장소에 권한이 있어야 하고, app이면 그 가운데 운영자 본인이어야 한다. 누구인지 모르면 받지 않는다.
    fun accepts(author: IssueAuthor): Boolean = author.trusted && (mode == AdeMode.LOCAL || isOperator(author.id))

    // GitHub의 숫자 id가 운영자의 것인지. 누구인지 모르면 아니다.
    fun isOperator(userId: Long?): Boolean = operatorId != null && userId == operatorId
}
