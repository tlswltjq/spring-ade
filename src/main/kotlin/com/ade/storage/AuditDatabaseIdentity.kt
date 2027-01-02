package com.ade.storage

import com.ade.ConditionalOnAppMode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

// 설치 서버에서만 실행합니다. 설정 파일 대신 서버가 실제로 연결한 DB와 CLI의 조회 대상을 대조합니다.
@Component
@ConditionalOnAppMode
class AuditDatabaseIdentity(private val jdbc: JdbcClient) {
    @EventListener(ApplicationReadyEvent::class)
    fun publish() {
        val directory = System.getenv("RUNTIME_DIRECTORY") ?: return
        if (directory != "/run/ade-audit") return
        val invocation = System.getenv("INVOCATION_ID") ?: return
        try {
            val uuid = jdbc.sql("select @@server_uuid where binary database() = 'ade'")
                .query(String::class.java).optional().orElse(null) ?: return
            writeIdentity(Path.of(directory), invocation, uuid)
        } catch (_: Exception) {
            // 진단이 불가능해도 서버는 계속 실행합니다. 연결 정보와 오류 원문은 출력하지 않습니다.
            LoggerFactory.getLogger(javaClass).warn("보안 진단용 DB 정보를 확인하지 못했습니다.")
        }
    }
}

internal fun writeIdentity(directory: Path, invocation: String, uuid: String) {
    require(invocation.matches(Regex("[0-9a-f]{32}")))
    require(uuid.matches(Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")))
    Files.writeString(directory.resolve("database"), "$invocation $uuid", StandardOpenOption.CREATE_NEW)
}
