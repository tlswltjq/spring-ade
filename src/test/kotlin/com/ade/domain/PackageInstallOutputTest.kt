package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

// 받는 곳과 proxy가 끊거나 429, 503, 403, 404를 답하게 하고 도구를 돌려 얻은 출력을 줄여 쓴다(npm 11, pnpm 10.20, yarn 1.22과 4.12, pip 26.3, uv 0.14, Go 1.25, Maven 3.6부터 4.0).
class PackageInstallOutputTest {
    @Test
    @DisplayName("라이브러리를 받다가 연결이 끊기거나 호출 한도에 걸린 것을 알아본다")
    fun tellsDownloadFailure() {
        val outputs: List<String> = listOf(
            npm("E429", "429 Too Many Requests - GET https://registry.npmjs.org/is-number"),
            npm("E503", "503 Service Unavailable - GET https://registry.npmjs.org/is-number"),
            npm("ECONNRESET", "network request to https://registry.npmjs.org/is-number failed, reason: socket hang up"),
            npm("FETCH_ERROR", "network timeout at: https://registry.npmjs.org/is-number"),
            pnpm("ERR_PNPM_FETCH_429\u2009 GET https://registry.npmjs.org/is-number: Too Many Requests - 429"),
            pnpm("ERR_PNPM_META_FETCH_FAIL\u2009 GET https://registry.npmjs.org/is-number: request to https://registry.npmjs.org/is-number failed, reason: Socket timeout"),
            yarn1("error Error: https://registry.yarnpkg.com/is-number: Request \"https://registry.yarnpkg.com/is-number\" returned a 429"),
            yarn1("error Error: https://registry.yarnpkg.com/is-number: tunneling socket could not be established, statusCode=503"),
            yarn1("error Error: read ECONNRESET"),
            "ResponseError: Request failed \"503 undefined\"\n    at params.callback (yarn/lib/cli.js:66658:19) {\n  responseCode: 503\n}\n\nNode.js v24.24.0",
            yarn("YN0035: │ is-number@npm:7.0.0: The remote server failed to provide the requested resource", "YN0035: │   Response Code: 429 (Too Many Requests)"),
            yarn("YN0001: │ RequestError: Timeout awaiting 'socket' for 3000ms\n    at ClientRequest.<anonymous> (yarn.js:146:14230)"),
            yarn("YN0001: │ RequestError: Bad response: 503\n    at ClientRequest.<anonymous> (yarn.js:146:14258)"),
            pip("ReadTimeoutError(\"HTTPSConnectionPool(host='pypi.org', port=443): Read timed out. (read timeout=15.0)\")"),
            pip("OSError('Tunnel connection failed: 503 Service Unavailable')"),
            "Collecting iniconfig\n  ERROR: HTTP error 429 while getting https://files.pythonhosted.org/iniconfig.whl\nERROR: Could not install requirement iniconfig because of HTTP error 429 Client Error",
            "Collecting iniconfig\nERROR: Could not install packages due to an OSError: HTTPSConnectionPool(host='files.pythonhosted.org', port=443): Max retries exceeded with url: /iniconfig.whl (Caused by ResponseError('too many 503 error responses'))\n",
            // proxy는 떠 있지만 받는 곳에 닿지 못했다.
            npm("ERR_SSL_WRONG_VERSION_NUMBER", "request to https://registry.npmjs.org/is-number failed, reason: wrong version number"),
            yarn1("error Error: write EPROTO 001E07342E7F0000:error:0A00010B:SSL routines:tls_validate_record_header:wrong version number:tlsany_meth.c:77:\n"),
            pip("SSLError(1, '[SSL] record layer failure (_ssl.c:1087)')").replace("ERROR: Could", "Could not fetch URL https://pypi.org/simple/iniconfig/: There was a problem confirming the ssl certificate - skipping\nERROR: Could"),
            uv("client error (Connect)\n  cause: received corrupt message of type InvalidContentType"),
            corepack("code: 'ERR_SSL_WRONG_VERSION_NUMBER'"),
            uv("HTTP status client error (429 Too Many Requests) for url (https://pypi.org/simple/iniconfig/)"),
            // uv sync는 왜 필요한지도 뒤에 적는다.
            uv("HTTP status server error (503 Service Unavailable) for url (https://files.pythonhosted.org/foo.whl)\n\nhint: `foo` (v1.0) was included because `p` (v0) depends on `foo`").replace("fetch: ", "download "),
            uv("error sending request for url (https://pypi.org/simple/iniconfig/)\n  cause: client error (SendRequest)\n  cause: connection closed before message completed"),
            goTest("reading $GO_CMP: 429 Too Many Requests"),
            goTest("reading $GO_CMP: 429 Too Many Requests\n\tserver response: rate limited"),
            goTest("Get \"$GO_CMP\": Service Unavailable"),
            goTest("Get \"$GO_CMP\": EOF"),
            goTest("Get \"$GO_CMP\": read tcp 172.17.0.3:42830->172.17.0.1:9500: read: connection reset by peer"),
            goTest("Get \"$GO_CMP\": proxyconnect tcp: dial tcp: lookup ade-proxy on 127.0.0.11:53: no such host"),
            goTest("Get \"$GO_CMP\": http: server gave HTTP response to HTTPS client"),
            "go: downloading go1.27.0 (linux/amd64)\ngo: download go1.27.0: golang.org/toolchain@v0.0.1-go1.27.0.linux-amd64: Get \"https://proxy.golang.org/golang.org/toolchain/@v/v0.0.1-go1.27.0.linux-amd64.zip\": Service Unavailable\n",
            "go: example.com/calc imports\n\tgithub.com/google/go-cmp/cmp: github.com/google/go-cmp@v0.7.0: Get \"$GO_CMP\": Service Unavailable\n",
            maven("status code: 429, reason phrase: Too Many Requests (429)"),
            maven("status code: 503, reason phrase: Service Unavailable (503)"),
            maven("Transfer failed for https://repo.maven.apache.org/maven2/a.pom 503 Service Unavailable"),
            maven("transfer failed for https://repo.maven.apache.org/maven2/a.pom, status: 503 Service Unavailable"),
            maven("HTTP Status: 429"),
            maven("Connection to https://repo.maven.apache.org refused"),
            maven("Connection reset"),
            maven("Remote host terminated the handshake"),
            maven("Unsupported or unrecognized SSL message"),
            maven("Connect to ade-proxy:3128 [ade-proxy/172.18.0.2] failed: Connection refused (connect failed)"),
            maven("ade-proxy: Name or service not known"),
        )

        assertEquals(emptyList<String>(), outputs.filterNot { CheckOutput(it).isDownloadFailure })
    }

    @Test
    @DisplayName("없는 라이브러리, 막힌 주소, 실패한 테스트는 기다려서 풀리지 않는다")
    fun tellsOtherFailures() {
        val reset: String = npm("ECONNRESET", "network request failed")
        val outputs: List<String> = listOf(
            npm("E404", "404 Not Found - GET https://registry.npmjs.org/is-number"),
            npm("E403", "403 403 Forbidden - GET https://registry.npmjs.org/is-number"),
            npm("1", "Lifecycle script `test` failed with error:"),
            pnpm("ERR_PNPM_FETCH_403\u2009 GET https://registry.npmjs.org/is-number: Forbidden - 403"),
            pnpm("ERR_PNPM_OUTDATED_LOCKFILE\u2009 Cannot install with \"frozen-lockfile\""),
            yarn1("error Couldn't find package \"is-number\" on the \"npm\" registry."),
            yarn1("error Error: https://registry.yarnpkg.com/is-number: tunneling socket could not be established, statusCode=403"),
            yarn1("error Command failed with exit code 1."),
            yarn("YN0035: │ is-number@npm:7.0.0: Package not found", "YN0035: │   Response Code: 404 (Not Found)"),
            // 하나는 없고 하나는 끊겼다.
            yarn("YN0035: │   Response Code: 404 (Not Found)", "YN0001: │ RequestError: read ECONNRESET"),
            yarn("YN0001: │ RequestError: Bad response: 403"),
            "ERROR: Could not find a version that satisfies the requirement iniconfig (from versions: none)\nERROR: No matching distribution found for iniconfig",
            pip("OSError('Tunnel connection failed: 403 Forbidden')"),
            "error: No solution found when resolving dependencies\n  cause: Because iniconfig was not found in the package registry",
            uv("error sending request for url (https://pypi.org/simple/iniconfig/)\n  cause: client error (Connect)\n  cause: tunnel error: unsuccessful"),
            goTest("reading $GO_CMP: 404 Not Found"),
            // storage.googleapis.com을 allowed-hosts에 적지 않았다.
            goTest("Get \"https://storage.googleapis.com/proxy-golang-org-prod/a.zip?Expires=1\": Forbidden"),
            goTest("Get \"$GO_CMP\": EOF") + "--- FAIL: TestSum (0.00s)\n    calc_test.go:12: Sum(1, 2) = -1\nFAIL\nFAIL\texample.com/calc/b\t0.002s\nFAIL\n",
            "calc.go:3:42: undefined: c\nFAIL\texample.com/calc [build failed]\nFAIL\n",
            maven("status code: 403, reason phrase: Forbidden (403)"),
            maven("transfer failed for https://repo.maven.apache.org/maven2/a.pom, status: 403 Forbidden"),
            maven("HTTP Status: 403"),
            "[INFO] BUILD FAILURE\n[ERROR] Plugin a or one of its dependencies could not be resolved:\n[ERROR] \tCould not find artifact a:b:jar:1 in central (https://repo.maven.apache.org/maven2)\n",
            "[ERROR] Failures: \n[ERROR]   CalcTest.sums:9 expected: <3> but was: <-1>\n[INFO] \n[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0\n" + maven("Connection reset"),
            corepack("cause: RequestAbortedError [AbortError]: Proxy response (403) !== 200 when HTTP Tunneling"),
            "ResponseError: connect ECONNREFUSED 127.0.0.1:9200\n    at search (/workspace/search.js:3:9)\n\nNode.js v24.24.0",
            // 설치한 뒤에 다른 것이 실패했다. 테스트하는 프로그램의 log에 같은 말이 있을 수 있다.
            "$reset\n\nadded 3 packages in 2s\nTests: 1 failed, 3 passed",
            "$reset\n    AssertionError: expected 1 to be 2",
            "${uv("operation timed out")}\n=== 1 failed in 0.12s ===",
            "",
        )

        assertEquals(emptyList<String>(), outputs.filter { CheckOutput(it).isDownloadFailure })
    }

    @Test
    @DisplayName("한 줄이 아주 길어도 곧 끝난다")
    @Timeout(10)
    fun readsHostileOutput() {
        listOf("➤ YN0001: " to "RequestError: ", "Error: when performing the request to " to "UND_ERR_", "WARNING: Retrying (Retry(total=0," to "total=0,", "ERROR: " to "due to an OSError: ", "go: a: Get \"https://" to "https://a: ", "[ERROR] " to " Could not transfer artifact a from/to a (a): ").forEach { (start, repeated) ->
            assertFalse(CheckOutput(start + repeated.repeat(200_000 / repeated.length)).isDownloadFailure)
            CheckOutput((start + repeated.repeat(1000 / repeated.length) + "\n").repeat(200)).isDownloadFailure
        }
    }

    private fun npm(code: String, reason: String): String =
        "npm warn deprecated a@1.0.0\nnpm error code $code\nnpm error $reason\nnpm error A complete log of this run can be found in: /home/agent/.downloads/npm/_logs/debug-0.log\n"

    private fun pnpm(error: String): String = "Progress: resolved 1, reused 0, downloaded 0, added 0\n\u2009$error\n\nThis error happened while installing a direct dependency of /workspace\n"

    private fun yarn1(error: String): String =
        "yarn install v1.22.22\n[1/4] Resolving packages...\ninfo There appears to be trouble with your network connection. Retrying...\n" +
            "$error\n    at ClientRequest.onConnect (yarn/lib/cli.js:152885:19)\ninfo Visit https://yarnpkg.com/en/docs/cli/install for documentation about this command.\n"

    private fun corepack(cause: String): String =
        "Error: Error when performing the request to https://registry.npmjs.org/pnpm/10.21.0; for troubleshooting help, see https://github.com/nodejs/corepack#troubleshooting\n" +
            "    at fetch (corepack.cjs:10009:11) {\n  [cause]: [TypeError: fetch failed] {\n    $cause\n  }\n}\n\nNode.js v24.24.0\n"

    private fun yarn(vararg errors: String): String =
        "➤ YN0000: · Yarn 4.12.0\n➤ YN0000: ┌ Resolution step\n" + errors.joinToString("") { "➤ $it\n" } + "➤ YN0000: └ Completed\n➤ YN0000: · Failed with errors in 0s 37ms\n"

    private fun pip(cause: String): String =
        "Collecting pytest\nWARNING: Retrying (Retry(total=0, connect=None, read=None, redirect=None, status=None)) after connection broken by '$cause': /simple/iniconfig/\n" +
            "ERROR: Could not find a version that satisfies the requirement iniconfig (from versions: none)\nERROR: No matching distribution found for iniconfig\n"

    private fun goTest(cause: String): String =
        "go: downloading github.com/google/go-cmp v0.7.0\n# example.com/calc\ndep.go:3:8: github.com/google/go-cmp@v0.7.0: $cause\nFAIL\texample.com/calc [setup failed]\n?   \texample.com/calc/a\t[no test files]\nok  \texample.com/calc/b\t0.002s\nFAIL\n"

    private fun maven(cause: String): String =
        "[INFO] BUILD FAILURE\n[INFO] Total time:  0.250 s\n[ERROR] Plugin org.apache.maven.plugins:maven-resources-plugin:3.3.1 or one of its dependencies could not be resolved:\n" +
            "[ERROR] \tThe following artifacts could not be resolved: org.apache.maven.plugins:maven-resources-plugin:pom:3.3.1 (absent): Could not transfer artifact org.apache.maven.plugins:maven-resources-plugin:pom:3.3.1 from/to central (https://repo.maven.apache.org/maven2): $cause\n" +
            "[ERROR] -> [Help 1]\n[ERROR] \n[ERROR] For more information about the errors and possible solutions, please read the following articles:\n[ERROR] [Help 1] http://cwiki.apache.org/confluence/display/MAVEN/PluginResolutionException\n"

    private fun uv(cause: String): String = "Using CPython 3.14.11 interpreter at: /usr/local/bin/python\nerror: Failed to fetch: https://pypi.org/simple/iniconfig/\n  cause: $cause"

    companion object {
        private const val GO_CMP = "https://proxy.golang.org/github.com/google/go-cmp/@v/v0.7.0.zip"
    }
}
