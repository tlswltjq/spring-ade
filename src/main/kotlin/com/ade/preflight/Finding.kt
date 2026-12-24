package com.ade.preflight

// 점검한 것 하나.
class Finding(
    val level: Level,
    val message: String,
    // 고치는 방법. 고칠 것이 없으면 없다.
    val fix: String? = null,
)

enum class Level(val label: String) {
    OK("통과"),
    // 서버는 뜨지만 알고 있어야 한다.
    WARN("주의"),
    // 고치지 않으면 작업이 PR까지 가지 못한다.
    FAIL("실패"),
    // 다른 항목이 실패해 확인하지 못했다. 그 항목을 고치고 다시 실행하면 확인한다.
    SKIPPED("건너뜀"),
}

fun ok(message: String) = Finding(Level.OK, message)

fun warn(message: String, fix: String? = null) = Finding(Level.WARN, message, fix)

fun skipped(message: String) = Finding(Level.SKIPPED, message)

fun fail(message: String, fix: String) = Finding(Level.FAIL, message, fix)
