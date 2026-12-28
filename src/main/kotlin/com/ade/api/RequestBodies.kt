package com.ade.api

import org.springframework.context.annotation.Configuration
import org.springframework.http.converter.HttpMessageConverters
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

// 요청 본문에 모르는 이름이 있으면 400이다. 그대로 두면 "instruction"을 잘못 적은 작업이 지시 없이 이슈 전체를 고친다.
// 정수를 적을 곳에 소수를 적어도 400이다. 그대로 두면 이슈 1.9를 이슈 1로 읽는다.
// 요청에만 쓴다. agent와 GitHub의 출력에는 모르는 이름이 늘어날 수 있다.
@Configuration(proxyBeanMethods = false)
class RequestBodies(
    private val jsonMapper: JsonMapper,
) : WebMvcConfigurer {
    override fun configureMessageConverters(builder: HttpMessageConverters.ServerBuilder) {
        builder.withJsonConverter(JacksonJsonHttpMessageConverter(jsonMapper.rebuild().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build()))
    }
}
