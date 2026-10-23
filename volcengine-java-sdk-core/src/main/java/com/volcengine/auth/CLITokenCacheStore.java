package com.volcengine.auth;

import com.volcengine.ApiException;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Shared token cache protocol used by the ve CLI and the SDKs in every
 * language for the console-login ({@code <configDir>/login/cache/*.json}) and
 * SSO ({@code <configDir>/sso/cache/*.json}) token caches.
 *
 * <ul>
 *   <li>OAuth refreshes are not locked: signin / SSO refreshes do not revoke
 *       the previous refresh_token or STS credentials already issued, so
 *       concurrent refreshes only cost extra OAuth calls.</li>
 *   <li>An explicit refresh writes back while holding {@code <cache>.lock},
 *       created atomically with CREATE_NEW; only the owner deletes it. If the
 *       lock exists and is not older than {@value #LOCK_STALE_AFTER_MILLIS} ms
 *       (by mtime) the write-back is skipped; otherwise it is treated as stale,
 *       removed and acquisition is retried once. Two processes removing the
 *       same stale lock may both write back; every write is an atomic
 *       whole-file replacement of valid credentials, so this is harmless.</li>
 *   <li>The cache is re-read under the lock: a missing file (logout) is not
 *       recreated and a changed baseline (another process refreshed or the
 *       user logged in again) abandons the write-back.</li>
 *   <li>The write patches the latest JSON on disk, keeping unknown fields
 *       verbatim, and replaces the file atomically through a temp file in the
 *       same directory. Right before the rename the lock must still be ours
 *       and the cache byte-identical to what was re-read under the lock;
 *       otherwise (login / logout in between) the write-back is skipped. Any
 *       failure only skips the write-back.</li>
 *   <li>{@code ve login} / {@code ve logout} take priority: they remove the
 *       lock first and never wait for it ({@link #saveTokenCacheFile},
 *       {@link #removeTokenCacheFile}).</li>
 * </ul>
 */
public final class CLITokenCacheStore {

    static final String LOCK_SUFFIX = ".lock";
    /** Age after which a lock file is treated as stale; a write-back takes milliseconds. */
    static final long LOCK_STALE_AFTER_MILLIS = 10_000;
    /** Upper bound for retrying a rename blocked by another process on Windows. */
    private static final long RENAME_RETRY_WAIT_MILLIS = 1_000;
    private static final long RETRY_PERIOD_MILLIS = 10;

    private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).startsWith("windows");
    private static final boolean POSIX = FileSystems.getDefault()
            .supportedFileAttributeViews().contains("posix");
    private static final SecureRandom RANDOM = new SecureRandom();
    // serializeNulls: explicit nulls in the cache (top-level, nested or in
    // arrays) must round-trip and must differ from absent fields when comparing.
    private static final Gson COMPACT = new GsonBuilder().serializeNulls().create();
    private static final Gson PRETTY = new GsonBuilder().serializeNulls().setPrettyPrinting()
            .disableHtmlEscaping().create();

    /** Result of {@link #commitRefresh}. */
    enum CommitStatus {
        /** The refreshed fields were written to the cache. */
        WRITTEN,
        /** Another process holds the lock; write-back skipped. */
        LOCK_BUSY,
        /** The cache no longer exists (logout); not recreated. */
        GONE,
        /** Another process already updated the cache; write-back abandoned. */
        CHANGED
    }

    /** Refresh / write-back result recorded by the console-login and SSO providers. */
    static final class Outcome {
        boolean refreshed;
        boolean persisted;
        Exception persistError;
    }

    private CLITokenCacheStore() {
    }

    /**
     * Returns the console-login cache path for {@code loginSession}, using the
     * ve CLI naming rule {@code <cacheDir>/sha1(loginSession).json}.
     */
    public static Path loginTokenCachePath(Path cacheDir, String loginSession) {
        try {
            return cacheDir.resolve(ConsoleLoginRefreshProvider.loginCacheFileName(loginSession));
        } catch (ApiException e) {
            // only thrown when SHA-1 is unavailable, which every JRE provides
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Returns the SSO token cache path for ({@code startUrl}, {@code sessionName}),
     * using the ve CLI naming rule.
     */
    public static Path ssoTokenCachePath(Path cacheDir, String startUrl, String sessionName) {
        try {
            return cacheDir.resolve(CLIConfigCredentialProvider.computeTokenCacheFileName(startUrl, sessionName));
        } catch (ApiException e) {
            // only thrown when SHA-1 is unavailable, which every JRE provides
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Writes a token cache (for {@code ve login}-like callers). Login takes
     * priority: the cache lock is removed first, then the file is replaced
     * atomically without waiting for other processes. {@code json} must be a
     * complete JSON object. Missing parent directories are created (0700).
     *
     * @throws IllegalArgumentException if {@code json} is not a JSON object
     * @throws IOException if the file cannot be written
     */
    public static void saveTokenCacheFile(Path path, String json) throws IOException {
        JsonElement parsed = parseStrict(json);
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IllegalArgumentException("token cache data for " + path + " is not a valid JSON object");
        }
        Path dir = path.toAbsolutePath().getParent();
        if (!Files.isDirectory(dir)) {
            if (POSIX) {
                Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectories(dir);
            }
        }
        removeLock(path);
        writeFileAtomic(path, json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Deletes a token cache (for {@code logout}-like callers). Logout takes
     * priority: the cache lock is removed first, then the cache file; a
     * missing file is treated as success.
     */
    public static void removeTokenCacheFile(Path path) throws IOException {
        removeLock(path);
        Files.deleteIfExists(path);
    }

    // -- read helpers -------------------------------------------------------

    /**
     * Reads a cache file as a JSON object tree. Numbers keep their original
     * text, so unknown fields (including big integers) round-trip verbatim.
     * Throws {@link NoSuchFileException} when the file is missing.
     */
    static JsonObject readObject(Path path) throws IOException {
        return parseObject(path, Files.readAllBytes(path));
    }

    private static JsonObject parseObject(Path path, byte[] bytes) throws IOException {
        String content = new String(bytes, StandardCharsets.UTF_8);
        JsonElement parsed;
        try {
            parsed = new JsonParser().parse(content);
        } catch (RuntimeException e) {
            throw new IOException("failed to parse token cache " + path + ": " + e.getMessage(), e);
        }
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IOException("token cache " + path + " is not a JSON object");
        }
        return parsed.getAsJsonObject();
    }

    /** Parses {@code s} as exactly one strict JSON value, or returns null. */
    static JsonElement parseStrict(String s) {
        if (s == null) {
            return null;
        }
        try {
            JsonReader reader = new JsonReader(new StringReader(s));
            reader.setLenient(false);
            JsonElement e = COMPACT.getAdapter(JsonElement.class).read(reader);
            return reader.peek() == JsonToken.END_DOCUMENT ? e : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Mirrors ve: an access_token that is itself JSON is stored as JSON,
     * otherwise as a JSON string.
     */
    static JsonElement accessTokenElement(String accessToken) {
        JsonElement parsed = parseStrict(accessToken);
        return parsed != null ? parsed : new JsonPrimitive(accessToken);
    }

    /** UTC RFC 3339 timestamp with second precision. */
    static String rfc3339(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    // -- write-back ---------------------------------------------------------

    /**
     * Writes a refresh result back to the cache under the lock. Returns
     * {@link CommitStatus#WRITTEN} when written; otherwise the reason the
     * write-back was skipped. I/O failures are thrown.
     *
     * @param baseline     cache object read before the refresh
     * @param baselineKeys fields that must be unchanged on disk
     * @param patch        refreshed fields to overwrite
     */
    static CommitStatus commitRefresh(Path path, JsonObject baseline, String[] baselineKeys,
                                      Map<String, JsonElement> patch) throws IOException {
        Lock lock = Lock.acquire(path);
        if (lock == null) {
            return CommitStatus.LOCK_BUSY;
        }
        try {
            byte[] currentBytes;
            try {
                currentBytes = Files.readAllBytes(path);
            } catch (NoSuchFileException e) {
                return CommitStatus.GONE;
            }
            JsonObject current = parseObject(path, currentBytes);
            for (String key : baselineKeys) {
                if (!jsonEquals(baseline.get(key), current.get(key))) {
                    return CommitStatus.CHANGED;
                }
            }
            for (Map.Entry<String, JsonElement> e : patch.entrySet()) {
                current.add(e.getKey(), e.getValue());
            }
            final byte[] expected = currentBytes;
            return replaceAtomic(path, PRETTY.toJson(current).getBytes(StandardCharsets.UTF_8),
                    () -> checkStillCurrent(path, lock, expected));
        } finally {
            lock.release();
        }
    }

    /**
     * Runs {@link #commitRefresh} and records the result in {@code outcome}.
     * A busy lock, a deleted cache or a cache updated by another process is
     * not an error; any other failure is recorded as the persist error and
     * never affects the credentials already obtained.
     */
    static void persistRefresh(Path path, JsonObject baseline, String[] baselineKeys,
                               Map<String, JsonElement> patch, Outcome outcome, String providerName) {
        try {
            outcome.persisted = commitRefresh(path, baseline, baselineKeys, patch) == CommitStatus.WRITTEN;
        } catch (IOException | RuntimeException e) {
            ApiException err = new ApiException(providerName + ": refreshed token could not be saved to "
                    + path + " - " + e);
            err.initCause(e);
            outcome.persistError = err;
        }
    }

    static Map<String, JsonElement> newPatch() {
        return new LinkedHashMap<>();
    }

    /** Compares two JSON values ignoring whitespace; absent differs from null. */
    static boolean jsonEquals(JsonElement a, JsonElement b) {
        if (a == null || b == null) {
            return a == b;
        }
        return COMPACT.toJson(a).equals(COMPACT.toJson(b));
    }

    /**
     * Replaces {@code path} through a unique temp file in the same directory
     * (mode 0600) and an atomic rename. The target is never deleted first, so
     * readers always see either the old or the new complete file.
     */
    static void writeFileAtomic(Path path, byte[] data) throws IOException {
        replaceAtomic(path, data, null);
    }

    /** Checked right before the final rename; a non-null result skips the replacement. */
    interface ReplaceCheck {
        CommitStatus check() throws IOException;
    }

    /**
     * Last check before a write-back rename. login / logout remove the lock
     * without waiting and then write or delete the cache, so the write-back is
     * skipped unless the lock is still ours and the cache is byte-identical to
     * what was re-read under the lock.
     */
    static CommitStatus checkStillCurrent(Path path, Lock lock, byte[] expected) throws IOException {
        byte[] now;
        try {
            now = Files.readAllBytes(path);
        } catch (NoSuchFileException e) {
            return CommitStatus.GONE;
        }
        if (!Arrays.equals(now, expected)) {
            return CommitStatus.CHANGED;
        }
        // Checked last, closest to the rename: login / logout remove the lock
        // before they touch the cache.
        return lock.isOwned() ? null : CommitStatus.LOCK_BUSY;
    }

    /**
     * Writes {@code data} to a temp file and renames it over {@code path};
     * when {@code check} returns a status the temp file is removed, the target
     * is left untouched and that status is returned.
     */
    static CommitStatus replaceAtomic(Path path, byte[] data, ReplaceCheck check) throws IOException {
        Path dir = path.toAbsolutePath().getParent();
        String prefix = "." + path.getFileName() + ".tmp-";
        Path tmp = POSIX
                ? Files.createTempFile(dir, prefix, "", PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(dir, prefix, "");
        boolean done = false;
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            if (check != null) {
                CommitStatus skipped = check.check();
                if (skipped != null) {
                    return skipped;
                }
            }
            renameReplace(tmp, path);
            done = true;
        } finally {
            if (!done) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
        // The rename is in effect; a failed directory sync only weakens
        // durability on power loss, so it is ignored.
        syncDir(dir);
        return CommitStatus.WRITTEN;
    }

    /**
     * Atomic rename over the target. There is no non-atomic fallback: a plain
     * {@code Files.move(REPLACE_EXISTING)} may delete the target first. On
     * Windows a target briefly opened by another process is retried for a
     * bounded time.
     */
    private static void renameReplace(Path from, Path to) throws IOException {
        long deadline = System.currentTimeMillis() + RENAME_RETRY_WAIT_MILLIS;
        while (true) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (FileSystemException e) {
                if (!IS_WINDOWS || System.currentTimeMillis() >= deadline) {
                    throw e;
                }
            }
            sleepQuietly(RETRY_PERIOD_MILLIS);
        }
    }

    private static void syncDir(Path dir) {
        if (IS_WINDOWS) {
            return;
        }
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | RuntimeException ignored) {
            // not supported on every platform / file system
        }
    }

    private static void removeLock(Path cachePath) {
        try {
            Files.deleteIfExists(lockPath(cachePath));
        } catch (IOException ignored) {
            // login / logout never fail because of the lock
        }
    }

    static Path lockPath(Path cachePath) {
        return cachePath.resolveSibling(cachePath.getFileName() + LOCK_SUFFIX);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // -- lock -----------------------------------------------------------------

    /** Write-back lock {@code <cache>.lock}; release only deletes a lock we own. */
    static final class Lock {
        private final Path path;
        /** Exact lock file content we wrote; it carries a unique random token. */
        private final byte[] content;

        private Lock(Path path, byte[] content) {
            this.path = path;
            this.content = content;
        }

        /**
         * Creates the lock without waiting. Returns null when another process
         * holds a fresh lock; a stale lock is removed and acquisition retried once.
         */
        static Lock acquire(Path cachePath) throws IOException {
            Path lockPath = lockPath(cachePath);
            Lock lock = create(lockPath);
            if (lock != null) {
                return lock;
            }
            try {
                long age = System.currentTimeMillis() - Files.getLastModifiedTime(lockPath).toMillis();
                if (age <= LOCK_STALE_AFTER_MILLIS) {
                    return null;
                }
            } catch (NoSuchFileException e) {
                // released in the meantime: fall through and retry once
            }
            // Stale (or just released): remove and retry once; concurrent
            // removal by another process is harmless.
            try {
                Files.deleteIfExists(lockPath);
            } catch (IOException ignored) {
                // the retry below reports busy
            }
            return create(lockPath);
        }

        private static Lock create(Path lockPath) throws IOException {
            String token = newToken();
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("token", token);
            content.put("pid", pid());
            content.put("host", hostname());
            content.put("created_at", rfc3339(Instant.now()));
            byte[] data = COMPACT.toJson(content).getBytes(StandardCharsets.UTF_8);
            try {
                if (POSIX) {
                    FileAttribute<?> perms = PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------"));
                    Files.createFile(lockPath, perms);
                } else {
                    Files.createFile(lockPath);
                }
            } catch (FileAlreadyExistsException e) {
                return null;
            } catch (AccessDeniedException e) {
                // On Windows a lock file being deleted may briefly deny access.
                if (IS_WINDOWS) {
                    return null;
                }
                throw e;
            }
            try {
                Files.write(lockPath, data, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                try {
                    Files.deleteIfExists(lockPath);
                } catch (IOException ignored) {
                    // best effort
                }
                throw e;
            }
            return new Lock(lockPath, data);
        }

        /** Whether the lock file still exists with exactly the content (unique token) we wrote. */
        boolean isOwned() {
            try {
                return Arrays.equals(Files.readAllBytes(path), content);
            } catch (IOException | RuntimeException e) {
                // removed (e.g. by login / logout) or unreadable
                return false;
            }
        }

        void release() {
            if (isOwned()) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // already removed
                }
            }
        }

        private static String newToken() {
            byte[] b = new byte[16];
            RANDOM.nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) {
                sb.append(String.format("%02x", x));
            }
            return sb.toString();
        }

        private static long pid() {
            // Java 8 compatible: RuntimeMXBean name is "<pid>@<host>".
            String name = ManagementFactory.getRuntimeMXBean().getName();
            try {
                return Long.parseLong(name.substring(0, name.indexOf('@')));
            } catch (RuntimeException e) {
                return -1;
            }
        }

        private static volatile String hostname;

        /** Informational only; resolved once per process. */
        private static String hostname() {
            String h = hostname;
            if (h == null) {
                h = System.getenv(IS_WINDOWS ? "COMPUTERNAME" : "HOSTNAME");
                if (h == null || h.isEmpty()) {
                    try {
                        h = InetAddress.getLocalHost().getHostName();
                    } catch (IOException | RuntimeException e) {
                        h = "";
                    }
                }
                hostname = h;
            }
            return h;
        }
    }
}
