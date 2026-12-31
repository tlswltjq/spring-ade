package com.ade.preflight

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import com.ade.domain.ResourceType
import com.ade.domain.isHeaderValue
import com.ade.domain.isReadableByOthers
import com.ade.storage.CodexLogin
import com.ade.storage.CodexLoginException
import com.ade.storage.CodexLogins
import java.net.http.HttpClient
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient

// 구독의 token과 API key를 확인한다. API key는 모델 목록을 읽어 본다. 돈이 들지 않는다.
// 구독의 token으로는 요청하지 않는다. 구독은 Claude Code로만 쓸 수 있다(https://code.claude.com/docs/en/legal-and-compliance).
// ChatGPT 구독은 서버에서 로그인한 파일이 있는지만 본다. 갱신하지 않는다. 갱신하면 token이 바뀐다.
class ResourceCheck(
    private val settings: Settings,
    // 로그인의 만료를 지금과 견준다.
    private val clock: Clock,
    private val openAiUrl: String = "https://api.openai.com",
) {
    fun run(): List<Finding> {
        // 설정을 잘못 적은 자원은 SettingsCheck가 알린다.
        val resources: List<AdeProperties.Resource> = settings.properties.resources.filter { resource ->
            if (resource.type == ResourceType.CODEX_SUBSCRIPTION) problemOf { codexLoginSettings(AdeProperties(resources = listOf(resource))) } == null
            else resource.credential?.let { isHeaderValue(it) } == true
        }
        if (resources.isEmpty()) return listOf(skipped("확인할 구독이나 API key가 없습니다."))
        return resources.flatMap { resource -> (resource.credential?.let { listOf(credential(resource, it)) } ?: login(resource)) + listOfNotNull(lastDay(resource)) }
    }

    private fun credential(resource: AdeProperties.Resource, credential: String): Finding {
        val name: String = resource.name
        return when (resource.type) {
            ResourceType.CLAUDE_SUBSCRIPTION -> when {
                credential.startsWith("sk-ant-oat") ->
                    ok("$name: setup-token의 모양이 맞습니다. 실제로 되는지는 여기서 확인하지 않습니다.")
                credential.startsWith("sk-ant-") -> fail("$name: 구독의 setup-token이 아니라 API key로 보입니다.", "$SETUP_TOKEN API key를 쓰려면 type을 anthropic-api-key로 바꾸고 budget-usd를 적습니다.")
                else -> warn("$name: setup-token은 보통 sk-ant-oat로 시작하는데 이 값은 다릅니다.", SETUP_TOKEN)
            }
            ResourceType.ANTHROPIC_API_KEY ->
                if (credential.startsWith("sk-ant-oat")) fail("$name: API key가 아니라 구독의 setup-token으로 보입니다.", "type을 claude-subscription으로 바꾸고 budget-usd를 지웁니다.")
                else apiKey(name, settings.properties.anthropic.apiUrl, mapOf("x-api-key" to credential, "anthropic-version" to "2023-06-01"))
            ResourceType.OPENAI_API_KEY ->
                // 다른 회사로 보내지 않는다.
                if (credential.startsWith("sk-ant-")) fail("$name: OpenAI의 key가 아니라 Anthropic의 것으로 보입니다.", "OpenAI의 API key를 적거나 type을 고칩니다.")
                else apiKey(name, openAiUrl, mapOf("Authorization" to "Bearer $credential"))
            // credential을 적지 않는다(AdeConfiguration.codexLoginSettings).
            ResourceType.CODEX_SUBSCRIPTION -> throw IllegalStateException("로그인 폴더를 쓰는 자원이다")
        }
    }

    // 서버에서 Codex에 로그인했는지. 로그인이 실제로 되는지는 실행해 봐야 안다.
    private fun login(resource: AdeProperties.Resource): List<Finding> {
        val name: String = resource.name
        val directory: Path = AdeConfiguration().codexLoginSettings(AdeProperties(resources = listOf(resource))).directories.getValue(name)
        val logins = CodexLogins(mapOf(name to directory), refresher = { throw IllegalStateException("점검에서는 갱신하지 않는다") }, clock)
        val login: CodexLogin = try {
            logins.find(name)
        } catch (e: CodexLoginException) {
            return listOf(fail("$name: ${e.message}", "서버를 실행하는 사용자로 로그인합니다. 설치한 서버면 sudo ade codex-login, 아니면 docs/guide.md의 \"ChatGPT 구독으로 Codex 실행하기\"에 있는 명령입니다."))
        }
        val file: Path = directory.resolve(CodexLogins.FILE)
        val expiry: Instant? = login.expiresAt
        return listOfNotNull(
            when {
                expiry == null -> ok("$name: ChatGPT 로그인이 있습니다. 실제로 되는지는 여기서 확인하지 않습니다.")
                expiry < clock.instant() -> warn("$name: ChatGPT 로그인의 접근 token이 ${TIME.format(expiry.atZone(clock.zone))}에 만료됐습니다. 실행할 때 갱신합니다.", "갱신하지 못하면 작업이 시작되지 않고 다시 로그인하라는 이유가 남습니다.")
                else -> ok("$name: ChatGPT 로그인이 있습니다(접근 token 만료 ${TIME.format(expiry.atZone(clock.zone))}, 실행할 때 갱신). 실제로 되는지는 여기서 확인하지 않습니다.")
            },
            warn("$name: token이 든 $file 파일을 이 컴퓨터의 다른 사용자도 읽을 수 있습니다.", "chmod 700 $directory && chmod 600 $file").takeIf { isReadableByOthers(file) },
        )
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
        return warn("${resource.name}: last-day는 더는 보지 않습니다. $lastDay 뒤에도 씁니다.", "그 줄을 지웁니다. 쓰지 않으려면 이 자원을 지웁니다.")
    }

    companion object {
        private const val SETUP_TOKEN = "docker run --rm -it ade-agent claude setup-token으로 만든 token을 줄바꿈 없이 옮겨 적습니다."
        private val TIMEOUT: Duration = Duration.ofSeconds(20)
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val client: RestClient = RestClient.builder()
            .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build()).apply { setReadTimeout(TIMEOUT) })
            .build()
    }
}
