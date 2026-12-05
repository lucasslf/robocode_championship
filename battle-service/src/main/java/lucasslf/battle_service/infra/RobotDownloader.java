package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import lucasslf.battle_service.domain.Robot;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Downloads robot jars from robot-service (security review #3).
 *
 * <p>The URL carried by a Kafka event is never fetched: only the
 * jar file name is taken from it, and the download URL is built
 * from the configured robot-service origin
 * ({@code ROBOT_SERVICE_ORIGIN}, default
 * {@code http://robot-service:8080}) plus the fixed
 * {@code /_uploads/robots/} path. A forged event therefore cannot
 * point the downloader at IMDS, internal services, {@code file:}
 * URLs, or an attacker jar host. Redirects are not followed at
 * all, connect/read timeouts bound a slow-loris peer, and the
 * body is capped (default 1 MiB, the scanner's upload limit) and
 * written to a temp file that is atomically renamed into place,
 * so a failed or oversized download never leaves a partial jar
 * in the cache.
 */
public class RobotDownloader {

    private static final Logger log =
            LoggerFactory.getLogger(RobotDownloader.class);

    public static final String BASE_DIR = "robots";

    static final String DEFAULT_ORIGIN = "http://robot-service:8080";
    static final String UPLOAD_PATH = "/_uploads/robots/";
    static final long DEFAULT_MAX_BYTES = 1024L * 1024L;
    // Jar-cache tmpfs is 512 MiB in prod compose; evict well
    // before downloads start failing (#162).
    static final long DEFAULT_CACHE_MAX_BYTES = 384L * 1024 * 1024;
    // Never evict a jar touched this recently: a queued battle may
    // still copy it into its sandbox.
    static final Duration EVICTION_MIN_AGE = Duration.ofHours(1);
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 5_000;
    static final int DEFAULT_READ_TIMEOUT_MS = 15_000;

    // Stored jar names come from robot-service's secure_filename +
    // uuid suffix: word chars, dots and dashes, ending in .jar.
    // Anything else (path separators, "..", query strings, encoded
    // traversal) is rejected before it reaches the filesystem.
    private static final Pattern SAFE_FILE_NAME = Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9._-]*\\.jar");

    public static void downloadRobot(Robot robot) {
        download(robot,
                envOrDefault("ROBOT_SERVICE_ORIGIN", DEFAULT_ORIGIN),
                Paths.get(BASE_DIR),
                envLong("ROBOT_DOWNLOAD_MAX_BYTES", DEFAULT_MAX_BYTES),
                envInt("ROBOT_DOWNLOAD_CONNECT_TIMEOUT_MS",
                        DEFAULT_CONNECT_TIMEOUT_MS),
                envInt("ROBOT_DOWNLOAD_READ_TIMEOUT_MS",
                        DEFAULT_READ_TIMEOUT_MS));
    }

    static void download(Robot robot, String origin, Path baseDir,
                         long maxBytes, int connectTimeoutMs,
                         int readTimeoutMs) {
        String fileName = safeFileName(robot.getUrl());
        URI uri = downloadUri(origin, fileName);
        Path target = baseDir.resolve(fileName);
        Path temp = null;
        try {
            Files.createDirectories(baseDir);
            // Supervisor-only cache (#85): sandbox UIDs must not
            // list or read other battles' jars. Battles receive
            // private copies in their temp dirs instead
            // (SandboxBattleRunner.copyJarIntoSandbox).
            try {
                Files.setPosixFilePermissions(baseDir, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE));
            } catch (Exception ignored) {
                // Non-POSIX filesystem (dev); compose tmpfs mode
                // and SandboxBattleRunner tightening backstop.
            }
            log.info("Downloading " + uri);
            HttpURLConnection connection =
                    (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(connectTimeoutMs);
            connection.setReadTimeout(readTimeoutMs);
            connection.setRequestProperty("Accept", "application/java-archive");
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                // Includes 3xx: redirects are never followed, so a
                // redirect to another host cannot smuggle the
                // download off the allowlisted origin.
                throw new IOException("robot-service returned HTTP "
                        + status + " for " + fileName);
            }
            long contentLength = connection.getContentLengthLong();
            if (contentLength > maxBytes) {
                throw new IOException("robot jar " + fileName + " is "
                        + contentLength + " bytes, over the "
                        + maxBytes + " byte download cap");
            }
            temp = Files.createTempFile(baseDir, ".download-", ".tmp");
            // Keep the cached jar supervisor-only (0600, #85):
            // unlike the old shared-UID sandbox, battles no longer
            // read the cache directly — each gets a private copy
            // chowned to its leased UID — so there is no need to
            // widen to 0644. createTempFile is already 0600; set
            // it explicitly so the rename preserves the intent.
            try {
                Files.setPosixFilePermissions(temp, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem: default permissions apply.
            }
            long total = 0;
            try (InputStream in = connection.getInputStream();
                 OutputStream out = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new IOException("robot jar " + fileName
                                + " exceeds the " + maxBytes
                                + " byte download cap");
                    }
                    out.write(buffer, 0, read);
                }
            } finally {
                connection.disconnect();
            }
            try {
                Files.move(temp, target,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target,
                        StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            evictOldestJars(baseDir,
                    envLong("ROBOT_JAR_CACHE_MAX_BYTES",
                            DEFAULT_CACHE_MAX_BYTES),
                    target);
        } catch (IOException ex) {
            throw new UncheckedIOException(
                    "Failed to download robot " + fileName
                            + " from " + uri, ex);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // Best effort: a stray temp file is harmless.
                }
            }
        }
    }

    /**
     * Evict oldest cached jars until the cache is within
     * {@code maxBytes} (#162). The just-downloaded jar and jars
     * touched within {@link #EVICTION_MIN_AGE} are never evicted,
     * so the cap can be exceeded temporarily rather than pulling a
     * jar from under a queued battle. Best-effort.
     */
    static void evictOldestJars(Path baseDir, long maxBytes,
                                Path keep) {
        try {
            List<Path> jars = new ArrayList<>();
            long total = 0;
            try (var entries = Files.list(baseDir)) {
                for (Path entry : entries.toList()) {
                    if (Files.isRegularFile(entry)
                            && entry.getFileName().toString()
                                    .endsWith(".jar")) {
                        jars.add(entry);
                        total += Files.size(entry);
                    }
                }
            }
            if (total <= maxBytes) {
                return;
            }
            jars.sort(Comparator.comparing(
                    RobotDownloader::lastModifiedQuietly));
            Instant cutoff = Instant.now().minus(EVICTION_MIN_AGE);
            for (Path jar : jars) {
                if (total <= maxBytes) {
                    break;
                }
                if (jar.equals(keep)
                        || lastModifiedQuietly(jar).isAfter(cutoff)) {
                    continue;
                }
                long size = Files.size(jar);
                if (Files.deleteIfExists(jar)) {
                    total -= size;
                    System.out.println("Evicted cached jar " + jar
                            + " (jar cache over " + maxBytes
                            + " bytes)");
                }
            }
        } catch (Exception e) {
            System.err.println("Jar cache eviction failed: " + e);
        }
    }

    private static Instant lastModifiedQuietly(Path path) {
        try {
            return Files.getLastModifiedTime(path).toInstant();
        } catch (IOException e) {
            return Instant.EPOCH;
        }
    }

    /** Mark a cached jar recently used, for eviction ordering. */
    public static void touchCachedJar(Path jar) {
        try {
            Files.setLastModifiedTime(
                    jar, FileTime.from(Instant.now()));
        } catch (Exception ignored) {
            // Best-effort LRU hint only.
        }
    }

    /** File name from an event URL, validated for safe local use. */
    static String safeFileName(String url) {
        if (url == null) {
            throw new UncheckedIOException(new IOException(
                    "robot URL is missing"));
        }
        String fileName = url.substring(url.lastIndexOf('/') + 1);
        if (fileName.length() > 128
                || fileName.contains("..")
                || !SAFE_FILE_NAME.matcher(fileName).matches()) {
            throw new UncheckedIOException(new IOException(
                    "unsafe robot file name in URL: " + url));
        }
        return fileName;
    }

    /**
     * Download URI on the configured origin. The origin must be a
     * bare http(s) origin (scheme + host + optional port): no
     * userinfo, path, query, or fragment, so configuration cannot
     * quietly widen the allowlist to an arbitrary URL prefix.
     */
    static URI downloadUri(String origin, String fileName) {
        URI parsed;
        try {
            parsed = new URI(origin);
        } catch (URISyntaxException e) {
            throw new UncheckedIOException(new IOException(
                    "invalid ROBOT_SERVICE_ORIGIN: " + origin));
        }
        String scheme = parsed.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme))
                || parsed.getHost() == null
                || parsed.getUserInfo() != null
                || parsed.getQuery() != null
                || parsed.getFragment() != null
                || !(parsed.getPath() == null
                        || parsed.getPath().isEmpty()
                        || "/".equals(parsed.getPath()))) {
            throw new UncheckedIOException(new IOException(
                    "ROBOT_SERVICE_ORIGIN must be a bare http(s) "
                            + "origin, got: " + origin));
        }
        return URI.create(scheme + "://" + parsed.getRawAuthority()
                + UPLOAD_PATH + fileName);
    }

    private static String envOrDefault(String name, String fallback) {
        // System property wins so tests can point the allowlist
        // at a local server; production uses the environment.
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            value = System.getenv(name);
        }
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static long envLong(String name, long fallback) {
        try {
            long value = Long.parseLong(envOrDefault(name, ""));
            return value > 0 ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int envInt(String name, int fallback) {
        long value = envLong(name, fallback);
        return value > Integer.MAX_VALUE ? fallback : (int) value;
    }
}
