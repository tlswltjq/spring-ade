package com.ade

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer

// 테스트용 MySQL을 Docker 컨테이너로 띄우고, 그 접속 정보를 Spring의 DataSource 설정에 연결한다.
// 이 설정을 쓰는 테스트에는 @Tag("db")를 붙인다. Docker가 없는 곳에서는 unitTest로 빼고 돌린다.
@TestConfiguration(proxyBeanMethods = false)
class MySqlTestConfiguration {
    @Bean
    @ServiceConnection
    fun mysql(): MySQLContainer = MySQLContainer("mysql:8.4")
}

// 테스트에서 DB를 바로 읽고 고친다. container 안의 mysql 명령은 ADE의 검증 container에서 쓸 수 없다(docs/guide.md의 "테스트용 DB").
fun MySQLContainer.openClient(): JdbcClient = JdbcClient.create(DriverManagerDataSource(jdbcUrl, username, password))

// 모든 table의 모든 값. 남기면 안 되는 것이 DB에 있는지 볼 때 쓴다. binary 칸도 보려고 byte를 글자 하나로 읽는다.
fun MySQLContainer.dump(): String {
    val jdbcClient: JdbcClient = openClient()
    val tables: List<String> = jdbcClient.sql("select table_name from information_schema.tables where table_schema = database() and table_type = 'BASE TABLE'").query(String::class.java).list().filterNotNull()
    return tables.joinToString("\n") { table ->
        val rows: List<String> = jdbcClient.sql("select * from `$table`").query { row, _ ->
            (1..row.metaData.columnCount).joinToString("\t") { row.getBytes(it)?.toString(Charsets.ISO_8859_1).orEmpty() }
        }.list()
        rows.joinToString("\n", prefix = "$table\n")
    }
}

// 서버가 쓰는 DB 연결을 모두 끊는다. 서버는 다음에 쓸 때에야 안다.
fun MySQLContainer.cutConnections() {
    val jdbcClient: JdbcClient = openClient()
    jdbcClient.sql("select id from information_schema.processlist where user = ? and command = 'Sleep'").param(username).query(Long::class.java).list()
        .forEach { jdbcClient.sql("kill $it").update() }
}
