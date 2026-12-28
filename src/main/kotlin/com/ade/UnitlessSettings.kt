package com.ade

import java.time.Duration
import org.springframework.boot.context.properties.bind.BindContext
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.BindHandler
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.util.unit.DataSize

// ade.* 의 시간이나 크기를 단위 없이 적으면 서버가 뜨지 않는다. 그대로 두면 Spring이 1000분의 1초와 byte로 읽어, 두 시간이라고 적은 outage-limit이 2ms가 된다.
// 0은 어느 단위로든 같아 받는다. "보지 않는다"는 뜻으로 적는 설정(min-free-disk)이 있다.
@Configuration(proxyBeanMethods = false)
class UnitlessSettings(
    environment: Environment,
) {
    init {
        val found: List<UnitlessSetting> = find(environment)
        require(found.isEmpty()) { "단위를 적지 않은 설정입니다: ${found.joinToString { "${it.name}(예: ${it.example})" }}. 숫자 뒤에 단위를 붙여 주세요." }
    }

    companion object {
        // AdeProperties를 거치지 않고 @Value나 @Scheduled로 바로 읽는 시간.
        private val READ_DIRECTLY: List<String> = listOf("ade.worker.interval", "ade.worker.initial-delay", "ade.worker.pull-request-interval", "ade.metrics.interval")
        private val EXAMPLES: Map<Class<*>, String> = mapOf(Duration::class.java to "30s, 15m, 2h", DataSize::class.java to "500MB, 5GB")
        private val NUMBER = Regex("[+-]?[0-9]+")

        // 이름과 적는 예만 돌려준다. 값은 자리를 잘못 적은 것일 수 있다.
        fun find(environment: Environment): List<UnitlessSetting> {
            val bound: MutableList<UnitlessSetting> = mutableListOf()
            val handler = object : BindHandler {
                override fun onSuccess(name: ConfigurationPropertyName, target: Bindable<*>, context: BindContext, result: Any): Any {
                    val example: String? = EXAMPLES[target.type.resolve()]
                    val written: Any? = context.configurationProperty?.value
                    // 적은 그대로라 ${...}가 들어 있을 수 있다.
                    if (example != null && written != null && isUnitless(environment.resolvePlaceholders(written.toString()))) bound += UnitlessSetting(name.toString(), example)
                    return result
                }
            }
            try {
                Binder.get(environment).bind("ade", Bindable.of(AdeProperties::class.java), handler)
            } catch (e: BindException) {
                // 값의 모양이 틀린 것은 AdeProperties를 만들 때 알린다.
            }
            val direct: List<UnitlessSetting> = READ_DIRECTLY.filter { name -> environment.getProperty(name)?.let(::isUnitless) == true }.map { UnitlessSetting(it, EXAMPLES.getValue(Duration::class.java)) }
            return (bound + direct).sortedBy { it.name }
        }

        private fun isUnitless(text: String): Boolean = text.trim().let { NUMBER.matches(it) && it.any { digit -> digit in '1'..'9' } }
    }
}

class UnitlessSetting(
    val name: String,
    // 단위를 붙여 적는 예.
    val example: String,
)
