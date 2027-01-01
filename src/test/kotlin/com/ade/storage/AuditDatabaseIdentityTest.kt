package com.ade.storage

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class AuditDatabaseIdentityTest {
    @Test
    fun `서버 실행 ID와 DB 식별자만 기록하고 기존 파일을 덮어쓰지 않습니다`(@TempDir directory: Path) {
        val invocation = "a".repeat(32)
        val uuid = "b19b2baa-d0ee-4355-a6ac-61cbd1d494d1"
        assertThrows<IllegalArgumentException> { writeIdentity(directory, invocation, "jdbc:mysql://host/ade") }
        writeIdentity(directory, invocation, uuid)
        assertThrows<FileAlreadyExistsException> { writeIdentity(directory, "b".repeat(32), uuid) }
        assertEquals("$invocation $uuid", Files.readString(directory.resolve("database")))
    }
}
