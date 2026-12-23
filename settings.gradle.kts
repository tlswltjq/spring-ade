pluginManagement {
    repositories {
        // Kotlin과 Spring Boot plugin은 Maven Central에 있다. 먼저 찾고, 없는 것만 plugin portal에서 받는다.
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // 로컬에 JDK 21이 없으면 내려받는다. 없으면 jvmToolchain(21)이 실패한다.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "spring-ade"
