package com.ade

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration

// Spring Boot가 스스로 켜는 로그인은 쓰지 않는다. 로그인은 ade.mode=app일 때만 LoginSecurity가 켠다.
@SpringBootApplication(exclude = [ServletWebSecurityAutoConfiguration::class, ManagementWebSecurityAutoConfiguration::class])
class AdeApplication

fun main(args: Array<String>) {
    runApplication<AdeApplication>(*args)
}
