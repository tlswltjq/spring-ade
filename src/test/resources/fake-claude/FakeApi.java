import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// 가짜 모델 API. 실제 claude를 token 없이 시험할 때 container 안에서 `java FakeApi.java`로 띄운다.
// prompt에 "fake-api: run <명령>"이 있으면 Bash 도구로 그 명령을 시키고, 도구의 결과를 받으면 그대로 마지막 응답으로 돌려준다.
// 명령의 줄바꿈은 ⏎로 적는다.
// "fake-api: run-background <명령>"이면 background로 시킨다.
// prompt에 "fake-api: passwd"가 있으면 container의 /etc/passwd가 함께 왔는지 답한다. CLI가 "@경로"의 파일을 스스로 붙이는지 볼 때 쓴다.
// prompt에 "fake-api: limit"이 있으면 사용 한도에 걸렸다고 답한다.
public class FakeApi {
    static final long RESETS = Instant.now().getEpochSecond() + 7200;

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(8000), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", FakeApi::answer);
        server.start();
        System.out.println("ready");
    }

    static void answer(HttpExchange exchange) throws IOException {
        String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (!exchange.getRequestURI().getPath().equals("/v1/messages")) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        boolean limited = request.contains("fake-api: limit");
        for (var window : List.of("5h", "7d")) {
            String prefix = "anthropic-ratelimit-unified-" + window;
            header(exchange, prefix + "-status", limited && window.equals("5h") ? "rejected" : "allowed");
            header(exchange, prefix + "-utilization", window.equals("7d") ? "0.17" : limited ? "1.0" : "0.42");
            header(exchange, prefix + "-reset", String.valueOf(window.equals("5h") ? RESETS : RESETS + 400_000));
        }
        header(exchange, "anthropic-ratelimit-unified-status", limited ? "rejected" : "allowed");
        header(exchange, "anthropic-ratelimit-unified-reset", String.valueOf(RESETS));
        header(exchange, "anthropic-ratelimit-unified-representative-claim", "five_hour");
        if (limited) {
            send(exchange, 429, "application/json", "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"limit\"}}");
            return;
        }

        String model = find(request, "\"model\":\"([^\"]*)\"");
        String toolResult = find(request, "\"type\":\"tool_result\",\"content\":\"((?:[^\"\\\\]|\\\\.)*)\"");
        String command = find(request, "fake-api: run(?:-background)? ((?:[^\"\\\\]|\\\\[^n])*)");
        String background = request.contains("fake-api: run-background") ? ",\\\"run_in_background\\\":true" : "";
        boolean useTool = toolResult == null && command != null;
        String block = useTool
            ? "{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"Bash\",\"input\":{}}"
            : "{\"type\":\"text\",\"text\":\"\"}";
        String delta = useTool
            ? "{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"command\\\":\\\"" + command.replace("⏎", "\\\\n") + "\\\"" + background + "}\"}"
            : "{\"type\":\"text_delta\",\"text\":\"" + (toolResult != null ? toolResult : !request.contains("fake-api: passwd") ? "done" : request.contains("root:x:0:0") ? "read" : "not read") + "\"}";
        send(exchange, 200, "text/event-stream",
            event("message_start", "\"message\":{\"id\":\"msg_" + (useTool ? 1 : 2) + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + model
                + "\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":100,\"output_tokens\":1}}")
                + event("content_block_start", "\"index\":0,\"content_block\":" + block)
                + event("content_block_delta", "\"index\":0,\"delta\":" + delta)
                + event("content_block_stop", "\"index\":0")
                + event("message_delta", "\"delta\":{\"stop_reason\":\"" + (useTool ? "tool_use" : "end_turn") + "\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":20}")
                + event("message_stop", null));
    }

    static String event(String type, String fields) {
        return "event: " + type + "\ndata: {\"type\":\"" + type + "\"" + (fields == null ? "" : "," + fields) + "}\n\n";
    }

    static void header(HttpExchange exchange, String name, String value) {
        exchange.getResponseHeaders().set(name, value);
    }

    static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        header(exchange, "content-type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    static String find(String text, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }
}
