package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.LogIn
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.LoginClient
import com.ade.domain.LoginExpiredException
import com.ade.domain.LoginRefusedException
import com.ade.domain.SiteAddress
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import java.net.http.HttpClient
import java.time.Duration
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.converter.FormHttpMessageConverter
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.ClientAuthenticationMethod
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter
import org.springframework.security.oauth2.core.user.OAuth2User
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

// GitHub App으로 로그인하는 방법. 순서(state, PKCE, code를 token으로 바꾸기)는 Spring Security가 맡는다.
// https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/generating-a-user-access-token-for-a-github-app
@Component
@ConditionalOnAppMode
class GitHubLogin(
    loginClient: LoginClient,
    siteAddress: SiteAddress,
    private val logIn: LogIn,
) : OAuth2UserService<OAuth2UserRequest, OAuth2User> {
    val registration: ClientRegistration = ClientRegistration.withRegistrationId("github")
        .clientName("GitHub")
        .clientId(loginClient.clientId)
        .clientSecret(loginClient.clientSecret)
        .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        // proxy 뒤의 서버는 자기가 https로 열린 줄 모른다. 요청의 주소로 만들지 않고 설정의 것을 적는다.
        .redirectUri("${siteAddress.url}$CALLBACK_PATH")
        .authorizationUri("${loginClient.webUrl}/login/oauth/authorize")
        .tokenUri("${loginClient.webUrl}/login/oauth/access_token")
        // App의 설정에서 token의 기한을 꺼 두었어도 기한(8시간)과 새로 받을 token이 있는 것을 받는다. 권한과는 상관없다.
        .scope("offline_access")
        .build()

    // GitHub가 답하지 않아도 로그인하는 요청이 끝없이 기다리지 않는다.
    private val restClient: RestClient = RestClient.builder()
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build()).apply { setReadTimeout(TIMEOUT) })
        .configureMessageConverters { it.addCustomConverter(FormHttpMessageConverter()).addCustomConverter(OAuth2AccessTokenResponseHttpMessageConverter()) }
        .build()

    val codeExchange: OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> = RestClientAuthorizationCodeTokenResponseClient().also { it.setRestClient(restClient) }

    val refresh: OAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> = RestClientRefreshTokenTokenResponseClient().also { it.setRestClient(restClient) }

    // code를 token으로 바꾼 뒤에 불린다. 여기서 예외가 나면 로그인되지 않는다.
    override fun loadUser(request: OAuth2UserRequest): OAuth2User = try {
        LoggedInUser(logIn.execute(UserToken(request.accessToken.tokenValue)))
    } catch (e: LoginRefusedException) {
        throw OAuth2AuthenticationException(OAuth2Error(REFUSED), e)
    } catch (e: LoginExpiredException) {
        throw OAuth2AuthenticationException(OAuth2Error("token_rejected"), e)
    } catch (e: GitHubUnavailableException) {
        throw OAuth2AuthenticationException(OAuth2Error("github_unavailable"), e)
    } catch (e: IllegalStateException) {
        // GitHub가 거절했다. 로그인을 처음부터 다시 하게 한다.
        throw OAuth2AuthenticationException(OAuth2Error("github_refused"), e)
    }

    companion object {
        const val START_PATH = "/oauth2/authorization/github"
        const val CALLBACK_PATH = "/login/oauth2/code/github"

        // 운영자가 아니다.
        const val REFUSED = "not_operator"
        private val TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}

// session에 두는 로그인한 사람. token은 여기에 없다(SessionViewerSource).
class LoggedInUser(val viewer: Viewer) : OAuth2User {
    override fun getName(): String = viewer.userId.value

    override fun getAttributes(): Map<String, Any> = emptyMap()

    override fun getAuthorities(): Collection<GrantedAuthority> = emptyList()

    override fun toString(): String = "LoggedInUser(${viewer.userId.value})"
}
