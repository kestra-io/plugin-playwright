package io.kestra.plugin.playwright;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPOutputStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NodeRuntimeTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(NodeRuntimeTest.class);
    private static final String RELEASE = "node-v" + NodeRuntime.NODE_VERSION + "-linux-x64";
    private static final String BINARY = "#!/bin/sh\necho fake node\n";

    @TempDir
    Path tmpDir;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private byte[] archive;
    private int status = 200;

    @BeforeEach
    void startServer() throws IOException {
        archive = archive(Map.entry(RELEASE + "/README.md", "x".repeat(700)), Map.entry(RELEASE + "/bin/node", BINARY));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(status, archive.length);
            try (var body = exchange.getResponseBody()) {
                body.write(archive);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void shouldDownloadVerifyAndExtractTheBinary() throws Exception {
        var node = runtime(Map.of(), "amd64", hash(archive)).resolve(LOGGER);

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
        var node = runtime.resolve(LOGGER);

        assertThat(runtime.resolve(LOGGER), is(node));
        assertThat(requests.size(), is(1));
    }

    @Test
    void shouldUseTheEnvironmentOverride() throws Exception {
        var node = runtime(Map.of("PLAYWRIGHT_NODEJS_PATH", "/opt/node"), "sparc", "unused").resolve(LOGGER);

        assertThat(node, is(Path.of("/opt/node")));
        assertThat(requests, empty());
    }

    @Test
    void shouldLeaveNoCachedFileOnHashMismatch() throws Exception {
        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", "0".repeat(64)).resolve(LOGGER));

        assertThat(error.getMessage(), containsString("SHA-256 mismatch"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
        try (var files = Files.list(cache().resolve(RELEASE).resolve("bin"))) {
            assertThat(files.toList(), empty());
        }
    }

    @Test
    void shouldReportAFailedDownload() {
        status = 404;

        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", "unused").resolve(LOGGER));

        assertThat(error.getMessage(), containsString("HTTP 404"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
    }

    @Test
    void shouldRejectAnUnsupportedArchitecture() {
        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "riscv64", "unused").resolve(LOGGER));

        assertThat(error.getMessage(), containsString("Unsupported platform Linux riscv64"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
    }

    @Test
    void shouldRefuseACacheWritableByOthers() throws Exception {
        Files.createDirectory(cache());
        Files.setPosixFilePermissions(cache(), PosixFilePermissions.fromString("rwxrwxrwx"));

        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", hash(archive)).resolve(LOGGER));

        assertThat(error.getMessage(), containsString("not writable by others"));
        assertThat(error.getMessage(), containsString("PLAYWRIGHT_NODEJS_PATH"));
        assertThat(requests, empty());
    }

    @Test
    void shouldRefuseASymlinkedCache() throws Exception {
        Files.createSymbolicLink(cache(), Files.createDirectory(tmpDir.resolve("elsewhere")));

        var error = assertThrows(IllegalStateException.class, () -> runtime(Map.of(), "amd64", hash(archive)).resolve(LOGGER));

        assertThat(error.getMessage(), containsString("Refusing to use the Node.js cache"));
        assertThat(requests, empty());
    }

    private Path cache() {
        return tmpDir.resolve("kestra-playwright");
    }

    private NodeRuntime runtime(Map<String, String> env, String arch, String sha256) {
        var distUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/dist/");
        return new NodeRuntime(env, "Linux", arch, tmpDir, distUrl, Map.of("x64", sha256));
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
