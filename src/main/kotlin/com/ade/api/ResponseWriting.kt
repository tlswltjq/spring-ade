package com.ade.api

import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.MediaType
import tools.jackson.databind.ObjectMapper

// controller에 닿기 전에 filter가 쓰는 응답.

// 다른 사이트가 이 서버의 화면을 자기 화면에 끼워 넣고 버튼을 누르게 하지 못한다. 화면에 섞인 글이 실행되지도 않는다.
// formTarget은 form을 보내거나, 보낸 뒤에 옮겨 갈 수 있는 다른 사이트다. browser는 form이 거쳐 가는 redirect도 여기에 있는지 본다.
fun writeSecurityHeaders(response: HttpServletResponse, formTarget: String? = null) {
    val formAction: String = listOfNotNull("'self'", formTarget).joinToString(" ")
    response.setHeader(
        "Content-Security-Policy",
        "default-src 'none'; style-src 'self'; script-src 'self'; connect-src 'self'; img-src 'self'; form-action $formAction; base-uri 'none'; frame-ancestors 'none'",
    )
    response.setHeader("X-Content-Type-Options", "nosniff")
    // no-referrer로 두면 browser가 이 화면의 form에도 Origin을 null로 보내 LocalRequestFilter가 거절한다.
    response.setHeader("Referrer-Policy", "same-origin")
}

// ApiExceptionHandler의 응답과 같은 모양이다.
fun writeProblem(response: HttpServletResponse, objectMapper: ObjectMapper, errorCode: ErrorCode) {
    response.status = errorCode.status.value()
    response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
    objectMapper.writeValue(response.outputStream, ProblemResponse(errorCode.status.reasonPhrase, errorCode.status.value(), errorCode.detail, errorCode.code))
}
