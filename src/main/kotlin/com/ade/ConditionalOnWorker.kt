package com.ade

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty

// worker를 켰을 때(ade.worker.enabled=true)만 만드는 bean. 꺼 두면 에이전트를 설정하지 않아도 접수와 조회를 쓸 수 있다.
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty("ade.worker.enabled", havingValue = "true")
annotation class ConditionalOnWorker
