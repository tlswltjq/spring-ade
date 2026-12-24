package com.ade.domain

// 글을 code block으로 두른다. 안에 있는 backtick이 block을 닫지 않게 더 길게 두른다.
internal fun fenced(text: String): String {
    val fence: String = "`".repeat(maxOf(3, (Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0) + 1))
    return "$fence\n$text\n$fence"
}
