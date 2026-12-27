package com.ade.api

import com.ade.ConditionalOnLocalMode
import com.ade.domain.LOCAL_NAMES
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper

// ade.mode=local의 서버에는 로그인이 없고 127.0.0.1에서만 듣는다. 하지만 이 컴퓨터의 browser로 연 다른 사이트도 127.0.0.1로 요청을 보낼 수 있다. 그런 요청을 막는다.
// 화면, API, actuator에 모두 적용한다. browser가 아닌 프로그램(curl 등)은 아래의 header를 붙이지 않아 그대로 된다.
// 로그인이 있는 서버는 AppRequestFilter와 LoginSecurity가 맡는다.
@Component
@ConditionalOnLocalMode
class LocalRequestFilter(
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        writeSecurityHeaders(response)
        if (isLocal(request) && (request.method in READ_METHODS || !isFromOtherSite(request))) {
            chain.doFilter(request, response)
        } else {
            writeProblem(response, objectMapper, ErrorCode.FOREIGN_REQUEST)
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

    companion object {
        private val READ_METHODS: Set<String> = setOf(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS).map { it.name() }.toSet()
    }
}
