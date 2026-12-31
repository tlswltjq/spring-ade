import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// 가짜 모델 API(Responses API). 실제 codex를 token 없이 시험할 때 container 안에서 `java FakeApi.java`로 띄운다.
// prompt에 "fake-api: run <명령>"이 있으면 그 명령을 시키고, 결과를 받으면 그대로 마지막 응답으로 돌려준다.
// "fake-api: patch <파일>"이면 그 파일을 새로 만들게 한다. "fake-api: limit"이면 잔액이 없다고, "fake-api: unauthorized"면 key가 틀렸다고 답한다.
// /v1은 API key로, /chatgpt는 ChatGPT 로그인의 접근 token으로 부르는 곳이다. /oauth/token은 로그인을 갱신하는 곳이다.
// 접근 token은 jti가 good으로 시작하는 것만, 갱신 token은 good-이나 rotated-로 시작하는 것만 받는다.
public class FakeApi {
    static final String OUTPUT = "\"type\":\"custom_tool_call_output\"";

    // ChatGPT 구독의 한도. 5시간 한도를 43%, 7일 한도를 95% 썼다.
    static final Map<String, String> QUOTAS = Map.of(
        "x-codex-primary-used-percent", "43", "x-codex-primary-window-minutes", "300", "x-codex-primary-reset-at", "1900000000",
        "x-codex-secondary-used-percent", "95", "x-codex-secondary-window-minutes", "10080", "x-codex-secondary-reset-at", "1900500000");

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(8000), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", FakeApi::answer);
        server.start();
        System.out.println("ready");
    }

    static void answer(HttpExchange exchange) throws IOException {
        String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/oauth/token")) {
            refresh(exchange, request);
            return;
        }
        boolean subscription = path.equals("/chatgpt/responses");
        if (!subscription && !path.equals("/v1/responses")) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        Map<String, String> headers = subscription ? QUOTAS : Map.of();
        if (request.contains("fake-api: limit")) {
            if (subscription) send(exchange, 429, "application/json", "{\"error\":{\"type\":\"usage_limit_reached\",\"message\":\"The usage limit has been reached\",\"plan_type\":\"plus\",\"resets_at\":1900000000}}", headers);
            else send(exchange, 429, "application/json", "{\"error\":{\"type\":\"insufficient_quota\",\"code\":\"insufficient_quota\",\"message\":\"You exceeded your current quota\"}}", headers);
            return;
        }
        boolean authorized = subscription ? isLoggedIn(exchange) : "Bearer test-key".equals(exchange.getRequestHeaders().getFirst("authorization"));
        if (request.contains("fake-api: unauthorized") || !authorized) {
            send(exchange, 401, "application/json", "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"invalid_api_key\",\"message\":\"Incorrect API key\"}}", headers);
            return;
        }

        int output = request.lastIndexOf(OUTPUT);
        String command = find(request, "fake-api: run ((?:[^\"\\\\]|\\\\[^n])*)");
        String file = find(request, "fake-api: patch ([^\"\\\\]*)");
        String item;
        if (output >= 0) item = message(request.substring(output, Math.min(request.length(), output + 3000)));
        // command는 요청의 JSON에서 꺼낸 그대로라 JavaScript의 문자열로 쓸 수 있다.
        else if (command != null) item = call("const r = await tools.exec_command({cmd: \"" + command + "\"}); text(r);");
        else if (file != null) item = call("const r = await tools.apply_patch(" + quote("*** Begin Patch\n*** Add File: " + file + "\n+patched\n*** End Patch") + "); text(r);");
        else item = message("done");
        send(exchange, 200, "text/event-stream",
            event("response.created", "\"response\":{\"id\":\"resp_1\"}")
                + event("response.output_item.done", "\"output_index\":0,\"item\":" + item)
                + event("response.completed", "\"response\":{\"id\":\"resp_1\",\"usage\":{\"input_tokens\":100,\"input_tokens_details\":{\"cached_tokens\":30,\"cache_write_tokens\":7},"
                    + "\"output_tokens\":20,\"output_tokens_details\":{\"reasoning_tokens\":5},\"total_tokens\":120}}"), headers);
    }

    // codex는 접근 token과 함께 계정의 id를 보낸다.
    static boolean isLoggedIn(HttpExchange exchange) {
        String authorization = exchange.getRequestHeaders().getFirst("authorization");
        if (authorization == null || !"acct_test".equals(exchange.getRequestHeaders().getFirst("chatgpt-account-id"))) return false;
        String[] parts = authorization.replaceFirst("^Bearer ", "").split("\\.");
        try {
            return parts.length == 3 && new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8).contains("\"jti\":\"good");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // 받은 갱신 token을 한 줄 적는다. 테스트가 누가 갱신했는지 본다.
    static void refresh(HttpExchange exchange, String request) throws IOException {
        String token = find(request, "\"refresh_token\":\"([^\"]*)\"");
        System.out.println("refresh " + token);
        if (token == null || !(token.startsWith("good-") || token.startsWith("rotated-"))) {
            send(exchange, 401, "application/json", "{\"error\":{\"code\":\"refresh_token_expired\",\"message\":\"Your refresh token has expired\"}}", Map.of());
            return;
        }
        String access = jwt("good-refreshed", Instant.now().getEpochSecond() + 864000);
        send(exchange, 200, "application/json", "{\"id_token\":\"" + access + "\",\"access_token\":\"" + access + "\",\"refresh_token\":\"rotated-refresh-token\"}", Map.of());
    }

    // 서명이 가짜인 JWT. codex는 서명을 확인하지 않는다.
    static String jwt(String id, long expiresAt) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String claims = "{\"exp\":" + expiresAt + ",\"jti\":\"" + id + "\",\"https://api.openai.com/auth\":{\"chatgpt_plan_type\":\"plus\",\"chatgpt_user_id\":\"user_test\",\"chatgpt_account_id\":\"acct_test\"}}";
        return encoder.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + "." + encoder.encodeToString("signature".getBytes(StandardCharsets.UTF_8));
    }

    static String call(String script) {
        return "{\"type\":\"custom_tool_call\",\"id\":\"ctc_1\",\"call_id\":\"call_1\",\"name\":\"exec\",\"input\":" + quote(script) + "}";
    }

    static String message(String text) {
        return "{\"type\":\"message\",\"role\":\"assistant\",\"id\":\"msg_1\",\"content\":[{\"type\":\"output_text\",\"text\":" + quote(text) + "}]}";
    }

    static String quote(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    static String event(String type, String fields) {
        return "event: " + type + "\ndata: {\"type\":\"" + type + "\"," + fields + "}\n\n";
    }

    static void send(HttpExchange exchange, int status, String contentType, String body, Map<String, String> headers) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("content-type", contentType);
        headers.forEach(exchange.getResponseHeaders()::set);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static String find(String text, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }
}
