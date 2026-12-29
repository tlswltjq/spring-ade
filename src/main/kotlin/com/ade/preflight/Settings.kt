package com.ade.preflight

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import java.nio.file.Path
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.core.env.Environment
import org.springframework.core.env.SimpleCommandLinePropertySource
import org.springframework.core.env.StandardEnvironment
import org.yaml.snakeyaml.error.MarkedYAMLException

// 서버가 읽을 설정. 읽지 못했으면 problem에 이유가 있고 나머지는 기본값이다.
class Settings(
    val environment: Environment,
    val properties: AdeProperties,
    val problem: Finding? = null,
    // 파일을 읽지 못했으면 false다. 나머지 점검은 모두 빈 설정을 보게 되어 뜻이 없다.
    val isLoaded: Boolean = true,
) {
    val secrets: List<String> = properties.secrets + listOfNotNull(environment.getProperty("spring.datasource.password")?.takeIf { it.length >= MIN_SECRET })

    // 쓸 수 있게 적은 저장소만. 잘못 적은 것은 SettingsCheck가 알린다.
    val repositories: List<AdeProperties.Repository> = properties.repositories.filter { problemOf { projectCatalog(AdeProperties(repositories = listOf(it))) } == null }

    companion object {
        // 짧은 비밀번호를 가리면 상관없는 글자까지 지워진다. 예시의 비밀번호는 "ade"다.
        private const val MIN_SECRET = 8

        // 서버와 같은 순서로 application.yml, ade-local.yml, 환경 변수를 읽는다. bean은 만들지 않는다. arguments는 테스트가 설정을 더할 때 쓴다.
        fun load(directory: Path, vararg arguments: String): Settings {
            // SpringApplication으로 읽으면 실패했을 때 그 줄의 내용을 로그에 적는다.
            val environment = StandardEnvironment()
            environment.propertySources.addFirst(SimpleCommandLinePropertySource(*arguments))
            try {
                ConfigDataEnvironmentPostProcessor.applyTo(environment)
                // user-name처럼 다른 표기로 적은 것도 서버처럼 찾는다.
                ConfigurationPropertySources.attach(environment)
            } catch (e: Exception) {
                return Settings(StandardEnvironment(), AdeProperties(), unreadable(e, directory), isLoaded = false)
            }
            return try {
                Settings(environment, Binder.get(environment).bindOrCreate("ade", AdeProperties::class.java))
            } catch (e: BindException) {
                // 원인의 설명에는 적은 값이 들어 있다. 자리를 잘못 적은 token일 수 있어 설정의 이름만 보여 준다.
                Settings(environment, AdeProperties(), fail("설정 ${e.name}을 읽지 못했습니다. 빠졌거나 모양이 맞지 않습니다.", "docs/guide.md와 ade-local.example.yml에서 그 설정을 찾아 맞춥니다."))
            } catch (e: IllegalArgumentException) {
                // 설명에 적은 값이 들어 있다.
                Settings(StandardEnvironment(), AdeProperties(), fail("설정에 적은 \${...}를 풀지 못했습니다.", "가리키는 이름이 있는지, 자기 자신을 가리키지 않는지 확인합니다."), isLoaded = false)
            }
        }

        private fun unreadable(e: Exception, directory: Path): Finding {
            // 예외의 설명에는 그 줄의 내용이 들어 있다. 줄 번호만 쓴다.
            val line: Int? = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<MarkedYAMLException>().firstOrNull()?.problemMark?.line
            val where: String = if (line == null) "" else " ${line + 1}번째 줄 근처의 들여쓰기나 기호가 YAML에 맞지 않습니다."
            return fail("${directory.resolve(LOCAL_SETTINGS)}을 읽지 못했습니다.$where", "들여쓰기는 빈칸으로 맞추고, 특수 문자가 든 값은 따옴표로 감쌉니다.")
        }

        const val LOCAL_SETTINGS = "ade-local.yml"
    }
}

// 서버가 뜰 때와 같은 코드로 설정값을 만들어 보고, 거절하면 그 이유를 돌려준다.
fun problemOf(create: AdeConfiguration.() -> Unit): String? = try {
    AdeConfiguration().create()
    null
} catch (e: IllegalArgumentException) {
    e.message
}
