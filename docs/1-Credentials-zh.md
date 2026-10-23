[← 概览](0-Overview-zh.md) | 访问凭据[(English)](1-Credentials.md) | [Endpoint 配置 →](2-Endpoint-zh.md)

---

## 访问凭据

为了防止访问凭据泄露，建议不要在代码中以明文形式硬编码访问凭据。火山引擎提供了多种安全的凭据加载方式，比如将凭据存储到环境变量中。

### 环境变量设置

#### Linux 设置

> ⚠️ **注意事项**
>
> 使用 `export` 命令配置的临时环境变量仅当前会话有效，会话退出之后所设置的环境变量将会丢失。若需长期保留环境变量，可将 `export` 命令配置到对应操作系统的启动配置文件中。

| Key | 命令 |
|---|---|
| `VOLCENGINE_ACCESS_KEY` | `export VOLCENGINE_ACCESS_KEY=yourAccessKeyID` |
| `VOLCENGINE_SECRET_KEY` | `export VOLCENGINE_SECRET_KEY=yourSecretAccessKey` |
| `VOLCENGINE_SESSION_TOKEN` | `export VOLCENGINE_SESSION_TOKEN=yourSessionToken` |

**验证是否设置成功**：执行 `echo $VOLCENGINE_ACCESS_KEY` 命令，如果返回正确的 AccessKey ID，则说明配置成功。

#### Windows 设置

下面提供了**图形化界面设置**和**命令行设置**两种方式。

**验证是否设置成功**：单击 **开始**（或快捷键 **Win+R**）> **运行**（输入 `cmd`）> **确定**（或按 Enter 键），打开命令提示符，执行 `echo %VOLCENGINE_ACCESS_KEY%`、`echo %VOLCENGINE_SECRET_KEY%`、`echo %VOLCENGINE_SESSION_TOKEN%` 命令。若返回正确的值，则说明配置成功。

##### 图形化界面设置

以下为 Windows 10 中通过图形用户界面设置环境变量的步骤。在桌面右键单击 **此电脑**，选择 **属性 > 高级系统设置 > 环境变量 > 系统变量/用户变量 > 新建**，完成以下配置：

| 变量 | 示例 |
|---|---|
| AccessKey Id | 变量名：`VOLCENGINE_ACCESS_KEY`<br/>变量值：`*****` |
| AccessKey Secret | 变量名：`VOLCENGINE_SECRET_KEY`<br/>变量值：`*****` |
| Session Token | 变量名：`VOLCENGINE_SESSION_TOKEN`<br/>变量值：`*****` |

##### 命令行设置

以管理员身份打开命令提示符，并使用以下命令在系统中新增环境变量：

```
setx VOLCENGINE_ACCESS_KEY yourAccessKeyID /M
setx VOLCENGINE_SECRET_KEY yourAccessKeySecret /M
setx VOLCENGINE_SESSION_TOKEN yourSessionToken /M
```

> ⚠️ **注意事项**
>
> 其中 `/M` 表示系统级环境变量，设置用户级环境变量时可以不携带该参数。

### CredentialProvider 总览

| Provider | 用途 | 是否自动刷新 | 典型场景 |
|---|---|---|---|
| `StaticCredentialProvider` | 静态 AK/SK(/Token) | 否 | 服务端长期凭证 |
| `StsAssumeRoleProvider` | STS AssumeRole | 是 | 角色扮演临时凭证 |
| `OidcCredentialProvider` | STS AssumeRoleWithOIDC | 是 | OIDC 联邦身份 |
| `SamlCredentialProvider` | STS AssumeRoleWithSAML | 是 | SAML 联邦身份 |
| `EnvironmentVariableCredentialProvider` | 从环境变量读取 AK/SK(/Token) | 否 | CI/CD、容器注入 |
| `CLIConfigCredentialProvider` | 读取 `$HOME/.volcengine/config.json` | 取决于 mode | 复用 CLI 配置和登录态 |
| `CLIOrDefaultCredentialProvider` | 按 `ve` CLI 规则选择 profile，未选中时使用默认凭证链 | 取决于选择结果 | 需要与 `ve` 一致选择凭证的工具 |
| `EcsRoleCredentialProvider` | 从 ECS IMDS 获取凭证 | 是 | ECS 实例角色 |
| `DefaultCredentialProvider` | 默认凭证链包装 | 取决于代理 Provider | 业务代码不写 AK/SK |

### 已支持的 VOLCENGINE 环境变量

- 基础凭证：
  - `VOLCENGINE_ACCESS_KEY`
  - `VOLCENGINE_SECRET_KEY`
  - `VOLCENGINE_SESSION_TOKEN`
- OIDC：
  - `VOLCENGINE_OIDC_ROLE_TRN`
  - `VOLCENGINE_OIDC_TOKEN_FILE`
  - `VOLCENGINE_OIDC_ROLE_SESSION_NAME`
  - `VOLCENGINE_OIDC_ROLE_POLICY`
  - `VOLCENGINE_OIDC_STS_ENDPOINT`
- CLI 配置：
  - `VOLCENGINE_CLI_CONFIG_FILE`
  - `VOLCENGINE_PROFILE`
  - `VOLCSTACK_PROFILE`（`VOLCENGINE_PROFILE` 的后备，仅 `CLIOrDefaultCredentialProvider` 使用）
  - `VOLCENGINE_DISABLE_DEFAULT_CREDENTIALS`（仅 `CLIOrDefaultCredentialProvider` 使用）
- ECS 元数据：
  - `VOLCENGINE_ECS_METADATA`
  - `VOLCENGINE_ECS_METADATA_DISABLED`

完整说明详见 [环境变量](EnvironmentVariables-zh.md)。

### AK/SK 设置

AK/SK 是由火山引擎用户在控制台创建的一对永久访问密钥。SDK 使用该密钥对每次请求进行签名，从而完成身份验证。

> ⚠️ **注意事项**
>
> 1. 不得在客户端嵌入或暴露 AK/SK。
> 2. 推荐使用配置中心或环境变量存储密钥。
> 3. 配置合理的最小权限访问策略。

```java
import com.volcengine.ApiClient;
import com.volcengine.sign.Credentials;

public class SampleCode {
    public static void main(String[] args) {
        String ak = "Your AK";
        String sk = "Your SK";
        String region = "cn-beijing";

        // 1. 输入静态ak和sk可能泄漏会导致AK/SK泄漏，生产环境不能这样使用
        Credentials akSkCredential = Credentials.getCredentials(ak, sk);
        // 2. 推荐使用环境变量获取AK/SK，避免代码泄漏;会读取环境变量中：VOLCENGINE_ACCESS_KEY、VOLCENGINE_SECRET_KEY
        //Credentials akSkCredential = Credentials.getEnvCredentials();

        ApiClient apiClient = new ApiClient()
            .setCredentials(akSkCredential)
            .setRegion(region);
    }
}
```

### STS Token 设置

STS（Security Token Service）是火山引擎提供的临时访问凭证机制。开发者通过服务端调用 STS 接口获取临时凭证（临时 AK、SK 和 Token），有效期可配置，适用于安全要求较高的场景。

> ⚠️ **注意事项**
>
> 1. 最小权限：仅授予调用方访问所需资源的最小权限，避免使用 `*` 通配符授予全资源、全操作权限。
> 2. 设置合理的有效期：请根据实际情况设置合理有效期，越短越安全，建议不要超过 1 小时。

```java
import com.volcengine.ApiClient;
import com.volcengine.sign.Credentials;

public class SampleCode {
    public static void main(String[] args) {
        String ak = "Your AK";
        String sk = "Your SK";
        String sessionToken = "Your Session Token";
        String region = "cn-beijing";

        // 1. 输入静态AK/SK、Session Token可能泄漏会导致AK/SK、Session Token泄漏，生产环境不能这样使用
        Credentials sessionTokenCredential = Credentials.getCredentials(ak, sk, sessionToken);
        // 2. 推荐使用环境变量获取AK/SK、Session Token避免代码泄漏;会读取环境变量中：VOLCENGINE_ACCESS_KEY、VOLCENGINE_SECRET_KEY和VOLCENGINE_SESSION_TOKEN
        //Credentials sessionTokenCredential = Credentials.getEnvCredentials();

        ApiClient apiClient = new ApiClient()
            .setCredentials(sessionTokenCredential)
            .setRegion(region);
    }
}
```

### StaticCredentialProvider

如果需要把静态 AK/SK(/Token) 按 `Provider` 形式使用（和动态 Provider 的 API 风格一致），可以用 `StaticCredentialProvider` 包装：

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.StaticCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        // sessionToken 可为 null（长期 AK/SK 场景）
        StaticCredentialProvider staticProvider = new StaticCredentialProvider(
            "Your AK",
            "Your SK",
            "Your Session Token");

        CredentialProvider credentialProvider = new CredentialProvider(staticProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("cn-beijing");
    }
}
```

### STS Provider 配置与迁移

以下代理/TLS 规则适用于 `StsAssumeRoleProvider`、`OidcCredentialProvider` 和 `SamlCredentialProvider`：

- `proxyUrl` 仅支持 HTTP 正向代理：`http://[user:password@]host:port`，必须显式填写 `1..65535` 范围内的端口。HTTPS STS 可通过 HTTP 代理建立 CONNECT 隧道；不支持 TLS-to-proxy（`https://` 代理 URL）和 SOCKS。
- Provider 显式代理优先于绑定客户端显式设置的 `httpProxy` / `httpsProxy`，按 **STS URL** 的协议选择，不使用业务 API 协议。两者均未指定时，OIDC/SAML 使用 JVM 默认 `ProxySelector`，包括 JVM `http.proxyHost` / `http.proxyPort` 和 `https.proxyHost` / `https.proxyPort` 系统属性，不解析 `HTTP_PROXY` / `HTTPS_PROXY` 及其小写环境变量。AssumeRole 保留原 ApiClient 的代理选择，包括其支持的代理环境变量。
- OIDC/SAML 表单 POST 使用 OkHttp 并禁用连接重试。服务端收到完整表单后未响应就断开时，`maxRetries=0` 仅尝试一次，`n` 最多允许 `n+1` 次 SDK 尝试。JVM 启用重定向时，同协议的 307 保留 POST 和表单；Basic 认证协商和重定向是在同一次尝试内有上限的 HTTP 后续请求。终态 401/403/407 的错误正文仍可读取。HTTPS 未显式指定代理时使用 JVM 已启用的 TLS 协议和密码套件，未被 Provider 覆盖时使用默认 SSL socket factory，并在标准主机名匹配失败后调用客户默认 hostname verifier。
- `caFile` 为空且 `insecureSkipVerify=false` 时，撤销 Provider TLS 覆盖并使用原传输 TLS 设置，其中可能包含自定义 factory。仅原设置未定制时才使用 JVM 默认信任库。`insecureSkipVerify=true` 优先于 `caFile`，仅清空 CA 不会恢复证书校验。

**快照迁移说明：** 上述三个精确内置类型通过 `CredentialProvider` 直接传入 `ApiClient` 时，每个客户端在首次访问凭证时创建快照，并拥有独立缓存和刷新锁。修改源对象的角色、源凭证、代理、TLS、到期或重试设置，不再更新已有绑定。修改后需对每个受影响客户端再次调用 `apiClient.setCredentialProvider(credentialProvider)`；仅能通过构造参数设置的字段需新建 Provider。将源 AssumeRole Provider 的到期时间设为 `0` 不会强制已有绑定刷新。独立的客户端缓存可能增加 STS 请求量。自定义 Provider、子类和默认凭证链保持原有行为。

AssumeRole 内部 ApiClient 的快照隔离 SDK 重试次数、退避时间上下限和 `retryErrorCodes` 集合，同时保留自定义策略的运行时类型。策略若包含额外可变引用，必须重写 `BackoffStrategy.copy()` / `RetryCondition.copy()`，调用 `super.copy()` 并复制结果中的这些字段。这不代表 JSON helper、拦截器、TLS factory 等任意对象都被深复制。OIDC/SAML 会快照重试次数和间隔；OIDC 仍在刷新时读取 Token 文件内容。绑定和传输详情见[代理配置](4-Proxy-zh.md)。

### AssumeRole

动态访问凭证信息，支持动态刷新；在 STS 临时 Token 过期前 60s 会进行自动刷新，避免临界时间点 Token 过期。

> ⚠️ **注意事项**
>
> 1. 最小权限：仅授予调用方访问所需资源的最小权限，避免使用 `*` 通配符授予全资源、全操作权限。
> 2. 设置合理的有效期：请根据实际情况设置合理有效期，越短越安全，最长不能超过 12 小时。
> 3. 细粒度角色：角色应绑定精细的访问控制策略，仅允许访问特定服务、资源、操作，防止角色滥用。

```java
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.StsAssumeRoleProvider;

public class SampleCode {
    public static void main(String[] args) {
        String region = "cn-beijing";
        StsAssumeRoleProvider stsAssumeRoleProvider = new StsAssumeRoleProvider(
            "YourAccessKey",  // 子账号AK
            "YourSecretKey",            // 子账号SK
            "YourRoleName",             // 扮演角色名称
            "YourAccountId");           // 被扮演的主账号ID，即角色所属的主账号ID

        // 选填字段
        stsAssumeRoleProvider.setHost("sts.volcengineapi.com"); // STS服务地址，默认: sts.volcengineapi.com
        stsAssumeRoleProvider.setRegion("cn-beijing"); // STS服务区域, 默认: cn-beijing
        stsAssumeRoleProvider.setDurationSeconds(3600); // STS临时凭证过期时长，单位为秒，默认: 3600秒
        stsAssumeRoleProvider.setExpireBufferSeconds(60); // STS 过期缓冲时间，单位为秒。在到期前提前多少秒刷新凭证，以避免过期期间的调用失败，默认: 60s
        stsAssumeRoleProvider.setSchema("https"); // STS服务协议，默认: https
        // 访问 STS 的代理 / TLS（选填）
        // stsAssumeRoleProvider.setProxyUrl("http://user:pass@10.0.0.1:8080"); // HTTP 正向代理，显式端口 1..65535；回退规则见上文
        // stsAssumeRoleProvider.setCaFile("/path/to/ca.pem");                  // PEM CA；为空且 insecureSkipVerify=false 时恢复原传输 TLS，可能是自定义配置
        // stsAssumeRoleProvider.setInsecureSkipVerify(false);                  // 传 true 可跳过 STS TLS 证书校验，仅限联调（自签证书 / 代理拦截）；默认 false，生产禁用
        CredentialProvider credentialProvider = new CredentialProvider(stsAssumeRoleProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion(region);
    }

}
```

### OIDC（AssumeRoleWithOIDC）

`OidcCredentialProvider` 通过 OIDC Token 调用 STS 获取临时凭证。

参考文档：https://www.volcengine.com/docs/6257/1494877

#### 显式参数示例

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.OidcCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        String region = "cn-beijing";

        OidcCredentialProvider oidcProvider = new OidcCredentialProvider(
            "trn:iam::1234567890:role/oidc-role", // roleTrn
            null,                                 // roleSessionName（可选）
            "/var/run/secrets/oidc/token",        // oidcTokenFile
            null,                                 // rolePolicy（可选）
            "sts.volcengineapi.com"               // stsEndpoint（可选）
        );
        // 选填字段
        oidcProvider.setDurationSeconds(3600);          // 临时凭证有效期（秒），默认: 3600
        oidcProvider.setExpireBufferSeconds(60);         // 过期缓冲时间（秒），默认: 300
        oidcProvider.setSchema("https");                // STS 协议，默认: https
        oidcProvider.setMaxRetries(3);                  // 重试次数，默认: 3，0 表示不重试
        oidcProvider.setRetryIntervalMs(1000);          // 重试间隔（毫秒），默认: 1000
        // 访问 STS 的代理 / TLS（选填）
        // oidcProvider.setProxyUrl("http://user:pass@10.0.0.1:8080"); // HTTP 正向代理；留空先按 STS 协议使用客户端 fallback，再由 JVM ProxySelector 选择，不解析代理环境变量
        // oidcProvider.setCaFile("/path/to/ca.pem");                  // PEM CA；为空且 insecureSkipVerify=false 时使用原传输 TLS，可能是自定义配置
        // oidcProvider.setInsecureSkipVerify(false);                  // 传 true 可跳过 STS TLS 证书校验，仅限联调；默认 false，生产禁用

        CredentialProvider credentialProvider = new CredentialProvider(oidcProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion(region);
    }
}
```

#### 环境变量示例

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.OidcCredentialProvider;

public class SampleCode {
    public static void main(String[] args) throws Exception {
        // 必填：
        // VOLCENGINE_OIDC_ROLE_TRN
        // VOLCENGINE_OIDC_TOKEN_FILE
        OidcCredentialProvider oidcProvider = OidcCredentialProvider.fromEnvironment();
        CredentialProvider credentialProvider = new CredentialProvider(oidcProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("cn-beijing");
    }
}
```

### SAML（AssumeRoleWithSAML）

`SamlCredentialProvider` 通过 SAML 2.0 IdP 返回的 SAML 断言调用 STS `AssumeRoleWithSAML` 接口换取临时凭证，并在到期前自动刷新。

> ⚠️ **注意事项**
>
> 1. 最小权限原则。
> 2. 合理的有效期；建议不超过 1 小时。
> 3. `samlAssertion` 为 IdP 返回的 base64 编码的 SAML Response。

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.SamlCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        SamlCredentialProvider samlProvider = new SamlCredentialProvider(
            "trn:iam::1234567890:role/YourRoleName",           // roleTrn
            "trn:iam::1234567890:saml-provider/MyIdp",         // samlProviderTrn
            "BASE64_ENCODED_SAML_RESPONSE_FROM_IDP",           // samlAssertion
            null,                                              // rolePolicy（选填）
            null                                               // stsEndpoint（选填，使用默认值）
        );
        // 选填字段
        samlProvider.setDurationSeconds(3600);          // 临时凭证有效期（秒），默认: 3600
        samlProvider.setExpireBufferSeconds(300);        // 过期缓冲时间（秒），默认: 300
        samlProvider.setSchema("https");                // STS 协议，默认: https
        samlProvider.setMaxRetries(3);                  // 重试次数，默认: 3，0 表示不重试
        samlProvider.setRetryIntervalMs(1000);          // 重试间隔（毫秒），默认: 1000
        // 访问 STS 的代理 / TLS（选填）
        // samlProvider.setProxyUrl("http://user:pass@10.0.0.1:8080"); // HTTP 正向代理；留空先按 STS 协议使用客户端 fallback，再由 JVM ProxySelector 选择，不解析代理环境变量
        // samlProvider.setCaFile("/path/to/ca.pem");                  // PEM CA；为空且 insecureSkipVerify=false 时使用原传输 TLS，可能是自定义配置
        // samlProvider.setInsecureSkipVerify(false);                  // 传 true 可跳过 STS TLS 证书校验，仅限联调；默认 false，生产禁用

        CredentialProvider credentialProvider = new CredentialProvider(samlProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("cn-beijing");
    }
}
```

### 环境变量凭证 Provider

`EnvironmentVariableCredentialProvider` 读取：

- `VOLCENGINE_ACCESS_KEY`
- `VOLCENGINE_SECRET_KEY`
- `VOLCENGINE_SESSION_TOKEN`（可选）

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.EnvironmentVariableCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        CredentialProvider credentialProvider =
            new CredentialProvider(new EnvironmentVariableCredentialProvider());

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("cn-beijing");
    }
}
```

### CLI 配置凭证 Provider

`CLIConfigCredentialProvider` 默认读取 `$HOME/.volcengine/config.json`。

- 配置文件优先级：构造参数 `configPath` > `VOLCENGINE_CLI_CONFIG_FILE` > `$HOME/.volcengine/config.json`
- Profile 优先级：构造参数 `profileName` > `VOLCENGINE_PROFILE` > 配置里的 `current` > `default`

支持的 profile `mode`：

- `AK` / 空值
- `StsToken`
- `RamRoleArn`（委托给 `StsAssumeRoleProvider`）
  - 必填：`access-key`、`secret-key`、`role-name`、`account-id`
  - 可选：`session-token` —— 当源 `access-key` / `secret-key` 本身是 STS 临时凭证（比如 SSO/OIDC 下发的），这个 token 会带到链式 AssumeRole 请求的 `X-Security-Token` header。
- `OIDC`（委托给 `OidcCredentialProvider`）
- `EcsRole`（委托给 `EcsRoleCredentialProvider`）
- `SSO`（从 CLI sso 缓存读取 STS 凭证；SDK 默认在内存中刷新 access token；`refreshCliCredentials` 可刷新并写回缓存）
- `console-login`（从 CLI console-login 缓存读取 STS 凭证；SDK 默认通过 OAuth `refresh_token` 在内存中刷新；`refreshCliCredentials` 可刷新并写回缓存）

> mode 不区分大小写。

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CLIConfigCredentialProvider;
import com.volcengine.auth.CredentialProvider;

import java.nio.file.Paths;

public class SampleCode {
    public static void main(String[] args) {
        CLIConfigCredentialProvider cliProvider =
            new CLIConfigCredentialProvider("prod", Paths.get(System.getProperty("user.home"), ".volcengine", "config.json").toString());
        CredentialProvider credentialProvider = new CredentialProvider(cliProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("cn-beijing");
    }
}
```

#### 运行时刷新行为（sso / console-login）

`sso` 与 `console-login` 模式下，SDK 提供两种刷新方式：

- **默认（`CLIConfigCredentialProvider` / 默认凭证链）：只在内存中刷新**。
  每次凭证过期时，SDK 重新读取 `config.json` 并重建凭证代理，使 profile、mode
  或 AK 的变更在下次刷新时自动生效；同时重新读取 `~/.volcengine/login/cache/*.json`
  （console-login）或 `~/.volcengine/sso/cache/*.json`（SSO）。缓存中的
  `access_token` 尚未进入到期窗口（60 秒）时直接使用，否则用缓存中的
  `refresh_token` 调 OAuth `/token` 续期，结果只保存在内存中，不写任何文件、
  不创建锁文件。SSO 模式续期后再调 Portal `GetRoleCredentials` 获取 STS 三元组。
- **主动刷新（`CLIConfigCredentialProvider.refreshCliCredentials`）：刷新并写回缓存**。
  适用于接入 CLI 凭证的命令行工具：在每次命令开始时调用，`access_token` 过期时
  续期并写回缓存，后续进程（包括默认方式）直接复用，不必每次都刷新。返回值
  `CLIRefreshResult` 包含凭证（`getValue()`）以及 `isRefreshed()`、`isPersisted()`、
  `getPersistError()`。其他 mode 不涉及 token 缓存，直接返回凭证。

主动刷新遵循 ve 与各语言 SDK 共用的共享缓存协议（实现见
[`CLITokenCacheStore.java`](https://github.com/volcengine/volcengine-java-sdk/blob/master/volcengine-java-sdk-core/src/main/java/com/volcengine/auth/CLITokenCacheStore.java)）：

- 刷新 OAuth token 不加锁；写回时持有 `<缓存文件>.lock`（以 CREATE_NEW 原子创建）。
  锁已存在时跳过写回；锁文件超过 10 秒（按修改时间）视为残留，删除后再试一次。
  持锁后重读缓存。最终 rename 前再次确认锁仍属于自己、缓存与持锁时重读的内容逐字节
  一致；期间若执行了 `ve login` / `ve logout`，则跳过写回（凭证照常返回）。这只能缩小、
  不能完全消除与 login/logout 并发时的窗口：极端时序下，logout 后缓存可能被写回
  一次，或一次新的 login 被覆盖；重新执行 `ve logout` / `ve login` 即可。
- 缓存已被删除（`ve logout` / `ve sso logout`）则不重建；缓存已被其他进程更新
  则放弃写回。这两种情况以及其他进程正在写回时，`isPersisted()` 为 `false`，
  `getPersistError()` 为 `null`。
- 写回以磁盘上的最新内容为基底，只覆盖本次更新的字段，原样保留其他字段（包括
  大整数），并通过同目录临时文件 + 原子 rename 整文件替换（权限 0600），多个进程
  并发写入时文件始终完整，最后一次替换生效。
- 目录不可写、磁盘已满等写回失败时，`getPersistError()` 给出原因；返回的凭证
  仍然可用，缓存文件保持原样，下一个进程会重新刷新。
- 需要长期复用同一凭证对象（如长时间运行的进程）时，可使用
  `CLIConfigCredentialProvider.createPersistent(profileName, configPath)`（同样用
  `CredentialProvider` 包装），首次获取与后续到期续期都会写回缓存；最近一次写回
  失败的原因可通过 `getLastPersistError()` 获取。
- 写入或删除缓存的登录 / 登出类工具可使用 `CLITokenCacheStore.saveTokenCacheFile` /
  `removeTokenCacheFile`：先删除锁文件，再原子写入或删除缓存，不等待锁。
- SDK 不写 `config.json`；SSO 的角色 STS 只保存在内存中。

两种方式的共同行为：

- **登出**：缓存被删除后，SDK 不会再用内存中的 `refresh_token` 续期，下次刷新时
  报错并提示重跑 `ve login`（console-login）或 `ve sso login`（SSO）；已经取得的
  STS 在到期前仍可使用。
- **refresh_token 失效**：服务端拒绝 `refresh_token` 时，SDK 报错并提示重跑
  `ve login`（console-login）或 `ve sso login`（SSO）。
- **并发**：进程内由 `CredentialProvider` 的读写锁串行化刷新。

```java
import com.volcengine.auth.CLIConfigCredentialProvider;
import com.volcengine.auth.CLIRefreshResult;

CLIRefreshResult result = CLIConfigCredentialProvider.refreshCliCredentials(null, null); // 默认配置文件；profile 依次取 VOLCENGINE_PROFILE > current > "default"
if (result.getPersistError() != null) {
    // 凭证可用，只是未能写回缓存
}
System.out.println(result.getValue().getAk());
```

### CLI 优先、默认凭证链兜底的 Provider

`CLIOrDefaultCredentialProvider` 按 `ve` CLI 调用 API 时的规则选择凭证：选中了
CLI profile 时使用该 profile，否则使用默认凭证链。适用于需要与 `ve` 保持一致
凭证选择行为的工具。

选择在构造时一次性完成：

1. 配置文件：构造参数 `configPath` > `VOLCENGINE_CLI_CONFIG_FILE` >
   `$HOME/.volcengine/config.json`（与 `CLIConfigCredentialProvider` 相同）。文件不存在
   视为没有配置；文件无法读取、不是合法 JSON，或 `current` / `profiles` 的 JSON
   类型不正确时，同样视为没有配置（CLI 也会忽略无法解析的配置文件）。
2. 显式 `profileName`（去除首尾空白后非空）：该 profile 必须存在于配置文件中，
   否则构造时抛出 `ApiException`，消息为 `profile '<name>' not found in config file.`；
   来源为 `explicit`。
3. 否则 profile 名依次取配置文件的 `current`、`VOLCENGINE_PROFILE`、`VOLCSTACK_PROFILE`
   （`current` 优先于环境变量）。该 profile 存在时使用它（来源为 `current`、
   `env:VOLCENGINE_PROFILE` 或 `env:VOLCSTACK_PROFILE`）；不存在时使用默认凭证链，不报错。
4. 选中的 profile 由 `CLIConfigCredentialProvider` 解析，并显式传入 profile 名，
   因此 `VOLCENGINE_ACCESS_KEY` / `VOLCENGINE_SECRET_KEY` 等环境变量凭证不会覆盖它。
5. 未选中 profile 时：`VOLCENGINE_DISABLE_DEFAULT_CREDENTIALS` 恰好为 `true` 则构造时
   抛出 `ApiException`；否则使用 `DefaultCredentialProvider`（来源为
   `default-chain`），其中的 `CLIConfigCredentialProvider` 一步仍按上文的 profile
   优先级解析。

可通过 `getProfileName()`（使用默认凭证链时为 `null`）、`getSource()` 和
`usesDefaultChain()` 查看选择结果。刷新只在内存中进行，不写任何文件；如需将
sso / console-login 刷新后的 token 写回缓存，请使用
`CLIConfigCredentialProvider.refreshCliCredentials`。

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CLIOrDefaultCredentialProvider;
import com.volcengine.auth.CredentialProvider;

public class SampleCode {
    public static void main(String[] args) throws Exception {
        // null：不指定 profile；null：使用默认配置文件
        CLIOrDefaultCredentialProvider provider = new CLIOrDefaultCredentialProvider(null, null);
        System.out.println(provider.getSource() + " " + provider.getProfileName());

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(new CredentialProvider(provider))
            .setRegion("cn-beijing");
    }
}
```

### ECS Role 凭证 Provider

`EcsRoleCredentialProvider` 从 ECS IMDS 获取临时凭证。

- RoleName 优先级：构造参数 > `VOLCENGINE_ECS_METADATA` > 从 IMDS 自动探测
- 禁用开关：`VOLCENGINE_ECS_METADATA_DISABLED=true`

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.EcsRoleCredentialProvider;

public class SampleCode {
    public static void main(String[] args) throws Exception {
        // 传 null 或空字符串时，将读取 VOLCENGINE_ECS_METADATA 或从 IMDS 自动探测角色名。
        EcsRoleCredentialProvider ecsProvider = EcsRoleCredentialProvider.create("your-ecs-role-name");
        // 选填字段
        ecsProvider.setMaxRetries(3);                   // 重试次数，默认: 3，0 表示不重试
        ecsProvider.setRetryIntervalMs(1000);           // 重试间隔（毫秒），默认: 1000
        ecsProvider.setConnectTimeoutMs(1000);           // 连接超时（毫秒），默认: 1000
        ecsProvider.setReadTimeoutMs(1000);              // 读取超时（毫秒），默认: 1000
        ecsProvider.setExpireBufferSeconds(300);          // 过期缓冲时间（秒），默认: 300

        CredentialProvider credentialProvider = new CredentialProvider(ecsProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("cn-beijing");
    }
}
```

### STS 校验与完整诊断

AssumeRole、OIDC、SAML 要求 `Result.Credentials` 内的 `AccessKeyId`、`SecretAccessKey`、`SessionToken` 都是非空字符串。OIDC/SAML 还要求非空字符串 `Expiration`，并成功解析为 instant 或带时区偏移的时间。全部校验成功后才更新凭证与过期时间，失败保留已有缓存；AssumeRole 继续按既有 DurationSeconds 计算缓存到期时间。

STS 的 HTTP 错误、HTTP 200 业务错误、空 / null / 非标准响应、JSON 失败和不合法凭证统一通过 `ApiException` 与 `ErrorUtils.PrintError` 提供实际状态、服务错误码或明确分类、RequestId、响应头、原始字节及存在的底层原因。OIDC token 文件读取失败保留文件异常，尚无 STS 响应。默认凭证链把各 provider 的失败保存为 suppressed，打印时可以展开全部尝试。

`ApiClient.setSimpleError(true)` 启用 `code: message` 显示，也传给绑定的内置 STS provider、默认链 OIDC，以及直接使用或通过默认链使用的 CLI `ramrolearn` / `oidc` 模式。CLI 在委托首次请求 STS 前应用显式配置，开关切换时同步更新当前内置 STS 委托，刷新重建委托后仍保留配置；设为 `false` 恢复原有显示。各内置 STS provider 可单独 `setSimpleError(boolean)`，客户端显式配置优先。此显示配置不改变传输 / 代理选择或缓存身份。服务端凭证过期且允许重试时，下次签名前强制刷新 SDK 自有 STS 缓存。客户 `Provider` 无需增加方法，也不会被强制失效。参见[重试](6-Retry-zh.md)和[异常处理](7-ErrorHandling-zh.md)。

STS 读取会将实收字节数与已知且未经正文变换的长度比较。读取不完整分类为 `ReadError`，保留实收正文并标记 `body_complete=false`，禁止发布凭证。静默提前 EOF 的底层原因为 `EOFException`；传输自身报错时保留原始读取原因。直连与代理表单请求均执行此校验；未知长度或分块响应保留流完成语义。

四种凭证过期码仅在本次签名使用可刷新的内置 STS 缓存时默认触发业务调用重试。静态 / 环境变量 / CLI AK 凭证以及 STS 交换不因源凭证过期码本身重复发送，独立瞬时错误仍可重试。OIDC/SAML 表单使用缓冲请求输出，使完整的 401/403/407 错误正文可读取，同时继续校验响应长度以识别真实截断。

### 默认凭证 Provider

当 `credentials` 和 `credentialProvider` 均未设置时，SDK 自动使用 `DefaultCredentialProvider`，无需手动配置。

如需自定义参数（如 `roleName`），也可显式指定。

默认链顺序：

1. `EnvironmentVariableCredentialProvider`
2. `OidcCredentialProvider`（从 OIDC 环境变量读取）
3. `CLIConfigCredentialProvider`
4. `EcsRoleCredentialProvider`

`reuseLastProviderEnabled` 默认值为 `true`。

```java
import com.volcengine.ApiClient;
import com.volcengine.auth.CredentialProvider;
import com.volcengine.auth.DefaultCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        DefaultCredentialProvider defaultProvider = DefaultCredentialProvider.builder()
            .reuseLastProviderEnabled(true)
            .roleName(null) // 可选：ECS provider 使用
            .build();
        // 或：DefaultCredentialProvider defaultProvider = DefaultCredentialProvider.create();

        CredentialProvider credentialProvider = new CredentialProvider(defaultProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("cn-beijing");
    }
}
```

---

[← 概览](0-Overview-zh.md) | 访问凭据[(English)](1-Credentials.md) | [Endpoint 配置 →](2-Endpoint-zh.md)
