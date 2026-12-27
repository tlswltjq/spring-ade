package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.ReceiveWebhook
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

// GitHub App의 webhook. 로그인 대신 서명으로 확인한다. 서명은 받은 byte 그대로를 견주므로 본문을 JSON으로 읽지 않고 넘긴다.
@RestController
@ConditionalOnAppMode
class WebhookController(
    private val receiveWebhook: ReceiveWebhook,
) {
    // 받아 두기만 하고 바로 답한다. 이미 받은 것도 202다.
    @PostMapping("/webhooks/github")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun receive(
        request: HttpServletRequest,
        @RequestHeader("X-GitHub-Delivery", required = false) deliveryId: String?,
        @RequestHeader("X-GitHub-Event", required = false) event: String?,
        @RequestHeader("X-Hub-Signature-256", required = false) signature: String?,
    ) {
        // 서명을 보기 전에는 누가 보냈는지 모른다. 큰 것을 memory에 담지 않는다.
        val body: ByteArray = request.inputStream.readNBytes(MAX_BYTES + 1)
        if (body.size > MAX_BYTES) throw WebhookTooLargeException()
        receiveWebhook.execute(deliveryId, event, signature, body)
    }

    companion object {
        // 저장소가 5천 개쯤인 설치의 통지가 1MB다. 이보다 커서 놓친 것은 주기마다 맞출 때 안다.
        private const val MAX_BYTES = 1024 * 1024
    }
}

class WebhookTooLargeException : RuntimeException()
