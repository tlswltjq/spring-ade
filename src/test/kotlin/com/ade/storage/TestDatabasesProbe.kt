package com.ade.storage

import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.Transferable
import org.testcontainers.mysql.MySQLContainer

// agent의 container 안에서 도는 대상 저장소의 테스트를 대신한다. TestDatabasesTest가 띄운다. 본 것을 한 줄에 "이름=값"으로 적는다.
fun main(args: Array<String>) {
    val first = MySQLContainer("mysql:8.4").apply { start() }
    if ("die" in args) {
        // Gradle이 시간을 넘겨 죽은 것처럼, 정리하지 않고 끝난다.
        println("running=${first.isRunning}")
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }
    // Spring의 context가 여럿이면 앞의 것이 도는 중에 하나를 더 띄운다. 설정도 저마다 준다.
    val second = MySQLContainer("mysql:8.4").withDatabaseName("other_db").withUsername("root").withPassword("p@ss")
        .withConfigurationOverride("test-database").withCommand("mysqld", "--max-connections=77", "--collation-server=utf8mb4_bin", "--lower_case_table_names=0").apply { start() }

    first.query("create table item (name varchar(10) character set utf8mb4)")
    first.query("insert into item values ('한글🎮')")
    println("version=${first.query("select version()")}")
    println("user=${first.query("select current_user()")}")
    println("row=${first.query("select name from item")}")
    // 공식 image는 시간대의 이름을 넣어 둔다.
    println("zone=${first.query("select convert_tz('2026-01-01 00:00:00', 'UTC', 'Asia/Seoul')")}")
    println("second=${second.query("select concat_ws(' ', database(), current_user(), @@max_connections, @@lock_wait_timeout, @@slow_query_log)")}")
    // CREATE DATABASE로 만든 것도 option의 collation을 따른다. 대소문자만 다른 값이 같은지가 여기에 달렸다.
    println("collation=${second.query("select concat_ws(' ', @@collation_server, @@collation_database)")}")
    println("fresh=${second.query("select count(*) from information_schema.tables where table_name = 'item'")}")
    println("logs=${"ready for connections" in first.logs}")

    val stopped: String = first.jdbcUrl
    first.stop()
    println("stopped=${runCatching { java.sql.DriverManager.getConnection(stopped, "test", "test") }.isFailure}")
    second.stop()

    // 이 class는 mysql-default-conf를 늘 넣는다. 앞에서 쓴 새 class는 넣지 않는다.
    org.testcontainers.containers.MySQLContainer("mysql:8.4").apply { start() }.use { println("default-conf=${it.createConnection("").use { c -> c.isValid(5) }}") }

    // 말없이 CI와 다르게 돌지 않는다.
    reject { GenericContainer("postgres:16") }
    reject { MySQLContainer("mysql:8.4").withCommand("--lower_case_table_names=1") }
    reject { MySQLContainer("mysql:8.4").withCopyToContainer(Transferable.of("[mysqld]\n"), "/etc/my.cnf") }
}

private fun reject(container: () -> GenericContainer<*>) {
    val failure: Throwable? = runCatching { container().start() }.exceptionOrNull()
    println("rejected=${generateSequence(failure) { it.cause }.mapNotNull { it.message }.firstOrNull { "mysql:8.4뿐" in it }?.lines()?.first()}")
}

private fun MySQLContainer.query(sql: String): String? = createConnection("").use { connection ->
    connection.createStatement().use { statement ->
        if (statement.execute(sql)) statement.resultSet.apply { next() }.getString(1) else null
    }
}
