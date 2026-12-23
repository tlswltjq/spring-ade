package com.ade.domain

// 서버가 멈추는 중이면 실패로 적지 않고 InterruptedException으로 넘긴다. 작업의 상태를 그대로 두면 다음에 시작할 때 정리한다.
// library에 따라 InterruptedException을 던지지 않고, thread에 표시만 남긴 채 다른 예외를 던진다(예: HTTP client).
fun rethrowIfInterrupted(e: Exception) {
    if (e is InterruptedException) throw e
    if (Thread.interrupted()) throw InterruptedException().apply { initCause(e) }
}
