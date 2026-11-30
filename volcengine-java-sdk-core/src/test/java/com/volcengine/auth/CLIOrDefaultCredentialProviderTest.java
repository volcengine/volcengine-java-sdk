package com.volcengine.auth;

import com.volcengine.ApiException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Profile selection tests for {@link CLIOrDefaultCredentialProvider}. */
public class CLIOrDefaultCredentialProviderTest {

    private static final String PROFILE_ENV = "VOLCENGINE_PROFILE";
    private static final String FALLBACK_PROFILE_ENV = "VOLCSTACK_PROFILE";
    private static final String DISABLE_ENV = "VOLCENGINE_DISABLE_DEFAULT_CREDENTIALS";
    private static final String CONFIG_FILE_ENV = "VOLCENGINE_CLI_CONFIG_FILE";
    private static final String ACCESS_KEY_ENV = "VOLCENGINE_ACCESS_KEY";
    private static final String SECRET_KEY_ENV = "VOLCENGINE_SECRET_KEY";
    private static final String ENV_PREFIXES_REGEX = "^(VOLCENGINE_|VOLCSTACK_).*";

    private static final String PROFILES = "\"profiles\":{"
            + "\"a\":{\"mode\":\"ak\",\"access-key\":\"AKA\",\"secret-key\":\"SKA\"},"
            + "\"b\":{\"mode\":\"ak\",\"access-key\":\"AKB\",\"secret-key\":\"SKB\"},"
            + "\"nul\":null}";

    private Path dir;
    private Path config;
    private final Map<String, String> env = new HashMap<>();

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("cli-or-default");
        config = dir.resolve("config.json");
    }

    @After
    public void tearDown() throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    // -- explicit profile ---------------------------------------------------

    @Test
    public void explicitProfileFoundIsTrimmedAndUsed() throws Exception {
        writeConfig("{\"current\":\"a\"," + PROFILES + "}");
        env.put(PROFILE_ENV, "a");
        CLIOrDefaultCredentialProvider p = provider("  b  ");
        assertSelected(p, "b", "explicit");
        assertEquals("AKB", new CredentialProvider(p).get().getAk());
    }

    @Test
    public void explicitProfileNotFoundThrows() throws Exception {
        writeConfig("{\"current\":\"a\"," + PROFILES + "}");
        assertNotFound(" zzz ", "zzz");
        assertNotFound("nul", "nul"); // a null profile entry counts as missing
    }

    @Test
    public void explicitProfileWithoutConfigFileThrows() throws Exception {
        assertNotFound("a", "a");
    }

    @Test
    public void blankExplicitProfileSelectsLikeNoProfile() throws Exception {
        writeConfig("{\"current\":\"a\"," + PROFILES + "}");
        assertSelected(provider("   "), "a", "current");
    }

    // -- current / env ------------------------------------------------------

    @Test
    public void currentWinsOverProfileEnv() throws Exception {
        writeConfig("{\"current\":\"a\"," + PROFILES + "}");
        env.put(PROFILE_ENV, "b");
        env.put(FALLBACK_PROFILE_ENV, "b");
        CLIOrDefaultCredentialProvider p = provider(null);
        assertSelected(p, "a", "current");
        assertEquals("AKA", new CredentialProvider(p).get().getAk());
    }

    @Test
    public void profileEnvOrder() throws Exception {
        writeConfig("{\"current\":\"\"," + PROFILES + "}");
        env.put(PROFILE_ENV, "b");
        env.put(FALLBACK_PROFILE_ENV, "a");
        CLIOrDefaultCredentialProvider p = provider(null);
        assertSelected(p, "b", "env:" + PROFILE_ENV);
        assertEquals("AKB", new CredentialProvider(p).get().getAk());

        env.remove(PROFILE_ENV);
        p = provider(null);
        assertSelected(p, "a", "env:" + FALLBACK_PROFILE_ENV);
        assertEquals("AKA", new CredentialProvider(p).get().getAk());
    }

    @Test
    public void missingCurrentProfileUsesDefaultChainWithoutConsultingEnv() throws Exception {
        writeConfig("{\"current\":\"gone\"," + PROFILES + "}");
        env.put(PROFILE_ENV, "b");
        assertDefaultChain(provider(null));
    }

    @Test
    public void missingEnvProfileUsesDefaultChain() throws Exception {
        writeConfig("{" + PROFILES + "}");
        env.put(PROFILE_ENV, "gone");
        env.put(FALLBACK_PROFILE_ENV, "a"); // not consulted: VOLCENGINE_PROFILE is set
        assertDefaultChain(provider(null));

        env.put(PROFILE_ENV, "nul");
        assertDefaultChain(provider(null));
    }

    @Test
    public void noSelectionUsesDefaultChain() throws Exception {
        writeConfig("{" + PROFILES + "}");
        assertDefaultChain(provider(null));
    }

    @Test
    public void configPathFromEnv() throws Exception {
        writeConfig("{\"current\":\"b\"," + PROFILES + "}");
        env.put(CONFIG_FILE_ENV, config.toString());
        CLIOrDefaultCredentialProvider p = new CLIOrDefaultCredentialProvider(null, null, env::get);
        assertSelected(p, "b", "current");
        assertEquals("AKB", new CredentialProvider(p).get().getAk());
    }

    // -- no / malformed config ----------------------------------------------

    @Test
    public void noConfigFileUsesDefaultChain() throws Exception {
        env.put(PROFILE_ENV, "a");
        assertDefaultChain(provider(null));
        assertFalse(Files.exists(config));
    }

    @Test
    public void malformedConfigIsTreatedAsNoConfig() throws Exception {
        String[] malformed = {
                "",
                "{\"current\":\"a\"," + PROFILES, // truncated
                "{'current':'a'," + PROFILES + "}", // lenient-only syntax
                "[]",
                "{\"current\":1," + PROFILES + "}",
                "{\"current\":\"a\",\"profiles\":[]}",
                "{\"current\":\"a\",\"profiles\":{\"a\":\"x\"}}",
        };
        for (String content : malformed) {
            writeConfig(content);
            assertDefaultChain(provider(null));
            try {
                provider("a");
                fail("expected not found for " + content);
            } catch (ApiException e) {
                assertEquals("profile 'a' not found in config file.", e.getMessage());
            }
        }
        writeConfig("null");
        assertDefaultChain(provider(null));
    }

    // -- disable flag -------------------------------------------------------

    @Test
    public void disableFlagRejectsDefaultChain() throws Exception {
        writeConfig("{\"current\":\"gone\"," + PROFILES + "}");
        env.put(DISABLE_ENV, "true");
        try {
            provider(null);
            fail("expected default chain to be disabled");
        } catch (ApiException e) {
            assertEquals("no profile configured and default credential chain is disabled ("
                    + DISABLE_ENV + "=true)", e.getMessage());
        }
        // Only the exact value "true" disables the chain, like the CLI.
        env.put(DISABLE_ENV, "TRUE");
        assertDefaultChain(provider(null));
        env.put(DISABLE_ENV, "1");
        assertDefaultChain(provider(null));
    }

    @Test
    public void disableFlagDoesNotAffectSelectedProfile() throws Exception {
        writeConfig("{\"current\":\"a\"," + PROFILES + "}");
        env.put(DISABLE_ENV, "true");
        assertSelected(provider(null), "a", "current");
        assertSelected(provider("b"), "b", "explicit");
    }

    // -- no file writes -----------------------------------------------------

    @Test
    public void selectionAndRetrievalWriteNoFiles() throws Exception {
        String content = "{\"current\":\"a\"," + PROFILES + "}";
        writeConfig(content);
        List<Path> before = list(dir);
        new CredentialProvider(provider(null)).get();
        new CredentialProvider(provider("b")).get();
        assertEquals(before, list(dir));
        assertArrayEquals(content.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(config));
    }

    // -- real environment (child JVM) ---------------------------------------

    /**
     * Uses real environment variables through the public constructor: env
     * credentials never override a selected profile but are used by the
     * default chain, and the real disable flag is honoured.
     */
    @Test
    public void realEnvironmentCredentialsDoNotOverrideSelectedProfile() throws Exception {
        writeConfig("{\"current\":\"a\"," + PROFILES + "}");
        Map<String, String> childEnv = new HashMap<>();
        childEnv.put(ACCESS_KEY_ENV, "ENVAK");
        childEnv.put(SECRET_KEY_ENV, "ENVSK");
        childEnv.put(PROFILE_ENV, "b");

        assertEquals("current a AKA", runChild(childEnv, config.toString(), ""));
        assertEquals("explicit b AKB", runChild(childEnv, config.toString(), "b"));
        Path missing = dir.resolve("missing.json");
        assertEquals("default-chain null ENVAK", runChild(childEnv, missing.toString(), ""));

        childEnv.put(DISABLE_ENV, "true");
        assertEquals("current a AKA", runChild(childEnv, config.toString(), ""));
        assertEquals("ERR no profile configured and default credential chain is disabled ("
                + DISABLE_ENV + "=true)", runChild(childEnv, missing.toString(), ""));
    }

    /** Child JVM entry point for {@link #realEnvironmentCredentialsDoNotOverrideSelectedProfile}. */
    public static final class Child {
        public static void main(String[] args) {
            try {
                CLIOrDefaultCredentialProvider p = new CLIOrDefaultCredentialProvider(
                        args.length > 1 ? args[1] : null, args[0]);
                System.out.print(p.getSource() + " " + p.getProfileName() + " "
                        + new CredentialProvider(p).get().getAk());
            } catch (Exception e) {
                System.out.print("ERR " + e.getMessage());
            }
        }
    }

    private static String runChild(Map<String, String> childEnv, String configPath, String profile)
            throws Exception {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        List<String> cmd = new ArrayList<>();
        cmd.add(java);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(Child.class.getName());
        cmd.add(configPath);
        cmd.add(profile);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        Map<String, String> e = pb.environment();
        for (Iterator<String> it = e.keySet().iterator(); it.hasNext(); ) {
            if (it.next().matches(ENV_PREFIXES_REGEX)) {
                it.remove();
            }
        }
        e.put("VOLCENGINE_ECS_METADATA_DISABLED", "true");
        e.putAll(childEnv);
        Process proc = pb.start();
        String out = readAll(proc.getInputStream());
        assertTrue("child timed out", proc.waitFor(60, TimeUnit.SECONDS));
        return out.trim();
    }

    // -- helpers ------------------------------------------------------------

    private CLIOrDefaultCredentialProvider provider(String profile) throws ApiException {
        return new CLIOrDefaultCredentialProvider(profile, config.toString(), env::get);
    }

    private void writeConfig(String content) throws IOException {
        Files.write(config, content.getBytes(StandardCharsets.UTF_8));
    }

    private void assertNotFound(String profile, String name) {
        try {
            provider(profile);
            fail("expected profile not found");
        } catch (ApiException e) {
            assertEquals("profile '" + name + "' not found in config file.", e.getMessage());
        }
    }

    private static void assertSelected(CLIOrDefaultCredentialProvider p, String name, String source) {
        assertEquals(name, p.getProfileName());
        assertEquals(source, p.getSource());
        assertFalse(p.usesDefaultChain());
    }

    private static void assertDefaultChain(CLIOrDefaultCredentialProvider p) {
        assertNull(p.getProfileName());
        assertEquals("default-chain", p.getSource());
        assertTrue(p.usesDefaultChain());
    }

    private static List<Path> list(Path d) throws IOException {
        try (Stream<Path> s = Files.walk(d)) {
            return s.sorted().collect(Collectors.toList());
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
