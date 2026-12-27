package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpSession
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.security.core.Authentication
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.core.OAuth2AuthorizationException
import org.springframework.security.oauth2.core.OAuth2RefreshToken
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.util.WebUtils

// 로그인한 사람과 그 GitHub token을 서버의 session에서 찾는다. token은 여기에만 있다. session은 memory에만 두므로 로그아웃하거나 서버를 끄면 사라진다.
@Component
@ConditionalOnAppMode
class SessionViewerSource(
    private val gitHubLogin: GitHubLogin,
    private val clock: Clock,
) : ViewerSource, OAuth2AuthorizedClientRepository {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun findViewer(request: HttpServletRequest): Viewer? = (SecurityContextHolder.getContext().authentication?.principal as? LoggedInUser)?.viewer

    // GitHub에 닿지 않아 새로 받지 못했으면 GitHubUnavailableException이다. 다시 로그인할 일은 아니다.
    override fun findToken(request: HttpServletRequest): UserToken? {
        val session: HttpSession = request.getSession(false) ?: return null
        // 새로 받으면 앞의 두 token은 못 쓰게 된다. 같은 session의 요청 둘이 함께 새로 받지 않게 한다.
        synchronized(WebUtils.getSessionMutex(session)) {
            val login: OAuth2AuthorizedClient = session.getAttribute(ATTRIBUTE) as? OAuth2AuthorizedClient ?: return null
            // 기한이 없는 token에는 새로 받을 token도 없다.
            val refreshToken: OAuth2RefreshToken = login.refreshToken ?: return login.toUserToken()
            if (checkNotNull(login.accessToken.expiresAt).minus(MARGIN).isAfter(Instant.now(clock))) return login.toUserToken()
            val renewed: OAuth2AuthorizedClient? = renew(login, refreshToken)
            if (renewed == null) session.removeAttribute(ATTRIBUTE) else session.setAttribute(ATTRIBUTE, renewed)
            return renewed?.toUserToken()
        }
    }

    // GitHub가 거절했으면 null이다.
    private fun renew(login: OAuth2AuthorizedClient, refreshToken: OAuth2RefreshToken): OAuth2AuthorizedClient? = try {
        val answer: OAuth2AccessTokenResponse = gitHubLogin.refresh.getTokenResponse(OAuth2RefreshTokenGrantRequest(login.clientRegistration, login.accessToken, refreshToken))
        OAuth2AuthorizedClient(login.clientRegistration, login.principalName, answer.accessToken, answer.refreshToken)
    } catch (e: OAuth2AuthorizationException) {
        if (generateSequence<Throwable>(e) { it.cause }.any(::isTemporary)) throw GitHubUnavailableException("로그인의 token을 새로 받지 못했다", cause = e)
        log.info("GitHub가 로그인의 token을 새로 주지 않아 다시 로그인해야 한다: {}", e.error.errorCode)
        null
    }

    // 호출 한도에 걸리면 403이나 429다.
    private fun isTemporary(e: Throwable): Boolean = e is IOException || e is HttpServerErrorException || (e is HttpClientErrorException && e.statusCode.value() in setOf(403, 429))

    private fun OAuth2AuthorizedClient.toUserToken() = UserToken(accessToken.tokenValue)

    // 아래 셋은 로그인할 때 Spring Security가 부른다.
    @Suppress("UNCHECKED_CAST")
    override fun <T : OAuth2AuthorizedClient> loadAuthorizedClient(clientRegistrationId: String, principal: Authentication, request: HttpServletRequest): T? =
        request.getSession(false)?.getAttribute(ATTRIBUTE) as T?

    override fun saveAuthorizedClient(authorizedClient: OAuth2AuthorizedClient, principal: Authentication, request: HttpServletRequest, response: HttpServletResponse) =
        request.session.setAttribute(ATTRIBUTE, authorizedClient)

    override fun removeAuthorizedClient(clientRegistrationId: String, principal: Authentication, request: HttpServletRequest, response: HttpServletResponse) {
        request.getSession(false)?.removeAttribute(ATTRIBUTE)
    }

    companion object {
        private const val ATTRIBUTE = "ade.gitHubToken"

        // 요청을 처리하는 사이에 끝나지 않게 조금 먼저 새로 받는다.
        private val MARGIN: Duration = Duration.ofMinutes(1)
    }
}
