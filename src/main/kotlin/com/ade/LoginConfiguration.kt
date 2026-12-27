package com.ade

import com.ade.domain.InstallationPage
import com.ade.domain.LoginClient
import com.ade.domain.Operator
import com.ade.domain.SiteAddress
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

// 로그인에 쓰는 설정(ade.app)을 domain의 값으로 바꾼다. 빠졌거나 틀렸으면 서버가 뜨지 않는다. local로 바꿔 켜지도 않는다.
@Configuration(proxyBeanMethods = false)
@ConditionalOnAppMode
class LoginConfiguration {
    @Bean
    fun siteAddress(properties: AdeProperties): SiteAddress = SiteAddress(properties.app.baseUrl.orEmpty())

    @Bean
    fun loginClient(properties: AdeProperties): LoginClient = LoginClient(properties.app.clientId.orEmpty(), properties.app.clientSecret.orEmpty(), properties.app.webUrl)

    @Bean
    fun operator(properties: AdeProperties): Operator = Operator(properties.app.operatorId ?: 0)

    @Bean
    fun installationPage(properties: AdeProperties): InstallationPage = InstallationPage(properties.app.webUrl, properties.app.slug.orEmpty())

    // 점검(preflight)은 처음 것에서 멈추지 않고 모두 보여 준다.
    fun problems(properties: AdeProperties): List<String> = listOf<() -> Any>(
        { siteAddress(properties) }, { loginClient(properties) }, { operator(properties) }, { installationPage(properties) },
    ).mapNotNull { create ->
        try {
            create()
            null
        } catch (e: IllegalArgumentException) {
            e.message
        }
    }.distinct()
}
