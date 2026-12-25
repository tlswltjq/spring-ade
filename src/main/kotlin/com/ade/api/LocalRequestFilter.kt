package com.ade.api

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper

// 이 서버에는 로그인이 없고 127.0.0.1에서만 듣는다. 하지만 이 컴퓨터의 browser로 연 다른 사이트도 127.0.0.1로 요청을 보낼 수 있다. 그런 요청을 막는다.
// 화면, API, actuator에 모두 적용한다. browser가 아닌 프로그램(curl 등)은 아래의 header를 붙이지 않아 그대로 된다.
@Component
class LocalRequestFilter(
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        // 다른 사이트가 이 서버의 화면을 자기 화면에 끼워 넣고 버튼을 누르게 하지 못한다. 화면에 섞인 글이 실행되지도 않는다.
        response.setHeader("Content-Security-Policy", CONTENT_SECURITY_POLICY)
        response.setHeader("X-Content-Type-Options", "nosniff")
        // no-referrer로 두면 browser가 이 화면의 form에도 Origin을 null로 보내 아래에서 거절된다.
        response.setHeader("Referrer-Policy", "same-origin")
        if (isLocal(request) && (request.method in READ_METHODS || !isFromOtherSite(request))) {
            chain.doFilter(request, response)
        } else {
            reject(response)
        }
    }

    // 다른 사이트가 자기 이름을 127.0.0.1로 바꿔 두면(DNS rebinding) browser는 같은 사이트로 여겨 응답까지 읽게 한다. 그때 Host에는 그 사이트의 이름이 온다.
    private fun isLocal(request: HttpServletRequest): Boolean = request.serverName.lowercase() in LOCAL_NAMES

    // browser가 붙이고, 화면의 JavaScript는 바꿀 수 없는 header로 안다. Sec-Fetch-Site가 없는 옛 browser도 Origin은 붙인다.
    private fun isFromOtherSite(request: HttpServletRequest): Boolean {
        val site: String? = request.getHeader("Sec-Fetch-Site")
        val origin: String? = request.getHeader(HttpHeaders.ORIGIN)
        // none은 사람이 주소창이나 즐겨찾기로 직접 연 것이다.
        return (site != null && site != "same-origin" && site != "none") || (origin != null && origin != "http://${request.getHeader(HttpHeaders.HOST)}")
    }

    private fun reject(response: HttpServletResponse) {
        val errorCode: ErrorCode = ErrorCode.FOREIGN_REQUEST
        response.status = errorCode.status.value()
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        objectMapper.writeValue(response.outputStream, ProblemResponse(errorCode.status.reasonPhrase, errorCode.status.value(), errorCode.detail, errorCode.code))
    }

    companion object {
        private val LOCAL_NAMES: Set<String> = setOf("localhost", "127.0.0.1", "[::1]")
        private val READ_METHODS: Set<String> = setOf(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS).map { it.name() }.toSet()
        private const val CONTENT_SECURITY_POLICY =
            "default-src 'none'; style-src 'self'; script-src 'self'; connect-src 'self'; img-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'"
    }
}
