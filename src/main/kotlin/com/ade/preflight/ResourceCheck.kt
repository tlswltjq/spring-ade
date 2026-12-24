package com.ade.preflight

import com.ade.AdeProperties
import com.ade.domain.ResourceType
import com.ade.domain.isHeaderValue
import java.net.http.HttpClient
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient

// 구독의 token과 API key를 확인한다. API key는 모델 목록을 읽어 본다. 돈이 들지 않는다.
// 구독의 token으로는 요청하지 않는다. 구독은 Claude Code로만 쓸 수 있다(https://code.claude.com/docs/en/legal-and-compliance).
class ResourceCheck(
    private val settings: Settings,
    private val clock: Clock,
    private val openAiUrl: String = "https://api.openai.com",
) {
    fun run(): List<Finding> {
        val resources: List<AdeProperties.Resource> = settings.properties.resources.filter { isHeaderValue(it.credential) }
        if (resources.isEmpty()) return listOf(skipped("확인할 구독이나 API key가 없습니다."))
        return resources.flatMap { listOfNotNull(credential(it), lastDay(it)) }
    }

    private fun credential(resource: AdeProperties.Resource): Finding {
        val name: String = resource.name
        return when (resource.type) {
            ResourceType.CLAUDE_SUBSCRIPTION -> when {
                resource.credential.startsWith("sk-ant-oat") ->
                    ok("$name: setup-token의 모양이 맞습니다. 실제로 되는지는 여기서 확인하지 않습니다.")
                resource.credential.startsWith("sk-ant-") -> fail("$name: 구독의 setup-token이 아니라 API key로 보입니다.", "$SETUP_TOKEN API key를 쓰려면 type을 anthropic-api-key로 바꾸고 budget-usd를 적습니다.")
                else -> warn("$name: setup-token은 보통 sk-ant-oat로 시작하는데 이 값은 다릅니다.", SETUP_TOKEN)
            }
            ResourceType.ANTHROPIC_API_KEY ->
                if (resource.credential.startsWith("sk-ant-oat")) fail("$name: API key가 아니라 구독의 setup-token으로 보입니다.", "type을 claude-subscription으로 바꾸고 budget-usd를 지웁니다.")
                else apiKey(name, settings.properties.anthropic.apiUrl, mapOf("x-api-key" to resource.credential, "anthropic-version" to "2023-06-01"))
            ResourceType.OPENAI_API_KEY ->
                // 다른 회사로 보내지 않는다.
                if (resource.credential.startsWith("sk-ant-")) fail("$name: OpenAI의 key가 아니라 Anthropic의 것으로 보입니다.", "OpenAI의 API key를 적거나 type을 고칩니다.")
                else apiKey(name, openAiUrl, mapOf("Authorization" to "Bearer ${resource.credential}"))
        }
    }

    private fun apiKey(name: String, url: String, headers: Map<String, String>): Finding {
        val status: Int = try {
            client.get().uri("$url/v1/models").headers { all -> headers.forEach { (key, value) -> all.set(key, value) } }.exchange { _, response -> response.statusCode.value() }
        } catch (e: ResourceAccessException) {
            return fail("$name: $url 에 연결하지 못했습니다.", "인터넷 연결을 확인하고 다시 실행합니다.")
        }
        return when (status) {
            200 -> ok("$name: API key가 맞습니다. 남은 잔액은 확인하지 않습니다.")
            401 -> fail("$name: API key가 거절됐습니다.", "key를 다시 복사하거나 새로 만들어 credential에 적습니다.")
            else -> warn("$name: 모델 목록을 읽지 못해 API key가 맞는지 알 수 없습니다($status).", "key의 권한을 확인하거나 잠시 뒤 다시 실행합니다.")
        }
    }

    private fun lastDay(resource: AdeProperties.Resource): Finding? {
        val lastDay: LocalDate = resource.lastDay ?: return null
        return if (lastDay.isBefore(LocalDate.ofInstant(clock.instant(), ZoneId.systemDefault()))) warn("${resource.name}: last-day($lastDay)가 지나 쓰지 않습니다.", "날짜를 고치거나 이 자원을 지웁니다.") else null
    }

    companion object {
        private const val SETUP_TOKEN = "docker run --rm -it ade-agent claude setup-token으로 만든 token을 줄바꿈 없이 옮겨 적습니다."
        private val TIMEOUT: Duration = Duration.ofSeconds(20)
        private val client: RestClient = RestClient.builder()
            .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build()).apply { setReadTimeout(TIMEOUT) })
            .build()
    }
}
