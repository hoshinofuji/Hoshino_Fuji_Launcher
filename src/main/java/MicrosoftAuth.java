import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

final class MicrosoftAuth {
    static final String CLIENT_ID = "d3d8ce3f-2fff-40a4-9ea1-ef8af3f030ce";
    private static final String OAUTH = "https://login.microsoftonline.com/consumers/oauth2/v2.0/";
    private static final String SCOPE = "XboxLive.signin offline_access";
    private static final String MC = "https://api.minecraftservices.com/";
    private static final Set<String> JAVA_PRODUCTS = Set.of("game_minecraft", "product_minecraft");
    private static final Set<String> VERIFICATION_HOSTS = Set.of(
            "www.microsoft.com", "microsoft.com", "login.microsoftonline.com");

    record Device(String code, String userCode, URI verification, int interval, Instant expires) {
        @Override public String toString() { return "Microsoft device authorization"; }
    }

    record Profile(String id, String name) {
        Profile {
            if (!id.matches("[a-f0-9]{32}") || !name.matches("[A-Za-z0-9_]{1,16}"))
                throw new IllegalArgumentException("无效的 Minecraft 玩家档案");
        }
    }

    record Session(Profile profile, String accessToken, String refreshToken, String xuid, Instant expires) {
        @Override public String toString() { return profile.name(); }
    }

    record Reply(int status, JsonObject body) {
        @Override public String toString() { return "HTTP " + status; }
    }

    @FunctionalInterface
    interface Transport {
        Reply send(HttpRequest request) throws IOException, InterruptedException;
    }

    private final Transport transport;

    MicrosoftAuth() {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        transport = request -> {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonObject body;
            try {
                body = JsonParser.parseString(response.body()).getAsJsonObject();
            } catch (RuntimeException malformed) {
                body = new JsonObject();
            }
            return new Reply(response.statusCode(), body);
        };
    }

    MicrosoftAuth(Transport transport) {
        this.transport = transport;
    }

    Device begin() throws IOException, InterruptedException {
        var reply = success("申请微软设备代码", form("devicecode", Map.of("scope", SCOPE)));
        try {
            URI verification = URI.create(required(reply, "verification_uri"));
            if (!"https".equals(verification.getScheme()) || verification.getHost() == null
                    || !VERIFICATION_HOSTS.contains(verification.getHost()) || verification.getUserInfo() != null
                    || (verification.getPort() != -1 && verification.getPort() != 443))
                throw new IOException("微软返回了无效的登录网址");
            int interval = boundedSeconds(reply, "interval", 5, 1, 120);
            int expires = boundedSeconds(reply, "expires_in", 0, 1, 1800);
            String userCode = required(reply, "user_code");
            if (!userCode.matches("[A-Z0-9-]{4,32}")) throw new IOException("微软返回了无效的设备验证码");
            return new Device(required(reply, "device_code"), userCode, verification, interval,
                    Instant.now().plusSeconds(expires));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("微软设备代码响应格式无效");
        }
    }

    Session complete(Device device) throws IOException, InterruptedException {
        return complete(device, message -> {});
    }

    Session complete(Device device, java.util.function.Consumer<String> progress)
            throws IOException, InterruptedException {
        int interval = device.interval();
        while (Instant.now().isBefore(device.expires())) {
            long wait = Math.min(interval * 1000L, Duration.between(Instant.now(), device.expires()).toMillis());
            if (wait > 0) Thread.sleep(wait);
            if (!Instant.now().isBefore(device.expires())) break;
            Reply reply = form("token", Map.of("grant_type", "urn:ietf:params:oauth:grant-type:device_code",
                    "device_code", device.code()));
            if (reply.status() == 200) return exchange(reply.body(), null, progress);
            String error = field(reply.body(), "error");
            switch (error) {
                case "authorization_pending" -> { }
                case "slow_down" -> interval += 5;
                case "authorization_declined", "access_denied" -> throw new IOException("微软登录授权已拒绝");
                case "expired_token", "code_expired" -> throw new IOException("微软设备验证码已过期");
                default -> {
                    if (reply.status() == 429) interval += 5;
                    else success("微软设备授权", reply);
                }
            }
        }
        throw new IOException("微软设备验证码已过期");
    }

    Session refresh(String refreshToken) throws IOException, InterruptedException {
        var reply = form("token", Map.of("grant_type", "refresh_token",
                "refresh_token", refreshToken, "scope", SCOPE));
        if (Set.of("invalid_grant", "interaction_required", "login_required").contains(field(reply.body(), "error")))
            throw new IOException("微软授权已失效，请重新登录此账户");
        return exchange(success("刷新微软授权", reply), refreshToken, message -> {});
    }

    private Session exchange(JsonObject msa, String previousRefresh, java.util.function.Consumer<String> progress)
            throws IOException, InterruptedException {
        String refresh = field(msa, "refresh_token");
        if (refresh.isBlank()) refresh = previousRefresh;
        if (refresh == null || refresh.isBlank()) throw new IOException("微软未返回可保存的刷新令牌");

        var userProps = new JsonObject();
        userProps.addProperty("AuthMethod", "RPS");
        userProps.addProperty("SiteName", "user.auth.xboxlive.com");
        userProps.addProperty("RpsTicket", "d=" + required(msa, "access_token"));
        progress.accept("微软授权已确认，正在验证 Xbox Live…");
        var xbox = success("Xbox Live 登录", xboxPost(
                "https://user.auth.xboxlive.com/user/authenticate", "http://auth.xboxlive.com", userProps));

        var xstsProps = new JsonObject();
        xstsProps.addProperty("SandboxId", "RETAIL");
        var tokens = new com.google.gson.JsonArray();
        tokens.add(required(xbox, "Token"));
        xstsProps.add("UserTokens", tokens);
        progress.accept("正在验证 Xbox XSTS…");
        Reply xstsReply = xboxPost("https://xsts.auth.xboxlive.com/xsts/authorize",
                "rp://api.minecraftservices.com/", xstsProps);
        if (xstsReply.status() == 401) {
            throw new IOException(switch (field(xstsReply.body(), "XErr")) {
                case "2148916233" -> "此微软账户尚无 Xbox 档案，请先在 Xbox 官网创建";
                case "2148916235" -> "此 Xbox 账户所在地区暂不支持 Xbox Live";
                case "2148916236", "2148916237" -> "此 Xbox 账户需要完成年龄验证";
                case "2148916238" -> "此 Xbox 儿童账户需要家庭组织者授权";
                default -> "Xbox XSTS 拒绝授权（HTTP 401）";
            });
        }
        var xsts = success("Xbox XSTS 授权", xstsReply);
        JsonObject claims;
        try {
            claims = xsts.getAsJsonObject("DisplayClaims").getAsJsonArray("xui").get(0).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException("Xbox XSTS 未返回玩家标识");
        }
        String xuid = field(claims, "xid");
        if (xuid.isBlank()) xuid = field(claims, "xuid");
        if (!xuid.matches("[0-9]{1,20}")) xuid = "";
        var identity = new JsonObject();
        identity.addProperty("identityToken", "XBL3.0 x=" + required(claims, "uhs") + ";" + required(xsts, "Token"));
        Instant issued = Instant.now();
        progress.accept("正在获取 Minecraft 会话…");
        var game = success("Minecraft 令牌交换", post(MC + "authentication/login_with_xbox",
                "application/json", identity.toString(), false));
        String access = required(game, "access_token");
        int lifetime = boundedSeconds(game, "expires_in", 0, 1, 172800);
        progress.accept("正在检查 Minecraft Java 版授权…");
        var entitlements = success("Minecraft 所有权检查", get(MC + "entitlements/mcstore", access));
        var items = entitlements.get("items");
        if (items == null || !items.isJsonArray()) throw new IOException("Minecraft 所有权响应格式无效");
        boolean owned = items.getAsJsonArray().asList().stream().anyMatch(item ->
                item.isJsonObject() && JAVA_PRODUCTS.contains(field(item.getAsJsonObject(), "name")));
        if (!owned) throw new IOException("该账户没有可用的 Minecraft Java 版授权");

        progress.accept("正在读取 Minecraft 玩家档案…");
        Reply profileReply = get(MC + "minecraft/profile", access);
        if (profileReply.status() == 404)
            throw new IOException("该账户没有 Minecraft Java 玩家档案，请先在官方启动器中创建");
        var profile = success("读取 Minecraft 玩家档案", profileReply);
        try {
            return new Session(new Profile(required(profile, "id"), required(profile, "name")),
                    access, refresh, xuid, issued.plusSeconds(lifetime));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Minecraft 玩家档案格式无效");
        }
    }

    private Reply xboxPost(String url, String party, JsonObject properties) throws IOException, InterruptedException {
        var json = new JsonObject();
        json.add("Properties", properties);
        json.addProperty("RelyingParty", party);
        json.addProperty("TokenType", "JWT");
        return post(url, "application/json", json.toString(), true);
    }

    private Reply form(String path, Map<String, String> fields) throws IOException, InterruptedException {
        String data = fields.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return post(OAUTH + path, "application/x-www-form-urlencoded", "client_id=" + CLIENT_ID + "&" + data, false);
    }

    private Reply get(String url, String token) throws IOException, InterruptedException {
        return send(request(url).header("Authorization", "Bearer " + token).GET().build());
    }

    private Reply post(String url, String mime, String body, boolean xbox) throws IOException, InterruptedException {
        var request = request(url).header("Content-Type", mime);
        if (xbox) request.header("x-xbl-contract-version", "1");
        return send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private Reply send(HttpRequest request) throws IOException, InterruptedException {
        try {
            return transport.send(request);
        } catch (IOException failure) {
            throw new IOException("无法连接认证服务 " + request.uri().getHost() + "，请检查网络后重试");
        }
    }

    private static HttpRequest.Builder request(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(25))
                .header("Accept", "application/json");
    }

    private static JsonObject success(String stage, Reply reply) throws IOException {
        if (reply.status() != 200) throw new IOException(stage + "失败（HTTP " + reply.status() + "）");
        return reply.body();
    }

    private static String field(JsonObject json, String key) {
        var value = json.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static String required(JsonObject json, String key) throws IOException {
        String value = field(json, key);
        if (value.isBlank() || value.chars().anyMatch(Character::isISOControl))
            throw new IOException("认证服务未返回有效的 " + key);
        return value;
    }

    private static int boundedSeconds(JsonObject json, String key, int fallback, int min, int max) throws IOException {
        try {
            int seconds = json.has(key) ? Integer.parseInt(field(json, key)) : fallback;
            if (seconds >= min && seconds <= max) return seconds;
        } catch (NumberFormatException invalid) {
            // Reject malformed service timing values below.
        }
        throw new IOException("认证服务返回了无效的 " + key);
    }
}
