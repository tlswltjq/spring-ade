package com.ade

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

// 시각을 손으로 바꾸는 시계.
class TestClock : Clock() {
    var now: Instant = Instant.EPOCH

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this
}
