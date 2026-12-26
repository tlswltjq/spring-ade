import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// Testcontainers가 Docker로 아는 작은 서버. agent의 container 안에서 돌고, MySQL container를 만들어 달라고 하면 이 container 안에서 mysqld를 process로 띄운다.
// 진짜 Docker에는 닿지 않는다. 테스트가 쓰는 만큼만 Docker의 API를 흉내 내고, 나머지는 무엇이 안 되는지 적어 거절한다.
// mysqld와 처음 상태의 자료는 공식 image에서 가져왔다(export.sh). 테스트가 띄울 때마다 그 자료를 복사한 새 DB다.
public class TestDatabases {
    private static final Path MYSQL = Path.of("/opt/mysql");
    private static final Path ROOT = Path.of("/tmp/ade-test-databases");
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    // ENV DOCKER_HOST와 같다(Dockerfile).
    private static final int PORT = 2375;
    private static final String API_VERSION = "1.44";
    private static final String ONLY_MYSQL = "ADE의 container에는 진짜 Docker가 없습니다. 테스트가 띄울 수 있는 것은 mysql:8.4뿐입니다. ";

    private static final Map<String, Instance> INSTANCES = new ConcurrentHashMap<>();

    public static void main(String[] args) throws IOException {
        Files.createDirectories(ROOT);
        HttpServer server = HttpServer.create(new InetSocketAddress(LOOPBACK, PORT), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", TestDatabases::handle);
        server.start();
    }

    private static void handle(HttpExchange exchange) throws IOException {
        // 앞의 버전은 있어도 되고 없어도 된다. 예: /v1.44/containers/create
        String path = exchange.getRequestURI().getPath().replaceFirst("^/v\\d+\\.\\d+(?=/)", "");
        String request = exchange.getRequestMethod() + " " + path;
        try (exchange) {
            try {
                answer(exchange, request, query(exchange.getRequestURI().getRawQuery()));
            } catch (Rejected e) {
                System.out.println(request + " -> " + e.status + " " + e.getMessage());
                send(exchange, e.status, Map.of("message", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                send(exchange, 500, Map.of("message", "" + e));
            }
        }
    }

    private static final Pattern CONTAINER = Pattern.compile("(\\w+) /containers/([^/]+)(?:/(\\w+))?");
    private static final Pattern IMAGE = Pattern.compile("GET /images/(.+)/json");

    private static void answer(HttpExchange exchange, String request, Map<String, String> query) throws Exception {
        switch (request) {
            case "GET /_ping", "HEAD /_ping" -> {
                exchange.getResponseHeaders().add("Api-Version", API_VERSION);
                send(exchange, 200, "OK");
                return;
            }
            case "GET /version" -> {
                send(exchange, 200, Map.of("Version", "28.0.0", "ApiVersion", API_VERSION, "MinAPIVersion", "1.24", "Os", "linux", "Arch", architecture()));
                return;
            }
            case "GET /info" -> {
                send(exchange, 200, Map.of("ServerVersion", "28.0.0", "OperatingSystem", "ADE test databases", "OSType", "linux", "MemTotal", memory(), "Labels", List.of()));
                return;
            }
            case "GET /images/json" -> {
                send(exchange, 200, List.of(Map.of("Id", "mysql", "RepoTags", List.of("mysql:8.4"), "Created", created().getEpochSecond())));
                return;
            }
            case "POST /images/create" -> {
                String name = query.getOrDefault("fromImage", "") + (query.getOrDefault("tag", "").isEmpty() ? "" : ":" + query.get("tag"));
                requireImage(name);
                send(exchange, 200, Map.of("status", "Image is up to date for " + name));
                return;
            }
            case "POST /containers/create" -> {
                Instance instance = create(query.get("name"), new Json(body(exchange)).read());
                send(exchange, 201, Map.of("Id", instance.id, "Warnings", List.of()));
                return;
            }
            default -> { }
        }
        Matcher image = IMAGE.matcher(request);
        if (image.matches()) {
            requireImage(image.group(1));
            send(exchange, 200, Map.of("Id", image.group(1), "RepoTags", List.of(image.group(1)), "Created", created().toString(),
                "Os", "linux", "Architecture", architecture(), "Config", Map.of("ExposedPorts", Map.of("3306/tcp", Map.of()))));
            return;
        }
        Matcher container = CONTAINER.matcher(request);
        // 목록을 읽거나 한꺼번에 지우는 요청이다. container의 이름이 아니다.
        if (!container.matches() || request.equals("GET /containers/json") || request.equals("POST /containers/prune")) throw unsupported(request);
        Instance instance = find(container.group(2));
        switch (container.group(1) + " " + (container.group(3) == null ? "" : container.group(3))) {
            case "GET json" -> send(exchange, 200, instance.describe());
            case "GET logs" -> instance.sendLogs(exchange, query.getOrDefault("follow", "").matches("1|true"));
            case "PUT archive" -> {
                instance.extract(query.getOrDefault("path", "/"), exchange.getRequestBody());
                send(exchange, 200, "");
            }
            case "POST start" -> {
                instance.start();
                send(exchange, 204, null);
            }
            case "POST stop" -> {
                instance.stop(Integer.parseInt(query.getOrDefault("t", "10")));
                send(exchange, 204, null);
            }
            case "POST kill" -> {
                instance.stop(0);
                send(exchange, 204, null);
            }
            case "DELETE " -> {
                remove(instance);
                send(exchange, 204, null);
            }
            default -> throw unsupported(request);
        }
    }

    private static Rejected unsupported(String request) {
        return new Rejected(501, ONLY_MYSQL + "지원하지 않는 요청: " + request);
    }

    private static Instance find(String key) {
        return INSTANCES.values().stream().filter(it -> it.id.startsWith(key) || it.name.equals(key)).findFirst()
            .orElseThrow(() -> new Rejected(404, "No such container: " + key));
    }

    private static Instance create(String name, Object request) throws IOException {
        String image = (String) at(request, "Image");
        requireImage(image);
        String id = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        Map<String, Object> labels = map(at(request, "Labels"));
        Instance instance = isReaper(image) ? new Reaper(id, name, image, labels) : new MySql(id, name, image, labels, request);
        INSTANCES.put(id, instance);
        return instance;
    }

    private static void remove(Instance instance) throws Exception {
        INSTANCES.remove(instance.id);
        instance.stop(0);
        instance.delete();
    }

    // image의 이름에서 registry를 뺀다. 예: docker.io/library/mysql:8.4
    private static void requireImage(String image) throws IOException {
        String name = image.replaceFirst("^(docker\\.io/)?(library/)?", "");
        // 자료의 판이 다르면 테스트의 결과도 다를 수 있다. 다른 버전을 8.4인 척 띄우지 않는다.
        if (!isReaper(image) && !name.equals("mysql:8.4") && !name.equals("mysql:" + Files.readString(MYSQL.resolve("version")).strip())) {
            throw new Rejected(404, ONLY_MYSQL + "없는 image: " + image);
        }
    }

    // Testcontainers가 청소용으로 먼저 띄우는 것.
    private static boolean isReaper(String image) {
        return image.replaceFirst("^docker\\.io/", "").startsWith("testcontainers/ryuk:");
    }

    // 만들어 달라고 한 container 하나.
    private abstract static class Instance {
        final String id;
        final String name;
        private final String image;
        final Map<String, Object> labels;
        final Path directory;
        final Path log;
        // 테스트가 접속하는 port. 띄울 때 정한다.
        volatile int hostPort;
        private volatile Instant startedAt = Instant.EPOCH;

        Instance(String id, String name, String image, Map<String, Object> labels) throws IOException {
            this.id = id;
            this.name = name == null ? "ade_" + id.substring(0, 12) : name;
            this.image = image;
            this.labels = labels;
            directory = Files.createDirectories(ROOT.resolve(id));
            log = Files.createFile(directory.resolve("log"));
        }

        abstract String port();

        abstract void launch() throws Exception;

        abstract void stop(int seconds) throws Exception;

        abstract boolean isRunning();

        int exitCode() {
            return 0;
        }

        synchronized void start() throws Exception {
            if (isRunning()) return;
            launch();
            startedAt = Instant.now();
        }

        void extract(String path, InputStream tar) throws Exception {
            throw unsupported("PUT archive " + path);
        }

        void delete() throws Exception {
            run("rm", "-rf", directory.toString());
        }

        Map<String, Object> describe() {
            boolean running = isRunning();
            Map<String, Object> ports = new LinkedHashMap<>();
            ports.put(port(), running ? List.of(Map.of("HostIp", "127.0.0.1", "HostPort", "" + hostPort)) : null);
            return Map.of(
                "Id", id, "Name", "/" + name, "Image", image, "Created", startedAt.toString(),
                "State", Map.of("Status", running ? "running" : startedAt.equals(Instant.EPOCH) ? "created" : "exited", "Running", running, "Paused", false,
                    "Restarting", false, "OOMKilled", false, "Dead", false, "Error", "", "ExitCode", running ? 0 : exitCode(), "StartedAt", startedAt.toString()),
                "Config", Map.of("Image", image, "Labels", labels, "ExposedPorts", Map.of(port(), Map.of())),
                "HostConfig", Map.of("NetworkMode", "bridge"),
                "NetworkSettings", Map.of("IPAddress", "127.0.0.1", "Ports", ports, "Networks", Map.of("bridge", Map.of("IPAddress", "127.0.0.1"))));
        }

        // Docker의 log 형식. 조각마다 앞에 8 byte(어느 출력인지, 길이)를 붙인다.
        void sendLogs(HttpExchange exchange, boolean follow) throws Exception {
            exchange.getResponseHeaders().add("Content-Type", "application/vnd.docker.raw-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody(); RandomAccessFile file = new RandomAccessFile(log.toFile(), "r")) {
                byte[] bytes = new byte[8192];
                while (true) {
                    // 먼저 보아야, 끝나기 직전에 적은 것을 빠뜨리지 않는다.
                    boolean more = follow && isRunning();
                    int count = file.read(bytes);
                    if (count > 0) {
                        out.write(ByteBuffer.allocate(8).put((byte) 2).putInt(4, count).array());
                        out.write(bytes, 0, count);
                        out.flush();
                    } else if (more) {
                        Thread.sleep(50);
                    } else {
                        return;
                    }
                }
            }
        }
    }

    // mysqld 하나.
    private static class MySql extends Instance {
        private static final String MYSQL_PORT = "3306/tcp";
        // 위의 둘은 공식 image의 /etc/my.cnf와 같다. 나머지는 테스트마다 몇 개씩 뜨는 MySQL의 memory를 줄인다(하나에 420MB에서 270MB로). SQL의 결과와는 상관없는 것만 고른다.
        private static final String CONFIGURATION = """
            [mysqld]
            host-cache-size=0
            skip-name-resolve
            innodb-log-buffer-size=8M
            table-open-cache=400
            table-definition-cache=400
            """;
        private static final Pattern UNSUPPORTED_ENVIRONMENT = Pattern.compile("MYSQL_(RANDOM_ROOT_PASSWORD|ONETIME_PASSWORD|.*_FILE)");
        // 자료를 처음 만들 때 정해져, 준비해 둔 자료로는 바꿀 수 없는 것.
        private static final Pattern FIXED_OPTION = Pattern.compile("[-\\s]*(loose[-_])?(lower[-_]case[-_]table[-_]names|innodb[-_](page[-_]size|data[-_]file[-_]path|undo[-_]directory|data[-_]home[-_]dir))\\b.*");
        // 준비해 둔 자료와 같은 값은 적어도 된다. ibdata1은 12MB이고, 처음 크기를 그보다 작게 적어도 MySQL은 그대로 연다. 10M은 org.testcontainers.containers.MySQLContainer가 늘 넣는 설정이다.
        private static final Pattern PREPARED_OPTION = Pattern.compile("[-\\s]*(lower[-_]case[-_]table[-_]names\\s*=\\s*0|innodb[-_]page[-_]size\\s*=\\s*16(384|[kK])|innodb[-_]data[-_]file[-_]path\\s*=\\s*ibdata1:1[0-2]M:autoextend)\\s*(#.*)?");
        private static final Pattern MYSQL_USER = Pattern.compile("(?m)^\\s*user\\s*=.*$");
        // 공식 image의 자료 폴더.
        private static final String OFFICIAL_DATA = "/var/lib/mysql/";
        private static final Path CONFIGURATION_FILES = Path.of("etc/mysql/conf.d");
        private final Map<String, String> environment = new LinkedHashMap<>();
        private final List<String> options;
        private final int fixedPort;
        private volatile Process process;

        MySql(String id, String name, String image, Map<String, Object> labels, Object request) throws IOException {
            super(id, name, image, labels);
            for (Object it : list(at(request, "Env"))) {
                String[] pair = ((String) it).split("=", 2);
                environment.put(pair[0], pair.length == 2 ? pair[1] : "");
            }
            // 공식 image는 빈 값을 없는 것으로 본다.
            environment.values().removeIf(String::isEmpty);
            List<String> unknown = environment.keySet().stream().filter(UNSUPPORTED_ENVIRONMENT.asMatchPredicate()).toList();
            if (!unknown.isEmpty() || !environment.getOrDefault("MYSQL_ROOT_HOST", "%").equals("%")) {
                throw new Rejected(501, ONLY_MYSQL + "지원하지 않는 환경 변수: " + (unknown.isEmpty() ? "MYSQL_ROOT_HOST" : String.join(", ", unknown)));
            }
            // 공식 image도 이것이 없으면 뜨지 않는다.
            if (environment.getOrDefault("MYSQL_ROOT_PASSWORD", "").isEmpty() && environment.getOrDefault("MYSQL_ALLOW_EMPTY_PASSWORD", "").isEmpty()) {
                throw new Rejected(400, "MYSQL_ROOT_PASSWORD나 MYSQL_ALLOW_EMPTY_PASSWORD가 있어야 합니다.");
            }
            // 명령은 "mysqld --option=값"이나 option만이다. 공식 image와 같다.
            List<String> command = list(at(request, "Cmd")).stream().map(it -> (String) it).toList();
            // 자료 폴더를 적은 option은 이 DB의 폴더로 바꾼다.
            options = command.stream().skip(!command.isEmpty() && command.getFirst().equals("mysqld") ? 1 : 0)
                .map(this::useOwnData).toList();
            if (!options.isEmpty() && !options.getFirst().startsWith("-") || !list(at(request, "Entrypoint")).isEmpty()) {
                throw new Rejected(501, ONLY_MYSQL + "mysqld의 option이 아닌 명령: " + command);
            }
            options.forEach(MySql::requireStartOption);
            List<Object> mounts = Stream.of("Binds", "Mounts").flatMap(it -> list(at(at(request, "HostConfig"), it)).stream()).toList();
            if (!mounts.isEmpty()) throw new Rejected(501, ONLY_MYSQL + "파일은 연결하지 말고 복사해야 합니다: " + mounts);
            List<String> ports = Stream.concat(map(at(request, "ExposedPorts")).keySet().stream(), map(at(at(request, "HostConfig"), "PortBindings")).keySet().stream())
                .distinct().filter(it -> !it.equals(MYSQL_PORT)).toList();
            if (!ports.isEmpty()) throw new Rejected(501, ONLY_MYSQL + "3306이 아닌 port: " + ports);
            fixedPort = list(at(at(at(request, "HostConfig"), "PortBindings"), MYSQL_PORT)).stream().map(it -> (String) at(it, "HostPort"))
                .filter(it -> it != null && !it.isEmpty()).mapToInt(Integer::parseInt).findFirst().orElse(0);
            Files.createDirectories(root().resolve(CONFIGURATION_FILES));
            Files.createDirectories(directory.resolve("files"));
        }

        private static void requireStartOption(String option) {
            if (FIXED_OPTION.matcher(option).matches() && !PREPARED_OPTION.matcher(option).matches()) throw new Rejected(501, ONLY_MYSQL + "DB를 처음 만들 때 정하는 설정은 바꿀 수 없습니다: " + option.strip());
        }

        private String useOwnData(String text) {
            return text.replace(OFFICIAL_DATA, directory.resolve("data") + "/");
        }

        // 복사해 넣는 파일을 두는 곳. MySQL이 읽는 것은 etc/mysql/conf.d뿐이다.
        private Path root() {
            return directory.resolve("root");
        }

        @Override
        String port() {
            return MYSQL_PORT;
        }

        @Override
        void extract(String path, InputStream tar) throws Exception {
            Path target = Files.createDirectories(root().resolve(path.replaceFirst("^/+", "")));
            Process extraction = new ProcessBuilder("tar", "-x", "--no-same-owner", "-C", target.toString()).redirectErrorStream(true).start();
            try (OutputStream out = extraction.getOutputStream()) {
                tar.transferTo(out);
            }
            String output = new String(extraction.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (extraction.waitFor() != 0) throw new IOException(output);
            // 읽지 않을 파일을 조용히 받아 두면 CI와 다른 결과가 나온다.
            try (Stream<Path> files = Files.walk(root())) {
                for (Path file : files.filter(it -> !Files.isDirectory(it)).toList()) {
                    Path name = root().relativize(file);
                    if (!name.startsWith(CONFIGURATION_FILES)) {
                        throw new Rejected(501, ONLY_MYSQL + "/etc/mysql/conf.d 밖의 파일은 읽지 않습니다. SQL은 withInitScript로 실행합니다: /" + name);
                    }
                    if (!name.toString().endsWith(".cnf")) continue;
                    // 주석은 어떤 문자 집합으로도 적을 수 있다. byte를 그대로 둔다.
                    String content = Files.readString(file, StandardCharsets.ISO_8859_1);
                    content.lines().forEach(MySql::requireStartOption);
                    // mysqld는 이 container의 사용자로 돈다. 설정에 적힌 사용자(mysql)는 여기에 없다.
                    String own = MYSQL_USER.matcher(useOwnData(content)).replaceAll("");
                    if (!own.equals(content)) Files.writeString(file, own, StandardCharsets.ISO_8859_1);
                }
            }
        }

        @Override
        void launch() throws Exception {
            Path data = directory.resolve("data");
            boolean first = !Files.exists(data);
            if (first) run("cp", "-r", MYSQL.resolve("data").toString(), data.toString());
            Path defaults = Files.writeString(directory.resolve("my.cnf"), CONFIGURATION + "!includedir " + root().resolve("etc/mysql/conf.d") + "/\n");
            hostPort = fixedPort != 0 ? fixedPort : freePort();

            List<String> command = new ArrayList<>(List.of(
                MYSQL.resolve("lib/ld.so").toString(), "--library-path", MYSQL.resolve("lib").toString(), MYSQL.resolve("usr/sbin/mysqld").toString(),
                "--defaults-file=" + defaults));
            command.addAll(options);
            // 여럿이 한 container에서 돌고, 사용자의 번호가 정해져 있지 않다. 뒤에 적은 것이 이긴다.
            command.addAll(List.of(
                "--basedir=" + MYSQL.resolve("usr"), "--datadir=" + data, "--socket=" + directory.resolve("sock"), "--pid-file=" + directory.resolve("pid"),
                "--secure-file-priv=" + directory.resolve("files"), "--bind-address=127.0.0.1", "--port=" + hostPort, "--mysqlx=OFF"));
            if (System.getProperty("user.name").equals("root")) command.add("--user=root");
            if (first) command.add("--init-file=" + Files.writeString(directory.resolve("init.sql"), accounts()));

            ProcessBuilder builder = new ProcessBuilder(command).directory(data.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                .redirectInput(new File("/dev/null"));
            builder.environment().putAll(environment);
            process = builder.start();
        }

        // 공식 image가 환경 변수를 보고 만드는 계정과 database. 한 줄에 하나다.
        private String accounts() {
            String password = environment.getOrDefault("MYSQL_ROOT_PASSWORD", "");
            String database = environment.getOrDefault("MYSQL_DATABASE", "");
            String user = environment.getOrDefault("MYSQL_USER", "");
            String userPassword = environment.getOrDefault("MYSQL_PASSWORD", "");
            // init-file은 option으로 준 값이 아니라 기본값으로 실행된다. 아래에서 만드는 database가 option의 collation을 따르게 한다.
            StringBuilder sql = new StringBuilder("SET SESSION collation_server = @@GLOBAL.collation_server;\n");
            for (String host : List.of("localhost", "%")) sql.append("ALTER USER 'root'@'").append(host).append("' IDENTIFIED BY '").append(password).append("';\n");
            if (!database.isEmpty()) sql.append("CREATE DATABASE IF NOT EXISTS `").append(database).append("`;\n");
            if (!user.isEmpty() && !userPassword.isEmpty()) {
                sql.append("CREATE USER '").append(user).append("'@'%' IDENTIFIED BY '").append(userPassword).append("';\n");
                if (!database.isEmpty()) sql.append("GRANT ALL ON `").append(database.replace("_", "\\_")).append("`.* TO '").append(user).append("'@'%';\n");
            }
            return sql.toString();
        }

        @Override
        boolean isRunning() {
            return process != null && process.isAlive();
        }

        @Override
        int exitCode() {
            return process == null ? 0 : process.exitValue();
        }

        @Override
        synchronized void stop(int seconds) throws Exception {
            if (process == null) return;
            if (seconds > 0) {
                process.destroy();
                process.waitFor(seconds, TimeUnit.SECONDS);
            }
            process.destroyForcibly().waitFor();
        }
    }

    // Testcontainers의 Ryuk이 하는 일. 테스트의 JVM이 연결해 두고 지울 것의 label을 적는다. 연결이 끊기면 그 JVM이 끝난 것이므로 지운다.
    // agent의 container는 테스트를 여러 번 돌린다. 도중에 죽은 테스트의 MySQL이 남으면 memory가 모자란다.
    private static class Reaper extends Instance {
        private ServerSocket server;

        Reaper(String id, String name, String image, Map<String, Object> labels) throws IOException {
            super(id, name, image, labels);
        }

        @Override
        String port() {
            return "8080/tcp";
        }

        @Override
        void launch() throws IOException {
            server = new ServerSocket(0, 50, LOOPBACK);
            hostPort = server.getLocalPort();
            // Testcontainers가 이 말을 기다린다.
            Files.writeString(log, "Started\n");
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        Socket client = server.accept();
                        Thread.ofVirtual().start(() -> serve(client));
                    } catch (IOException e) {
                        // 닫았다.
                        return;
                    }
                }
            });
        }

        private void serve(Socket client) {
            List<List<String>> filters = new ArrayList<>();
            try (client) {
                BufferedReader lines = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    // 예: label=org.testcontainers%3Dtrue&label=org.testcontainers.sessionId%3D...
                    filters.add(Stream.of(line.split("&")).map(it -> URLDecoder.decode(it, StandardCharsets.UTF_8)).toList());
                    client.getOutputStream().write("ACK\n".getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                // JVM이 갑자기 죽었다.
            }
            for (Instance instance : INSTANCES.values()) {
                boolean abandoned = filters.stream().anyMatch(filter -> !filter.isEmpty() && filter.stream().allMatch(it -> matches(instance, it)));
                try {
                    if (abandoned) remove(instance);
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
            try {
                if (!filters.isEmpty()) remove(this);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        private boolean matches(Instance instance, String filter) {
            String[] parts = filter.split("=", 3);
            return parts.length == 3 && parts[0].equals("label") && parts[2].equals(instance.labels.get(parts[1]));
        }

        @Override
        boolean isRunning() {
            return server != null && !server.isClosed();
        }

        @Override
        void stop(int seconds) throws IOException {
            if (server != null) server.close();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, LOOPBACK)) {
            return socket.getLocalPort();
        }
    }

    private static void run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new IOException(String.join(" ", command) + ": " + output);
    }

    private static Instant created() throws IOException {
        FileTime time = Files.getLastModifiedTime(MYSQL.resolve("version"));
        return time.toInstant();
    }

    private static String architecture() {
        return System.getProperty("os.arch").equals("aarch64") ? "arm64" : "amd64";
    }

    private static long memory() {
        return ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize();
    }

    private static Map<String, String> query(String raw) {
        if (raw == null) return Map.of();
        return Stream.of(raw.split("&")).map(it -> it.split("=", 2))
            .collect(Collectors.toMap(it -> it[0], it -> it.length == 2 ? URLDecoder.decode(it[1], StandardCharsets.UTF_8) : "", (first, second) -> first));
    }

    private static String body(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    // body가 null이면 본문이 없다. 글이면 그대로, 아니면 JSON으로 보낸다.
    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        if (body == null || exchange.getRequestMethod().equals("HEAD")) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = (body instanceof String text ? text : Json.write(body)).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", body instanceof String ? "text/plain" : "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) exchange.getResponseBody().write(bytes);
    }

    private static Object at(Object object, String name) {
        return object instanceof Map<?, ?> map ? map.get(name) : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value == null ? List.of() : (List<Object>) value;
    }

    private static class Rejected extends RuntimeException {
        final int status;

        Rejected(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    // JDK에는 JSON을 읽는 것이 없다. Map, List, String, Number, Boolean, null로 읽는다.
    private static class Json {
        private final String text;
        private int at = 0;

        Json(String text) {
            this.text = text;
        }

        Object read() {
            char c = next();
            switch (c) {
                case '{' -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    at++;
                    while (next() != '}') {
                        String name = string();
                        expect(':');
                        map.put(name, read());
                        if (next() != '}') expect(',');
                    }
                    at++;
                    return map;
                }
                case '[' -> {
                    List<Object> list = new ArrayList<>();
                    at++;
                    while (next() != ']') {
                        list.add(read());
                        if (next() != ']') expect(',');
                    }
                    at++;
                    return list;
                }
                case '"' -> {
                    return string();
                }
                default -> {
                    int start = at;
                    while (at < text.length() && ",]} \t\r\n".indexOf(text.charAt(at)) < 0) at++;
                    String word = text.substring(start, at);
                    return switch (word) {
                        case "null" -> null;
                        case "true", "false" -> Boolean.valueOf(word);
                        default -> Double.valueOf(word);
                    };
                }
            }
        }

        private char next() {
            while (" \t\r\n".indexOf(text.charAt(at)) >= 0) at++;
            return text.charAt(at);
        }

        private void expect(char c) {
            if (next() != c) throw new Rejected(400, "JSON의 " + at + "번째 글자가 '" + c + "'가 아닙니다.");
            at++;
        }

        private String string() {
            expect('"');
            StringBuilder value = new StringBuilder();
            while (text.charAt(at) != '"') {
                char c = text.charAt(at++);
                if (c == '\\') {
                    c = text.charAt(at++);
                    switch (c) {
                        case 'n' -> c = '\n';
                        case 't' -> c = '\t';
                        case 'r' -> c = '\r';
                        case 'b' -> c = '\b';
                        case 'f' -> c = '\f';
                        case 'u' -> {
                            c = (char) Integer.parseInt(text.substring(at, at + 4), 16);
                            at += 4;
                        }
                        default -> { }
                    }
                }
                value.append(c);
            }
            at++;
            return value.toString();
        }

        static String write(Object value) {
            return switch (value) {
                case null -> "null";
                case Map<?, ?> map -> map.entrySet().stream().map(it -> write(it.getKey()) + ":" + write(it.getValue())).collect(Collectors.joining(",", "{", "}"));
                case List<?> list -> list.stream().map(Json::write).collect(Collectors.joining(",", "[", "]"));
                case String text -> {
                    StringBuilder quoted = new StringBuilder("\"");
                    for (char c : text.toCharArray()) {
                        if (c == '"' || c == '\\') quoted.append('\\').append(c);
                        else if (c < ' ') quoted.append(String.format("\\u%04x", (int) c));
                        else quoted.append(c);
                    }
                    yield quoted.append('"').toString();
                }
                default -> value.toString();
            };
        }
    }
}
