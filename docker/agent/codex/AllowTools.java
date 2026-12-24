import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Codex가 도구를 쓰기 전에 부르는 hook. 에이전트의 허용 목록에 없으면 2로 끝나 막는다. 이유는 표준 오류에 적고, Codex가 모델에 전한다.
// 허용 목록은 환경 변수 ADE_ALLOWED_TOOLS로 받는다. 한 줄에 하나고, 표기는 Claude Code와 같다.
//   Edit, Write         파일을 고친다(apply_patch).
//   Read                읽기만 하는 명령. Codex에는 파일을 읽는 도구가 따로 없어 cat, rg 같은 명령으로 읽는다.
//   Bash(./gradlew *)   그렇게 시작하는 명령. 끝의 " *"가 없으면 똑같은 명령만이다.
//   Bash                모든 명령.
// 모델은 shell을 bash와 sh(dash) 가운데서 고를 수 있고, hook은 무엇을 골랐는지 모른다. 둘이 똑같이 읽는 것만 허용한다.
// shell을 다 해석하지 않는다. 뜻이 분명하지 않은 것(치환, 파일로 보내기, background 등)은 거절한다.
public class AllowTools {
    // 어떤 인자를 주어도 파일을 고치거나 다른 명령을 실행하지 않는 명령. printf는 -v와 %n으로 PATH를 바꿀 수 있어 뺀다.
    private static final Set<String> READ_ONLY = Set.of(
        "cat", "head", "tail", "wc", "nl", "ls", "pwd", "cd", "grep", "stat", "cut", "tr", "echo", "true", "basename", "dirname", "realpath");
    private static final Set<String> FIND_ACTIONS = Set.of(
        "-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls");
    private static final Pattern SED_PRINT = Pattern.compile("(\\d+|\\$)(,(\\d+|\\$))?p(;(\\d+|\\$)(,(\\d+|\\$))?p)*");
    // 출력을 버리거나 합치는 것만 허용한다. "&>"는 dash에서 background로 돌리고 다음 명령을 실행하는 것이라 뺀다.
    private static final Pattern HARMLESS_REDIRECT = Pattern.compile("(2>&1|[12]?> ?/dev/null)(?=[\\s;|&]|$)");

    public static void main(String[] args) {
        try {
            String input = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
            String denied = deny(input, System.getenv().getOrDefault("ADE_ALLOWED_TOOLS", ""));
            if (denied == null) System.exit(0);
            System.err.println("허용하지 않은 도구입니다. 허용한 것: " + allowed(System.getenv("ADE_ALLOWED_TOOLS")) + ".\n" + denied);
        } catch (Throwable e) {
            System.err.println("도구를 검사하지 못했습니다.\n" + e);
        }
        System.exit(2);
    }

    private static String allowed(String tools) {
        return tools == null ? "없음" : String.join(", ", tools.lines().toList());
    }

    // 막을 것이면 "도구: 이유"를, 허용하면 null을 돌려준다. input은 Codex가 넘기는 JSON이다.
    static String deny(String input, String allowedTools) {
        List<String> tools = allowedTools.lines().toList();
        String tool = text(input, "tool_name");
        if (tool == null) throw new IllegalArgumentException("tool_name이 없다");
        if (tool.equals("apply_patch")) return tools.contains("Edit") || tools.contains("Write") ? null : "apply_patch";
        if (!tool.equals("Bash")) return tool;
        int toolInput = input.indexOf("\"tool_input\":");
        String command = toolInput < 0 ? null : text(input.substring(toolInput), "command");
        if (command == null) throw new IllegalArgumentException("command가 없다");
        if (tools.contains("Bash")) return null;
        String shown = "Bash: " + command;
        try {
            List<List<String>> commands = split(command);
            if (commands.isEmpty()) return shown;
            for (List<String> words : commands) {
                boolean permitted = tools.contains("Read") && readsOnly(words) || tools.stream().anyMatch(it -> matches(it, words));
                if (!permitted) return shown;
            }
            return null;
        } catch (UnsupportedCommand e) {
            return shown + "\n(" + e.getMessage() + ")";
        }
    }

    private static boolean matches(String tool, List<String> words) {
        if (!tool.startsWith("Bash(") || !tool.endsWith(")")) return false;
        List<String> pattern = List.of(tool.substring(5, tool.length() - 1).split(" "));
        if (!pattern.getLast().equals("*")) return pattern.equals(words);
        List<String> prefix = pattern.subList(0, pattern.size() - 1);
        return !prefix.isEmpty() && words.size() >= prefix.size() && words.subList(0, prefix.size()).equals(prefix);
    }

    private static boolean readsOnly(List<String> words) {
        List<String> arguments = words.subList(1, words.size());
        return switch (words.getFirst()) {
            // 줄 번호로 고른 줄을 출력하는 것만. sed에는 파일에 쓰고 명령을 실행하는 기능이 있다.
            case "sed" -> arguments.size() >= 2 && arguments.get(0).equals("-n") && SED_PRINT.matcher(arguments.get(1)).matches()
                && arguments.stream().skip(2).noneMatch(it -> it.startsWith("-"));
            // --pre는 다른 명령을, -z는 압축을 푸는 명령을 실행한다.
            case "rg" -> arguments.stream().noneMatch(it -> it.startsWith("--pre") || it.startsWith("--hostname-bin") || it.startsWith("--search-zip")
                || it.matches("-[^-]*z.*"));
            case "find" -> arguments.stream().noneMatch(FIND_ACTIONS::contains);
            // 결과를 쓸 파일을 받지 못하게 한다.
            case "sort" -> arguments.stream().allMatch(it -> !it.startsWith("-") || it.matches("-[bdfghiMnRrsuVz]+|-[kt].*"));
            case "uniq" -> arguments.stream().allMatch(it -> it.matches("-[cdiu]+"));
            default -> READ_ONLY.contains(words.getFirst());
        };
    }

    // 명령을 &&, ||, ;, |, 줄바꿈으로 나누고 낱말로 자른다. bash가 다르게 읽을 수 있는 것이 있으면 UnsupportedCommand다.
    static List<List<String>> split(String command) throws UnsupportedCommand {
        List<List<String>> commands = new ArrayList<>();
        List<String> words = new ArrayList<>();
        // 낱말이 시작되지 않았으면 null이다.
        StringBuilder word = null;
        Matcher redirect = HARMLESS_REDIRECT.matcher(command);
        int at = 0;
        while (at < command.length()) {
            char c = command.charAt(at);
            boolean separator = c == ' ' || c == '\t' || c == '\n' || c == ';' || c == '|' || c == '&';
            if (word == null && redirect.region(at, command.length()).lookingAt()) {
                at = redirect.end();
                continue;
            }
            if (separator) {
                if (word != null) words.add(word.toString());
                word = null;
                if (c == '&' && !command.startsWith("&&", at)) throw new UnsupportedCommand("background로 실행할 수 없다");
                if (c != ' ' && c != '\t') {
                    if (!words.isEmpty()) commands.add(words);
                    words = new ArrayList<>();
                }
                at += command.startsWith("&&", at) || command.startsWith("||", at) ? 2 : 1;
                continue;
            }
            if ("<>(){}`".indexOf(c) >= 0) throw new UnsupportedCommand("'" + c + "'는 따옴표 밖에 쓸 수 없다");
            // 폴더에 있는 파일의 이름이 option으로 들어갈 수 있다. 예: 이름이 -delete인 파일이 있을 때의 *나 -del*
            if ("*?[".indexOf(c) >= 0 && (word == null || word.isEmpty() || word.charAt(0) == '-')) {
                throw new UnsupportedCommand("낱말의 처음이나 option에 '" + c + "'를 쓸 수 없다. 따옴표로 감싸거나 ./를 붙인다");
            }
            if (word == null && "#~".indexOf(c) >= 0) throw new UnsupportedCommand("낱말을 '" + c + "'로 시작할 수 없다. 따옴표로 감싼다");
            if (c < ' ') throw new UnsupportedCommand("제어 문자를 쓸 수 없다");
            if (word == null) word = new StringBuilder();
            switch (c) {
                case '\'' -> {
                    int end = command.indexOf('\'', at + 1);
                    if (end < 0) throw new UnsupportedCommand("따옴표가 닫히지 않았다");
                    word.append(command, at + 1, end);
                    at = end + 1;
                }
                case '"' -> at = readDoubleQuoted(command, at + 1, word);
                case '\\' -> {
                    if (at + 1 == command.length() || command.charAt(at + 1) == '\n') throw new UnsupportedCommand("줄 끝에 \\를 쓸 수 없다");
                    word.append(command.charAt(at + 1));
                    at += 2;
                }
                default -> {
                    if (c == '$') checkDollar(command, at, false);
                    word.append(c);
                    at++;
                }
            }
        }
        if (word != null) words.add(word.toString());
        if (!words.isEmpty()) commands.add(words);
        return commands;
    }

    // 닫는 따옴표의 다음 위치를 돌려준다.
    private static int readDoubleQuoted(String command, int start, StringBuilder word) throws UnsupportedCommand {
        for (int at = start; at < command.length(); at++) {
            char c = command.charAt(at);
            if (c == '"') return at + 1;
            if (c == '`') throw new UnsupportedCommand("'`'는 작은따옴표 안에만 쓸 수 있다");
            if (c == '$') checkDollar(command, at, true);
            // 뒤의 글자가 이 가운데 하나일 때만 \가 사라진다.
            if (c == '\\' && at + 1 < command.length() && "$`\"\\\n".indexOf(command.charAt(at + 1)) >= 0) {
                at++;
                if (command.charAt(at) == '\n') continue;
                c = command.charAt(at);
            }
            word.append(c);
        }
        throw new UnsupportedCommand("따옴표가 닫히지 않았다");
    }

    // 변수나 명령의 결과로 바뀌는 $가 아니어야 한다. 정규식의 끝을 뜻하는 $는 된다.
    private static void checkDollar(String command, int at, boolean quoted) throws UnsupportedCommand {
        if (at + 1 == command.length()) return;
        char next = command.charAt(at + 1);
        boolean literal = " \t\n|/;.,%)".indexOf(next) >= 0 || quoted && next == '"';
        if (!literal) throw new UnsupportedCommand("'$'는 작은따옴표 안에만 쓸 수 있다");
    }

    static class UnsupportedCommand extends Exception {
        UnsupportedCommand(String message) {
            super(message);
        }
    }

    // JSON에서 그 이름의 첫 문자열. 문자열 안에 같은 글자가 있어도 그 따옴표에는 \가 붙어 있어 걸리지 않는다.
    private static String text(String json, String name) {
        int start = json.indexOf("\"" + name + "\":\"");
        if (start < 0) return null;
        StringBuilder value = new StringBuilder();
        for (int at = start + name.length() + 4; at < json.length(); at++) {
            char c = json.charAt(at);
            if (c == '"') return value.toString();
            if (c != '\\') {
                value.append(c);
                continue;
            }
            at++;
            switch (json.charAt(at)) {
                case 'n' -> value.append('\n');
                case 't' -> value.append('\t');
                case 'r' -> value.append('\r');
                case 'b' -> value.append('\b');
                case 'f' -> value.append('\f');
                case 'u' -> {
                    value.append((char) Integer.parseInt(json.substring(at + 1, at + 5), 16));
                    at += 4;
                }
                default -> value.append(json.charAt(at));
            }
        }
        throw new IllegalArgumentException("JSON이 끊겼다");
    }
}
