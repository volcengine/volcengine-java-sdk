package com.volcengine.auth;

import com.volcengine.ApiException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * CLI profile 的 iamrole 模式（含兼容别名 ramrolearn）测试。
 *
 * <p>STS AssumeRole delegate 通过包级方法 {@code newStsAssumeRoleProvider} 替换为桩实现，
 * 不发出任何网络请求；配置文件写在临时目录，凭证均为假值。
 */
public class CLIConfigCredentialProviderTest {

    private static final String PROFILE = "test-profile";
    private static final String ACCESS_KEY = "test-access-key";
    private static final String SECRET_KEY = "test-secret-key";
    private static final String SOURCE_SESSION_TOKEN = "test-source-session-token";
    private static final String ROLE_NAME = "test-role";
    private static final String ACCOUNT_ID = "2100000000";

    /** iamrole 及其兼容别名、大小写和空白变体；缺字段时都应报同样的错误。 */
    private static final String[] ASSUME_ROLE_SPELLINGS = {
            "iamrole", "ramrolearn", "IamRole", "RamRoleArn", " IAMROLE ", " ramrolearn "};

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void iamroleDelegatesToStsAssumeRoleProvider() throws Exception {
        assertDelegatesToAssumeRole("iamrole");
    }

    @Test
    public void ramrolearnAliasStillSupported() throws Exception {
        assertDelegatesToAssumeRole("ramrolearn");
    }

    @Test
    public void modeMatchingIsCaseInsensitiveAndTrimmed() throws Exception {
        String[] modes = {"IamRole", "IAMROLE", " IAMROLE ", " iamrole ", "RamRoleArn", "RAMROLEARN", " RamRoleArn "};
        for (String mode : modes) {
            assertDelegatesToAssumeRole(mode);
        }
    }

    @Test
    public void missingAccessKeyReportsSameIamRoleErrorForAllSpellings() throws Exception {
        String expected = "CLIConfigCredentialProvider: access-key and secret-key are required for iamrole mode in profile '"
                + PROFILE + "'";
        for (String mode : ASSUME_ROLE_SPELLINGS) {
            Map<String, Object> missingSecret = assumeRoleProfile(mode);
            missingSecret.remove("secret-key");
            assertRejectedWithoutStsCall(missingSecret, expected);

            Map<String, Object> missingAccess = assumeRoleProfile(mode);
            missingAccess.remove("access-key");
            assertRejectedWithoutStsCall(missingAccess, expected);
        }
    }

    @Test
    public void missingRoleFieldsReportsSameIamRoleErrorForAllSpellings() throws Exception {
        String expected = "CLIConfigCredentialProvider: role-name and account-id are required for iamrole mode in profile '"
                + PROFILE + "'";
        for (String mode : ASSUME_ROLE_SPELLINGS) {
            Map<String, Object> missingAccount = assumeRoleProfile(mode);
            missingAccount.remove("account-id");
            assertRejectedWithoutStsCall(missingAccount, expected);

            Map<String, Object> missingRole = assumeRoleProfile(mode);
            missingRole.remove("role-name");
            assertRejectedWithoutStsCall(missingRole, expected);
        }
    }

    @Test
    public void unknownModesAreUnsupported() throws Exception {
        // {配置里的 mode, 错误信息中归一化后的 mode}；iamroletrn 未发布，不应被当作别名。
        String[][] cases = {
                {"iamroletrn", "iamroletrn"},
                {"IamRoleTrn", "iamroletrn"},
                {"iam-role", "iam-role"},
                {"assumerole", "assumerole"},
        };
        for (String[] c : cases) {
            assertRejectedWithoutStsCall(assumeRoleProfile(c[0]),
                    "CLIConfigCredentialProvider: unsupported mode: " + c[1]);
        }
    }

    private void assertDelegatesToAssumeRole(String mode) throws Exception {
        RecordingProvider provider = new RecordingProvider(PROFILE, writeConfig(assumeRoleProfile(mode)));

        provider.refresh();

        assertEquals("mode '" + mode + "' should build exactly one AssumeRole delegate", 1, provider.created.size());
        StubStsAssumeRoleProvider sts = provider.created.get(0);
        assertEquals(ACCESS_KEY, sts.getAccessKey());
        assertEquals(SECRET_KEY, sts.getSecurityKey());
        assertEquals(SOURCE_SESSION_TOKEN, sts.getSessionToken());
        assertEquals(ROLE_NAME, sts.getRoleName());
        assertEquals(ACCOUNT_ID, sts.getAccountId());
        assertEquals("delegate must be refreshed once while loading the profile", 1, sts.refreshCount);

        assertFalse(provider.isExpired());
        assertSame(sts.stubValue, provider.retrieve());
    }

    private void assertRejectedWithoutStsCall(Map<String, Object> profile, String expectedMessage) throws Exception {
        RecordingProvider provider = new RecordingProvider(PROFILE, writeConfig(profile));
        try {
            provider.refresh();
            fail("expected ApiException for mode '" + profile.get("mode") + "'");
        } catch (ApiException e) {
            assertEquals("mode '" + profile.get("mode") + "'", expectedMessage, e.getMessage());
        }
        assertTrue("STS delegate must not be built for mode '" + profile.get("mode") + "'", provider.created.isEmpty());
    }

    private static Map<String, Object> assumeRoleProfile(String mode) {
        Map<String, Object> profile = new LinkedHashMap<String, Object>();
        profile.put("mode", mode);
        profile.put("access-key", ACCESS_KEY);
        profile.put("secret-key", SECRET_KEY);
        profile.put("session-token", SOURCE_SESSION_TOKEN);
        profile.put("role-name", ROLE_NAME);
        profile.put("account-id", ACCOUNT_ID);
        return profile;
    }

    private String writeConfig(Map<String, Object> profile) throws Exception {
        StringBuilder json = new StringBuilder();
        json.append("{\"current\":\"").append(PROFILE).append("\",\"profiles\":{\"")
                .append(PROFILE).append("\":{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : profile.entrySet()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('"').append(entry.getKey()).append("\":\"").append(entry.getValue()).append('"');
        }
        json.append("}}}");
        File config = tmp.newFile();
        Files.write(config.toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
        return config.getAbsolutePath();
    }

    /** 记录 AssumeRole delegate 的构造参数，并用桩实现替代真实 STS 调用。 */
    private static final class RecordingProvider extends CLIConfigCredentialProvider {
        final List<StubStsAssumeRoleProvider> created = new ArrayList<StubStsAssumeRoleProvider>();

        RecordingProvider(String profileName, String configPath) {
            super(profileName, configPath);
        }

        @Override
        StsAssumeRoleProvider newStsAssumeRoleProvider(String accessKey, String secretKey, String sessionToken,
                                                       String roleName, String accountId) {
            StubStsAssumeRoleProvider sts = new StubStsAssumeRoleProvider(
                    accessKey, secretKey, sessionToken, roleName, accountId);
            created.add(sts);
            return sts;
        }
    }

    /** refresh() 只写入固定的假凭证，不访问 STS。 */
    private static final class StubStsAssumeRoleProvider extends StsAssumeRoleProvider {
        final CredentialValue stubValue =
                new CredentialValue("stub-sts-ak", "stub-sts-sk", "stub-sts-token", "StsCredentialProvider");
        int refreshCount;

        StubStsAssumeRoleProvider(String accessKey, String secretKey, String sessionToken,
                                  String roleName, String accountId) {
            super(accessKey, secretKey, sessionToken, roleName, accountId);
        }

        @Override
        public void refresh() {
            refreshCount++;
            setCredentialValue(stubValue);
            setExpirationTime(System.currentTimeMillis() / 1000 + 3600);
        }
    }
}
