package com.volcengine.auth;

import com.volcengine.ApiException;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

/**
 * SSO {@link Provider} that resolves STS credentials from the SSO token cache
 * via the CloudIdentity OAuth endpoint and Portal GetRoleCredentials. Mirrors
 * {@link ConsoleLoginRefreshProvider} for the SSO flow.
 *
 * <p>Contract:
 * <ul>
 *   <li>Every refresh re-reads the token cache from disk, so tokens refreshed
 *       by ve or other processes are reused. A deleted cache (ve sso logout)
 *       is an error; the old refresh_token is never reused.</li>
 *   <li>Fast path: if the cached access token is outside its 60-second expiry
 *       buffer the OAuth refresh is skipped; Portal GetRoleCredentials is
 *       still called for the STS triple.</li>
 *   <li>Slow path: OAuth refresh. When {@code persist} is set (explicit
 *       refresh, see {@link CLIConfigCredentialProvider#refreshCliCredentials})
 *       the new token is written back per the shared cache protocol
 *       ({@link CLITokenCacheStore}) before Portal GetRoleCredentials is
 *       called. Role STS credentials are kept in memory only.</li>
 * </ul>
 *
 * <p>{@code refresh()} is the only mutating method; {@code isExpired()} and
 * {@code retrieve()} are pure reads. Concurrency control lives in the outer
 * {@link CredentialProvider} via its read-write lock.
 */
class SsoRefreshProvider implements Provider {

    private static final String PROVIDER_NAME = "CLIConfigCredentialProvider";
    private static final long EXPIRE_BUFFER_SECONDS = 60;

    /** Fields that must be unchanged on disk before a write-back. */
    static final String[] BASELINE_KEYS = {
            "start_url", "session_name", "client_id", "client_secret",
            "access_token", "refresh_token", "expires_at",
    };

    private final Path tokenCachePath;
    private final String accountId;
    private final String roleName;
    private final String region;
    private final SsoPortalClientFactory clientFactory;
    private final boolean persist;

    private CredentialValue credentials;
    private long expirationEpoch; // seconds since epoch; 0 = not yet set
    private CLITokenCacheStore.Outcome lastOutcome = new CLITokenCacheStore.Outcome();

    SsoRefreshProvider(Path tokenCachePath, String accountId, String roleName,
                       String region, boolean persist) {
        this(tokenCachePath, accountId, roleName, region, DEFAULT_FACTORY, persist);
    }

    /** Test-only constructor accepting a client factory for HTTP injection. */
    SsoRefreshProvider(Path tokenCachePath, String accountId, String roleName,
                       String region, SsoPortalClientFactory clientFactory, boolean persist) {
        this.tokenCachePath = tokenCachePath;
        this.accountId = accountId;
        this.roleName = roleName;
        this.region = region;
        this.clientFactory = clientFactory;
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
            throw new ApiException(PROVIDER_NAME
                    + ": SSO credentials not refreshed; call refresh() first or use CredentialProvider");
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
        JsonObject raw = loadCacheFromDisk();
        SsoTokenCache tokenCache = toTokenCache(raw);
        String accessToken = tokenCache.getAccessToken();

        // 2) Fast path: cached access token still within TTL. A missing or
        //    empty access token is treated as expired (matches Go).
        if (accessToken != null && !accessToken.trim().isEmpty()
                && !isTokenExpired(tokenCache.getExpiresAt())) {
            fetchRoleCredentials(accessToken);
            return;
        }

        // 3) Slow path: OAuth refresh (not locked).
        SsoPortalClient.OAuthTokenResponse resp = doRefreshAccessToken(tokenCache);
        String expiresAt = CLITokenCacheStore.rfc3339(Instant.now().plusSeconds(resp.expiresIn));
        outcome.refreshed = true;

        // 4) Explicit refresh: write back the OAuth token before calling Portal.
        if (persist) {
            Map<String, JsonElement> patch = CLITokenCacheStore.newPatch();
            patch.put("access_token", new JsonPrimitive(resp.accessToken));
            patch.put("expires_at", new JsonPrimitive(expiresAt));
            if (resp.refreshToken != null && !resp.refreshToken.trim().isEmpty()) {
                patch.put("refresh_token", new JsonPrimitive(resp.refreshToken));
            }
            CLITokenCacheStore.persistRefresh(tokenCachePath, raw, BASELINE_KEYS, patch, outcome, PROVIDER_NAME);
        }

        fetchRoleCredentials(resp.accessToken);
    }

    private void fetchRoleCredentials(String accessToken) throws ApiException {
        SsoPortalClient portalClient = clientFactory.create(region);
        SsoPortalClient.RoleCredentialsResult creds;
        try {
            creds = portalClient.getRoleCredentials(accessToken, accountId, roleName);
        } catch (ApiException e) {
            throw new ApiException(PROVIDER_NAME + ": SSO Portal GetRoleCredentials failed"
                    + " - please run 've sso login' if the token is expired. Cause: " + e.getMessage());
        }

        long expirationSeconds = (creds.expiration > 0)
                ? normalizeTimestamp(creds.expiration)
                : System.currentTimeMillis() / 1000 + 3600;
        credentials = new CredentialValue(creds.accessKeyId, creds.secretAccessKey,
                creds.sessionToken, PROVIDER_NAME);
        expirationEpoch = expirationSeconds;
    }

    /** Exchanges the cached refresh_token at the OAuth token endpoint. */
    private SsoPortalClient.OAuthTokenResponse doRefreshAccessToken(SsoTokenCache cache) throws ApiException {
        String refreshToken = cache.getRefreshToken();
        if (isNullOrEmpty(refreshToken)) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO token cache missing refresh_token, please run 've sso login'");
        }
        long clientSecretExpiresAt = cache.getClientSecretExpiresAt();
        if (clientSecretExpiresAt > 0) {
            long expSeconds = normalizeTimestamp(clientSecretExpiresAt);
            if (System.currentTimeMillis() / 1000 >= expSeconds) {
                throw new ApiException(PROVIDER_NAME
                        + ": SSO refresh token has expired, please run 've sso login'");
            }
        }
        String clientId = cache.getClientId();
        String clientSecret = cache.getClientSecret();
        if (isNullOrEmpty(clientId) || isNullOrEmpty(clientSecret)) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO token cache missing client_id or client_secret, please run 've sso login'");
        }

        SsoPortalClient portalClient = clientFactory.create(region);
        try {
            return portalClient.refreshToken(clientId, clientSecret, refreshToken);
        } catch (ApiException e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.contains("invalid_grant") || msg.contains("InvalidGrant")
                    || msg.contains("status 400") || msg.contains("status 401")) {
                throw new ApiException(PROVIDER_NAME
                        + ": SSO refresh token rejected by OAuth server; please run 've sso login'."
                        + " underlying error: " + msg);
            }
            throw new ApiException(PROVIDER_NAME
                    + ": SSO access token refresh failed, please run 've sso login'. Cause: " + msg);
        }
    }

    private JsonObject loadCacheFromDisk() throws ApiException {
        try {
            return CLITokenCacheStore.readObject(tokenCachePath);
        } catch (NoSuchFileException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO token cache file not found: " + tokenCachePath
                    + ", please run 've sso login'");
        } catch (IOException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": failed to read SSO token cache: " + tokenCachePath
                    + " - please run 've sso login'. Cause: " + e.getMessage());
        }
    }

    private static SsoTokenCache toTokenCache(JsonObject raw) throws ApiException {
        try {
            return new Gson().fromJson(raw, SsoTokenCache.class);
        } catch (Exception e) {
            throw new ApiException(PROVIDER_NAME
                    + ": failed to parse SSO token cache - please run 've sso login'. Cause: " + e.getMessage());
        }
    }

    /** True when {@code expiresAt} is missing, unparsable or within the 60-second buffer. */
    private static boolean isTokenExpired(String expiresAt) {
        if (isNullOrEmpty(expiresAt)) {
            return true;
        }
        try {
            Instant exp = Instant.parse(expiresAt.trim());
            return !Instant.now().plusSeconds(EXPIRE_BUFFER_SECONDS).isBefore(exp);
        } catch (java.time.format.DateTimeParseException e) {
            return true;
        }
    }

    private static long normalizeTimestamp(long ts) {
        if (ts >= 1_000_000_000_000_000_000L) {
            return ts / 1_000_000_000L;
        } else if (ts >= 1_000_000_000_000_000L) {
            return ts / 1_000_000L;
        } else if (ts >= 1_000_000_000_000L) {
            return ts / 1_000L;
        }
        return ts;
    }

    private static boolean isNullOrEmpty(String s) {
        return s == null || s.isEmpty();
    }

    /** Pluggable client factory; production uses DEFAULT_FACTORY. */
    interface SsoPortalClientFactory {
        SsoPortalClient create(String region);
    }

    private static final SsoPortalClientFactory DEFAULT_FACTORY =
            new SsoPortalClientFactory() {
                @Override
                public SsoPortalClient create(String region) {
                    return new SsoPortalClient(region);
                }
            };
}
