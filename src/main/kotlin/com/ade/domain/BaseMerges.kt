package com.ade.domain

// PR에 더해진 commit이 기준 branch를 합치기만 한 것인지 본다. git에서 읽는 것은 storage의 구현이 한다. 테스트에서는 가짜 구현을 쓴다.
interface BaseMerges {
    // from에 기준 branch를 한 번이나 여러 번 합치기만 하면 to가 되는지. commit의 글쓴이나 제목은 누구나 지어낼 수 있어 믿지 않고, 서버가 다시 합쳐 보아 내용까지 같을 때만 true다.
    // 아무것도 바꾸지 않은 commit(--allow-empty)이나 코드는 그대로 두고 다시 쓴 commit(--amend)도 같은 변경이다. to를 받지 못했으면 던진다. 다른 변경으로 보면 받은 답을 버린다. from이 이미 지워져 견줄 수 없으면 다른 변경으로 본다.
    fun isOnlyBase(task: Task, number: Int, from: String, to: String): Boolean
}
