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

// 서버가 쓰는 DB 연결을 모두 끊는다. 서버는 다음에 쓸 때에야 안다.
fun MySQLContainer.cutConnections() {
    val jdbcClient: JdbcClient = JdbcClient.create(DriverManagerDataSource(jdbcUrl, username, password))
    jdbcClient.sql("select id from information_schema.processlist where user = ? and command = 'Sleep'").param(username).query(Long::class.java).list()
        .forEach { jdbcClient.sql("kill $it").update() }
}
