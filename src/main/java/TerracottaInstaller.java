import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class TerracottaInstaller {
    private static final String VERSION = "0.4.2";
    private static final String RELEASE = "https://github.com/burningtnt/Terracotta/releases/download/v" + VERSION + "/";
    private static final Path MAC_AGENT = Path.of("/Library/LaunchAgents/net.burningtnt.terracotta.daemon.plist");
    private static final int LIMIT = 32 * 1024 * 1024;
    private static final String DLL_HASH = "3d4b24061f72c0e957c7b04a0c4098c94c8f1afb4a7e159850b9939c7210d73398be6f27b5ab85073b4e8c999816e7804fef0f6115c39cd061f4aaeb4dcda8cf";
    private static final String MAC_INSTALL = """
            on run argv
                do shell script "/usr/sbin/installer -pkg " & quoted form of (item 1 of argv) & " -target /" ¬
                    with prompt "Hoshino Fuji Launcher 需要安装官方陶瓦联机组件。" with administrator privileges
            end run
            """;

    // Release archive SHA-256 from upstream GitHub, executable SHA-512 from HMCL's pinned metadata.
    record Bundle(String platform, String archiveHash, String executableHash) {
        boolean mac() { return platform.startsWith("macos"); }
        String stem() { return "terracotta-" + VERSION + "-" + platform; }
        String archiveName() { return stem() + "-pkg.tar.gz"; }
        String executableName() { return stem() + (mac() ? "" : ".exe"); }
    }

    static Bundle platform() throws IOException {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        boolean intel = arch.equals("x86_64") || arch.equals("amd64");
        if (os.startsWith("mac") && (arch.equals("aarch64") || arch.equals("arm64")))
            return new Bundle("macos-arm64", "13de7f9ce8733971b23493fabbe7e16d480f1e0d16a6265b4861f5a01bbecb60",
                    "8e59a9d78acd57702dc044d6f2799c6af586b075a262f7d4dbbf0876e1af8d8271e04783c24ff820b801e3b14cd0190ab8403d097f3f2d98b6d911f95ed1e972");
        if (os.startsWith("mac") && intel)
            return new Bundle("macos-x86_64", "16306157d89423ce79fa901cdb75a6386ec1a9b1bd43a5d47c2c47cf01a16b86",
                    "24efb85390eff88a538ed7e503fb1488e5e622730ca30c741a0e8b4c8f4e8d4868a2f9f38da8de540aeb535af2fd1e41c7081dae9c700e8a1a03b6c540218164");
        if (os.startsWith("windows") && intel)
            return new Bundle("windows-x86_64", "07ebe139e3ca5f74576e58b1a96efe59abdfbe148d3f1a49bfdca8b6f70745f0",
                    "6e98d1f2380ed22fb5a2dd4aafce6c773e9cf69100c8bb8e49e7d6983756bdb9a31f80e06bcfbe5a2742144fe806d3d687dec54d8f09d87c659341f99dd9fd80");
        throw new IOException("当前平台暂无陶瓦组件");
    }

    static Path prepare(Consumer<String> progress) throws IOException, InterruptedException {
        Bundle bundle = platform();
        Path home = Path.of(System.getProperty("user.home"));
        Path cache = bundle.mac() ? home.resolve("Library/Application Support/HFML/terracotta")
                : Path.of(System.getenv().getOrDefault("LOCALAPPDATA", home.resolve("AppData/Local").toString()))
                        .resolve("HFML/terracotta");
        Path target = cache.resolve(bundle.stem());
        Path executable = bundle.mac() ? Terracotta.MAC_APP : target.resolve(bundle.executableName());
        if (installed(bundle, executable)) return executable;
        Files.createDirectories(cache);
        try (var channel = FileChannel.open(cache.resolve("install.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            if (installed(bundle, executable)) return executable;
            Path stage = Files.createTempDirectory(cache, "install-");
            try {
                progress.accept("正在下载官方陶瓦联机组件…");
                Path archive = stage.resolve(bundle.archiveName());
                download(bundle, archive);
                if (bundle.mac()) {
                    String packageName = bundle.stem() + ".pkg";
                    Path installer = extract(bundle, archive, stage, packageName);
                    progress.accept("正在安装陶瓦组件。请在 macOS 系统窗口确认授权。");
                    run(new ProcessBuilder("/usr/bin/osascript", "-e", MAC_INSTALL, installer.toString()), 300,
                            "陶瓦系统安装未完成，可重试并在 macOS 提示时授权");
                } else {
                    progress.accept("正在配置陶瓦组件…");
                    Path binary = extract(bundle, archive, stage, bundle.executableName());
                    Path dll = extract(bundle, archive, stage, "VCRUNTIME140.DLL");
                    if (!ready(bundle, binary)) throw new IOException("陶瓦组件文件校验失败");
                    Files.createDirectories(target);
                    Files.move(dll, target.resolve(dll.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                    Files.move(binary, executable, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!installed(bundle, executable)) throw new IOException("找不到校验通过的陶瓦组件");
                return executable;
            } finally {
                LoaderInstaller.removeTree(stage);
            }
        }
    }

    static void download(Bundle bundle, Path archive) throws IOException {
        try (var input = TrustedNetwork.openTerracottaPackage(RELEASE + bundle.archiveName() + "?download=1");
             var output = Files.newOutputStream(archive)) {
            SafeFiles.copyLimited(input, output, LIMIT);
        }
        if (!matches(archive, "SHA-256", bundle.archiveHash()))
            throw new IOException("陶瓦发布包校验失败，请重试");
    }

    private static boolean installed(Bundle bundle, Path binary) throws IOException {
        return ready(bundle, binary) && (!bundle.mac() ||
                (Files.isExecutable(binary.resolveSibling("terracotta-daemon")) && Files.isRegularFile(MAC_AGENT)));
    }

    static boolean ready(Bundle bundle, Path binary) throws IOException {
        return Files.isExecutable(binary) && matches(binary, "SHA-512", bundle.executableHash())
                && (bundle.mac() || matches(binary.resolveSibling("VCRUNTIME140.DLL"), "SHA-512", DLL_HASH));
    }

    private static Path extract(Bundle bundle, Path archive, Path stage, String name)
            throws IOException, InterruptedException {
        Path target = stage.resolve(name);
        String tar = bundle.mac() ? "/usr/bin/tar" : Path.of(System.getenv().getOrDefault("SystemRoot", "C:\\Windows"),
                "System32", "tar.exe").toString();
        run(new ProcessBuilder(tar, "-xOf", archive.toString(), name).redirectOutput(target.toFile()),
                30, "无法解包陶瓦组件");
        return target;
    }

    static boolean matches(Path path, String algorithm, String expected) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) > LIMIT) return false;
        try (var input = new DigestInputStream(Files.newInputStream(path), MessageDigest.getInstance(algorithm))) {
            SafeFiles.copyLimited(input, OutputStream.nullOutputStream(), LIMIT);
            return HexFormat.of().formatHex(input.getMessageDigest().digest()).equals(expected);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void run(ProcessBuilder command, int seconds, String message)
            throws IOException, InterruptedException {
        Process process = command.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(seconds, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new IOException(message);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private TerracottaInstaller() {}
}
