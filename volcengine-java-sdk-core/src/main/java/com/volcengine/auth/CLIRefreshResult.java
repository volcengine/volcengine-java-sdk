package com.volcengine.auth;

/**
 * Result of {@link CLIConfigCredentialProvider#refreshCliCredentials(String, String)}.
 */
public class CLIRefreshResult {

    private final CredentialValue value;
    private final boolean refreshed;
    private final boolean persisted;
    private final Exception persistError;

    CLIRefreshResult(CredentialValue value, boolean refreshed, boolean persisted, Exception persistError) {
        this.value = value;
        this.refreshed = refreshed;
        this.persisted = persisted;
        this.persistError = persistError;
    }

    /** Usable credentials; always valid when the refresh call did not throw. */
    public CredentialValue getValue() {
        return value;
    }

    /**
     * Whether this call ran an OAuth refresh; false when the cached token was
     * still valid or the profile mode does not use a token cache.
     */
    public boolean isRefreshed() {
        return refreshed;
    }

    /** Whether the refresh result was written back to the token cache. */
    public boolean isPersisted() {
        return persisted;
    }

    /**
     * Why the write-back failed (read-only directory, disk full, ...). The
     * credentials are still usable and the next process refreshes again.
     * Null when another process held the lock, the cache was deleted by
     * logout or already updated by another process; {@link #isPersisted()}
     * is false in those cases.
     */
    public Exception getPersistError() {
        return persistError;
    }
}
