import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// 가짜 모델 API(Responses API). 실제 codex를 token 없이 시험할 때 container 안에서 `java FakeApi.java`로 띄운다.
// prompt에 "fake-api: run <명령>"이 있으면 그 명령을 시키고, 결과를 받으면 그대로 마지막 응답으로 돌려준다.
// "fake-api: patch <파일>"이면 그 파일을 새로 만들게 한다. "fake-api: limit"이면 잔액이 없다고, "fake-api: unauthorized"면 key가 틀렸다고 답한다.
public class FakeApi {
    static final String OUTPUT = "\"type\":\"custom_tool_call_output\"";

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(8000), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", FakeApi::answer);
        server.start();
        System.out.println("ready");
    }

    static void answer(HttpExchange exchange) throws IOException {
        String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (!exchange.getRequestURI().getPath().equals("/v1/responses")) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        if (request.contains("fake-api: limit")) {
            send(exchange, 429, "application/json", "{\"error\":{\"type\":\"insufficient_quota\",\"code\":\"insufficient_quota\",\"message\":\"You exceeded your current quota\"}}");
            return;
        }
        if (request.contains("fake-api: unauthorized") || !"Bearer test-key".equals(exchange.getRequestHeaders().getFirst("authorization"))) {
            send(exchange, 401, "application/json", "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"invalid_api_key\",\"message\":\"Incorrect API key\"}}");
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
                    + "\"output_tokens\":20,\"output_tokens_details\":{\"reasoning_tokens\":5},\"total_tokens\":120}}"));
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

    static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("content-type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static String find(String text, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }
}
