package com.ade

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty

// 저장소를 DB의 프로젝트로 등록하고 GitHub App과 로그인을 쓰는 서버(ade.mode=app)에만 만드는 bean.
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty("ade.mode", havingValue = "app")
annotation class ConditionalOnAppMode

// 설정 파일에 적은 저장소를 쓰는 서버(기본)에만 만드는 bean. 다른 값을 적으면 AdeProperties를 읽다가 실패해 켜지지 않는다.
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty("ade.mode", havingValue = "local", matchIfMissing = true)
annotation class ConditionalOnLocalMode
