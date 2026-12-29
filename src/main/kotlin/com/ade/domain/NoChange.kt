package com.ade.domain

import java.time.Instant

// 바꿀 것이 없다(NO_CHANGES)며 끝난 것을 서버가 어디까지 확인했는지.
class NoChange(
    val result: NoChangeResult,
    // 서버가 무엇을 확인했거나 확인하지 못했는지.
    val note: String,
    // 에이전트가 적은 이유. 읽지 못했으면 없다.
    val reason: String? = null,
    // agent가 근거로 든 것 가운데 시작한 commit에 정말 있는 것. "경로:줄 설명"이다.
    val evidence: List<String> = emptyList(),
    // 끝난 것으로 한 사람의 GitHub 이름. 로그인이 없는 서버에서 했으면 없다.
    val acceptedBy: String? = null,
    // ACCEPTED일 때만 있다.
    val acceptedAt: Instant? = null,
) {
    companion object {
        const val MAX_REASON_LENGTH = 4000

        // 화면과 GitHub의 댓글, Goal이 같은 말을 쓴다.
        fun describe(result: NoChangeResult): String = when (result) {
            NoChangeResult.CONFIRMED -> "에이전트가 이미 구현되어 있다고 판단했습니다. 근거로 제시한 파일이 있고 해당 파일의 검증 명령도 통과했습니다. 이슈의 요구 사항을 모두 충족하는지는 확인하지 않았습니다."
            NoChangeResult.UNCHECKED -> "에이전트가 이미 구현되어 있다고 판단했습니다. 근거로 제시한 파일은 있지만 해당 파일에 맞는 검증 명령이 없어 동작을 확인하지 못했습니다."
            NoChangeResult.EXPLAINED -> "에이전트가 코드를 변경하지 않고 답변만 작성했습니다. 답변이 맞는지는 서버가 확인할 수 없습니다."
            NoChangeResult.UNCONFIRMED -> "정말 변경할 내용이 없는지 확인하지 못했습니다."
            NoChangeResult.ACCEPTED -> "담당자가 확인하고 완료로 처리했습니다."
        }
    }
}

enum class NoChangeResult(
    // 이 작업을 기다리는 작업을 시작해도 되는지. false인 것은 TaskSql.UNDECIDED와 같아야 한다.
    val opensFollowers: Boolean,
) {
    // 이미 되어 있다고 한다. 근거로 든 파일이 있고, 거기에 맞는 검증이 통과했다.
    CONFIRMED(true),

    // 이미 되어 있다고 한다. 근거로 든 것은 모두 있지만 맞는 검증이 없다.
    UNCHECKED(true),

    // 묻거나 조사하는 이슈에 글로 답했다.
    EXPLAINED(false),

    // 확인하지 못했다. 까닭을 적지 않았거나, 근거로 든 것이 없거나, 지어낸 것이 섞였는데 통과한 검증이 없거나, 검증이 실패했거나, agent도 확실하지 않다고 했다.
    UNCONFIRMED(false),

    // EXPLAINED나 UNCONFIRMED인 것을 사람이 끝난 것으로 했다.
    ACCEPTED(true),
}
