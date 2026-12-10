import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.prefs.Preferences;

final class AccountStore {
    private static final String SERVICE = "com.hoshinofuji.hfml.microsoft." + MicrosoftAuth.CLIENT_ID;
    private static final boolean MAC = System.getProperty("os.name").startsWith("Mac");
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final String DPAPI = """
            $ErrorActionPreference = 'Stop'
            Add-Type -AssemblyName System.Security
            $data = [Convert]::FromBase64String([Console]::ReadLine())
            $scope = [System.Security.Cryptography.DataProtectionScope]::CurrentUser
            """;
    private final Preferences preferences = Preferences.userRoot().node("com/hoshinofuji/hfml");
    private final Preferences names = preferences.node("microsoft-profiles");
    private final Preferences encrypted = preferences.node("microsoft-dpapi");
    private static final String SELECTED = "selected-profile";

    List<MicrosoftAuth.Profile> profiles() throws IOException {
        try {
            var profiles = new ArrayList<MicrosoftAuth.Profile>();
            for (String id : names.keys()) {
                try {
                    profiles.add(new MicrosoftAuth.Profile(id, names.get(id, "")));
                } catch (IllegalArgumentException invalid) {
                    // Ignore malformed non-secret display metadata.
                }
            }
            profiles.sort(Comparator.comparing(MicrosoftAuth.Profile::name, String.CASE_INSENSITIVE_ORDER));
            return profiles;
        } catch (java.util.prefs.BackingStoreException failure) {
            throw new IOException("无法读取已保存的账户列表");
        }
    }

    String selected() {
        return preferences.get(SELECTED, "");
    }

    void select(String id) throws IOException {
        preferences.put(SELECTED, id);
        flush(preferences);
    }

    void save(MicrosoftAuth.Session session) throws IOException, InterruptedException {
        var profile = session.profile();
        String encoded = Base64.getEncoder().encodeToString(session.refreshToken().getBytes(StandardCharsets.UTF_8));
        if (MAC) {
            // Keychain's interactive command input keeps the secret out of the process arguments.
            String item = " -s " + SERVICE + " -a " + profile.id();
            String password = " -w " + encoded + "\n";
            var helper = List.of("/usr/bin/security", "-i");
            var result = run(helper, "add-generic-password" + item + " -T \"\"" + password);
            // Duplicate item: update the password without altering the existing access list.
            if (result.code() == 45) result = run(helper, "add-generic-password -U" + item + password);
            if (result.code() != 0)
                throw new IOException("无法在 macOS 钥匙串中保存账户");
        } else if (WINDOWS) {
            String value = dpapi("Protect", encoded);
            if (value.length() > Preferences.MAX_VALUE_LENGTH) throw new IOException("加密令牌超过系统存储上限");
            encrypted.put(profile.id(), value);
            flush(encrypted);
        } else {
            throw new IOException("当前系统没有受支持的账户安全存储");
        }
        names.put(profile.id(), profile.name());
        flush(names);
    }

    String read(MicrosoftAuth.Profile profile) throws IOException, InterruptedException {
        String encoded;
        if (MAC) {
            encoded = readMac(profile.id());
        } else if (WINDOWS) {
            String value = encrypted.get(profile.id(), "");
            if (value.isBlank()) throw new IOException("未找到已保存的授权，请重新登录");
            encoded = dpapi("Unprotect", value);
        } else {
            throw new IOException("当前系统没有受支持的账户安全存储");
        }
        try {
            String token = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            if (!token.isBlank()) return token;
        } catch (IllegalArgumentException invalid) {
            // A corrupt credential requires sign-in again.
        }
        throw new IOException("已保存的授权无法读取，请重新登录");
    }

    void remove(MicrosoftAuth.Profile profile) throws IOException, InterruptedException {
        String id = profile.id();
        if (MAC) {
            var result = run(List.of("/usr/bin/security", "delete-generic-password", "-s", SERVICE, "-a", id), "");
            if (result.code() != 0 && result.code() != 44) throw new IOException("无法从 macOS 钥匙串移除账户");
        } else if (WINDOWS) {
            encrypted.remove(id);
            flush(encrypted);
        }
        if (id.equals(selected())) select("");
        names.remove(id);
        flush(names);
    }

    private static String readMac(String id) throws IOException, InterruptedException {
        var result = run(List.of("/usr/bin/security", "find-generic-password", "-s", SERVICE, "-a", id, "-w"), "");
        if (result.code() != 0) throw new IOException("无法读取 macOS 钥匙串中的授权，请重新登录或检查钥匙串权限");
        return result.output().strip();
    }

    private static String dpapi(String operation, String input) throws IOException, InterruptedException {
        String script = DPAPI + "$result = [System.Security.Cryptography.ProtectedData]::" + operation
                + "($data, $null, $scope)\n[Console]::Write([Convert]::ToBase64String($result))";
        String encodedScript = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        Path executable = Path.of(System.getenv().getOrDefault("SystemRoot", "C:\\Windows"),
                "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        var result = run(List.of(executable.toString(), "-NoProfile", "-NonInteractive", "-EncodedCommand",
                encodedScript), input + "\n");
        if (result.code() != 0 || !result.output().strip().matches("[A-Za-z0-9+/=]+"))
            throw new IOException("Windows 无法访问当前用户的加密授权");
        return result.output().strip();
    }

    private static void flush(Preferences node) throws IOException {
        try {
            node.flush();
        } catch (java.util.prefs.BackingStoreException failure) {
            throw new IOException("无法写入账户设置");
        }
    }

    private record CommandResult(int code, String output) {
        @Override public String toString() { return "Credential helper exit " + code; }
    }

    private static CommandResult run(List<String> command, String input) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            // Drain stdout concurrently to accommodate large tokens without pipe deadlock.
            var output = new java.util.concurrent.FutureTask<>(() -> process.getInputStream().readAllBytes());
            Thread.ofVirtual().start(output);
            try (var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
            if (!process.waitFor(90, TimeUnit.SECONDS)) throw new IOException("系统凭据存储响应超时");
            return new CommandResult(process.exitValue(), new String(output.get(), StandardCharsets.UTF_8));
        } catch (java.util.concurrent.ExecutionException failure) {
            throw new IOException("无法读取系统凭据存储的响应");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
