package com.volcengine.auth;

import com.volcengine.ApiException;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;

/**
 * Credential provider that selects credentials the same way the {@code ve}
 * CLI does for an API call: a CLI profile when one is selected, otherwise the
 * SDK default credential chain.
 *
 * <p>Selection happens once, in the constructor:
 * <ol>
 *   <li>The CLI config file is {@code configPath}, else
 *       {@code VOLCENGINE_CLI_CONFIG_FILE}, else
 *       {@code ~/.volcengine/config.json} (same as
 *       {@link CLIConfigCredentialProvider}). A missing or unreadable file, a
 *       file that is not valid JSON, or a file whose {@code current} /
 *       {@code profiles} have the wrong JSON type is treated as no config file,
 *       like the CLI, which ignores a config file it cannot decode.</li>
 *   <li>An explicit {@code profileName} (trimmed, non-empty) must exist in the
 *       config file, otherwise the constructor throws
 *       {@code profile '<name>' not found in config file.}
 *       ({@link #getSource()} is {@code "explicit"}).</li>
 *   <li>Otherwise the profile name is the config file's {@code current}, else
 *       {@code VOLCENGINE_PROFILE}, else {@code VOLCSTACK_PROFILE}
 *       ({@link #getSource()} is {@code "current"},
 *       {@code "env:VOLCENGINE_PROFILE"} or {@code "env:VOLCSTACK_PROFILE"}).
 *       If that profile does not exist, the default chain is used; this is not
 *       an error.</li>
 *   <li>A selected profile is resolved by a {@link CLIConfigCredentialProvider}
 *       created with that profile name, so environment credentials such as
 *       {@code VOLCENGINE_ACCESS_KEY} never override it.</li>
 *   <li>Without a profile, if {@code VOLCENGINE_DISABLE_DEFAULT_CREDENTIALS} is
 *       {@code "true"} the constructor throws; otherwise
 *       {@link DefaultCredentialProvider} is used ({@link #getSource()} is
 *       {@code "default-chain"}).</li>
 * </ol>
 *
 * <p>Refreshes stay in memory; this provider never writes any file. Wrap it in
 * a {@link CredentialProvider} like the other providers:
 * {@code new CredentialProvider(new CLIOrDefaultCredentialProvider())}.
 */
public class CLIOrDefaultCredentialProvider implements Provider {

    static final String PROFILE_ENV = "VOLCENGINE_PROFILE";
    static final String FALLBACK_PROFILE_ENV = "VOLCSTACK_PROFILE";
    static final String DISABLE_DEFAULT_CREDENTIALS_ENV = "VOLCENGINE_DISABLE_DEFAULT_CREDENTIALS";

    static final String SOURCE_EXPLICIT = "explicit";
    static final String SOURCE_CURRENT = "current";
    static final String SOURCE_DEFAULT_CHAIN = "default-chain";

    private static final Function<String, String> SYSTEM_ENV = System::getenv;

    private final String profileName;
    private final String source;
    private final Provider delegate;

    /** Selects with the default config file and no explicit profile. */
    public CLIOrDefaultCredentialProvider() throws ApiException {
        this(null, null);
    }

    /**
     * @param profileName explicit profile; null or blank selects as the CLI does
     *                    without {@code --profile}
     */
    public CLIOrDefaultCredentialProvider(String profileName) throws ApiException {
        this(profileName, null);
    }

    /**
     * @param profileName explicit profile; null or blank selects as the CLI does
     *                    without {@code --profile}
     * @param configPath  CLI config file; null or empty uses
     *                    {@code VOLCENGINE_CLI_CONFIG_FILE} or
     *                    {@code ~/.volcengine/config.json}
     * @throws ApiException if the explicit profile does not exist, or no profile
     *                      is selected and the default chain is disabled
     */
    public CLIOrDefaultCredentialProvider(String profileName, String configPath) throws ApiException {
        this(profileName, configPath, SYSTEM_ENV);
    }

    /** Test hook: {@code getenv} replaces {@link System#getenv(String)} for selection. */
    CLIOrDefaultCredentialProvider(String profileName, String configPath,
                                   Function<String, String> getenv) throws ApiException {
        Path path = CLIConfigCredentialProvider.resolveConfigPath(configPath, getenv);
        CliConfig config = CliConfig.load(path);

        String name = null;
        String src = null;
        String explicit = profileName == null ? "" : profileName.trim();
        if (!explicit.isEmpty()) {
            if (config == null || !config.hasProfile(explicit)) {
                throw new ApiException("profile '" + explicit + "' not found in config file.");
            }
            name = explicit;
            src = SOURCE_EXPLICIT;
        } else if (config != null) {
            // Same order as the CLI: config current, then the profile env vars.
            String candidate = null;
            String candidateSource = null;
            if (!isNullOrEmpty(config.current)) {
                candidate = config.current;
                candidateSource = SOURCE_CURRENT;
            } else if (!isNullOrEmpty(getenv.apply(PROFILE_ENV))) {
                candidate = getenv.apply(PROFILE_ENV);
                candidateSource = "env:" + PROFILE_ENV;
            } else if (!isNullOrEmpty(getenv.apply(FALLBACK_PROFILE_ENV))) {
                candidate = getenv.apply(FALLBACK_PROFILE_ENV);
                candidateSource = "env:" + FALLBACK_PROFILE_ENV;
            }
            // A selected name without a matching profile falls back to the default chain.
            if (candidate != null && config.hasProfile(candidate)) {
                name = candidate;
                src = candidateSource;
            }
        }

        if (name == null && "true".equals(getenv.apply(DISABLE_DEFAULT_CREDENTIALS_ENV))) {
            throw new ApiException("no profile configured and default credential chain is disabled ("
                    + DISABLE_DEFAULT_CREDENTIALS_ENV + "=true)");
        }
        this.profileName = name;
        this.source = name != null ? src : SOURCE_DEFAULT_CHAIN;
        // With an explicit profile name CLIConfigCredentialProvider ignores the
        // profile env vars and never consults environment credentials.
        this.delegate = name != null
                ? new CLIConfigCredentialProvider(name, path.toString())
                : DefaultCredentialProvider.create();
    }

    /** The parts of the CLI config file used for selection. */
    private static final class CliConfig {
        private final String current;
        private final JsonObject profiles;

        private CliConfig(String current, JsonObject profiles) {
            this.current = current;
            this.profiles = profiles;
        }

        /**
         * Returns null when there is no usable config file: missing or
         * unreadable, not valid JSON, not a JSON object, or {@code current} /
         * {@code profiles} (or a profile entry) of the wrong JSON type.
         */
        static CliConfig load(Path path) {
            String content;
            try {
                content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
            } catch (IOException | RuntimeException e) {
                return null;
            }
            JsonElement root = CLITokenCacheStore.parseStrict(content);
            if (root == null || !(root.isJsonObject() || root.isJsonNull())) {
                return null;
            }
            if (root.isJsonNull()) {
                return new CliConfig(null, new JsonObject());
            }
            JsonObject obj = root.getAsJsonObject();
            String current = null;
            JsonElement c = obj.get("current");
            if (c != null && !c.isJsonNull()) {
                if (!c.isJsonPrimitive() || !c.getAsJsonPrimitive().isString()) {
                    return null;
                }
                current = c.getAsString();
            }
            JsonObject profiles = new JsonObject();
            JsonElement p = obj.get("profiles");
            if (p != null && !p.isJsonNull()) {
                if (!p.isJsonObject()) {
                    return null;
                }
                profiles = p.getAsJsonObject();
                for (Map.Entry<String, JsonElement> e : profiles.entrySet()) {
                    if (!e.getValue().isJsonNull() && !e.getValue().isJsonObject()) {
                        return null;
                    }
                }
            }
            return new CliConfig(current, profiles);
        }

        /** A profile exists when its value is a JSON object; null counts as missing, like the CLI. */
        boolean hasProfile(String name) {
            JsonElement v = profiles.get(name);
            return v != null && v.isJsonObject();
        }
    }

    /** Selected profile name; null when the default credential chain is used. */
    public String getProfileName() {
        return profileName;
    }

    /**
     * Where the selection came from: {@code "explicit"}, {@code "current"},
     * {@code "env:VOLCENGINE_PROFILE"}, {@code "env:VOLCSTACK_PROFILE"} or
     * {@code "default-chain"}.
     */
    public String getSource() {
        return source;
    }

    /** Whether the SDK default credential chain is used instead of a CLI profile. */
    public boolean usesDefaultChain() {
        return profileName == null;
    }

    @Override
    public boolean isExpired() {
        return delegate.isExpired();
    }

    @Override
    public void refresh() throws ApiException {
        delegate.refresh();
    }

    @Override
    public CredentialValue retrieve() throws ApiException {
        return delegate.retrieve();
    }

    private static boolean isNullOrEmpty(String s) {
        return s == null || s.isEmpty();
    }
}
