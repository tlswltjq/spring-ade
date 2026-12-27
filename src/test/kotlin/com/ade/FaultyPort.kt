package com.ade

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

// 다른 port로 이어 주다가, 시키면 연결을 끊거나 받지 않거나 멈춘다. 서버와 DB 사이에 둔다.
// virtual thread로 돌리지 않는다. 가짜 GitHub가 멈춘 body를 기다리며 carrier를 모두 붙잡으면 DB로 가는 길까지 멈춘다.
class FaultyPort(private val target: Int) : AutoCloseable {
    enum class Mode {
        // 그대로 잇는다.
        PASS,
        // 이어진 연결을 끊고 새 연결도 끊는다. DB가 꺼졌다.
        REFUSE,
        // 보낸 것은 전하지만, 답이 오면 전하지 않고 끊는다. 커밋됐는지 서버는 알 수 없다.
        LOSE_ANSWER,
        // 답을 붙잡아 둔다. DB가 느리다.
        STALL,
    }

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    val port: Int = server.localPort

    @Volatile
    var mode: Mode = Mode.PASS
        set(value) {
            field = value
            if (value == Mode.REFUSE) cut()
        }

    init {
        Thread.ofPlatform().daemon().start {
            while (!server.isClosed) {
                try {
                    val client: Socket = server.accept()
                    if (mode == Mode.REFUSE) client.close() else connect(client)
                } catch (e: IOException) {
                    // 닫았거나 DB에 닿지 않는다.
                }
            }
        }
    }

    // 지금 이어진 연결을 모두 끊는다.
    fun cut() = sockets.forEach { it.close() }

    private fun connect(client: Socket) {
        val database = Socket(InetAddress.getLoopbackAddress(), target)
        val both: List<Socket> = listOf(client, database)
        sockets += both
        fun pump(from: Socket, to: Socket, isAnswer: Boolean) = Thread.ofPlatform().daemon().start {
            val buffer = ByteArray(65536)
            try {
                while (true) {
                    val count: Int = from.getInputStream().read(buffer)
                    if (count < 0) break
                    if (isAnswer) {
                        while (mode == Mode.STALL) Thread.sleep(20)
                        if (mode == Mode.LOSE_ANSWER) break
                    }
                    to.getOutputStream().write(buffer, 0, count)
                }
            } catch (e: IOException) {
                // 한쪽이 끊었다.
            } finally {
                both.forEach { it.close() }
                sockets -= both.toSet()
            }
        }
        pump(client, database, isAnswer = false)
        pump(database, client, isAnswer = true)
    }

    override fun close() {
        server.close()
        cut()
    }
}
