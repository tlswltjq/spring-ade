package com.ade.domain

// 이 변경이 얼마나 큰 결정인지. 병합 전 리뷰어가 판정과 함께 매긴다. 크기가 아니라 무엇이 달라지는지로 정하고, 헷갈리면 높은 쪽이다.
enum class MergeGrade(val label: String) {
    // 의도와 다르게 동작하던 것을 고친다. 설계는 그대로다. 문서, 테스트, 동작이 그대로인 정리도 든다.
    T1("설계 변경 없는 수정"),

    // 있던 동작은 그대로 두고 작은 것을 더한다.
    T2("소규모 기능 추가"),

    // 쓰던 사람이나 부르던 쪽이 겪는 것이 바뀐다.
    T3("기존 사용 방식 변경"),

    // 전에 없던 개념이나 구조가 생긴다.
    T4("새로운 개념 도입"),
    ;

    // 코드가 맞아도, 그렇게 바꾸기로 하는 것은 사람이 정한다.
    val needsPerson: Boolean get() = this >= T3

    val description: String get() = "$name($label)"
}
