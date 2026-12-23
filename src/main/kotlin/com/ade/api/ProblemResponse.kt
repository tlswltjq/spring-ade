package com.ade.api

// 오류 응답 본문. RFC 9457(Problem Details)의 필드에 code를 더했다. application/problem+json으로 보낸다.
// Spring의 ProblemDetail을 그대로 돌려주면 Spring이 instance에 요청 경로를 채운다. instance를 싣지 않으려고 따로 둔다.
class ProblemResponse(
    val title: String,
    val status: Int,
    val detail: String,
    // 오류의 종류. ErrorCode에 모여 있다.
    val code: String,
) {
    // 오류 종류마다 문서 주소를 두지 않는다. RFC가 그런 경우에 쓰라고 정한 값이다.
    val type: String = "about:blank"
}
