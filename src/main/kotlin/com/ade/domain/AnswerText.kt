package com.ade.domain

// 고른 선택지에 사람이 적은 말을 덧붙여 답 하나로 만든다. 작업과 지시의 질문(Inquiry), 분석의 질문(Question)이 함께 쓴다.
// 답은 글 하나로 agent, GitHub, 화면에 전해진다. 그 글만 읽고도 무엇을 골랐고 무엇이 조건인지 알 수 있어야 한다.
object AnswerText {
    // 화면의 미리보기(form.js)도 이 말을 받아 쓴다.
    const val ADDED = "덧붙인 말: "

    // 사람이 적은 글의 앞뒤 빈칸을 지우고 줄바꿈을 하나로 맞춘다. 어디에서 답했든 같은 글이면 같은 답이다.
    fun clean(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n').trim()

    // agent가 낸 선택지는 한 줄로 만든다. 줄바꿈이 있으면 덧붙인 말처럼 보일 수 있다.
    fun oneLine(option: String): String = option.trim().replace(SPACES, " ")

    fun join(option: String, addition: String?): String = if (addition == null) option else "$option\n$ADDED$addition"

    private val SPACES = Regex("\\s+")
}
