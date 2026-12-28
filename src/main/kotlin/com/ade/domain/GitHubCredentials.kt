package com.ade.domain

// GitHub의 주소. 설정 ade.github에서 만든다(AdeConfiguration).
class GitHubEndpoint(
    val apiUrl: String,
    // 저장소를 clone하는 주소의 앞부분. 뒤에 "/owner/name.git"을 붙인다.
    val gitUrl: String,
    // 이슈나 PR에 붙인 그림을 잠깐 받을 수 있게 GitHub가 내주는 서버.
    val pictureUrl: String = PICTURE_URL,
) {
    companion object {
        const val PICTURE_URL = "https://private-user-images.githubusercontent.com"
    }
}

// 저장소 하나를 지금 부를 이름과 token. 이슈를 읽고, clone과 push를 하고, PR을 여는 데 쓴다. agent에는 넘기지 않는다.
class GitHubAccess(
    // GitHub의 "owner/name". 저장소의 이름이 바뀌었으면 새 이름이다.
    val name: String,
    val token: String,
)

// 저장소마다 쓸 token을 준다. 부를 때마다 묻는다. token은 도중에 새것으로 바뀔 수 있다.
interface GitHubCredentialProvider {
    // GitHub에 닿지 않아 받지 못했으면 GitHubUnavailableException이다. 저장소를 쓸 수 없게 됐으면 IllegalStateException이다.
    fun access(repository: RepositoryRef): GitHubAccess

    // GitHub가 그 token을 거절했다. 다음에 access를 부르면 새것을 줄 수 있으면 true다.
    fun discard(repository: RepositoryRef, token: String): Boolean
}

// 설정에 적은 token 하나를 모든 저장소에 쓴다.
class FixedCredentialProvider(
    private val token: String,
) : GitHubCredentialProvider {
    init {
        require(isHeaderValue(token)) { "ade.github.token에 빈칸, 줄바꿈이나 쓸 수 없는 글자가 있습니다." }
    }

    override fun access(repository: RepositoryRef): GitHubAccess = GitHubAccess(repository.name, token)

    override fun discard(repository: RepositoryRef, token: String): Boolean = false
}

// HTTP header에 그대로 넣을 수 있는 인증 정보인지. terminal에서 복사하면 줄바꿈이 섞이기도 한다.
// 넣을 수 없는 값이면 HTTP client가 그 값을 담은 예외를 던져, 인증 정보가 로그에 남는다.
fun isHeaderValue(credential: String): Boolean = credential.isNotEmpty() && credential.all { it in '!'..'~' }
