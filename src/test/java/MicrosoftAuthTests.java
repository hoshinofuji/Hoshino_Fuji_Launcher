import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;

final class MicrosoftAuthTests {
    private static final String PROFILE_ID = "0123456789abcdef0123456789abcdef";
    private static final String PROFILE = "{\"id\":\"" + PROFILE_ID + "\",\"name\":\"TestPlayer\"}";
    private static final String OWNED = """
            {"items":[{"name":"product_minecraft"}]}
            """;
    private static final String DEVICE = """
            {"device_code":"mock-device","user_code":"TEST-CODE","verification_uri":"https://www.microsoft.com/link",
             "expires_in":30,"interval":1}
            """;

    private record Step(String host, String path, String method, String bearer, int status, String json) {
        MicrosoftAuth.Reply response(HttpRequest request) {
            if (!request.uri().getHost().equals(host) || !request.uri().getPath().equals(path)
                    || !request.method().equals(method)
                    || !request.headers().firstValue("Authorization").orElse("").equals(bearer))
                throw new AssertionError("Unexpected authentication request: " + request.method() + " " + request.uri());
            return new MicrosoftAuth.Reply(status, JsonParser.parseString(json).getAsJsonObject());
        }
    }

    private static final class Flow {
        final ArrayDeque<Step> steps = new ArrayDeque<>();
        final MicrosoftAuth auth = new MicrosoftAuth(request -> {
            Step step = steps.pollFirst();
            if (step == null) throw new AssertionError("Unexpected authentication request");
            return step.response(request);
        });

        Flow oauth(String path, int status, String json) {
            steps.add(new Step("login.microsoftonline.com", "/consumers/oauth2/v2.0/" + path,
                    "POST", "", status, json));
            return this;
        }

        Flow xbox(int status, String json) {
            steps.add(new Step("user.auth.xboxlive.com", "/user/authenticate", "POST", "", 200,
                    "{\"Token\":\"mock-xbox\"}"));
            steps.add(new Step("xsts.auth.xboxlive.com", "/xsts/authorize", "POST", "", status, json));
            return this;
        }

        Flow minecraft(String ownership) {
            xbox(200, """
                    {"Token":"mock-xsts","DisplayClaims":{"xui":[{"uhs":"mock-hash","xid":"8675309"}]}}
                    """);
            steps.add(new Step("api.minecraftservices.com", "/authentication/login_with_xbox", "POST", "", 200,
                    "{\"access_token\":\"mock-game\",\"expires_in\":3600}"));
            steps.add(new Step("api.minecraftservices.com", "/entitlements/mcstore", "GET", "Bearer mock-game", 200,
                    ownership));
            return this;
        }

        Flow profile(int status, String json) {
            steps.add(new Step("api.minecraftservices.com", "/minecraft/profile", "GET", "Bearer mock-game", status, json));
            return this;
        }
    }

    private static final String OAUTH_NEW = "{\"access_token\":\"mock-msa\",\"refresh_token\":\"mock-new\"}";
    private static final String OAUTH_REUSE = "{\"access_token\":\"mock-msa\"}";

    static void run() throws Exception {
        var login = new Flow().oauth("devicecode", 200, DEVICE)
                .oauth("token", 400, "{\"error\":\"authorization_pending\"}")
                .oauth("token", 200, OAUTH_NEW).minecraft(OWNED).profile(200, PROFILE);
        var device = login.auth.begin();
        SecurityTests.check(device.verification().equals(URI.create("https://www.microsoft.com/link"))
                && device.interval() == 1, "validated Microsoft verification URI and poll interval");
        var progress = new java.util.ArrayList<String>();
        var session = login.auth.complete(device, progress::add);
        SecurityTests.check(progress.size() == 5 && progress.getFirst().contains("Xbox Live")
                && progress.getLast().contains("玩家档案") && progress.stream().noneMatch(step -> step.contains("mock-")),
                "device completion reports stages without exposing credentials");
        SecurityTests.check(session.profile().name().equals("TestPlayer") && session.profile().id().equals(PROFILE_ID),
                "verified Minecraft profile");
        SecurityTests.check(session.refreshToken().equals("mock-new") && session.expires().isAfter(Instant.now()),
                "refresh token and game expiry");
        SecurityTests.check(login.steps.isEmpty() && !session.toString().contains("mock-"),
                "complete device flow and safe session description");
        var online = Minecraft.authenticationArguments("LocalPlayer", session);
        SecurityTests.check(List.of("TestPlayer", PROFILE_ID, "mock-game", "8675309", MicrosoftAuth.CLIENT_ID, "msa")
                        .equals(List.of(online.get("auth_player_name"), online.get("auth_uuid"),
                                online.get("auth_access_token"), online.get("auth_xuid"), online.get("clientid"),
                                online.get("user_type"))), "official game launch arguments");
        var offline = Minecraft.authenticationArguments("LocalPlayer", null);
        SecurityTests.check(offline.get("auth_player_name").equals("LocalPlayer")
                && offline.get("auth_access_token").equals("0") && !offline.get("auth_uuid").equals(PROFILE_ID),
                "existing local player launch arguments");

        var rotated = new Flow().oauth("token", 200, OAUTH_NEW).minecraft(OWNED).profile(200, PROFILE);
        SecurityTests.check(rotated.auth.refresh("mock-old").refreshToken().equals("mock-new"),
                "refresh token rotation");
        var retained = new Flow().oauth("token", 200, OAUTH_REUSE).minecraft(OWNED).profile(200, PROFILE);
        SecurityTests.check(retained.auth.refresh("mock-old").refreshToken().equals("mock-old"),
                "older refresh token retained when no rotation is sent");

        var unowned = new Flow().oauth("token", 200, OAUTH_NEW).minecraft("{\"items\":[{\"name\":\"bedrock\"}]}");
        SecurityTests.denied(() -> unowned.auth.refresh("mock-old"), "Java ownership required");
        var noProfile = new Flow().oauth("token", 200, OAUTH_NEW).minecraft(OWNED).profile(404, "{}");
        SecurityTests.denied(() -> noProfile.auth.refresh("mock-old"), "Minecraft profile required");
        var invalidProfile = new Flow().oauth("token", 200, OAUTH_NEW).minecraft(OWNED)
                .profile(200, "{\"id\":\"malformed\",\"name\":\"TestPlayer\"}");
        SecurityTests.denied(() -> invalidProfile.auth.refresh("mock-old"), "invalid profile UUID rejected");
        var unauthorized = new Flow().oauth("devicecode", 200, DEVICE)
                .oauth("token", 400, "{\"error\":\"authorization_declined\"}");
        SecurityTests.denied(() -> unauthorized.auth.complete(unauthorized.auth.begin()), "denied device authorization");
        var invalidGrant = new Flow().oauth("token", 400, "{\"error\":\"invalid_grant\"}");
        SecurityTests.denied(() -> invalidGrant.auth.refresh("mock-old"), "invalid grant requires sign-in");
        var noXbox = new Flow().oauth("token", 200, OAUTH_NEW).xbox(401, "{\"XErr\":2148916233}");
        SecurityTests.denied(() -> noXbox.auth.refresh("mock-old"), "Xbox profile required");
        var invalidUrl = new Flow().oauth("devicecode", 200, DEVICE.replace("www.microsoft.com", "example.com"));
        SecurityTests.denied(invalidUrl.auth::begin, "untrusted device verification URI rejected");
        var expired = new MicrosoftAuth.Device("mock-device", "TEST-CODE", device.verification(), 1, Instant.EPOCH);
        SecurityTests.denied(() -> new Flow().auth.complete(expired), "expired device code is not polled");
    }
}
