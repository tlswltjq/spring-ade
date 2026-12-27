package com.ade.api.ui

// 버튼을 누른 뒤 돌아갈 화면. 요청에 실려 오므로 다른 사이트로 보내거나 redirect의 문법({})을 넣지 못하게, ADE의 화면 주소에 쓰는 글자만 받는다.
object ScreenPath {
    private val SCREEN = Regex("/ui/[A-Za-z0-9/_.-]*(\\?[A-Za-z0-9=&_.-]*)?(#[A-Za-z0-9_-]*)?")

    // 받을 수 없는 주소면 null이다.
    fun of(back: String?): String? = back?.takeIf { SCREEN.matches(it) }
}
