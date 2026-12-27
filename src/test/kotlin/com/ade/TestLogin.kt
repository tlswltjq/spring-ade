package com.ade

import com.ade.api.AppRequestFilter
import com.ade.api.ViewerSource
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.PropertySource
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.util.matcher.RequestMatcher

// 진짜 로그인 없이 로그인한 사람을 정한다. @Import로 넣는다. 로그인과 CSRF, 주소의 확인은 하지 않는다. 그것은 LoginTest가 본다.
@Primary
@PropertySource("classpath:test-login.properties")
@TestConfiguration
class TestLogin : ViewerSource {
    @Volatile
    var viewer: Viewer? = null

    @Volatile
    var token: UserToken? = UserToken("user-token")

    override fun findViewer(request: HttpServletRequest): Viewer? = viewer

    override fun findToken(request: HttpServletRequest): UserToken? = token

    // LoginSecurity의 것보다 앞서 모든 요청을 맡는다.
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @ConditionalOnAppMode
    fun openFilterChain(http: HttpSecurity): SecurityFilterChain = http.securityMatcher(RequestMatcher { true }).csrf { it.disable() }.authorizeHttpRequests { it.anyRequest().permitAll() }.build()

    @Bean
    @ConditionalOnAppMode
    fun noAddressCheck(filter: AppRequestFilter) = FilterRegistrationBean(filter).apply { isEnabled = false }
}
