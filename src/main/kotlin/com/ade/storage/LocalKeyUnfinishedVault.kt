package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.UnfinishedVault
import com.ade.domain.WorkspaceRoot
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.springframework.stereotype.Component

// AES-256-GCM. key는 DB가 아니라 서버의 폴더에 두고 서버를 실행하는 사용자만 읽는다. DB의 백업만으로는 보관본을 열 수 없다.
// agent의 container에는 작업 공간만 넣으므로 key는 보이지 않는다.
@Component
@ConditionalOnWorker
class LocalKeyUnfinishedVault(
    private val workspaceRoot: WorkspaceRoot,
) : UnfinishedVault {
    private val random = SecureRandom()

    override fun seal(plain: ByteArray, context: String): ByteArray {
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        return iv + cipher(Cipher.ENCRYPT_MODE, createKey(), iv, context).doFinal(plain)
    }

    override fun open(sealed: ByteArray, context: String): ByteArray? {
        val path: Path = keyPath()
        if (!Files.isRegularFile(path) || sealed.size <= IV_BYTES) return null
        return try {
            cipher(Cipher.DECRYPT_MODE, Files.readAllBytes(path), sealed.copyOfRange(0, IV_BYTES), context).doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray, context: String): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        updateAAD(context.toByteArray())
    }

    // 처음 보관할 때 만든다. 다 쓴 파일을 link로 옮기므로 쓰다 만 key가 남거나 이미 있는 key를 덮어쓰지 않는다.
    private fun createKey(): ByteArray {
        val path: Path = keyPath()
        if (!Files.exists(path)) {
            Files.createDirectories(path.parent)
            val temporary: Path = Files.createTempFile(path.parent, "handover", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            try {
                Files.write(temporary, ByteArray(KEY_BYTES).also { random.nextBytes(it) })
                Files.createLink(path, temporary)
            } catch (e: FileAlreadyExistsException) {
                // 다른 실행이 먼저 만들었다.
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
        return Files.readAllBytes(path).also { check(it.size == KEY_BYTES) { "보관본의 key 파일이 손상됐다" } }
    }

    private fun keyPath(): Path = workspaceRoot.path.resolve("handover.key")

    companion object {
        private const val KEY_BYTES = 32
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
    }
}
