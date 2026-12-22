package io.kestra.plugin.playwright;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;
import java.util.zip.GZIPOutputStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(30)
class NodeRuntimeTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(NodeRuntimeTest.class);
    private static final String RELEASE = "node-v" + NodeRuntime.NODE_VERSION + "-linux-x64";
    private static final String BINARY = "#!/bin/sh\necho fake node\n";

    @TempDir
    Path tmpDir;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private byte[] archive;
    private volatile int status = 200;
    private final CountDownLatch requested = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean hold;

    @BeforeEach
    void startServer() throws IOException {
        archive = archive(Map.entry(RELEASE + "/README.md", "x".repeat(700)), Map.entry(RELEASE + "/bin/node", BINARY));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            requested.countDown();
            if (hold) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.sendResponseHeaders(status, archive.length);
            try (var body = exchange.getResponseBody()) {
                body.write(archive);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        release.countDown();
        server.stop(0);
    }

    @Test
    void shouldDownloadVerifyAndExtractTheBinary() throws Exception {
        var node = runtime(Map.of(), "amd64", hash(archive)).resolve(LOGGER, new CompletableFuture<>());

        assertThat(node, is(cache().resolve(RELEASE).resolve("bin/node")));
        assertThat(Files.readString(node), is(BINARY));
        assertThat(Files.isExecutable(node), is(true));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(cache())), is("rwx------"));
        assertThat(requests, is(List.of("/dist/v" + NodeRuntime.NODE_VERSION + "/" + RELEASE + ".tar.gz")));
        try (var files = Files.list(node.getParent())) {
            assertThat(files.toList(), is(List.of(node)));
        }
    }

    @Test
    void shouldReuseTheCachedBinaryWithoutNetwork() throws Exception {
        var runtime = runtime(Map.of(), "x86_64", hash(archive));
        var node = runtime.resolve(LOGGER, new CompletableFuture<>());

        assertThat(runtime.resolve(LOGGER, new CompletableFuture<>()), is(node));
        assertThat(requests.size(), is(1));
    }

    @Test
    void shouldUseTheEnvironmentOverride() throws Exception {
        var node = runtime(Map.of("PLAYWRIGHT_NODEJS_PATH", "/opt/node"), "sparc", "unused").resolve(LOGGER, new CompletableFuture<>());

        assertThat(node, is(Path.of("/opt/node")));
        assertThat(requests, empty());
    }

    @Test
    void shouldLeaveNoCachedFileOnHashMismatch() throws Exception {
        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", "0".repeat(64)).resolve(LOGGER, new CompletableFuture<>()));

        assertThat(error.getMessage(), containsString("SHA-256 mismatch"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
        try (var files = Files.list(cache().resolve(RELEASE).resolve("bin"))) {
            assertThat(files.toList(), empty());
        }
    }

    @Test
    void shouldReportAFailedDownload() {
        status = 404;

        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", "unused").resolve(LOGGER, new CompletableFuture<>()));

        assertThat(error.getMessage(), containsString("HTTP 404"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
    }

    @Test
    void shouldRejectAnUnsupportedArchitecture() {
        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "riscv64", "unused").resolve(LOGGER, new CompletableFuture<>()));

        assertThat(error.getMessage(), containsString("Unsupported platform Linux riscv64"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
    }

    @Test
    void shouldRefuseACacheWritableByOthers() throws Exception {
        Files.createDirectory(cache());
        Files.setPosixFilePermissions(cache(), PosixFilePermissions.fromString("rwxrwxrwx"));

        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", hash(archive)).resolve(LOGGER, new CompletableFuture<>()));

        assertThat(error.getMessage(), containsString("not writable by others"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
        assertThat(requests, empty());
    }

    @Test
    void shouldRefuseASymlinkedCache() throws Exception {
        Files.createSymbolicLink(cache(), Files.createDirectory(tmpDir.resolve("elsewhere")));

        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", hash(archive)).resolve(LOGGER, new CompletableFuture<>()));

        assertThat(error.getMessage(), containsString("Refusing to use the Node.js cache"));
        assertThat(requests, empty());
    }

    @Test
    void shouldFinishTheDownloadWhenTheWaitingRunIsInterrupted() throws Exception {
        hold = true;
        var runtime = runtime(Map.of(), "amd64", hash(archive));
        var error = new CompletableFuture<Throwable>();
        var interrupted = new CompletableFuture<Boolean>();
        var run = Thread.ofPlatform().start(() -> {
            try {
                runtime.resolve(LOGGER, new CompletableFuture<>());
                error.complete(null);
            } catch (RuntimeException e) {
                interrupted.complete(Thread.currentThread().isInterrupted());
                error.complete(e);
            }
        });
        requested.await();
        run.interrupt();

        assertThat(error.get().getMessage(), containsString("Interrupted while waiting"));
        assertThat(interrupted.get(), is(true));

        release.countDown();
        var node = runtime.resolve(LOGGER, new CompletableFuture<>());

        assertThat(Files.readString(node), is(BINARY));
        assertThat(requests.size(), is(1));
    }

    @Test
    void shouldShareOneDownloadBetweenConcurrentRuns() throws Exception {
        hold = true;
        var runtime = runtime(Map.of(), "amd64", hash(archive));
        var results = IntStream.range(0, 5).mapToObj(i -> new CompletableFuture<Path>()).toList();
        var runs = results.stream()
            .map(result -> Thread.ofPlatform().start(() -> {
                try {
                    result.complete(runtime.resolve(LOGGER, new CompletableFuture<>()));
                } catch (RuntimeException e) {
                    result.completeExceptionally(e);
                }
            }))
            .toList();
        requested.await();
        // Release the response only once every run is parked on the download.
        while (!runs.stream().allMatch(run -> run.getState() == Thread.State.WAITING)) {
            Thread.onSpinWait();
        }
        release.countDown();

        for (var result : results) {
            assertThat(Files.readString(result.get()), is(BINARY));
        }
        assertThat(requests.size(), is(1));
    }

    @Test
    void shouldDownloadAgainAfterAFailure() throws Exception {
        var runtime = runtime(Map.of(), "amd64", hash(archive));
        status = 503;
        assertThrows(IllegalStateException.class, () -> runtime.resolve(LOGGER, new CompletableFuture<>()));
        status = 200;

        assertThat(Files.readString(runtime.resolve(LOGGER, new CompletableFuture<>())), is(BINARY));
        assertThat(requests.size(), is(2));
    }

    @Test
    void shouldEndTheWaitWhenTheTaskIsStopped() throws Exception {
        hold = true;
        var task = Check.builder().id("check").type(Check.class.getName()).build();
        var runtime = runtime(Map.of(), "amd64", hash(archive));
        var error = new CompletableFuture<Throwable>();
        Thread.ofPlatform().start(() -> {
            try {
                task.createPlaywright(LOGGER, runtime);
                error.complete(null);
            } catch (RuntimeException e) {
                error.complete(e);
            }
        });
        requested.await();
        task.stop();

        // The response is still held, so only stop() can have ended the wait.
        assertThat(error.get().getMessage(), is("Playwright check stopped during worker shutdown"));
        // stop() may also come before the wait starts.
        assertThat(assertThrows(IllegalStateException.class, () -> task.createPlaywright(LOGGER, runtime)).getMessage(),
            is("Playwright check stopped during worker shutdown"));

        release.countDown();
        runtime.resolve(LOGGER, new CompletableFuture<>());
        assertThat(requests.size(), is(1));
    }

    @Test
    void shouldUseTheNodePathSystemPropertyOverTheEnvironment() {
        var node = runtime(Map.of("PLAYWRIGHT_NODEJS_PATH", "/opt/node"), Map.of("playwright.nodejs.path", "/srv/node"))
            .resolve(LOGGER, new CompletableFuture<>());

        assertThat(node, is(Path.of("/srv/node")));
        assertThat(requests, empty());
    }

    @Test
    void shouldUseTheNodeOfAPreinstalledDriver() {
        var property = Map.of("playwright.cli.dir", "/opt/cli", "playwright.nodejs.path", "/srv/node");
        var environment = Map.of("PLAYWRIGHT_DRIVER_DIR", "/opt/driver");

        assertThat(runtime(environment, Map.of()).resolve(LOGGER, new CompletableFuture<>()),
            is(Path.of("/opt/driver/node")));
        assertThat(runtime(environment, property).resolve(LOGGER, new CompletableFuture<>()),
            is(Path.of("/opt/cli/node")));
        assertThat(runtime(Map.of("PLAYWRIGHT_NODEJS_PATH", "/opt/node"), property).resolve(LOGGER, new CompletableFuture<>()),
            is(Path.of("/opt/node")));
        assertThat(requests, empty());
    }

    @Test
    void shouldCacheInThePlaywrightDriverTempDirectory() throws Exception {
        var driverTmpDir = Files.createDirectory(tmpDir.resolve("driver-tmp"));

        var node = runtime(Map.of(), Map.of("playwright.driver.tmpdir", driverTmpDir.toString()))
            .resolve(LOGGER, new CompletableFuture<>());

        assertThat(node.startsWith(driverTmpDir), is(true));
        assertThat(Files.readString(node), is(BINARY));
    }

    @Test
    void shouldKeepTheCacheDirectoryNameASinglePathSegment() {
        assertThat(NodeRuntime.cacheDirectoryName("kestra"), is("kestra-playwright-kestra"));
        assertThat(NodeRuntime.cacheDirectoryName("../DOMAIN\\some user"), is("kestra-playwright-.._DOMAIN_some_user"));
    }

    private Path cache() throws IOException {
        return tmpDir.resolve("kestra-playwright-" + Files.getOwner(tmpDir).getName());
    }

    private NodeRuntime runtime(Map<String, String> env, String arch, String sha256) {
        return runtime(env, Map.of(), arch, sha256);
    }

    private NodeRuntime runtime(Map<String, String> env, Map<String, String> settings) {
        try {
            return runtime(env, settings, "amd64", hash(archive));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private NodeRuntime runtime(Map<String, String> env, Map<String, String> settings, String arch, String sha256) {
        var properties = new HashMap<>(settings);
        properties.put("java.io.tmpdir", tmpDir.toString());
        var distUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/dist/");
        return new NodeRuntime(env, properties::get, "Linux", arch, distUrl, Map.of("x64", sha256));
    }

    private static String hash(byte[] content) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    @SafeVarargs
    private static byte[] archive(Map.Entry<String, String>... entries) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            for (var entry : entries) {
                var content = entry.getValue().getBytes(StandardCharsets.UTF_8);
                var header = new byte[512];
                var name = entry.getKey().getBytes(StandardCharsets.US_ASCII);
                var size = "%011o".formatted(content.length).getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(name, 0, header, 0, name.length);
                System.arraycopy(size, 0, header, 124, size.length);
                gzip.write(header);
                gzip.write(content);
                gzip.write(new byte[(512 - content.length % 512) % 512]);
            }
            gzip.write(new byte[1024]);
        }
        return bytes.toByteArray();
    }
}
