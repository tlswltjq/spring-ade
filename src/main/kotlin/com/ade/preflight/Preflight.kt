package com.ade.preflight

import ch.qos.logback.classic.LoggerContext
import com.ade.AdeProperties
import com.ade.ClockConfiguration
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import kotlin.system.exitProcess
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import ch.qos.logback.classic.Level as LogLevel

// 서버를 켜기 전에 설정과 이 컴퓨터, 계정의 권한을 확인한다: ./gradlew preflight
// 서버와 같은 설정을 읽지만 서버를 띄우지 않는다. 처음 문제에서 멈추지 않고 모두 보여 준다.
// 돈이 들거나 흔적이 남는 요청은 보내지 않는다(#66의 5번).
fun main() {
    // library의 로그에는 설정 파일의 내용이나 요청의 header가 섞일 수 있다. 화면에는 report가 적는 것만 남긴다.
    (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(Logger.ROOT_LOGGER_NAME).level = LogLevel.OFF
    val directory: Path = Path.of("").toAbsolutePath()
    val settings: Settings = Settings.load(directory)
    val clock: Clock = ClockConfiguration().clock()
    val sections: List<Pair<String, () -> List<Finding>>> = listOf(
        "설정" to { SettingsCheck(settings, directory).run() },
        "이 컴퓨터" to { MachineCheck(settings, directory).run() },
        "DB" to { DatabaseCheck(settings).run() },
        "Docker" to { DockerCheck(settings).run() },
        "GitHub" to { GitHubCheck(settings, clock).run() },
        "자원" to { ResourceCheck(settings, clock).run() },
    )
    // 설정을 읽지 못했으면 나머지는 모두 빈 설정으로 보게 되어 뜻이 없다.
    val meaningful = if (settings.problem == null) sections else sections.take(1)
    exitProcess(if (report(meaningful, settings.secrets, System.out)) 0 else 1)
}

// 항목마다 점검하고 바로 적는다. 실패가 없으면 true다.
fun report(sections: List<Pair<String, () -> List<Finding>>>, secrets: Collection<String>, out: PrintStream): Boolean {
    // 오류의 설명에 인증 정보가 섞여 나와도 화면에는 남기지 않는다.
    fun print(text: String) = out.println(secrets.fold(text) { masked, secret -> masked.replace(secret, "***") })

    var failures = 0
    for ((title, check) in sections) {
        print("\n$title")
        val findings: List<Finding> = try {
            check()
        } catch (e: Exception) {
            listOf(fail("점검하다가 예상하지 못한 오류가 났습니다: ${e.javaClass.simpleName}: ${e.message}", "이 항목은 확인되지 않았습니다. 오류의 내용을 보고 다시 실행합니다."))
        }
        for (finding in findings) {
            print("  [${finding.level.label}] ${finding.message.trim().prependIndent("         ").trimStart()}")
            if (finding.fix != null) print("         고치는 방법: ${finding.fix.prependIndent("           ").trimStart()}")
        }
        failures += findings.count { it.level == Level.FAIL }
    }
    print(if (failures == 0) "\n준비됐습니다. ./gradlew bootRun으로 서버를 켭니다." else "\n${failures}개를 고친 뒤 ./gradlew preflight를 다시 실행합니다.")
    return failures == 0
}

// 등록한 token과 key 전부.
val AdeProperties.secrets: List<String> get() = (resources.map { it.credential } + listOfNotNull(github.token)).filter { it.isNotBlank() }
