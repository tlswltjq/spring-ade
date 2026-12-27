package com.ade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch

class FaultyPortTest {
    // JDK 21의 HTTP 서버는 body를 synchronized 안에서 기다린다. 그만큼 carrier가 묶인다.
    @Test
    @DisplayName("virtual thread의 carrier가 모두 묶여도 그대로 이어 준다")
    fun passesWhileCarriersArePinned() {
        val release = CountDownLatch(1)
        val pinned: List<Thread> = List(Runtime.getRuntime().availableProcessors() * 2) {
            Thread.ofVirtual().start { synchronized(Any()) { release.await() } }
        }
        try {
            ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { target ->
                FaultyPort(target.localPort).use { port ->
                    Socket(InetAddress.getLoopbackAddress(), port.port).use { client ->
                        client.soTimeout = 5_000
                        target.soTimeout = 5_000
                        target.accept().use { server ->
                            server.getOutputStream().write(7)
                            assertEquals(7, client.getInputStream().read())
                        }
                    }
                }
            }
        } finally {
            release.countDown()
            pinned.forEach(Thread::join)
        }
    }
}
