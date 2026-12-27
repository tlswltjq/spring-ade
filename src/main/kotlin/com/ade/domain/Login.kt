package com.ade.domain

import java.net.URI
import java.net.URISyntaxException

// 아래는 모두 설정 ade.app에서 만든다(LoginConfiguration). 거절할 때의 글에 적은 값을 넣지 않는다. 자리를 잘못 적은 비밀일 수 있다.

// 사람이 browser로 여는 이 서버의 주소. 밖으로 알려 주는 주소는 요청이 아니라 여기서 만든다.
class SiteAddress(baseUrl: String) {
    private val uri: URI = webAddress(baseUrl, "ade.app.base-url")

    // 끝에 "/"가 없다. 예: https://ade.example.com
    val url: String = uri.toString()

    // https가 아니면 이 컴퓨터에서만 연다. 그때는 cookie에 Secure를 붙이면 browser가 돌려보내지 않을 수 있다.
    val isSecure: Boolean = uri.scheme == "https"

    private val host: String = withoutDefaultPort(uri.authority)

    // 요청의 Host가 이 주소의 것인지. 앞의 proxy는 받은 Host를 그대로 넘겨야 한다.
    fun isHost(value: String?): Boolean = value != null && withoutDefaultPort(value.lowercase()) == host

    private fun withoutDefaultPort(authority: String): String = authority.removeSuffix(if (isSecure) ":443" else ":80")
}

// GitHub App으로 로그인하는 데 쓰는 것.
class LoginClient(
    val clientId: String,
    val clientSecret: String,
    webUrl: String,
) {
    // 사람이 여는 GitHub의 주소. 끝에 "/"가 없다.
    val webUrl: String = webAddress(webUrl, "ade.app.web-url").toString()

    init {
        require(isHeaderValue(clientId)) { "ade.app.client-id를 적어야 합니다. 빈칸이나 줄바꿈이 있으면 안 됩니다." }
        require(isHeaderValue(clientSecret)) { "ade.app.client-secret을 적어야 합니다. 빈칸이나 줄바꿈이 있으면 안 됩니다." }
    }
}

// GitHub App을 설치하는 GitHub의 화면.
class InstallationPage(
    webUrl: String,
    slug: String,
) {
    private val url: String = "${webAddress(webUrl, "ade.app.web-url")}/apps/$slug/installations/new"

    init {
        require(Regex("[a-z0-9-]+").matches(slug)) { "ade.app.slug에는 GitHub App의 주소(github.com/apps/<slug>)에 나오는 이름을 적습니다." }
    }

    // GitHub는 설치가 끝나면 state를 그대로 돌려준다. state에는 주소에 그대로 쓸 수 있는 글자만 있다.
    fun url(state: String): String = "$url?state=$state"
}

// 로그인할 수 있는 한 사람.
class Operator(
    val gitHubUserId: Long,
) {
    init {
        require(gitHubUserId > 0) { "ade.app.operator-id에는 GitHub의 숫자 id를 적습니다." }
    }
}

// GitHub의 사람. id는 이름이 바뀌어도 같다.
class GitHubUser(
    val id: Long,
    val login: String,
)

// token의 주인을 읽는다. token이 거절당하면 LoginExpiredException, GitHub에 닿지 않으면 GitHubUnavailableException이다.
interface GitHubUsers {
    fun findOwner(token: UserToken): GitHubUser
}

// 운영자가 아닌 사람이 로그인하려고 했다.
class LoginRefusedException : RuntimeException()

// 로그인한 사람의 것으로 확인할 수 없는 설치다. 아무것도 저장하지 않았다.
class InstallationNotConfirmedException : RuntimeException()

// https이거나 이 컴퓨터의 주소여야 한다. 로그인의 비밀과 session이 오가는 주소다.
private fun webAddress(value: String, name: String): URI {
    val uri: URI? = try {
        URI(value.trim().lowercase().removeSuffix("/"))
    } catch (_: URISyntaxException) {
        null
    }
    val isPlain: Boolean = uri != null && uri.host != null && uri.userInfo == null && uri.path.isNullOrEmpty() && uri.query == null && uri.fragment == null
    require(uri != null && isPlain && (uri.scheme == "https" || (uri.scheme == "http" && uri.host in LOCAL_NAMES))) {
        "${name}에는 https://로 시작하는 주소만 경로 없이 적습니다. 이 컴퓨터에서만 쓰면 http://localhost:8080도 됩니다."
    }
    return uri
}

// 이 컴퓨터를 가리키는 이름.
val LOCAL_NAMES: Set<String> = setOf("localhost", "127.0.0.1", "[::1]")
