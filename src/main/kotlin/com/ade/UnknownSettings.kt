package com.ade

import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.BindHandler
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.ConfigurationPropertySource
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.context.properties.source.ConfigurationPropertyState
import org.springframework.boot.context.properties.source.UnboundElementsSourceFilter
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

// 서버가 읽지 않는 이름이 ade.* 에 있으면 서버가 뜨지 않는다. 그대로 두면 오타가 난 설정이 없는 것이 되어, 예를 들어 checks를 잘못 적은 저장소에 검증 없이 PR을 연다.
@Configuration(proxyBeanMethods = false)
class UnknownSettings(
    environment: Environment,
) {
    init {
        val names: List<String> = find(environment)
        require(names.isEmpty()) { "모르는 설정입니다: ${names.joinToString()}. 이름에 오타가 없는지 확인해 주세요." }
    }

    companion object {
        // AdeProperties를 거치지 않고 @Value 등으로 바로 읽는 것.
        private val READ_DIRECTLY: Set<ConfigurationPropertyName> = listOf(
            "ade.worker.enabled", "ade.worker.interval", "ade.worker.initial-delay", "ade.worker.pull-request-interval", "ade.metrics.interval",
        ).map { ConfigurationPropertyName.of(it) }.toSet()

        // 이름만 돌려준다. 값은 자리를 잘못 적은 token일 수 있다. 환경 변수와 system property는 보지 않는다. ade.* 와 상관없는 ADE_* 도 있다.
        fun find(environment: Environment): List<String> = try {
            Binder.get(environment).bind("ade", Bindable.of(AdeProperties::class.java), NoUnboundElementsBindHandler(BindHandler.DEFAULT, UnboundElementsSourceFilter()))
            emptyList()
        } catch (e: BindException) {
            // 값의 모양이 틀린 것은 AdeProperties를 만들 때 알린다.
            (e.cause as? UnboundConfigurationPropertiesException)?.unboundProperties.orEmpty().map { it.name }
                .filter { name -> READ_DIRECTLY.none { it == name || name.isAncestorOf(it) } }.filter { !isReplaced(it, environment) }.map { it.toString() }
        }

        // 목록을 여러 곳에 적으면 앞서는 곳의 것만 쓴다. 쓰지 않는 목록의 나머지는 오타가 아니다. 예: 파일에 적은 저장소를 명령의 인자로 바꾸거나 비웠다.
        private fun isReplaced(name: ConfigurationPropertyName, environment: Environment): Boolean {
            val index: Int = (0 until name.numberOfElements).firstOrNull { name.isNumericIndex(it) } ?: return false
            val list: ConfigurationPropertyName = name.chop(index)
            val used: ConfigurationPropertySource? = ConfigurationPropertySources.get(environment).firstOrNull {
                it.getConfigurationProperty(list) != null || it.containsDescendantOf(list) == ConfigurationPropertyState.PRESENT
            }
            return used?.getConfigurationProperty(name) == null
        }
    }
}
