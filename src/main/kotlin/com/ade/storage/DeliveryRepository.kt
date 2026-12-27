package com.ade.storage

import com.ade.domain.Delivery
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. GitHub가 보낸 webhook을 적는다. table github_delivery를 읽고 쓴다. 내용은 적지 않는다.
@Repository
class DeliveryRepository(
    private val jdbcClient: JdbcClient,
) {
    // 처리할 것이 아니면 IGNORED로 적는다. 이미 받은 것이면 그대로 두고 false다.
    fun append(delivery: Delivery, isHandled: Boolean): Boolean = jdbcClient.sql(
        """
        insert into github_delivery (id, event, action, installation_id, status, attempts, next_try_at, received_at)
        values (:id, :event, :action, :installation, :status, 0, :next, :at) on duplicate key update id = github_delivery.id
        """,
    ).param("id", delivery.id).param("event", delivery.event).param("action", delivery.action).param("installation", delivery.installationId)
        .param("status", if (isHandled) "RECEIVED" else "IGNORED").param("next", if (isHandled) delivery.receivedAt.toDateTime() else null)
        .param("at", delivery.receivedAt.toDateTime()).update() == 1

    // 지금 처리할 것. 먼저 온 것부터다.
    fun findDue(now: Instant): List<Delivery> =
        jdbcClient.sql("select * from github_delivery where status = 'RECEIVED' and next_try_at <= ? order by received_at limit $LIMIT").param(now.toDateTime()).query { row, _ ->
            val installationId: Long = row.getLong("installation_id")
            Delivery(row.getString("id"), row.getString("event"), row.getString("action"), installationId.takeIf { it > 0 }, row.getInt("attempts"), checkNotNull(row.instant("received_at")))
        }.list()

    fun markHandled(ids: Collection<String>, at: Instant) {
        jdbcClient.sql("update github_delivery set status = 'HANDLED', next_try_at = null, handled_at = :at where id in (:ids)").param("at", at.toDateTime()).param("ids", ids).update()
    }

    fun retryLater(id: String, attempts: Int, nextTryAt: Instant) {
        jdbcClient.sql("update github_delivery set attempts = ?, next_try_at = ? where id = ?").params(attempts, nextTryAt.toDateTime(), id).update()
    }

    fun markFailed(id: String, attempts: Int, at: Instant) {
        jdbcClient.sql("update github_delivery set status = 'FAILED', attempts = ?, next_try_at = null, handled_at = ? where id = ?").params(attempts, at.toDateTime(), id).update()
    }

    companion object {
        private const val LIMIT = 200
    }
}
