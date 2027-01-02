package com.ade

import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClass.Predicates.INTERFACES
import com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage
import com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage
import com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleNameEndingWith
import com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleNameStartingWith
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.core.domain.properties.CanBeAnnotated.Predicates.annotatedWith
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations

// docs/guide.md "코드 규칙"의 레이어 참조 규칙을 검사한다.
// 레이어는 이렇게 가린다.
//   Presentation = api 패키지
//   Business     = application 패키지 (@Service, 기능 하나에 클래스 하나)
//   Implement    = domain 패키지의 @Component 클래스와 port(외부 호출의 interface)
//   Data Access  = storage 패키지 (port의 HTTP 구현 Http...가 여기 있다)
// domain 패키지의 나머지(값, 예외)는 레이어 사이를 오가는 타입이라 Presentation과 Business가 함께 쓴다.
class LayerRulesTest {
    private val classes: JavaClasses = ClassFileImporter()
        .withImportOption(ImportOption.DoNotIncludeTests())
        // 가짜 GitHub(src/demo)는 서버의 코드가 아니다.
        .withImportOption { !it.contains("/kotlin/demo/") }
        .importPackages("com.ade")

    @Test
    @DisplayName("Presentation은 Data Access를 참조하지 않는다 (건너뛰기 금지)")
    fun presentationDoesNotUseDataAccess() {
        noClasses().that().resideInAPackage(API)
            .should().dependOnClassesThat().resideInAPackage(STORAGE)
            .check(classes)
    }

    @Test
    @DisplayName("Presentation은 Implement를 참조하지 않는다 (건너뛰기 금지)")
    fun presentationDoesNotUseImplement() {
        noClasses().that().resideInAPackage(API)
            .should().dependOnClassesThat(IMPLEMENT)
            .check(classes)
    }

    @Test
    @DisplayName("Business는 Data Access를 참조하지 않는다 (건너뛰기 금지)")
    fun businessDoesNotUseDataAccess() {
        noClasses().that(BUSINESS)
            .should().dependOnClassesThat().resideInAPackage(STORAGE)
            .check(classes)
    }

    @Test
    @DisplayName("Business는 다른 Business를 참조하지 않는다 (같은 레이어 참조 금지)")
    fun businessDoesNotUseOtherBusiness() {
        noClasses().that(BUSINESS)
            .should().dependOnClassesThat(BUSINESS)
            .check(classes)
    }

    @Test
    @DisplayName("Business와 domain은 Presentation을 참조하지 않는다 (역방향 금지)")
    fun lowerLayersDoNotUsePresentation() {
        noClasses().that().resideInAnyPackage(APPLICATION, DOMAIN)
            .should().dependOnClassesThat().resideInAPackage(API)
            .check(classes)
    }

    @Test
    @DisplayName("application 패키지의 클래스는 모두 @Service다 (Business만 둔다)")
    fun applicationHoldsOnlyBusiness() {
        classes().that().resideInAPackage(APPLICATION).and().areTopLevelClasses()
            .should().beAnnotatedWith(Service::class.java)
            .check(classes)
    }

    @Test
    @DisplayName("Business 클래스의 공개 메서드는 execute 하나다 (기능 하나에 클래스 하나)")
    fun businessHasSingleEntryPoint() {
        // 기본값이 있는 인자를 채우려고 컴파일러가 만든 것(execute$default)은 세지 않는다.
        methods().that().areDeclaredInClassesThat().resideInAPackage(APPLICATION).and().arePublic().and().doNotHaveModifier(JavaModifier.SYNTHETIC)
            // 값 클래스(TaskId)를 받거나 돌려주는 메서드는 바이트코드에서 이름 뒤에 해시가 붙는다(execute-xxxx).
            .should().haveNameMatching("execute(-.+)?")
            .check(classes)
    }

    @Test
    @DisplayName("domain 패키지에는 @Service를 두지 않는다 (Business는 application에 둔다)")
    fun domainHoldsNoBusiness() {
        noClasses().that().resideInAPackage(DOMAIN)
            .should().beAnnotatedWith(Service::class.java)
            .check(classes)
    }

    @Test
    @DisplayName("Implement는 Business를 참조하지 않는다 (역방향 금지)")
    fun implementDoesNotUseBusiness() {
        noClasses().that(IMPLEMENT)
            .should().dependOnClassesThat(BUSINESS)
            .check(classes)
    }

    @Test
    @DisplayName("Data Access는 위 레이어를 참조하지 않는다 (역방향 금지). port와 domain의 값, 예외는 참조할 수 있다")
    fun dataAccessDoesNotUseUpperLayers() {
        noClasses().that().resideInAPackage(STORAGE)
            .should().dependOnClassesThat(resideInAnyPackage(API, APPLICATION).or(IMPLEMENT_CLASS))
            .check(classes)
    }

    @Test
    @DisplayName("Implement는 Entity, JPA repository, Spring Data, JPA, Hibernate, DB 예외를 참조하지 않는다 (storage의 Repository만 쓴다)")
    fun implementDoesNotUsePersistenceTechnology() {
        noClasses().that().resideInAPackage(DOMAIN)
            .should().dependOnClassesThat(
                resideInAPackage(STORAGE).and(simpleNameEndingWith("Entity").or(simpleNameEndingWith("JpaRepository")))
                    .or(resideInAnyPackage("org.springframework.data..", "org.springframework.dao..", "jakarta.persistence..", "org.hibernate..")),
            )
            .check(classes)
    }

    @Test
    @DisplayName("외부 호출은 port로만 참조한다 (HTTP 구현은 storage 밖에서 쓰지 않는다)")
    fun serviceCallsAreUsedThroughPorts() {
        noClasses().that().resideOutsideOfPackage(STORAGE)
            .should().dependOnClassesThat(resideInAPackage(STORAGE).and(simpleNameStartingWith("Http")))
            .check(classes)
    }

    @Test
    @DisplayName("Spring AI와 Anthropic SDK는 storage에서만 쓴다 (모델을 부르는 library가 바뀌어도 분석의 규칙은 그대로 둔다)")
    fun modelLibraryStaysInDataAccess() {
        noClasses().that().resideOutsideOfPackage(STORAGE)
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework.ai..", "com.anthropic..")
            .check(classes)
    }

    @Test
    @DisplayName("서버는 따로 실행하는 프로그램(preflight, cli)을 참조하지 않는다")
    fun serverDoesNotUseSeparatePrograms() {
        noClasses().that().resideOutsideOfPackages(PREFLIGHT, CLI)
            .should().dependOnClassesThat().resideInAnyPackage(PREFLIGHT, CLI)
            .check(classes)
    }

    @Test
    @DisplayName("점검 프로그램(preflight)은 ade 명령의 프로그램(cli)을 참조하지 않는다")
    fun preflightDoesNotUseCli() {
        noClasses().that().resideInAPackage(PREFLIGHT)
            .should().dependOnClassesThat().resideInAPackage(CLI)
            .check(classes)
    }

    @Test
    @DisplayName("따로 실행하는 프로그램(preflight, cli)의 class는 서버가 bean으로 찾지 않는다 (@Component 계열과 @Configuration을 붙이지 않는다)")
    fun separateProgramsHoldNoServerBeans() {
        noClasses().that().resideInAnyPackage(PREFLIGHT, CLI)
            .should().beAnnotatedWith(Component::class.java).orShould().beMetaAnnotatedWith(Component::class.java)
            .check(classes)
    }

    @Test
    @DisplayName("Micrometer는 storage에서만 쓴다 (지표의 이름과 형식은 RunMetrics의 구현만 안다)")
    fun metricsLibraryStaysInDataAccess() {
        noClasses().that().resideOutsideOfPackage(STORAGE)
            .should().dependOnClassesThat().resideInAPackage("io.micrometer..")
            .check(classes)
    }

    @Test
    @DisplayName("Business는 TransactionTemplate을 쓰지 않는다 (트랜잭션은 execute의 @Transactional이나 단계를 맡은 Implement가 연다)")
    fun businessDoesNotUseTransactionTemplate() {
        noClasses().that(BUSINESS)
            .should().dependOnClassesThat().areAssignableTo(TransactionOperations::class.java)
            .check(classes)
    }

    @Test
    @DisplayName("Data Access에는 @Transactional을 두지 않는다 (트랜잭션은 Business나 단계를 맡은 Implement가 연다)")
    fun dataAccessOpensNoTransaction() {
        noClasses().that().resideInAPackage(STORAGE)
            .should().beAnnotatedWith(Transactional::class.java)
            .check(classes)
        noMethods().that().areDeclaredInClassesThat().resideInAPackage(STORAGE)
            .should().beAnnotatedWith(Transactional::class.java)
            .check(classes)
    }

    @Test
    @DisplayName("시각은 Clock bean으로만 얻는다 (인자 없는 now(), 시스템 시계 직접 사용 금지. ClockConfiguration만 예외)")
    fun timeComesFromClock() {
        val nowTypes = listOf(Instant::class.java, LocalDateTime::class.java, LocalDate::class.java, LocalTime::class.java, OffsetDateTime::class.java, ZonedDateTime::class.java)
        nowTypes.forEach { type ->
            noClasses().should().callMethod(type, "now").check(classes)
        }
        noClasses().should().callMethod(System::class.java, "currentTimeMillis").check(classes)
        noClasses().that().doNotHaveSimpleName("ClockConfiguration")
            .should().callMethod(Clock::class.java, "systemUTC")
            .orShould().callMethod(Clock::class.java, "systemDefaultZone")
            .check(classes)
    }

    companion object {
        private const val API = "com.ade.api.."
        private const val APPLICATION = "com.ade.application.."
        private const val DOMAIN = "com.ade.domain.."
        private const val STORAGE = "com.ade.storage.."
        private const val PREFLIGHT = "com.ade.preflight.."
        private const val CLI = "com.ade.cli.."

        private val BUSINESS: DescribedPredicate<JavaClass> =
            resideInAPackage(APPLICATION).`as`("Business(application 패키지)")
        private val IMPLEMENT_CLASS: DescribedPredicate<JavaClass> =
            resideInAPackage(DOMAIN).and(annotatedWith(Component::class.java)).`as`("Implement class(domain의 @Component)")
        private val IMPLEMENT: DescribedPredicate<JavaClass> =
            IMPLEMENT_CLASS.or(resideInAPackage(DOMAIN).and(INTERFACES)).`as`("Implement(domain의 @Component와 port)")
    }
}
