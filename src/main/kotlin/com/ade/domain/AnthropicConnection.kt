package com.ade.domain

// Anthropic API의 주소. 설정 ade.anthropic에서 만든다(AdeConfiguration). key는 자원마다 다르다(ResourceCredentials).
class AnthropicConnection(
    val apiUrl: String,
) {
    init {
        require(Regex("https?://[^/?#\\s]+[^?#\\s]*").matches(apiUrl)) { "ade.anthropic.api-url은 http://나 https://로 시작하는 주소여야 합니다." }
    }
}
