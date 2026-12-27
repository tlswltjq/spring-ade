package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.DeliveryRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// GitHub가 보낸 webhook을 적어 두고 바로 답할 수 있게 한다. 나머지는 DeliveryHandler가 한다. GitHub는 10초만 기다린다.
@Component
@ConditionalOnAppMode
class WebhookReceiver(
    private val secret: WebhookSecret,
    private val deliveryRepository: DeliveryRepository,
    private val installationBlocker: InstallationBlocker,
    private val json: JsonMapper,
    private val clock: Clock,
) {
    // body는 받은 그대로다. 같은 것을 다시 받으면 아무것도 하지 않는다.
    fun receive(id: String?, event: String?, signature: String?, body: ByteArray) {
        if (!secret.verifies(body, signature)) throw WebhookSignatureException()
        if (id.isNullOrBlank() || id.length > MAX_ID || event.isNullOrBlank() || event.length > MAX_NAME) throw InvalidWebhookException()
        val payload: JsonNode = read(body)
        val action: String? = payload.path("action").asString("").take(MAX_NAME).ifEmpty { null }
        val installationId: Long? = payload.path("installation").path("id").asLong(0).takeIf { it > 0 }
        val isHandled: Boolean = event in EVENTS && installationId != null
        if (!deliveryRepository.append(Delivery(id, event, action, installationId, attempts = 0, Instant.now(clock)), isHandled)) return
        // 여기서 멈춰도 적어 둔 것이 남아 DeliveryHandler가 GitHub에 물어 막는다.
        if (isHandled) block("$event.$action", installationId, payload)
    }

    // 권한을 잃었다는 통지면 GitHub에 묻기 전에 먼저 막는다. 늦게 온 옛 통지여도 그때 잃었던 것은 맞고, 되찾은 것은 어차피 사람이 푼다.
    private fun block(what: String, installationId: Long, payload: JsonNode) = when (what) {
        "installation.deleted" -> installationBlocker.remove(installationId)
        "installation.suspend" -> installationBlocker.suspend(installationId)
        "installation_repositories.removed" -> installationBlocker.loseRepositories(installationId, payload.path("repositories_removed").values().map { it.path("id").asLong(0) })
        "repository.deleted" -> installationBlocker.loseRepositories(installationId, listOf(payload.path("repository").path("id").asLong(0)))
        else -> Unit
    }

    private fun read(body: ByteArray): JsonNode = try {
        json.readTree(body)
    } catch (e: JacksonException) {
        throw InvalidWebhookException()
    }

    companion object {
        // 나머지(ping, issues 등)는 받았다고만 적는다.
        private val EVENTS: Set<String> = setOf("installation", "installation_repositories", "repository")
        private const val MAX_ID = 100
        private const val MAX_NAME = 50
    }
}
