package com.ade.storage

import com.ade.domain.RepositoryRef
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 마지막으로 읽은 이슈의 제목(table issue_title). 저장소는 RepositoryRef.key로 가린다.
@Repository
class IssueTitleRepository(
    private val jdbcClient: JdbcClient,
) {
    // 한 줄씩 적는다. 여러 줄을 한꺼번에 적으면 함께 적는 다른 화면과 서로를 기다릴 수 있다.
    fun save(repository: RepositoryRef, number: Int, title: String?, at: Instant) {
        jdbcClient.sql("insert into issue_title (repo_key, issue_number, title, read_at) values (:key, :number, :title, :at) on duplicate key update title = :title, read_at = :at")
            .param("key", repository.key).param("number", number).param("title", title).param("at", at.toDateTime()).update()
    }

    // 아직 읽지 않았거나 GitHub에 없는 것은 나오지 않는다.
    fun findAll(repository: RepositoryRef, numbers: Collection<Int>): Map<Int, String> =
        if (numbers.isEmpty()) emptyMap()
        else jdbcClient.sql("select issue_number, title from issue_title where repo_key = :key and issue_number in (:numbers) and title is not null")
            .param("key", repository.key).param("numbers", numbers)
            .query { row, _ -> row.getInt("issue_number") to row.getString("title") }.list().toMap()

    // 작업이나 분석을 맡겼는데 제목을 모르는 이슈. 아직 읽지 않은 것부터, 그 안에서는 번호가 큰 것부터다. 찾지 못했던 것은 retryBefore보다 먼저 찾아본 것만 다시 찾는다.
    fun findUnknown(repository: RepositoryRef, retryBefore: Instant, size: Int): List<Int> = jdbcClient.sql(
        """
        select t.issue_number
          from (select repo_key, issue_number from task where repo_key = :key union select repo_key, issue_number from analysis where repo_key = :key) t
          left join issue_title i on i.repo_key = t.repo_key and i.issue_number = t.issue_number
         where i.issue_number is null or (i.title is null and i.read_at < :retryBefore)
         order by i.read_at is null desc, t.issue_number desc limit :size
        """,
    ).param("key", repository.key).param("retryBefore", retryBefore.toDateTime()).param("size", size).query(Int::class.java).list().filterNotNull()
}
