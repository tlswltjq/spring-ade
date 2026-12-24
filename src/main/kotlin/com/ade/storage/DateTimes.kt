package com.ade.storage

import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

// JdbcClient로 datetime column을 쓰고 읽을 때 쓴다. 시각은 UTC로 저장한다.
internal fun Instant.toDateTime(): LocalDateTime = LocalDateTime.ofInstant(this, ZoneOffset.UTC)

internal fun ResultSet.instant(column: String): Instant? = getObject(column, LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC)
