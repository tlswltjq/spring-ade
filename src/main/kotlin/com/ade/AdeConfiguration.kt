package com.ade

import com.ade.domain.TargetRepositories
import com.ade.domain.TargetRepository
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

// 설정값을 domain이 쓰는 값으로 바꿔 bean으로 올린다. 설정 class(AdeProperties)는 이 밖으로 넘기지 않는다.
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AdeProperties::class)
class AdeConfiguration {
    @Bean
    fun targetRepositories(properties: AdeProperties): TargetRepositories =
        TargetRepositories(properties.repositories.map { TargetRepository(it.name, it.baseBranch) })
}
