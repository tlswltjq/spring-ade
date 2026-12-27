package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.domain.LOCAL_NAMES
import com.ade.domain.LoginClient
import com.ade.domain.SiteAddress
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper

// 로그인이 있는 서버(ade.mode=app)에서 요청이 ade.app.base-url의 주소로 왔는지 본다. local의 LocalRequestFilter를 대신한다.
// 로그인으로 보내거나 거절하는 응답에도 header가 붙게 LoginSecurity보다 먼저 돈다. 누가 보냈는지는 거기서 session과 CSRF token으로 본다.
@Component
@ConditionalOnAppMode
@Order(SecurityFilterProperties.DEFAULT_FILTER_ORDER - 1)
class AppRequestFilter(
    private val siteAddress: SiteAddress,
    private val loginClient: LoginClient,
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        // 저장소를 연결하는 버튼이 GitHub로 옮겨 간다.
        writeSecurityHeaders(response, formTarget = loginClient.webUrl)
        // X-Forwarded-Host는 보지 않는다. 다른 사이트가 자기 이름을 이 서버의 주소로 바꿔 두어도(DNS rebinding) Host에는 그 이름이 온다.
        if (siteAddress.isHost(request.getHeader(HttpHeaders.HOST)) || isHealthCheck(request)) {
            chain.doFilter(request, response)
        } else {
            writeProblem(response, objectMapper, ErrorCode.UNTRUSTED_REQUEST)
        }
    }

    // 이 컴퓨터의 다른 프로그램이 proxy를 거치지 않고 서버가 떴는지 본다(deploy/install.sh).
    private fun isHealthCheck(request: HttpServletRequest): Boolean = request.requestURI == HEALTH && request.serverName.lowercase() in LOCAL_NAMES

    companion object {
        const val HEALTH = "/actuator/health"
    }
}
