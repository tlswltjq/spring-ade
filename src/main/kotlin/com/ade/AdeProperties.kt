package com.ade

import org.springframework.boot.context.properties.ConfigurationProperties

// 설정 ade.* 를 읽는다. 이 컴퓨터에서만 쓰는 값이라 ade-local.yml에 둔다.
@ConfigurationProperties("ade")
class AdeProperties(
    // 작업을 맡길 수 있는 저장소의 목록. 여기에 없는 저장소의 작업은 받지 않는다.
    val repositories: List<Repository> = emptyList(),
) {
    class Repository(
        // GitHub의 "owner/name". 대소문자까지 이 값과 같아야 한다.
        val name: String,
        // 작업 branch를 따고 PR을 보낼 기준 branch. 저장소의 기본 branch와 다를 수 있어 반드시 적는다.
        val baseBranch: String,
    )
}
