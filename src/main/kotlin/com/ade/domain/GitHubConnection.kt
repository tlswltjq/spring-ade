package com.ade.domain

// GitHub에 접근하는 주소와 token. 설정 ade.github에서 만든다(AdeConfiguration).
class GitHubConnection(
    val apiUrl: String,
    // 저장소를 clone하는 주소의 앞부분. 뒤에 "/owner/name.git"을 붙인다.
    val gitUrl: String,
    // 없으면 로그인하지 않고 읽는다. 공개 저장소만 읽을 수 있고 한 시간에 60번까지다.
    val token: String?,
)
