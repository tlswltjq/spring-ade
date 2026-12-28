package com.ade.domain

// 댓글 끝에 붙는 서명. AI가 대신 쓴 댓글에는 늘 붙는다. "---"나 "--"만 있는 줄부터다.
object CommentSignature {
    fun remove(text: String): String = LINE.split(text.trim(), limit = 2).first().trimEnd()

    private val LINE = Regex("""\n---?[ \t]*\r?(?=\n|$)""")
}
