package com.ade.api.ui

import com.ade.domain.CheckProgress

// 서버가 지금 실행하는 검증. 예: 검증 11개 중 8번째 (1분 전 시작) order.
class CheckLine(
    val number: Int,
    val total: Int,
    // 실행하는 폴더. 저장소 전체면 없다.
    val directory: String?,
    val started: Moment,
) {
    companion object {
        fun of(progress: CheckProgress, times: Times) = with(progress) { CheckLine(number, total, directory.takeIf { it != "." }, times.ago(startedAt)) }
    }
}
