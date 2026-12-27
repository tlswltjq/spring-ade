package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.domain.SiteAddress
import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.Locale
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.tomcat.TomcatContextCustomizer
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.boot.web.server.Cookie
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.server.servlet.Session
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.core.AuthenticationException
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.savedrequest.DefaultSavedRequest
import org.springframework.security.web.savedrequest.HttpSessionRequestCache
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.web.util.HttpSessionMutexListener
import org.thymeleaf.spring6.view.ThymeleafViewResolver
import tools.jackson.databind.ObjectMapper

// 로그인이 있는 서버(ade.mode=app)의 문. GitHub로 로그인한 운영자의 요청만 받고, 바꾸는 요청은 CSRF token도 본다.
// 예외는 로그인하는 화면과 콜백, 화면의 CSS와 JavaScript, 서명을 따로 확인하는 webhook, 떴는지 보는 health뿐이다.
// 요청이 이 서버의 주소로 왔는지는 AppRequestFilter가 먼저 본다.
@Configuration(proxyBeanMethods = false)
@ConditionalOnAppMode
@EnableWebSecurity
class LoginSecurity(
    private val viewerSource: ViewerSource,
    private val objectMapper: ObjectMapper,
    // filter는 화면을 그리는 것보다 먼저 만들어진다. 쓸 때 찾는다.
    private val viewResolver: ObjectProvider<ThymeleafViewResolver>,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 로그인하기 전에 열려던 화면. 로그인한 뒤에 그리로 간다.
    private val requestCache = HttpSessionRequestCache().apply {
        setRequestMatcher(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/ui/**"))
    }

    @Bean
    fun loginFilterChain(http: HttpSecurity, gitHubLogin: GitHubLogin, sessionTokens: SessionViewerSource): SecurityFilterChain = http
        .authorizeHttpRequests {
            // 거절한 응답을 그리는 중이다.
            it.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, LOGIN, "/ui/*.css", "/ui/*.js", "/ui/*.svg", AppRequestFilter.HEALTH).permitAll()
                .requestMatchers(HttpMethod.POST, WEBHOOK).permitAll()
                .anyRequest().access { _, context -> AuthorizationDecision(viewerSource.findViewer(context.request) != null) }
        }
        .csrf { it.ignoringRequestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WEBHOOK)) }
        // 로그인하면 session의 id를 바꾸는 것은 Spring Security의 기본값이다. 로그인하기 전의 id를 심어 둔 사람은 쓰지 못한다.
        .oauth2Login {
            it.loginPage(LOGIN)
                .clientRegistrationRepository(InMemoryClientRegistrationRepository(gitHubLogin.registration))
                .authorizedClientRepository(sessionTokens)
                .tokenEndpoint { endpoint -> endpoint.accessTokenResponseClient(gitHubLogin.codeExchange) }
                .userInfoEndpoint { endpoint -> endpoint.userService(gitHubLogin) }
                .successHandler { request, response, _ -> response.sendRedirect(takeSavedPath(request, response)) }
                .failureHandler { _, response, e -> response.sendRedirect("$LOGIN?error=${reasonOf(e).code}") }
        }
        // POST /logout. session과 그 안의 GitHub token을 버린다.
        .logout { it.logoutSuccessUrl(LOGIN) }
        .requestCache { it.requestCache(requestCache) }
        .exceptionHandling {
            it.authenticationEntryPoint { request, response, _ -> askLogin(request, response) }
                .accessDeniedHandler { request, response, _ -> deny(request, response) }
        }
        .build()

    // 저장해 둔 요청에서 경로만 쓴다. Spring Security가 만든 주소는 proxy 뒤에서 http://로 시작한다. "/ui/"로 시작하는 것만 저장하므로 다른 사이트로 가지 않는다.
    private fun takeSavedPath(request: HttpServletRequest, response: HttpServletResponse): String {
        val saved: DefaultSavedRequest = requestCache.getRequest(request, response) as? DefaultSavedRequest ?: return "/"
        requestCache.removeRequest(request, response)
        return saved.requestURI + saved.queryString?.let { "?$it" }.orEmpty()
    }

    private fun reasonOf(e: AuthenticationException): ErrorCode {
        val reason: String? = (e as? OAuth2AuthenticationException)?.error?.errorCode
        // 종류만 적는다. 설명에는 GitHub의 답이 섞일 수 있다.
        log.warn("로그인하지 못했다: {}", reason ?: e.javaClass.simpleName)
        return if (reason == GitHubLogin.REFUSED) ErrorCode.LOGIN_REFUSED else ErrorCode.GITHUB_NOT_CONFIRMED
    }

    private fun askLogin(request: HttpServletRequest, response: HttpServletResponse) =
        if (isPage(request)) response.sendRedirect(LOGIN) else writeProblem(response, objectMapper, ErrorCode.LOGIN_REQUIRED)

    // CSRF token이 없거나 다르다. session이 끝나 token도 사라진 것이면 다시 로그인하게 한다.
    private fun deny(request: HttpServletRequest, response: HttpServletResponse) {
        val errorCode: ErrorCode = ErrorCode.UNTRUSTED_REQUEST
        if (viewerSource.findViewer(request) == null) return askLogin(request, response)
        if (!isPage(request)) return writeProblem(response, objectMapper, errorCode)
        response.status = errorCode.status.value()
        response.contentType = "${MediaType.TEXT_HTML_VALUE};charset=UTF-8"
        checkNotNull(viewResolver.getObject().resolveViewName("ui/error", Locale.KOREAN)).render(mapOf("detail" to errorCode.detail, "code" to errorCode.code), request, response)
    }

    private fun isPage(request: HttpServletRequest): Boolean = request.requestURI.let { it == "/" || it == "/ui" || it.startsWith("/ui/") || it == "/logout" }

    // 같은 session의 요청들이 한 줄로 서는 자리(WebUtils.getSessionMutex)를 session마다 하나 만든다.
    @Bean
    fun sessionMutex() = HttpSessionMutexListener()

    @Bean
    fun sessionCookie(siteAddress: SiteAddress): WebServerFactoryCustomizer<TomcatServletWebServerFactory> = WebServerFactoryCustomizer { factory ->
        factory.settings.session.apply {
            // session의 id를 주소에 넣지도, 주소에서 읽지도 않는다.
            setTrackingModes(setOf(Session.SessionTrackingMode.COOKIE))
            // 같은 이름의 컴퓨터에서 도는 다른 서버의 cookie와 겹치지 않게 한다. browser는 port를 가리지 않는다.
            cookie.name = "ADE_SESSION"
            cookie.httpOnly = true
            cookie.secure = siteAddress.isSecure
            cookie.sameSite = Cookie.SameSite.LAX
        }
        // redirect를 경로로만 보낸다. 앞의 proxy가 HTTPS를 맡으면 서버가 아는 자기 주소는 http라 browser가 엉뚱한 곳으로 간다.
        factory.addContextCustomizers(TomcatContextCustomizer { it.useRelativeRedirects = true })
    }

    companion object {
        const val LOGIN = "/login"

        // 요청을 보낸 것이 GitHub인지는 받는 쪽이 본문의 서명으로 본다.
        private const val WEBHOOK = "/webhooks/github"
    }
}
