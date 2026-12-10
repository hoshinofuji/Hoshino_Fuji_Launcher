import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

final class Terracotta {
    static final String DOWNLOAD = "https://github.com/burningtnt/Terracotta/releases/tag/v0.4.2";
    static final Path MAC_APP = Path.of("/Applications/terracotta.app/Contents/MacOS/terracotta");
    private static final int RESPONSE_LIMIT = 512 * 1024;
    private int port;
    private Process process;
    private String role;

    record State(String phase, String address, String room, String error) {}

    static String roomCode(String input) {
        String code = input.strip().toUpperCase(Locale.ROOT);
        if (!code.matches("U/[A-Z0-9]{4}(?:-[A-Z0-9]{4}){3}"))
            throw new IllegalArgumentException("请输入 U/XXXX-XXXX-XXXX-XXXX 格式的房间号");
        return code;
    }

    synchronized void start(Path executable, String player, String room) throws IOException, InterruptedException {
        if (role != null) throw new IOException("请先结束当前联机会话");
        connect(executable);
        if (!state().phase().equals("waiting"))
            throw new IOException("陶瓦组件已有活动房间，请先在原来的窗口退出房间");
        String query = "?player=" + encode(player);
        String path = room == null ? "/state/scanning" : "/state/guesting";
        if (room != null) query += "&room=" + encode(roomCode(room));
        get(path + query);
        role = room == null ? "host" : "guest";
    }

    synchronized State state() throws IOException {
        JsonObject state = json(get("/state"));
        String phase = field(state, "state");
        String address = field(state, "url");
        if (phase.equals("guest-ok") && !localGameAddress(address))
            throw new IOException("陶瓦组件返回了无效的本地连接地址");
        return new State(phase, address, field(state, "room"), field(state, "type"));
    }

    synchronized void leave() throws IOException {
        if (role == null) return;
        String phase;
        try {
            phase = state().phase();
        } catch (IOException unavailable) {
            port = 0;
            role = null;
            if (process != null && process.isAlive()) process.destroy();
            return;
        }
        if (phase.startsWith(role + "-") || phase.equals("exception")) get("/state/ide");
        role = null;
    }

    private void connect(Path executable) throws IOException, InterruptedException {
        if (port != 0) {
            try {
                state();
                return;
            } catch (IOException disconnected) {
                port = 0;
            }
        }
        Path binary = executable.toAbsolutePath();
        if (!Files.isRegularFile(binary) || !Files.isExecutable(binary))
            throw new IOException("请先安装官方陶瓦联机组件，并选择它的可执行文件");
        Path directory = Files.createTempDirectory("hfml-terracotta-");
        Path handoff = directory.resolve("http.json");
        try {
            process = new ProcessBuilder(binary.toString(), "--hmcl", handoff.toString())
                    .directory(binary.getParent().toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (System.nanoTime() < deadline) {
                if (Files.isRegularFile(handoff) && Files.size(handoff) <= 1024) {
                    try {
                        int candidate = Integer.parseInt(field(json(Files.readString(handoff)), "port"));
                        if (candidate > 0 && candidate <= 65535) {
                            port = candidate;
                            if (!field(json(get("/meta")), "version").equals("0.4.2"))
                                throw new IOException("请选择官方陶瓦联机 v0.4.2 组件");
                            return;
                        }
                    } catch (NumberFormatException incomplete) {
                        // The helper can still be writing the handoff.
                    }
                }
                if (!process.isAlive() && process.exitValue() != 0)
                    throw new IOException("陶瓦组件启动失败（退出码 " + process.exitValue() + "）");
                Thread.sleep(150);
            }
            throw new IOException("陶瓦组件启动超时，请确认已完成官方组件安装");
        } catch (IOException | InterruptedException failure) {
            port = 0;
            if (process != null && process.isAlive()) process.destroy();
            throw failure;
        } finally {
            Files.deleteIfExists(handoff);
            Files.deleteIfExists(directory.resolve("http.json.tmp"));
            Files.deleteIfExists(directory);
        }
    }

    private String get(String path) throws IOException {
        if (port == 0) throw new IOException("陶瓦组件尚未启动");
        var url = URI.create("http://127.0.0.1:" + port + path).toURL();
        var connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(1600);
        connection.setReadTimeout(2200);
        try {
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException("陶瓦组件拒绝操作（HTTP " + code + "）");
            try (var input = connection.getInputStream()) {
                byte[] bytes = input.readNBytes(RESPONSE_LIMIT + 1);
                if (bytes.length > RESPONSE_LIMIT) throw new IOException("陶瓦组件响应过大");
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static JsonObject json(String value) throws IOException {
        try {
            return JsonParser.parseString(value).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException("陶瓦组件响应格式无效");
        }
    }

    private static String field(JsonObject json, String name) {
        var value = json.get(name);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static boolean localGameAddress(String address) {
        if (address.equals("127.0.0.1")) return true;
        if (!address.matches("127\\.0\\.0\\.1:[0-9]{1,5}")) return false;
        int value = Integer.parseInt(address.substring("127.0.0.1:".length()));
        return value > 0 && value <= 65535;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
