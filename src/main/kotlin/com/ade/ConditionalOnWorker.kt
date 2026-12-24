package com.ade

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty

// worker를 켰을 때만 만드는 bean. 끄지(ade.worker.enabled=false) 않으면 켠다. 꺼 두면 Docker나 GitHub token이 없어도 접수와 조회를 쓸 수 있다.
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty("ade.worker.enabled", havingValue = "true", matchIfMissing = true)
annotation class ConditionalOnWorker
