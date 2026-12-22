package io.kestra.plugin.playwright;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import java.util.zip.GZIPInputStream;

/** Finds the Node.js binary that runs the Playwright driver, downloading it on first use. */
final class NodeRuntime {
    static final String NODEJS_PATH_ENV = "PLAYWRIGHT_NODEJS_PATH";
    // The version bundled by Playwright: bump it and both hashes (SHASUMS256.txt) with playwrightVersion.
    static final String NODE_VERSION = "24.21.0";
    private static final Map<String, String> SHA256 = Map.of(
        "x64", "6e1db87ef58b8819e5d5402eff1536491b18edd8eb7bee5ef7897876e88dc5ff",
        "arm64", "724282c3b43aec998aa9527380465b45d229e021b58035f5f4f63095eabfe5d5"
    );
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(5);
    private static final int TAR_BLOCK = 512;
    private static final Logger LOGGER = LoggerFactory.getLogger(NodeRuntime.class);
    // Downloads in flight in this JVM, by target binary. Entries are removed when done, successful or not.
    private static final Map<Path, CompletableFuture<Void>> DOWNLOADS = new ConcurrentHashMap<>();

    private final Map<String, String> env;
    private final UnaryOperator<String> properties;
    private final String osName;
    private final String osArch;
    private final Path tmpDir;
    private final URI distUrl;
    private final Map<String, String> sha256;

    NodeRuntime(Map<String, String> env, UnaryOperator<String> properties, String osName, String osArch, URI distUrl,
                Map<String, String> sha256) {
        this.env = env;
        this.properties = properties;
        this.osName = osName;
        this.osArch = osArch;
        var driverTmpDir = properties.apply("playwright.driver.tmpdir");
        this.tmpDir = Path.of(driverTmpDir != null ? driverTmpDir : properties.apply("java.io.tmpdir"));
        this.distUrl = distUrl;
        this.sha256 = sha256;
    }

    static NodeRuntime system() {
        return new NodeRuntime(
            System.getenv(),
            System::getProperty,
            System.getProperty("os.name"),
            System.getProperty("os.arch"),
            URI.create("https://nodejs.org/dist/"),
            SHA256
        );
    }

    /**
     * Returns the Node.js binary the driver will use. A download runs in the background and is shared by the whole
     * JVM, so an interrupt or {@code shutdown} only ends this caller's wait, not the download.
     */
    Path resolve(Logger logger, CompletableFuture<Void> shutdown) {
        var configured = configuredNode();
        if (configured != null) {
            return configured;
        }

        var arch = arch();
        var release = "node-v" + NODE_VERSION + "-linux-" + arch;
        Path node = null;
        try {
            var user = currentUser();
            var root = tmpDir.resolve(cacheDirectoryName(user));
            var binDir = root.resolve(release).resolve("bin");
            node = binDir.resolve("node");
            for (var directory : new Path[]{root, binDir.getParent(), binDir}) {
                createPrivateDirectory(directory, user);
            }
            if (isCached(node)) {
                logger.debug("Using cached Node.js {}", node);
                return node;
            }
            await(startOrJoinDownload(logger, release, arch, node), shutdown);
            return node;
        } catch (IOException e) {
            throw installFailure(node, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IllegalStateException cause) {
                throw cause;
            }
            throw installFailure(node, e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure("Interrupted while waiting for the Node.js " + NODE_VERSION + " download", e);
        }
    }

    // Same precedence as the Playwright driver, null when it needs a Node.js from us.
    private Path configuredNode() {
        var override = env.get(NODEJS_PATH_ENV);
        var hasOverride = override != null && !override.isBlank();
        var driverDir = properties.apply("playwright.cli.dir");
        if (driverDir == null) {
            driverDir = env.get("PLAYWRIGHT_DRIVER_DIR");
        }
        // A preinstalled driver ignores playwright.nodejs.path and ships its own node.
        if (driverDir != null) {
            return hasOverride ? Path.of(override) : Path.of(driverDir).resolve("node").toAbsolutePath();
        }
        var property = properties.apply("playwright.nodejs.path");
        if (property != null) {
            return Path.of(property);
        }
        return hasOverride ? Path.of(override) : null;
    }

    static String cacheDirectoryName(String user) {
        return "kestra-playwright-" + user.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static boolean isCached(Path node) {
        return Files.isRegularFile(node) && Files.isExecutable(node);
    }

    private CompletableFuture<Void> startOrJoinDownload(Logger logger, String release, String arch, Path node) {
        var created = new CompletableFuture<Void>();
        var pending = DOWNLOADS.putIfAbsent(node, created);
        if (pending != null) {
            logger.info("Waiting for the Node.js {} download already in progress", NODE_VERSION);
            return pending;
        }
        logger.info("Downloading Node.js {} for linux {} to {}", NODE_VERSION, arch, node);
        // A virtual thread is a daemon: it never keeps the JVM alive.
        Thread.startVirtualThread(() -> {
            try {
                // Another download may have finished since the caller looked.
                if (!isCached(node)) {
                    install(release, arch, node);
                }
                DOWNLOADS.remove(node);
                created.complete(null);
            } catch (Throwable e) {
                // Removed before completing, so a waiter that retries starts a new download.
                DOWNLOADS.remove(node);
                // Every waiting run may be gone by now.
                LOGGER.warn("Node.js {} download failed: {}", NODE_VERSION, e.toString());
                created.completeExceptionally(e);
            }
        });
        return created;
    }

    private static void await(CompletableFuture<Void> download, CompletableFuture<Void> shutdown)
        throws InterruptedException, ExecutionException {
        CompletableFuture.anyOf(download, shutdown).get();
        if (shutdown.isDone()) {
            throw failure("Stopped while waiting for the Node.js " + NODE_VERSION + " download", null);
        }
    }

    private static IllegalStateException installFailure(Path node, Throwable cause) {
        return failure("Could not install Node.js " + NODE_VERSION + " to " + (node == null ? "the temp directory" : node)
            + " (" + cause + ")", cause);
    }

    private String arch() {
        if (osName.startsWith("Linux")) {
            if (osArch.equals("amd64") || osArch.equals("x86_64")) {
                return "x64";
            }
            if (osArch.equals("aarch64")) {
                return "arm64";
            }
        }
        throw failure("Unsupported platform " + osName + " " + osArch + ": Node.js is only downloaded for Linux x64 and ARM64", null);
    }

    private String currentUser() throws IOException {
        var probe = Files.createTempFile(tmpDir, "kestra-playwright-", ".probe");
        try {
            return Files.getOwner(probe).getName();
        } finally {
            Files.delete(probe);
        }
    }

    // The cached binary gets executed and the temp dir is shared, so no other user may be able to write to it.
    private void createPrivateDirectory(Path directory, String user) throws IOException {
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (FileAlreadyExistsException ignored) {
            // Checked below.
        }
        var attributes = Files.readAttributes(directory, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()
            || !attributes.owner().getName().equals(user)
            || attributes.permissions().contains(PosixFilePermission.GROUP_WRITE)
            || attributes.permissions().contains(PosixFilePermission.OTHERS_WRITE)) {
            throw failure("Refusing to use the Node.js cache " + directory + ": it must be a directory owned by "
                + user + " and not writable by others", null);
        }
    }

    private void install(String release, String arch, Path node) throws IOException, InterruptedException {
        var executable = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        var binary = Files.createTempFile(node.getParent(), "node-", ".tmp", executable);
        var archive = Files.createTempFile(node.getParent(), "node-", ".tar.gz");
        try {
            if (!Files.isExecutable(binary)) {
                throw failure("Cannot execute files in " + node.getParent() + ": is the temp directory mounted noexec?", null);
            }
            fetch(distUrl.resolve("v" + NODE_VERSION + "/" + release + ".tar.gz"), archive);
            var actual = sha256(archive);
            if (!actual.equals(sha256.get(arch))) {
                throw failure("SHA-256 mismatch for " + release + ".tar.gz: got " + actual, null);
            }
            extract(archive, release + "/bin/node", binary);
            // Cached binaries are not re-verified, so make sure the content is on disk before publishing it.
            try (var channel = FileChannel.open(binary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            // Other worker JVMs each move an identical verified file, so the last rename winning is harmless.
            Files.move(binary, node, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(binary);
            Files.deleteIfExists(archive);
        }
    }

    private static void fetch(URI uri, Path target) throws IOException, InterruptedException {
        try (var client = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .proxy(ProxySelector.getDefault())
            .build()) {
            var request = HttpRequest.newBuilder(uri).timeout(CONNECT_TIMEOUT).build();
            // The request timeout stops at the response headers, so bound the whole download too.
            var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofFile(target));
            try {
                var status = response.get(DOWNLOAD_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).statusCode();
                if (status != 200) {
                    throw new IOException("GET " + uri + " returned HTTP " + status);
                }
            } catch (ExecutionException e) {
                throw new IOException("GET " + uri + " failed: " + e.getCause(), e);
            } catch (TimeoutException e) {
                throw new IOException("GET " + uri + " did not finish within " + DOWNLOAD_TIMEOUT, e);
            } finally {
                client.shutdownNow();
            }
        }
    }

    private static String sha256(Path file) throws IOException {
        try (var input = new DigestInputStream(Files.newInputStream(file), MessageDigest.getInstance("SHA-256"))) {
            input.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(input.getMessageDigest().digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // Minimal tar reader: the archive is already verified and only one short-named file is needed.
    private static void extract(Path archive, String entry, Path target) throws IOException {
        try (var input = new GZIPInputStream(Files.newInputStream(archive))) {
            var header = new byte[TAR_BLOCK];
            while (input.readNBytes(header, 0, TAR_BLOCK) == TAR_BLOCK && header[0] != 0) {
                var name = field(header, 0, 100);
                var size = Long.parseLong(field(header, 124, 12).trim(), 8);
                if (name.equals(entry)) {
                    copy(input, target, size);
                    return;
                }
                input.skipNBytes((size + TAR_BLOCK - 1) / TAR_BLOCK * TAR_BLOCK);
            }
        }
        throw new IOException(entry + " not found in the Node.js archive");
    }

    private static String field(byte[] header, int offset, int length) {
        var end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.US_ASCII);
    }

    private static void copy(InputStream input, Path target, long size) throws IOException {
        try (var output = Files.newOutputStream(target)) {
            var buffer = new byte[64 * 1024];
            var remaining = size;
            while (remaining > 0) {
                var read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    throw new EOFException("Truncated Node.js archive");
                }
                output.write(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    private static IllegalStateException failure(String problem, Throwable cause) {
        return new IllegalStateException(
            problem + ". To run without the download, set " + NODEJS_PATH_ENV
                + " on the worker to a local Node.js v" + NODE_VERSION + " binary.",
            cause
        );
    }
}
