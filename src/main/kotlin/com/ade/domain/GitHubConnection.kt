package com.ade.domain

// GitHub에 접근하는 주소와 token. 설정 ade.github에서 만든다(AdeConfiguration).
class GitHubConnection(
    val apiUrl: String,
    // 저장소를 clone하는 주소의 앞부분. 뒤에 "/owner/name.git"을 붙인다.
    val gitUrl: String,
    // 이슈를 읽고, clone과 push를 하고, PR을 여는 데 쓴다. agent에는 넘기지 않는다.
    val token: String,
) {
    init {
        require(isHeaderValue(token)) { "ade.github.token에 빈칸, 줄바꿈이나 쓸 수 없는 글자가 있습니다." }
    }
}

// HTTP header에 그대로 넣을 수 있는 인증 정보인지. terminal에서 복사하면 줄바꿈이 섞이기도 한다.
// 넣을 수 없는 값이면 HTTP client가 그 값을 담은 예외를 던져, 인증 정보가 로그에 남는다.
fun isHeaderValue(credential: String): Boolean = credential.isNotEmpty() && credential.all { it in '!'..'~' }
