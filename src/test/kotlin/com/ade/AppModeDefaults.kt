package com.ade

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64
import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

// ade.mode=app으로 띄우는 테스트에 GitHub App과 로그인의 설정을 넣는다. key는 파일로 두지 않고 그때 만든다. 테스트가 따로 적은 값이 앞선다.
// GitHub의 주소를 적지 않은 테스트가 진짜 GitHub에 연결하지 않도록 닫힌 port로 둔다.
class AppModeDefaults : EnvironmentPostProcessor, Ordered {
    // 테스트의 설정을 모두 읽은 뒤에 본다.
    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        if (!environment.getProperty("ade.mode").equals("app", ignoreCase = true)) return
        val defaults: Map<String, Any> = mapOf(
            "ade.app.id" to "4242", "ade.app.private-key-path" to "$KEY", "ade.github.api-url" to CLOSED, "ade.github.git-url" to CLOSED,
            "ade.app.base-url" to "http://localhost:8080", "ade.app.slug" to "ade", "ade.app.client-id" to "client", "ade.app.client-secret" to "secret", "ade.app.operator-id" to "1",
            // 테스트가 만드는 설치와 겹치지 않게, 저절로는 맞추지 않는다.
            "ade.app.first-sync-delay" to "1h",
        )
        environment.propertySources.addLast(MapPropertySource("app-mode-defaults", defaults))
    }

    companion object {
        private const val CLOSED = "http://127.0.0.1:1"
        private val KEY: Path by lazy {
            val key: ByteArray = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private.encoded
            val file: Path = Files.createTempFile("ade-test-app", ".pem")
            file.toFile().deleteOnExit()
            Files.writeString(file, "-----BEGIN PRIVATE KEY-----\n${Base64.getMimeEncoder().encodeToString(key)}\n-----END PRIVATE KEY-----\n")
        }
    }
}
