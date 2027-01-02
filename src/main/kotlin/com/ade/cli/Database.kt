package com.ade.cli

import com.ade.preflight.Settings
import java.util.Properties
import javax.sql.DataSource
import org.springframework.jdbc.datasource.DriverManagerDataSource

// ade 명령의 조회 프로그램이 함께 쓴다. 서버와 같은 접속 정보로 연결한다. 주소가 없으면 null이다.
// 풀지 못한 ${...}가 있으면 PlaceholderResolutionException이다. 그 설명에는 설정에 적은 값이 들어 있다.
internal fun connect(settings: Settings): DataSource? {
    val url: String = settings.environment.getProperty("spring.datasource.url")?.ifBlank { null } ?: return null
    val login = Properties().apply {
        settings.environment.getProperty("spring.datasource.username")?.let { setProperty("user", it) }
        settings.environment.getProperty("spring.datasource.password")?.let { setProperty("password", it) }
        // DB가 응답하지 않을 때 명령이 멈춰 있지 않게 한다.
        setProperty("connectTimeout", "5000")
        setProperty("socketTimeout", "10000")
    }
    return DriverManagerDataSource(url, login)
}
