package com.ade.api.ui

// 버튼을 누른 뒤 돌아갈 화면. 요청에 실려 오므로 다른 사이트로 보내거나 redirect의 문법({})을 넣지 못하게, ADE의 화면 주소에 쓰는 글자만 받는다.
object ScreenPath {
    // ..로 /ui 밖에 나가지 못하게 점으로 시작하는 이름은 받지 않는다. %는 저장소의 이름이나 돌아갈 주소를 값으로 넣을 때 쓰는 것(/ ? = & # %)만 받아, 줄바꿈을 숨기지 못한다.
    private val SCREEN = Regex("/ui(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+(\\?([A-Za-z0-9=&_./-]|%(23|25|26|2[Ff]|3[DdFf]))*)?(#[A-Za-z0-9_-]*)?")

    // 길면 정규식이 stack을 다 쓴다.
    private const val MAX_LENGTH = 1000

    // 받을 수 없는 주소면 null이다.
    fun of(back: String?): String? = back?.takeIf { it.length <= MAX_LENGTH && SCREEN.matches(it) }
}
