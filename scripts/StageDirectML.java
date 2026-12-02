import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;

/** Standalone JDK 17+ source launcher; no build-tool or third-party bootstrap dependencies. */
public final class StageDirectML {
    private static final long MAX_ARCHIVE = 192L * 1024 * 1024;
    private static final long MAX_BINARY = 192L * 1024 * 1024;
    private static final long MAX_LICENSE = 256L * 1024;
    private static final Map<String, String> WANTED = Map.of(
        "runtimes/win-x64/native/onnxruntime.dll", "onnxruntime.dll",
        "runtimes/win-x64/native/onnxruntime_providers_shared.dll", "onnxruntime_providers_shared.dll",
        "LICENSE", "LICENSE-onnxruntime.txt"
    );
    private static final String JNI = "ai/onnxruntime/native/win-x64/onnxruntime4j_jni.dll";

    public static void main(String[] args) throws Exception {
        boolean offline = args.length == 5 && "--offline".equals(args[4]);
        if ((args.length != 4 && !offline) || !args[1].matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Usage: StageDirectML.java URL SHA256 JNI_JAR OUTPUT_DIR [--offline]");
        }
        var url = URI.create(args[0]);
        if (!Set.of("file", "https").contains(url.getScheme())) throw new IOException("Expected HTTPS or a local fixture URI");
        var jar = Path.of(args[2]);
        var output = Path.of(args[3]).toAbsolutePath().normalize();
        Files.createDirectories(output.getParent());
        var previous = output.resolveSibling(output.getFileName() + ".previous");
        // Resume after a prior interruption between the two directory renames.
        if (Files.exists(previous) && Files.notExists(output)) move(previous, output);
        Path work = Files.createTempDirectory(output.getParent(), ".directml-");
        try {
            Path archive = work.resolve("verified.nupkg");
            Path cache = output.resolveSibling(output.getFileName() + ".downloads");
            Path cached = cache.resolve(args[1] + ".nupkg");
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            // Verify even a cache hit while copying to a private file. Extract from those same
            // bytes rather than reopening a potentially replaced cache entry.
            boolean fromCache = false;
            if (Files.isRegularFile(cached, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    download(cached.toUri(), args[1], archive, deadline);
                    fromCache = true;
                } catch (IOException invalid) {
                    if (offline) throw new IOException("Invalid cached DirectML package in offline mode", invalid);
                }
            }
            if (!fromCache) {
                if (offline) throw new IOException("No verified DirectML package in offline cache: " + cached);
                download(url, args[1], archive, deadline);
            }
            Path staged = Files.createDirectory(work.resolve("staged"));
            try (var zip = new ZipFile(archive.toFile())) {
                for (var required : WANTED.entrySet()) {
                    extract(zip, required.getKey(), staged.resolve(required.getValue()),
                        required.getKey().equals("LICENSE") ? MAX_LICENSE : MAX_BINARY);
                }
            }
            try (var zip = new ZipFile(jar.toFile())) {
                extract(zip, JNI, staged.resolve("onnxruntime4j_jni.dll"), MAX_BINARY);
            }
            if (!fromCache) {
                Files.createDirectories(cache);
                Files.move(archive, cached, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            if (Files.exists(previous)) removeTree(previous);
            if (Files.exists(output)) move(output, previous);
            try {
                move(staged, output);
            } catch (IOException failed) {
                if (Files.exists(previous) && Files.notExists(output)) {
                    try { move(previous, output); }
                    catch (IOException rollback) { failed.addSuppressed(rollback); }
                }
                throw failed;
            }
            if (Files.exists(previous)) removeTree(previous);
        } finally {
            removeTree(work);
        }
        System.out.println("Verified and staged all four DirectML files");
    }

    private static void download(URI uri, String expected, Path path, long deadline) throws Exception {
        if (System.nanoTime() - deadline >= 0) throw new IOException("DirectML download timed out");
        var connection = uri.toURL().openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        HttpURLConnection http = connection instanceof HttpURLConnection h ? h : null;
        if (http != null) http.setInstanceFollowRedirects(false);
        try {
            if (http != null && http.getResponseCode() != 200) {
                throw new IOException("DirectML download returned HTTP " + http.getResponseCode());
            }
            long contentLength = connection.getContentLengthLong();
            if (contentLength > MAX_ARCHIVE) throw new IOException("DirectML archive exceeds its byte budget");
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(connection.getInputStream(), digest);
                 var out = Files.newOutputStream(path)) {
                long bytes = copyBounded(input, out, MAX_ARCHIVE, deadline);
                if (contentLength >= 0 && bytes != contentLength) throw new IOException("Truncated DirectML download");
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) {
                throw new IOException("DirectML package checksum mismatch");
            }
        } finally {
            if (http != null) http.disconnect();
        }
    }

    private static void extract(ZipFile zip, String key, Path output, long limit) throws IOException {
        var entries = zip.stream().filter(entry -> entry.getName().equals(key)).limit(2).toList();
        if (entries.size() != 1) throw new IOException("Missing or duplicate zip entry: " + key);
        var entry = entries.get(0);
        if (entry.isDirectory() || entry.getSize() < 1 || entry.getSize() > limit) {
            throw new IOException("Invalid size for zip entry: " + key);
        }
        var crc = new CRC32();
        try (var input = new CheckedInputStream(zip.getInputStream(entry), crc);
             var out = Files.newOutputStream(output)) {
            if (copyBounded(input, out, limit, Long.MAX_VALUE) != entry.getSize() || crc.getValue() != entry.getCrc()) {
                throw new IOException("Damaged zip entry: " + key);
            }
        }
    }

    private static long copyBounded(InputStream input, OutputStream out, long limit, long deadline) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        while (true) {
            if (deadline != Long.MAX_VALUE && System.nanoTime() - deadline >= 0) throw new IOException("DirectML download timed out");
            int n = input.read(buffer);
            if (n == -1) return total;
            total += n;
            if (total > limit) throw new IOException("DirectML file exceeds its byte budget");
            out.write(buffer, 0, n);
        }
    }

    private static void move(Path source, Path target) throws IOException {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void removeTree(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            for (var element : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(element);
        }
    }
}
