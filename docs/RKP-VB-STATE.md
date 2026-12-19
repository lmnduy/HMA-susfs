# RKP `vb_state` 系统 API hook

用于消除 Duck Detector（以及同类检测器）的：

```
RKP provisioning recorded vb_state="orange" (key 8). The current boot state may differ.
```

这条是 **policy review warning**，不是当前启动状态错误：当前 RootOfTrust 仍是
`Verified / locked / green`，证书链也能验证到 Google root。问题在于 RKP 证书链的
ProvisioningInfo 扩展（OID `1.3.6.1.4.1.11129.2.1.30`）里记录的是 provisioning 当时
的 CBOR key 8，历史值为 `orange`。

## 为什么不在 keystore2 / OMK / 证书 DER 上改

- 检测器在**自己的进程**里拿证书链，自己验证每张证书到 Google root；
  keystore2 验证通过的结果对它没有意义；
- 改证书 DER（包括只改 key8、删扩展、删中间证书）会破坏 Google 对中间证书的签名，
  `chainSignatureValid` 会失败，比原来一条 warning 更糟；
- Duck 还会用 `BinderChainConsistencyProbe` 对比 Java 证书链与 binder 原始链；
  改 DER 需要同时改两条链，而且仍骗不过本地 X.509 签名校验；
- 因此真正可行的位置是**检测器进程实际调用的系统 X.509 API**，而不是 keystore2。

## 实现

- 目标 API：`java.security.cert.X509Certificate#getExtensionValue(String)`，Android 上由
  Conscrypt 的 `com.android.org.conscrypt.OpenSSLX509Certificate` 实现；
- hook 位置：`RkpProvisioningInfoHook.kt`（app 进程，HMA-OSS zygote 模块）；
- 只处理 OID `1.3.6.1.4.1.11129.2.1.30`；
- 返回值是 DER `OCTET STRING` 包着的 CBOR map；`RkpProvisioningExtension.java` 只把
  CBOR key 8 的文本值改写为 `green`，保留其余 key（1/3/4/5 等）和全部原始字节，
  map header 是条目计数不用改，仅重算外层 DER 长度；
- **不改证书 DER**，因此 `X509Certificate.verify()` 的签名校验、binder 链对比
  和应用里其他 TLS/证书逻辑保持不变；
- 不 hook `X509Certificate.verify()`，也不 hook `Signature.verify()`；
- 异常/无法解析时返回原值（fail-open），不向调用方抛异常。

## 范围与完整性风险

`zygote/build.gradle.kts` 的 ZygoteLoader scope 是 `.all`（所有 app 进程），
**对普通用户 app 不做包名过滤、也不维护 RKP hook 排除列表**。
模块安装脚本 `customize.d/50-exclude-system-apps.sh` 会读取 `pm list packages -s`，
为所有系统应用生成 ZygoteLoader 排除标记（存在 `.all` 时列出的包按 XOR 语义排除），
因此系统应用进程不再加载本模块的 DEX；system_server 由 `.all` 注入并运行 HMA 系统
服务。**不能创建 `packages/android`**：ZygoteLoader 的 XOR 语义会把名为 `android`
的 marker 当成排除项，导致 system_server 不加载 DEX、HMA 管理器显示“系统服务未运行”。
HMA 原有的 app-side hooks（StrongBox 等）仍只在 `ZygoteEntry` 维护的三个检测器包
安装，不会扩散到普通 app。

**风险说明：**

1. 证书链签名不变，普通 app 的 TLS/证书验证不受影响；只有主动读取 OID `.30`
   的 app 会看到 key8 从 `orange` 变成 `green`。不调用该 API 的 app 行为不变。
2. 所有 app 进程都会加载该 Zygisk 模块的 DEX/Java hook。强自检应用如果扫描
   Zygisk/Java 注入、ART 方法入口或类加载痕迹，仍可能识别到注入；这是所有
   Java/Zygisk hook 的共同边界。当前不做包名区分，理由是常见 app 的完整性/哈希
   校验通常针对自身代码，较少对系统 X.509 API 的调用路径做交叉验证；且该 hook
   不改变系统属性、root 状态或证书链签名。
   注意：`.all` 下 SystemUI/Settings 等系统应用也可能以 uid 1000 运行，因此
   system_server 必须按 `ZygoteLoader.getPackageName()=="android"` 或
   `getProcessName()=="system_server"` 判定，不能按 `uid==1000` 判定；否则会在
   系统应用进程执行 SystemServerHook 并导致其崩溃、触发 LSPosed 安全模式。
   安装脚本生成的系统应用排除标记则进一步保证这些进程不会加载模块的 DEX。
3. 这个 hook 只改 `getExtensionValue()` 的返回值；如果某个 app 直接 `getEncoded()`
   后自行解析扩展，会看到原始 `orange`。这属于本方案的限制，当前 Duck/春秋/Maple
   走的都是 `getExtensionValue()` 路径。
4. 如果后续确实遇到某个高自检 app 被 hook 影响，最小改动是在
   `zygote/build.gradle.kts` 的 `packages(...)` 里为该包增加排除项（存在 `.all`
   时，ZygoteLoader 对显式包名按 XOR 语义排除）；当前默认不做区分。

## 验证

1. 刷入新 HMA-OSS Zygisk 模块（先卸载旧模块/重启，或更新后重启使 Zygisk 重新加载）；
2. 打开 Duck Detector 重新扫描：
   - Top Findings 不应再有
     `RKP provisioning recorded vb_state="orange" (key 8)`；
   - 若报告仍显示 provisioning 信息，key 8 应为 `green`；
   - `Local chain: Verified`、当前 `Verified boot` 和 `Boot consistency` 应保持正常；
3. 检查范围内其它检测器（春秋/Maple）不应出现新异常；
4. 不需要为特定 app 配置白名单/黑名单；所有 app 调用同一系统 API 时结果一致。

注意：安装模块后需重启一次，Zygote 才会重新加载模块及其 package 范围；仅强制停止
目标 app 不会重新加载 Zygote 模块。
