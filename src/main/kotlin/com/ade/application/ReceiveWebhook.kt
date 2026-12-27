package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.WebhookReceiver
import org.springframework.stereotype.Service

// GitHub가 보낸 webhook을 받아 둔다. 처리는 HandleDeliveries가 한다.
@Service
@ConditionalOnAppMode
class ReceiveWebhook(
    private val webhookReceiver: WebhookReceiver,
) {
    fun execute(deliveryId: String?, event: String?, signature: String?, body: ByteArray) = webhookReceiver.receive(deliveryId, event, signature, body)
}
