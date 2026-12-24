package com.ade.domain

import java.time.Duration

// Anthropic API의 주소. 설정 ade.anthropic에서 만든다(AdeConfiguration). key는 자원마다 다르다(ResourceCredentials).
class AnthropicConnection(
    val apiUrl: String,
    // API가 바쁘거나 한도에 걸렸다고 답하면 이만큼씩 쉬고 다시 부른다. 다 쓰면 그만둔다.
    val retryDelays: List<Duration> = listOf(Duration.ofSeconds(2), Duration.ofSeconds(8), Duration.ofSeconds(30)),
) {
    init {
        require(Regex("https?://[^/?#\\s]+[^?#\\s]*").matches(apiUrl)) { "ade.anthropic.api-url은 http://나 https://로 시작하는 주소여야 합니다." }
    }
}
