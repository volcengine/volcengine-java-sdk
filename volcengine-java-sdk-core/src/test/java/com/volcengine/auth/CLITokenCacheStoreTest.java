package com.volcengine.auth;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.volcengine.ApiException;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Shared token cache protocol tests for the console-login and SSO providers. */
public class CLITokenCacheStoreTest {

    private static final String SESSION = "trn:iam::1:user/test";
    private static final String BIG_INT = "12345678901234567890";

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger oauthCalls = new AtomicInteger();
    private final AtomicInteger portalCalls = new AtomicInteger();
    /** Optional hook run inside the OAuth handler before responding. */
    private volatile Runnable duringRefresh;
    /** refresh_token returned by the OAuth server; null = not returned. */
    private volatile String returnedRefreshToken;
    /** When true the signin OAuth endpoint answers 400 invalid_grant. */
    private volatile boolean rejectRefresh;
    /** access_token seen in the SSO cache file when Portal was called. */
    private volatile String cacheAccessTokenAtPortal;
    private volatile Path ssoCachePath;

    private Path dir;
    private Path configPath;
    private Path cachePath;
    private String cacheJson;

    @Before
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/authorize/oauth/token", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                int n = oauthCalls.incrementAndGet();
                runHook();
                if (rejectRefresh) {
                    respond(ex, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"expired\"}");
                    return;
                }
                JsonObject sts = new JsonObject();
                sts.addProperty("access_key_id", "AK" + n);
                sts.addProperty("secret_access_key", "SK");
                sts.addProperty("session_token", "ST");
                JsonObject resp = new JsonObject();
                resp.addProperty("access_token", sts.toString());
                resp.addProperty("expires_in", 900);
                resp.addProperty("token_type", "Bearer");
                if (returnedRefreshToken != null) {
                    resp.addProperty("refresh_token", returnedRefreshToken);
                }
                respond(ex, resp.toString());
            }
        });
        server.createContext("/token", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                int n = oauthCalls.incrementAndGet();
                runHook();
                JsonObject resp = new JsonObject();
                resp.addProperty("access_token", "SSOAT" + n);
                resp.addProperty("expires_in", 3600);
                if (returnedRefreshToken != null) {
                    resp.addProperty("refresh_token", returnedRefreshToken);
                }
                respond(ex, resp.toString());
            }
        });
        server.createContext("/federation/credentials", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                portalCalls.incrementAndGet();
                Path p = ssoCachePath;
                if (p != null && Files.exists(p)) {
                    cacheAccessTokenAtPortal = read(p).get("access_token").getAsString();
                }
                String token = ex.getRequestHeaders().getFirst("x-bd-cloudidentity-bearer-token");
                long exp = Instant.now().getEpochSecond() + 3600;
                respond(ex, "{\"Result\":{\"RoleCredentials\":{\"AccessKeyId\":\"RAK-" + token
                        + "\",\"SecretAccessKey\":\"RSK\",\"SessionToken\":\"RST\",\"Expiration\":" + exp + "}}}");
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        dir = Files.createTempDirectory("clicache");
        configPath = dir.resolve("config.json");
        write(configPath, "{\"current\":\"p\",\"profiles\":{"
                + "\"p\":{\"mode\":\"console-login\",\"login-session\":\"" + SESSION + "\"},"
                + "\"static\":{\"mode\":\"ak\",\"access-key\":\"SAK\",\"secret-key\":\"SSK\"}}}");
        Path cacheDir = dir.resolve("login").resolve("cache");
        Files.createDirectories(cacheDir);
        cachePath = CLITokenCacheStore.loginTokenCachePath(cacheDir, SESSION);
        cacheJson = "{\n"
                + "  \"login_session\": \"" + SESSION + "\",\n"
                + "  \"access_token\": {\"access_key_id\":\"AK0\",\"secret_access_key\":\"SK\",\"session_token\":\"ST\"},\n"
                + "  \"refresh_token\": \"RT0\",\n"
                + "  \"id_token\": \"IDT\",\n"
                + "  \"scope\": \"s\",\n"
                + "  \"client_id\": \"c\",\n"
                + "  \"endpoint_url\": \"" + baseUrl + "\",\n"
                + "  \"issued_at\": \"" + CLITokenCacheStore.rfc3339(Instant.now().minusSeconds(3600)) + "\",\n"
                + "  \"expires_in\": 900,\n"
                + "  \"token_type\": \"Bearer\",\n"
                + "  \"x_unknown\": {\"n\": " + BIG_INT + "}\n"
                + "}";
        write(cachePath, cacheJson);
    }

    @After
    public void tearDown() throws Exception {
        server.stop(0);
        if (dir != null) {
            makeWritable(cachePath.getParent());
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    // -- console-login ------------------------------------------------------

    @Test
    public void defaultProviderRefreshesInMemoryOnly() throws Exception {
        CredentialProvider cp = new CredentialProvider(new CLIConfigCredentialProvider(null, configPath.toString()));
        assertEquals("AK1", cp.get().getAk());
        // A new provider re-reads the (unchanged, expired) cache and refreshes again.
        CredentialProvider cp2 = new CredentialProvider(new CLIConfigCredentialProvider(null, configPath.toString()));
        assertEquals("AK2", cp2.get().getAk());
        assertEquals(2, oauthCalls.get());
        assertEquals(cacheJson, readString(cachePath));
        assertFalse(Files.exists(lockPath()));
        assertEquals(1, countFiles(cachePath.getParent()));
    }

    @Test
    public void explicitRefreshPersistsAndIsReused() throws Exception {
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertEquals("AK1", r.getValue().getAk());
        assertTrue(r.isRefreshed());
        assertTrue(r.isPersisted());
        assertNull(r.getPersistError());

        CLIRefreshResult r2 = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertEquals("AK1", r2.getValue().getAk());
        assertFalse(r2.isRefreshed());
        CredentialProvider cp = new CredentialProvider(new CLIConfigCredentialProvider(null, configPath.toString()));
        assertEquals("AK1", cp.get().getAk());
        assertEquals(1, oauthCalls.get());

        JsonObject got = read(cachePath);
        assertEquals("AK1", got.getAsJsonObject("access_token").get("access_key_id").getAsString());
        assertEquals("IDT", got.get("id_token").getAsString());
        assertEquals("RT0", got.get("refresh_token").getAsString());
        assertEquals(900, got.get("expires_in").getAsLong());
        assertTrue(readString(cachePath).contains("\"n\": " + BIG_INT));
        assertFalse(Files.exists(lockPath()));
        assertEquals(1, countFiles(cachePath.getParent()));
        if (posix()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(cachePath)));
        }
    }

    @Test
    public void explicitRefreshStoresReturnedRefreshToken() throws Exception {
        returnedRefreshToken = "RT1";
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertTrue(r.isPersisted());
        assertEquals("RT1", read(cachePath).get("refresh_token").getAsString());
    }

    @Test
    public void explicitRefreshPreservesNulls() throws Exception {
        String withNulls = cacheJson.replace("\"x_unknown\": {\"n\": " + BIG_INT + "}",
                "\"x_top\": null, \"x_unknown\": {\"n\": null, \"arr\": [1, null, {\"k\": null}]}");
        write(cachePath, withNulls);
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertTrue(r.isPersisted());
        JsonObject got = read(cachePath);
        assertTrue(got.has("x_top"));
        assertTrue(got.get("x_top").isJsonNull());
        assertEquals("{\"n\":null,\"arr\":[1,null,{\"k\":null}]}",
                new com.google.gson.GsonBuilder().serializeNulls().create().toJson(got.get("x_unknown")));

        // persistent provider path as well
        write(cachePath, withNulls);
        CLIConfigCredentialProvider p = CLIConfigCredentialProvider.createPersistent(null, configPath.toString());
        new CredentialProvider(p).get();
        assertNull(p.getLastPersistError());
        assertTrue(readString(cachePath).contains("\"n\": null"));
        assertTrue(read(cachePath).get("x_top").isJsonNull());
    }

    @Test
    public void baselineNullDiffersFromAbsent() {
        JsonObject a = new JsonParser().parse("{\"x\":{\"n\":null}}").getAsJsonObject();
        JsonObject b = new JsonParser().parse("{\"x\":{}}").getAsJsonObject();
        assertFalse(CLITokenCacheStore.jsonEquals(a.get("x"), b.get("x")));
        assertTrue(CLITokenCacheStore.jsonEquals(a.get("x"),
                new JsonParser().parse("{ \"n\" : null }")));
    }

    @Test
    public void persistentProviderWritesBack() throws Exception {
        CLIConfigCredentialProvider p = CLIConfigCredentialProvider.createPersistent(null, configPath.toString());
        assertEquals("AK1", new CredentialProvider(p).get().getAk());
        assertNull(p.getLastPersistError());
        assertEquals("AK1", read(cachePath).getAsJsonObject("access_token").get("access_key_id").getAsString());
    }

    @Test
    public void logoutDuringRefreshIsNotResurrected() throws Exception {
        duringRefresh = () -> deleteQuietly(cachePath);
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertEquals("AK1", r.getValue().getAk());
        assertFalse(r.isPersisted());
        assertNull(r.getPersistError());
        assertFalse(Files.exists(cachePath));
        assertFalse(Files.exists(lockPath()));

        duringRefresh = null;
        try {
            CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
            fail("expected error after logout");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("ve login"));
        }
        assertEquals(1, oauthCalls.get());
    }

    @Test
    public void cacheUpdatedByOtherProcessIsNotOverwritten() throws Exception {
        final String other = cacheJson.replace("\"RT0\"", "\"RT-other\"");
        duringRefresh = () -> writeQuietly(cachePath, other);
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertTrue(r.isRefreshed());
        assertFalse(r.isPersisted());
        assertNull(r.getPersistError());
        assertEquals(other, readString(cachePath));
    }

    @Test
    public void freshLockSkipsWriteBackAndIsKept() throws Exception {
        String lock = "{\"token\":\"someone-else\"}";
        write(lockPath(), lock);
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertEquals("AK1", r.getValue().getAk());
        assertFalse(r.isPersisted());
        assertNull(r.getPersistError());
        assertEquals(cacheJson, readString(cachePath));
        assertEquals(lock, readString(lockPath()));
    }

    @Test
    public void staleLockIsRemovedAndWrittenBack() throws Exception {
        write(lockPath(), "{\"token\":\"crashed\"}");
        Files.setLastModifiedTime(lockPath(), FileTime.fromMillis(System.currentTimeMillis() - 60_000));
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertTrue(r.isPersisted());
        assertFalse(Files.exists(lockPath()));
        assertEquals("AK1", read(cachePath).getAsJsonObject("access_token").get("access_key_id").getAsString());
    }

    @Test
    public void readOnlyDirectoryReportsPersistError() throws Exception {
        Assume.assumeTrue(posix());
        Files.setPosixFilePermissions(cachePath.getParent(), PosixFilePermissions.fromString("r-x------"));
        Assume.assumeFalse("running as root", Files.isWritable(cachePath.getParent()));
        CLIConfigCredentialProvider p = CLIConfigCredentialProvider.createPersistent(null, configPath.toString());
        CredentialValue v = new CredentialProvider(p).get();
        assertEquals("AK1", v.getAk());
        assertNotNull(p.getLastPersistError());

        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
        assertEquals("AK2", r.getValue().getAk());
        assertFalse(r.isPersisted());
        assertNotNull(r.getPersistError());
        assertEquals(cacheJson, readString(cachePath));
    }

    @Test
    public void nonTokenCacheModeReturnsCredentials() throws Exception {
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials("static", configPath.toString());
        assertEquals("SAK", r.getValue().getAk());
        assertFalse(r.isRefreshed());
        assertFalse(r.isPersisted());
        assertNull(r.getPersistError());
    }

    @Test
    public void invalidGrantReportsLoginHint() throws Exception {
        rejectRefresh = true;
        try {
            CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
            fail("expected invalid_grant error");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("please run 've login'"));
        }
        assertEquals(cacheJson, readString(cachePath));
        assertFalse(Files.exists(lockPath()));
    }

    @Test
    public void persistentProviderRenewalWritesBack() throws Exception {
        CLIConfigCredentialProvider p = CLIConfigCredentialProvider.createPersistent("p", configPath.toString());
        CredentialProvider creds = new CredentialProvider(p);
        for (int i = 0; i < 3; i++) {
            assertEquals("AK1", creds.get().getAk());
        }
        assertEquals(1, oauthCalls.get());
        assertNull(p.getLastPersistError());

        // Expire the cache again: a renewal on the same object refreshes and writes back.
        write(cachePath, cacheJson);
        p.refresh();
        assertEquals("AK2", p.retrieve().getAk());
        assertEquals("AK2", read(cachePath).getAsJsonObject("access_token").get("access_key_id").getAsString());
        assertNull(p.getLastPersistError());
        assertFalse(Files.exists(lockPath()));
    }

    @Test
    public void ssoProfileFromConfigReadsCacheUnderConfigDir() throws Exception {
        write(configPath, "{\"current\":\"s\",\"profiles\":{\"s\":{\"mode\":\"sso\","
                + "\"sso-session-name\":\"sess\",\"account-id\":\"1\",\"role-name\":\"r\"}},"
                + "\"sso-session\":{\"sess\":{\"start-url\":\"https://start\",\"region\":\"cn-beijing\"}}}");
        Path expected = CLITokenCacheStore.ssoTokenCachePath(dir.resolve("sso").resolve("cache"), "https://start", "sess");
        try {
            CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
            fail("expected missing SSO cache error");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(expected.toString()));
            assertTrue(e.getMessage(), e.getMessage().contains("ve sso login"));
        }
        assertFalse(Files.exists(expected));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(expected)));
    }

    // -- login / logout -----------------------------------------------------

    @Test
    public void lockReleaseOnlyRemovesOwnLock() throws Exception {
        Path path = dir.resolve("c.json");
        CLITokenCacheStore.Lock lock = CLITokenCacheStore.Lock.acquire(path);
        assertNotNull(lock);
        JsonObject content = read(CLITokenCacheStore.lockPath(path));
        assertTrue(content.has("token") && content.has("pid") && content.has("host") && content.has("created_at"));
        assertNull("second acquire should report busy", CLITokenCacheStore.Lock.acquire(path));

        // login removes the lock and another process takes it
        Files.delete(CLITokenCacheStore.lockPath(path));
        CLITokenCacheStore.Lock other = CLITokenCacheStore.Lock.acquire(path);
        assertNotNull(other);
        lock.release();
        assertTrue("release removed a lock it does not own", Files.exists(CLITokenCacheStore.lockPath(path)));
        other.release();
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(path)));
    }

    @Test
    public void failedAtomicWriteLeavesNoTempFiles() throws Exception {
        Path d = dir.resolve("atomic");
        Files.createDirectories(d);
        Path path = d.resolve("c.json");
        write(path, "{\"old\":true}");
        CLITokenCacheStore.writeFileAtomic(path, "{\"new\":true}".getBytes(StandardCharsets.UTF_8));
        assertEquals("{\"new\":true}", readString(path));
        assertEquals(1, countFiles(d));

        // The rename fails when the target is a non-empty directory.
        Path blocked = d.resolve("blocked.json");
        Files.createDirectories(blocked.resolve("child"));
        try {
            CLITokenCacheStore.writeFileAtomic(blocked, "{}".getBytes(StandardCharsets.UTF_8));
            fail("expected rename failure");
        } catch (IOException expected) {
            // ok
        }
        assertEquals(2, countFiles(d));
    }

    /** login / logout between the re-read under the lock and the rename skip the write-back. */
    @Test
    public void writeBackSkippedWhenLoginOrLogoutRacesBeforeRename() throws Exception {
        Path d = dir.resolve("race");
        Files.createDirectories(d);
        Path path = d.resolve("c.json");
        byte[] data = "{\"refreshed\":true}".getBytes(StandardCharsets.UTF_8);

        // login: lock removed and the cache replaced
        write(path, "{\"a\":1}");
        CLITokenCacheStore.Lock lock = CLITokenCacheStore.Lock.acquire(path);
        byte[] reread = Files.readAllBytes(path);
        CLITokenCacheStore.saveTokenCacheFile(path, "{\"login\":true}");
        assertEquals(CLITokenCacheStore.CommitStatus.CHANGED, replace(path, data, lock, reread));
        assertEquals("{\"login\":true}", readString(path));
        assertEquals(1, countFiles(d));
        lock.release();

        // logout: lock removed and the cache deleted
        write(path, "{\"a\":1}");
        lock = CLITokenCacheStore.Lock.acquire(path);
        reread = Files.readAllBytes(path);
        CLITokenCacheStore.removeTokenCacheFile(path);
        assertEquals(CLITokenCacheStore.CommitStatus.GONE, replace(path, data, lock, reread));
        assertFalse(Files.exists(path));
        assertEquals(0, countFiles(d));

        // lock removed by login / logout that has not touched the cache yet
        write(path, "{\"a\":1}");
        lock = CLITokenCacheStore.Lock.acquire(path);
        reread = Files.readAllBytes(path);
        Files.delete(CLITokenCacheStore.lockPath(path));
        assertEquals(CLITokenCacheStore.CommitStatus.LOCK_BUSY, replace(path, data, lock, reread));
        assertEquals("{\"a\":1}", readString(path));

        // lock taken over by another owner
        CLITokenCacheStore.Lock other = CLITokenCacheStore.Lock.acquire(path);
        assertEquals(CLITokenCacheStore.CommitStatus.LOCK_BUSY, replace(path, data, lock, reread));
        other.release();
        assertEquals(1, countFiles(d));

        // unchanged: written
        lock = CLITokenCacheStore.Lock.acquire(path);
        assertEquals(CLITokenCacheStore.CommitStatus.WRITTEN, replace(path, data, lock, reread));
        assertEquals("{\"refreshed\":true}", readString(path));
        lock.release();
        assertEquals(1, countFiles(d));
    }

    private static CLITokenCacheStore.CommitStatus replace(Path path, byte[] data, CLITokenCacheStore.Lock lock,
                                                           byte[] reread) throws IOException {
        return CLITokenCacheStore.replaceAtomic(path, data,
                () -> CLITokenCacheStore.checkStillCurrent(path, lock, reread));
    }

    @Test
    public void saveAndRemoveTokenCacheFileRemoveLock() throws Exception {
        Path newCache = dir.resolve("sso").resolve("cache").resolve("x.json");
        Files.createDirectories(newCache.getParent());
        write(CLITokenCacheStore.lockPath(newCache), "{\"token\":\"busy\"}");
        CLITokenCacheStore.saveTokenCacheFile(newCache, "{\"access_token\":\"A\"}");
        assertEquals("{\"access_token\":\"A\"}", readString(newCache));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(newCache)));
        if (posix()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(newCache)));
        }

        write(CLITokenCacheStore.lockPath(newCache), "{\"token\":\"busy\"}");
        CLITokenCacheStore.removeTokenCacheFile(newCache);
        assertFalse(Files.exists(newCache));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(newCache)));
        CLITokenCacheStore.removeTokenCacheFile(newCache); // missing file is fine

        Path nested = dir.resolve("new-dir").resolve("y.json");
        CLITokenCacheStore.saveTokenCacheFile(nested, "{}");
        assertTrue(Files.exists(nested));
        if (posix()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(nested.getParent())));
        }
        try {
            CLITokenCacheStore.saveTokenCacheFile(nested, "not json");
            fail("expected invalid JSON error");
        } catch (IllegalArgumentException expected) {
            assertEquals("{}", readString(nested));
        }
    }

    // -- SSO ----------------------------------------------------------------

    @Test
    public void ssoPersistWritesTokenBeforePortalAndIsReused() throws Exception {
        Path ssoCache = dir.resolve("sso").resolve("cache").resolve("t.json");
        Files.createDirectories(ssoCache.getParent());
        ssoCachePath = ssoCache;
        String ssoJson = "{\"start_url\":\"https://x\",\"session_name\":\"s\",\"access_token\":\"SSOAT0\","
                + "\"expires_at\":\"" + CLITokenCacheStore.rfc3339(Instant.now().minusSeconds(10)) + "\","
                + "\"client_id\":\"cid\",\"client_secret\":\"csec\",\"refresh_token\":\"SRT0\","
                + "\"client_secret_expires_at\":0,\"x_big\":" + BIG_INT + ",\"x_extra\":[1,2]}";
        write(ssoCache, ssoJson);
        SsoRefreshProvider.SsoPortalClientFactory factory = region -> new SsoPortalClient(baseUrl, baseUrl);

        // Default: in-memory only.
        SsoRefreshProvider def = new SsoRefreshProvider(ssoCache, "1", "r", "cn-beijing", factory, false);
        def.refresh();
        assertEquals("RAK-SSOAT1", def.retrieve().getAk());
        assertEquals(ssoJson, readString(ssoCache));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(ssoCache)));

        // Explicit: written back before Portal is called.
        SsoRefreshProvider p = new SsoRefreshProvider(ssoCache, "1", "r", "cn-beijing", factory, true);
        p.refresh();
        assertEquals("RAK-SSOAT2", p.retrieve().getAk());
        assertTrue(p.getLastOutcome().refreshed);
        assertTrue(p.getLastOutcome().persisted);
        assertEquals("SSOAT2", cacheAccessTokenAtPortal);
        JsonObject got = read(ssoCache);
        assertEquals("SSOAT2", got.get("access_token").getAsString());
        assertEquals("SRT0", got.get("refresh_token").getAsString());
        assertTrue(Instant.parse(got.get("expires_at").getAsString()).isAfter(Instant.now().plusSeconds(3000)));
        assertTrue(readString(ssoCache).contains("\"x_big\": " + BIG_INT));
        assertEquals("[1,2]", got.get("x_extra").toString());

        // A new default provider reuses the OAuth token; Portal is still called.
        SsoRefreshProvider again = new SsoRefreshProvider(ssoCache, "1", "r", "cn-beijing", factory, false);
        again.refresh();
        assertEquals("RAK-SSOAT2", again.retrieve().getAk());
        assertEquals(2, oauthCalls.get());
        assertEquals(3, portalCalls.get());

        // Logout: deleted cache is an error.
        CLITokenCacheStore.removeTokenCacheFile(ssoCache);
        try {
            again.refresh();
            fail("expected error after logout");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("ve sso login"));
        }
    }

    @Test
    public void ssoEmptyAccessTokenIsRefreshed() throws Exception {
        Path ssoCache = dir.resolve("sso").resolve("cache").resolve("e.json");
        Files.createDirectories(ssoCache.getParent());
        SsoRefreshProvider.SsoPortalClientFactory factory = region -> new SsoPortalClient(baseUrl, baseUrl);
        String valid = "\"expires_at\":\"" + CLITokenCacheStore.rfc3339(Instant.now().plusSeconds(3600)) + "\","
                + "\"client_id\":\"cid\",\"client_secret\":\"csec\",\"refresh_token\":\"SRT0\"";

        // Empty access_token with a still-valid expires_at: refreshed, not an error.
        write(ssoCache, "{\"access_token\":\"\"," + valid + "}");
        SsoRefreshProvider p = new SsoRefreshProvider(ssoCache, "1", "r", "cn-beijing", factory, true);
        p.refresh();
        assertEquals("RAK-SSOAT1", p.retrieve().getAk());
        assertTrue(p.getLastOutcome().refreshed);
        assertTrue(p.getLastOutcome().persisted);
        assertEquals("SSOAT1", read(ssoCache).get("access_token").getAsString());

        // Missing access_token field: also refreshed (default provider, in memory only).
        String noToken = "{" + valid + "}";
        write(ssoCache, noToken);
        SsoRefreshProvider def = new SsoRefreshProvider(ssoCache, "1", "r", "cn-beijing", factory, false);
        def.refresh();
        assertEquals("RAK-SSOAT2", def.retrieve().getAk());
        assertEquals(noToken, readString(ssoCache));
        assertEquals(2, oauthCalls.get());
    }

    // -- helpers ------------------------------------------------------------

    private void runHook() {
        Runnable h = duringRefresh;
        if (h != null) {
            h.run();
        }
    }

    private Path lockPath() {
        return CLITokenCacheStore.lockPath(cachePath);
    }

    private static void respond(HttpExchange ex, String body) throws IOException {
        respond(ex, 200, body);
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    private static void makeWritable(Path p) {
        if (posix() && p != null && Files.exists(p)) {
            try {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    private static long countFiles(Path d) throws IOException {
        try (Stream<Path> s = Files.list(d)) {
            return s.count();
        }
    }

    private static JsonObject read(Path p) throws IOException {
        return new JsonParser().parse(readString(p)).getAsJsonObject();
    }

    private static String readString(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private static void write(Path p, String s) throws IOException {
        Files.write(p, s.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeQuietly(Path p, String s) {
        try {
            write(p, s);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
