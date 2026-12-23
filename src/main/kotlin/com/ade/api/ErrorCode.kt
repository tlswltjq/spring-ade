package com.ade.api

import org.springframework.http.HttpStatus

// 서버가 돌려주는 오류 코드의 전체 목록. 한번 내보낸 코드의 뜻은 바꾸지 않는다.
// detail은 고정 문구다. 입력값이나 예외 메시지를 넣지 않는다.
enum class ErrorCode(
    val code: String,
    val status: HttpStatus,
    val detail: String,
) {
    // repo, issue, scope, instruction 가운데 형식이 틀린 값이 있다.
    INVALID_TASK_REQUEST(
        "ADE-001",
        HttpStatus.BAD_REQUEST,
        "repo는 owner/name, issue는 1 이상의 정수여야 합니다. " +
            "scope는 영문 소문자, 숫자, -로 50자까지, instruction은 비어 있지 않은 4000자까지입니다.",
    ),
    // 설정(ade.repositories)에 없는 저장소다.
    REPOSITORY_NOT_ALLOWED("ADE-002", HttpStatus.UNPROCESSABLE_CONTENT, "작업을 맡길 수 있는 저장소가 아닙니다."),
    TASK_NOT_FOUND("ADE-003", HttpStatus.NOT_FOUND, "작업이 없습니다."),
    // 접수하는 동안 같은 이슈와 범위의 다른 작업이 연달아 끝났다. 다시 요청하면 된다.
    TASK_SUBMIT_CONFLICT("ADE-004", HttpStatus.CONFLICT, "같은 이슈의 작업 상태가 바뀌는 중입니다. 다시 요청해 주세요."),
    // 같은 이슈와 범위의 작업이 다른 instruction으로 진행 중이다. 그 작업이 끝난 뒤 맡기거나 scope를 다르게 적는다.
    TASK_INSTRUCTION_CONFLICT("ADE-005", HttpStatus.CONFLICT, "같은 이슈와 범위의 작업이 다른 지시로 진행 중입니다."),

    // Spring이 컨트롤러에 닿기 전에 거절한 요청(깨진 JSON, 없는 경로, 지원하지 않는 메서드 등). 상태 코드는 Spring이 정한 것을 쓴다.
    REQUEST_REJECTED("ADE-900", HttpStatus.BAD_REQUEST, "요청을 처리할 수 없습니다. 주소, 메서드, 본문 형식을 확인해 주세요."),

    // 예상하지 못한 오류. 원인은 응답에 싣지 않고 로그에만 남긴다.
    INTERNAL_ERROR("ADE-999", HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다."),
}
