package com.ade.storage

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Base64

// 가짜 ChatGPT 로그인. Codex CLI가 쓰는 auth.json과 모양이 같고, token의 서명은 가짜다.
// id는 token마다 다르게 준다. 같은 시각에 만료되는 token을 구분한다.
fun testCodexToken(expiresAt: Instant, id: String = "a"): String {
    fun encode(json: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    val claims = """{"email":"someone@example.com","exp":${expiresAt.epochSecond},"jti":"$id-${"x".repeat(60)}","https://api.openai.com/auth":{"chatgpt_plan_type":"plus","chatgpt_user_id":"user_test","chatgpt_account_id":"acct_test"}}"""
    return "${encode("""{"alg":"RS256","typ":"JWT"}""")}.${encode(claims)}.${encode("signature-of-$id")}"
}

// 로그인 폴더에 auth.json을 쓴다. more는 Codex가 뒤에 더할지 모르는 값이다.
fun writeTestCodexLogin(directory: Path, accessToken: String, refreshToken: String = "refresh-token-${"r".repeat(40)}", more: String = ""): Path {
    Files.createDirectories(directory)
    return Files.writeString(
        directory.resolve("auth.json"),
        """{"auth_mode":"chatgpt","OPENAI_API_KEY":null,"tokens":{"id_token":"$accessToken","access_token":"$accessToken","refresh_token":"$refreshToken","account_id":"acct_test"},"last_refresh":"2026-12-29T00:00:00Z"$more}""",
    )
}
