package com.ade.api.ui

import com.ade.domain.ActionKind
import com.ade.domain.AttemptActivity
import com.ade.domain.shorten

// 지금 도는 agent가 마지막으로 한 일. 예: src/Login.kt 읽기, 20초 전 (지금까지 37번).
// 오래 조용해도 멈췄다고 하지 않고 언제였는지만 보인다. 명령 하나가 오래 걸리거나 모델이 생각하는 것일 수 있다.
class ActivityLine(
    // 파일이나 명령. agent가 적은 글이다.
    val target: String?,
    val verb: String,
    val at: Moment,
    val count: Int,
) {
    companion object {
        fun of(activity: AttemptActivity, times: Times, maxTarget: Int = Int.MAX_VALUE) = with(activity) {
            ActivityLine(target?.shorten(maxTarget), verbOf(kind), times.ago(at), count)
        }

        private fun verbOf(kind: ActionKind): String = when (kind) {
            ActionKind.READ -> "읽기"
            ActionKind.EDIT -> "고치기"
            ActionKind.WRITE -> "만들기"
            ActionKind.SEARCH -> "찾기"
            ActionKind.COMMAND -> "실행"
            ActionKind.OTHER -> "사용"
        }
    }
}
