import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    // Kotlin 버전은 Spring Boot 4.2.1이 관리하는 버전(kotlin.version)과 맞춘다.
    kotlin("jvm") version "2.4.21"
    // Kotlin 클래스는 기본이 final이다. Spring이 프록시를 만들 수 있게 @Component 계열 클래스를 open으로 연다.
    kotlin("plugin.spring") version "2.4.21"
    // JPA 엔티티에 인자 없는 생성자를 만들어 준다. Hibernate가 엔티티를 만들 때 필요하다.
    kotlin("plugin.jpa") version "2.4.21"
    id("org.springframework.boot") version "4.2.1"
}

group = "com.ade"
// release의 앞자리. 끝자리는 deploy/release.sh가 release마다 올린다. 크게 바뀌었을 때만 "0.2"처럼 고친다.
version = "0.1"

// Hibernate는 지연 로딩을 위해 엔티티를 상속한 프록시를 만든다. Kotlin 클래스는 기본이 final이라 열어 준다.
allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Spring의 null 관련 애너테이션을 Kotlin 타입 검사에 엄격하게 반영한다.
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

repositories {
    mavenCentral()
}

// 가짜 GitHub. 체험(demo/)과 테스트가 함께 쓴다. 서버의 jar에는 들어가지 않는다.
val demo: SourceSet = sourceSets.create("demo") {
    compileClasspath += sourceSets.main.get().output + configurations.compileClasspath.get()
}

dependencies {
    // 의존성 버전은 Spring Boot BOM이 정한다. 아래에는 버전을 적지 않는다.
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))

    // HTTP 서버(Spring MVC + 내장 Tomcat)
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    // 현황 화면(/ui)의 HTML을 서버가 그린다.
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
    // GitHub로 로그인한다(ade.mode=app). session, CSRF, OAuth2를 맡는다. local에서는 켜지지 않는다.
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    // 기동 여부를 확인할 /actuator/health
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // 지표를 Prometheus가 읽는 형식으로 내보낸다(/actuator/prometheus).
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    // Spring이 Kotlin 클래스의 생성자·null 가능성을 읽는 데 필요하다.
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // 요청 JSON을 Kotlin 클래스로 읽는 데 필요하다.
    implementation("tools.jackson.module:jackson-module-kotlin")

    // DB 접근(Spring Data JPA + Hibernate)
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    // 테이블은 Flyway 마이그레이션으로 만든다.
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    runtimeOnly("org.flywaydb:flyway-mysql")
    runtimeOnly("com.mysql:mysql-connector-j")

    // 이슈를 분석하는 자체 agent가 모델을 부른다. 자동 설정(starter)은 쓰지 않는다. API key가 자원마다 다르다.
    // Spring Boot BOM 밖이라 버전을 직접 적는다. Spring AI 2.1은 Spring Boot 4.2와 맞는다.
    implementation("org.springframework.ai:spring-ai-anthropic:2.1.1")

    // agent에게 보여 줄 글에서 화면에 보이지 않는 HTML 주석을 찾는다. Spring Boot BOM 밖이라 버전을 직접 적는다.
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("org.commonmark:commonmark-ext-footnotes:0.33.0")
    // agent의 글을 화면에 그릴 때 표를 읽는다(api/ui의 Markdown). agent에 넘길 글에는 쓰지 않는다(VisibleText).
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.33.0")

    testImplementation(demo.output)
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    // 테스트에서 MySQL을 Docker 컨테이너로 띄운다.
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-mysql")
    // 레이어 참조 규칙 검사. Spring Boot BOM 밖이라 버전을 직접 적는다.
    testImplementation("com.tngtech.archunit:archunit:1.4.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    // Spring의 context를 설정마다 하나씩 띄워 끝까지 다시 쓴다. 기본값(512MB)으로는 전체를 돌릴 때 모자란다.
    maxHeapSize = "2g"
    // context마다 MySQL이 하나씩 뜬다. 다 남겨 두면 끝에는 6GB를 넘어 ADE의 container에서 process가 죽는다. 오래 쓰지 않은 것부터 닫는다.
    systemProperty("spring.test.context.cache.maxSize", 4)
    // 테스트 클래스마다 몇 개가 돌았는지 로그에 남긴다. CI 로그만 보고 DB 테스트가 실제로 돌았는지 알 수 있다.
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {}
        override fun beforeTest(testDescriptor: TestDescriptor) {}
        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.className != null) {
                logger.lifecycle(
                    "${suite.className}: ${result.testCount}개 중 성공 ${result.successfulTestCount}, " +
                        "실패 ${result.failedTestCount}, 건너뜀 ${result.skippedTestCount}",
                )
            }
        }
    })
}

// main이 둘이다(서버와 preflight). 서버를 실행하고 jar로 묶을 때 쓸 것을 정한다.
springBoot {
    mainClass = "com.ade.AdeApplicationKt"
}

// 서버를 켜기 전에 설정과 이 컴퓨터, 계정의 권한을 확인한다. bootRun과 같은 폴더에서 같은 설정을 읽는다.
tasks.register<JavaExec>("preflight") {
    description = "서버를 켜기 전에 빠진 token이나 Docker의 문제를 찾는다."
    group = "application"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.ade.preflight.PreflightKt"
    systemProperty("stdout.encoding", "UTF-8")
}

// 체험(demo/)의 가짜 GitHub를 실행할 파일.
tasks.register<Sync>("demoGitHub") {
    description = "체험에 쓰는 가짜 GitHub를 build/demo-github에 모은다."
    group = "application"
    into(layout.buildDirectory.dir("demo-github"))
    into("classes") { from(sourceSets.main.get().output.classesDirs, demo.output.classesDirs) }
    into("lib") {
        from(configurations.runtimeClasspath)
        include("kotlin-*.jar", "jackson-*.jar")
    }
}

tasks.test {
    useJUnitPlatform {
        // container 테스트는 image와 network를 먼저 만들어야 한다. containerTest로 따로 돌린다.
        excludeTags("container", "crash", "fault")
    }
    // CI가 둘로 나누어 돌린다. 한쪽은 고른 package, 다른 쪽은 그 나머지 전부라 새 테스트가 빠지지 않는다.
    // 한 컴퓨터에서 maxParallelForks로 나누면 MySQL container가 두 배로 떠서 메모리가 모자란다.
    val core: List<String> = listOf("com.ade.application.*", "com.ade.domain.*")
    when (val part: String? = providers.gradleProperty("testPart").orNull) {
        null -> {}
        "core" -> filter { core.forEach { includeTestsMatching(it) } }
        "rest" -> filter { core.forEach { excludeTestsMatching(it) } }
        else -> throw GradleException("testPart는 core나 rest여야 한다: $part")
    }
}

// Docker가 없는 곳에서 돌리는 테스트. DB가 필요한 테스트(@Tag("db"))만 뺀다. CI는 test로 전부 돌린다.
tasks.register<Test>("unitTest") {
    description = "DB가 필요 없는 테스트만 실행한다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        excludeTags("db", "container", "crash", "fault")
    }
}

// agent의 container를 실제로 띄우는 테스트. docker/compose.yml의 image와 proxy를 먼저 준비한다(README).
tasks.register<Test>("containerTest") {
    description = "agent의 container를 띄우는 테스트만 실행한다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("container")
    }
    // image나 network가 바뀐 것을 Gradle은 모른다. 항상 다시 돌린다.
    outputs.upToDateWhen { false }
}

// 서버를 임의의 순간에 강제로 끝내고 다시 켜기를 되풀이하는 테스트. 준비할 것은 containerTest와 같다.
//   ./gradlew crashTest -Pkills=100
tasks.register<Test>("crashTest") {
    description = "서버를 강제로 끝내고 다시 켜며 작업이 이어지는지 본다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("crash")
    }
    systemProperty("ade.crash.kills", providers.gradleProperty("kills").getOrElse("5"))
    // 테스트 코드가 섞이지 않은 서버를 띄운다.
    val server: FileCollection = sourceSets.main.get().runtimeClasspath
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dade.crash.server=${server.asPath}") })
    // 결과의 숫자를 화면에 보여 준다.
    testLogging.showStandardStreams = true
    // CI에서 실패하면 무엇이 어긋났는지 로그에 남는다.
    testLogging.exceptionFormat = TestExceptionFormat.FULL
    outputs.upToDateWhen { false }
}

// 켜 둔 서버에 DB와 GitHub의 장애를 겹쳐 일으키는 테스트. 준비할 것은 containerTest와 같다.
//   ./gradlew faultTest -Pseconds=600 -Pseed=7
tasks.register<Test>("faultTest") {
    description = "DB와 GitHub를 끊고 답을 잃게 하며 작업이 끝까지 가는지 본다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("fault")
    }
    systemProperty("ade.fault.seconds", providers.gradleProperty("seconds").getOrElse("60"))
    systemProperty("ade.fault.seed", providers.gradleProperty("seed").getOrElse("1"))
    // 테스트 코드가 섞이지 않은 서버를 띄운다.
    val server: FileCollection = sourceSets.main.get().runtimeClasspath
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dade.crash.server=${server.asPath}") })
    testLogging.showStandardStreams = true
    testLogging.exceptionFormat = TestExceptionFormat.FULL
    outputs.upToDateWhen { false }
}

// 자원을 고르는 배분 규칙을 선착순과 비교한 표를 출력한다. 시간을 빨리 감는 실험이라 agent도 DB도 쓰지 않는다.
tasks.register<JavaExec>("allocationReport") {
    description = "배분 규칙을 선착순과 비교한다."
    group = "verification"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.ade.simulation.AllocationReportKt"
    // 표가 한글이다.
    systemProperty("stdout.encoding", "UTF-8")
}

// 가짜 agent로 부하를 걸고 서버가 얼마나 느려지는지 표로 출력한다. Docker로 MySQL을 띄운다. 컴퓨터마다 숫자가 달라 CI에서는 돌리지 않는다.
//   ./gradlew loadReport -Psizes=20000x1000
tasks.register<JavaExec>("loadReport") {
    description = "가짜 agent로 부하를 걸어 서버의 한계를 잰다."
    group = "verification"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.ade.load.LoadReportKt"
    args(listOfNotNull(providers.gradleProperty("sizes").orNull))
    systemProperty("stdout.encoding", "UTF-8")
}
