package com.ade.storage

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// 실제 docker 명령을 가짜 Docker에 연결한다. container는 띄우지 않는다. docker 명령이 없는 곳(ADE의 검증 container)에서는 돌 수 없어 container 테스트에 넣는다.
@Tag("container")
class AgentContainerTest(
    @param:TempDir private val temp: Path,
) {
    @Test
    @DisplayName("닫을 때 Docker에 잠깐 닿지 않아도 다시 해서 container를 지운다")
    fun removesAfterDockerComesBack() {
        val requests: MutableList<String> = CopyOnWriteArrayList()
        val port: Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val files: Path = Files.createDirectories(temp.resolve("ade-att_1"))
        val docker = CommandLine("docker", Duration.ofSeconds(20), mapOf("DOCKER_HOST" to "tcp://127.0.0.1:$port", "DOCKER_CONFIG" to temp.toString()))
        val container = AgentContainer("ade-att_1", "image", ProcessBuilder("true").start(), docker, files, startupFiles = emptyList(), onRemoved = { requests += "volume 반납" })

        // 지우기 시작한 뒤에 Docker가 돌아온다.
        val server: CompletableFuture<HttpServer> = CompletableFuture.supplyAsync({ fakeDocker(port, requests) }, CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS))
        try {
            container.close()
        } finally {
            server.get().stop(0)
        }

        assertEquals(listOf("DELETE ade-att_1", "volume 반납"), requests)
        assertFalse(files.exists())
    }

    private fun fakeDocker(port: Int, requests: MutableList<String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).apply {
            createContext("/") { exchange ->
                if (exchange.requestMethod == "DELETE") requests += "DELETE ${exchange.requestURI.path.substringAfterLast("/")}"
                exchange.responseHeaders.add("Api-Version", "1.45")
                exchange.sendResponseHeaders(if (exchange.requestMethod == "DELETE") 204 else 200, -1)
                exchange.close()
            }
            start()
        }
}
