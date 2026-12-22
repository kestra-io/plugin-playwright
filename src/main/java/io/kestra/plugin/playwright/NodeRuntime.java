package io.kestra.plugin.playwright;

import org.slf4j.Logger;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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

    private final Map<String, String> env;
    private final String osName;
    private final String osArch;
    private final Path tmpDir;
    private final URI distUrl;
    private final Map<String, String> sha256;

    NodeRuntime(Map<String, String> env, String osName, String osArch, Path tmpDir, URI distUrl, Map<String, String> sha256) {
        this.env = env;
        this.osName = osName;
        this.osArch = osArch;
        this.tmpDir = tmpDir;
        this.distUrl = distUrl;
        this.sha256 = sha256;
    }

    static NodeRuntime system() {
        return new NodeRuntime(
            System.getenv(),
            System.getProperty("os.name"),
            System.getProperty("os.arch"),
            Path.of(System.getProperty("java.io.tmpdir")),
            URI.create("https://nodejs.org/dist/"),
            SHA256
        );
    }

    Path resolve(Logger logger) {
        var override = env.get(NODEJS_PATH_ENV);
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }

        var arch = arch();
        var release = "node-v" + NODE_VERSION + "-linux-" + arch;
        var root = tmpDir.resolve("kestra-playwright");
        var binDir = root.resolve(release).resolve("bin");
        var node = binDir.resolve("node");
        try {
            var user = currentUser();
            for (var directory : new Path[]{root, binDir.getParent(), binDir}) {
                createPrivateDirectory(directory, user);
            }
            if (Files.isRegularFile(node) && Files.isExecutable(node)) {
                logger.debug("Using cached Node.js {}", node);
                return node;
            }
            logger.info("Downloading Node.js {} for linux {} to {}", NODE_VERSION, arch, node);
            install(release, arch, node);
            return node;
        } catch (IOException e) {
            throw failure("Could not install Node.js " + NODE_VERSION + " to " + node + " (" + e + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure("Interrupted while downloading Node.js " + NODE_VERSION, e);
        }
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
            download(distUrl.resolve("v" + NODE_VERSION + "/" + release + ".tar.gz"), archive);
            var actual = sha256(archive);
            if (!actual.equals(sha256.get(arch))) {
                throw failure("SHA-256 mismatch for " + release + ".tar.gz: got " + actual, null);
            }
            extract(archive, release + "/bin/node", binary);
            // Concurrent runs each move an identical verified file, so the last rename winning is harmless.
            Files.move(binary, node, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(binary);
            Files.deleteIfExists(archive);
        }
    }

    private static void download(URI uri, Path target) throws IOException, InterruptedException {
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
