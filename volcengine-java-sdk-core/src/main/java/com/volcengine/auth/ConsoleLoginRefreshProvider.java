package com.volcengine.auth;

import com.volcengine.ApiException;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

/**
 * console-login {@link Provider} that resolves STS credentials from the ve
 * login cache and refreshes them via the signin OAuth endpoint. Mirrors the
 * Go and Python implementations.
 *
 * <p>Contract:
 * <ul>
 *   <li>Every refresh re-reads the login cache from disk; no refresh_token is
 *       kept in memory. A deleted cache (ve logout) is an error, the old
 *       refresh_token is never reused.</li>
 *   <li>A cached access_token outside its 60-second expiry buffer is used as
 *       is (possibly written back by another process).</li>
 *   <li>Otherwise the cached refresh_token is exchanged at the signin OAuth
 *       endpoint. By default the result stays in memory only; when
 *       {@code persist} is set (explicit refresh, see
 *       {@link CLIConfigCredentialProvider#refreshCliCredentials}) it is also
 *       written back per the shared cache protocol ({@link CLITokenCacheStore}).</li>
 *   <li>A failed write-back never affects the returned credentials; it is
 *       recorded in {@link #getLastOutcome()}.</li>
 * </ul>
 *
 * <p>{@code refresh()} is the only mutating method; {@code isExpired()} and
 * {@code retrieve()} are pure reads. Concurrency control lives in the outer
 * {@link CredentialProvider} via its read-write lock.
 */
class ConsoleLoginRefreshProvider implements Provider {

    private static final String PROVIDER_NAME = "ConsoleLoginCredentialProvider";
    private static final long EXPIRE_BUFFER_SECONDS = 60;

    /** Fields that must be unchanged on disk before a write-back. */
    static final String[] BASELINE_KEYS = {
            "login_session", "client_id", "endpoint_url",
            "access_token", "refresh_token", "issued_at", "expires_in",
    };

    private final String loginSession;
    private final Path cacheDir;
    private final ConsoleLoginOAuthClientFactory oauthFactory;
    private final boolean persist;

    private CredentialValue credentials;
    private long expirationEpoch;        // seconds since epoch
    private CLITokenCacheStore.Outcome lastOutcome = new CLITokenCacheStore.Outcome();

    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir) {
        this(loginSession, cacheDir, false);
    }

    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir, boolean persist) {
        this(loginSession, cacheDir, DEFAULT_FACTORY, persist);
    }

    /** Test-only constructor accepting an OAuth factory for HTTP injection. */
    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir,
                                ConsoleLoginOAuthClientFactory oauthFactory) {
        this(loginSession, cacheDir, oauthFactory, false);
    }

    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir,
                                ConsoleLoginOAuthClientFactory oauthFactory, boolean persist) {
        this.loginSession = loginSession;
        this.cacheDir = cacheDir;
        this.oauthFactory = oauthFactory;
        this.persist = persist;
    }

    @Override
    public boolean isExpired() {
        if (credentials == null || expirationEpoch == 0) {
            return true;
        }
        return System.currentTimeMillis() / 1000 + EXPIRE_BUFFER_SECONDS >= expirationEpoch;
    }

    @Override
    public CredentialValue retrieve() throws ApiException {
        if (credentials == null) {
            throw new ApiException(PROVIDER_NAME + ": not refreshed; call refresh() first or use CredentialProvider");
        }
        return credentials;
    }

    /** Refresh / write-back result of the latest {@link #refresh()}. */
    CLITokenCacheStore.Outcome getLastOutcome() {
        return lastOutcome;
    }

    @Override
    public void refresh() throws ApiException {
        CLITokenCacheStore.Outcome outcome = new CLITokenCacheStore.Outcome();
        lastOutcome = outcome;

        // 1) Always reload the disk cache (a deleted cache is an error).
        Path cachePath = cacheDir.resolve(loginCacheFileName(loginSession));
        JsonObject raw = loadCacheFromDisk(cachePath);
        LoginCache cache = toLoginCache(raw);

        // 2) Fast path: cached access_token still within TTL.
        if (tryApplyFromCache(cache)) {
            return;
        }

        // 3) Slow path: refresh via OAuth (not locked).
        Instant issuedAt = Instant.now();
        ConsoleLoginOAuthClient.TokenResponse resp = requestRefresh(cache);

        JsonElement accessToken = CLITokenCacheStore.accessTokenElement(resp.accessToken);
        String issuedAtText = CLITokenCacheStore.rfc3339(issuedAt);
        cache.accessToken = accessToken;
        cache.issuedAt = issuedAtText;
        cache.expiresIn = resp.expiresIn;
        if (!tryApplyFromCache(cache)) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login refresh succeeded but the new access_token could not be"
                    + " parsed into STS credentials; please run 've login' to re-authenticate.");
        }
        outcome.refreshed = true;
        if (!persist) {
            return;
        }

        // 4) Explicit refresh: write back per the shared cache protocol.
        Map<String, JsonElement> patch = CLITokenCacheStore.newPatch();
        patch.put("access_token", accessToken);
        patch.put("issued_at", new JsonPrimitive(issuedAtText));
        patch.put("expires_in", new JsonPrimitive(resp.expiresIn));
        // refresh_token etc. only when the server returned a new value (matches ve cli).
        putIfNotEmpty(patch, "refresh_token", resp.refreshToken);
        putIfNotEmpty(patch, "token_type", resp.tokenType);
        putIfNotEmpty(patch, "id_token", resp.idToken);
        putIfNotEmpty(patch, "scope", resp.scope);
        CLITokenCacheStore.persistRefresh(cachePath, raw, BASELINE_KEYS, patch, outcome, PROVIDER_NAME);
    }

    private ConsoleLoginOAuthClient.TokenResponse requestRefresh(LoginCache c) throws ApiException {
        if (isNullOrEmpty(c.refreshToken)) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login cache has expired and lacks refresh_token; please run 've login' first.");
        }
        if (isNullOrEmpty(c.clientId)) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login cache lacks client_id; please run 've login' to regenerate.");
        }
        try {
            ConsoleLoginOAuthClient client = oauthFactory.create(c.endpointUrl);
            return client.refreshToken(c.clientId, c.scope, c.refreshToken);
        } catch (ConsoleLoginOAuthClient.InvalidGrantException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login refresh token rejected by signin service;"
                    + " please run 've login' to re-authenticate. underlying error: " + e.getMessage());
        } catch (ApiException | RuntimeException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login refresh failed; please run 've login'. underlying error: " + e.getMessage());
        }
    }

    private boolean tryApplyFromCache(LoginCache c) {
        if (c == null || isNullOrEmpty(c.issuedAt) || c.expiresIn <= 0) {
            return false;
        }
        long exp;
        try {
            exp = Instant.parse(c.issuedAt.trim()).getEpochSecond() + c.expiresIn;
        } catch (DateTimeParseException e) {
            return false;
        }
        if (System.currentTimeMillis() / 1000 + EXPIRE_BUFFER_SECONDS >= exp) {
            return false;
        }
        // access_token is either a JSON-string or a JSON-object whose fields are
        // {access_key_id, secret_access_key, session_token}; reuse the same
        // parsing semantics as ve cli's readLoginCache.
        StsTriple sts = parseSts(c.accessToken);
        if (sts == null) {
            return false;
        }
        credentials = new CredentialValue(sts.accessKeyId, sts.secretAccessKey,
                sts.sessionToken, PROVIDER_NAME);
        expirationEpoch = exp;
        return true;
    }

    // -- disk IO ------------------------------------------------------------

    private JsonObject loadCacheFromDisk(Path cachePath) throws ApiException {
        try {
            return CLITokenCacheStore.readObject(cachePath);
        } catch (NoSuchFileException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login token cache file not found: " + cachePath
                    + ", please run 've login' first");
        } catch (IOException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": failed to read console-login token cache: " + cachePath + " - " + e.getMessage());
        }
    }

    private static LoginCache toLoginCache(JsonObject raw) throws ApiException {
        try {
            return new Gson().fromJson(raw, LoginCache.class);
        } catch (Exception e) {
            throw new ApiException(PROVIDER_NAME
                    + ": failed to parse console-login token cache: " + e.getMessage());
        }
    }

    static String loginCacheFileName(String loginSession) throws ApiException {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] hash = sha1.digest(loginSession.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString() + ".json";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new ApiException(PROVIDER_NAME + ": SHA-1 algorithm not available");
        }
    }

    // -- helpers ------------------------------------------------------------

    private static void putIfNotEmpty(Map<String, JsonElement> patch, String key, String value) {
        if (value != null && !value.trim().isEmpty()) {
            patch.put(key, new JsonPrimitive(value));
        }
    }

    private static StsTriple parseSts(JsonElement accessToken) {
        if (accessToken == null || accessToken.isJsonNull()) {
            return null;
        }
        JsonObject obj;
        try {
            if (accessToken.isJsonObject()) {
                obj = accessToken.getAsJsonObject();
            } else {
                obj = new JsonParser().parse(accessToken.getAsString()).getAsJsonObject();
            }
        } catch (Exception e) {
            return null;
        }
        StsTriple t = new StsTriple();
        t.accessKeyId = optString(obj, "access_key_id");
        t.secretAccessKey = optString(obj, "secret_access_key");
        t.sessionToken = optString(obj, "session_token");
        if (isNullOrEmpty(t.accessKeyId) || isNullOrEmpty(t.secretAccessKey)
                || isNullOrEmpty(t.sessionToken)) {
            return null;
        }
        return t;
    }

    private static String optString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private static boolean isNullOrEmpty(String s) {
        return s == null || s.isEmpty();
    }

    // -- inner types --------------------------------------------------------

    /** Mirror of the ve login cache file shape. */
    static class LoginCache {
        @SerializedName("login_session")
        String loginSession;
        @SerializedName("access_token")
        JsonElement accessToken;
        @SerializedName("issued_at")
        String issuedAt;
        @SerializedName("expires_in")
        long expiresIn;
        @SerializedName("token_type")
        String tokenType;
        @SerializedName("refresh_token")
        String refreshToken;
        @SerializedName("client_id")
        String clientId;
        @SerializedName("scope")
        String scope;
        @SerializedName("endpoint_url")
        String endpointUrl;
        @SerializedName("id_token")
        String idToken;
    }

    private static class StsTriple {
        String accessKeyId;
        String secretAccessKey;
        String sessionToken;
    }

    /** Pluggable OAuth client factory; production uses DEFAULT_FACTORY. */
    interface ConsoleLoginOAuthClientFactory {
        ConsoleLoginOAuthClient create(String endpointUrl);
    }

    private static final ConsoleLoginOAuthClientFactory DEFAULT_FACTORY =
            new ConsoleLoginOAuthClientFactory() {
                @Override
                public ConsoleLoginOAuthClient create(String endpointUrl) {
                    return new ConsoleLoginOAuthClient(endpointUrl);
                }
            };
}
