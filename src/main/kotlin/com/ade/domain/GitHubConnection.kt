package com.ade.domain

// GitHub에 접근하는 주소와 token. 설정 ade.github에서 만든다(AdeConfiguration).
class GitHubConnection(
    val apiUrl: String,
    // 저장소를 clone하는 주소의 앞부분. 뒤에 "/owner/name.git"을 붙인다.
    val gitUrl: String,
    // 이슈를 읽고, clone과 push를 하고, PR을 여는 데 쓴다. agent에는 넘기지 않는다.
    val token: String,
)
