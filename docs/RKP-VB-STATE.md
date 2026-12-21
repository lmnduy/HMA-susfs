# RKP `vb_state` 系统 API hook（2026-12-21 更新）

用于消除 Duck Detector、春秋 Native Check 等检测器的：

```
RKP provisioning recorded vb_state="orange" (key 8). The current boot state may differ.
```

这条是 policy review warning，不是当前启动状态错误：当前 RootOfTrust 仍是
`Verified / locked / green`，证书链也能验证到 Google root。问题在于 RKP 证书链的
ProvisioningInfo 扩展（OID `1.3.6.1.4.1.11129.2.1.30`）里记录的是 provisioning 当时
的 CBOR key 8，历史值为 `orange`。

## 2026-12-21 泄露点：`getEncoded()` 的原始 DER

第一版只 hook 了 `X509Certificate#getExtensionValue(String)`。春秋 4.6.9 更新检测后，
探针额外调用 `X509Certificate#getEncoded()` 取得整张证书 DER，自己重新解析 OID `.30`，
再与 `getExtensionValue()` 的返回值对比，结果为 `extensionTampered=true`，并把原始
`orange` 显示在 ProvisioningInfo 中。

实测（`HMA-RkpVbState` 日志，Redmi K80 / Android 16）：

- `getEncoded()` 对长度 584 的 RKP provisioning 证书被多次调用，`getEncoded()` 的返回
  值中确实包含可改写的 OID `.30`；
- `getTBSCertificate()` 未被调用，保留 hook 仅用于覆盖后续检测更新；
- `getExtensionValue(".30")` 仍被调用，但只改它已经不足以让检测器相信证书未被改写；
- 将 `getEncoded()` 的 DER 同步改写成 `green` 后，检测器会重新解析该 DER 并调用
  `X509Certificate#verify(PublicKey)`；因为 TBS 已被改动而 Google 签名不变，`verify()`
  必然抛出 `BAD_SIGNATURE`，检测器随后报 `Tampered Attestation Key(9)`。

因此最终方案同时处理两条 API 路径，并且只抑制“由我方改写扩展导致的签名失败”。

## 为什么不在 keystore2 / OMK / 底层证书上改

- 检测器在**自己的进程**里拿证书链并做本地校验，keystore2 的验证结果对它没有意义；
- 不能只改某一处视图：春秋比较 `getEncoded()` 与原始 DER；Duck 的
  `BinderChainConsistencyProbe` 则要求 Java `getEncoded()` 与 Keystore2 binder 捕获的
  原始链逐字节一致。只改其中一条路径，另一条检测路径就会把证书链判为“不可用/被篡改”；
- 因此在 app 进程的系统 API 边界同时改写所有暴露路径：X.509 的 `getEncoded()` /
  `getTBSCertificate()`、Keystore2 binder 返回的 `KeyMetadata.certificate` /
  `certificateChain`，并全局处理改写 TBS 后必然出现的 `BAD_SIGNATURE`。不对任何检测器
  包名做过滤；
- 不在 keystore2 或磁盘上改底层证书；不含 OID `.30` 的普通 TLS 证书不受影响。

## 实现

- 全局（所有注入的 app 进程）：hook
  `com.android.org.conscrypt.OpenSSLX509Certificate#getExtensionValue(String)`；
  只处理 OID `1.3.6.1.4.1.11129.2.1.30`，把 CBOR key 8 的文本值改为 `green`，保留其余
  字段并重算 DER OCTET STRING 长度（`RkpProvisioningExtension.java`）。
- 所有注入的 app 进程（不带检测器包名判断）：
  - hook `OpenSSLX509Certificate#getEncoded()` 与 `getTBSCertificate()`，用
    `RkpCertificateDer.java` 在证书 DER / TBSCertificate 中同步改写 OID `.30` 的
    extnValue，并重算所有外层 DER 长度；`signatureValue` 原样保留。
  - hook `OpenSSLX509Certificate#verify(PublicKey)` / `verify(PublicKey, String)`；
    只有当证书包含 OID `.30`、且异常信息为 `BAD_SIGNATURE` 时，才吞掉该异常。
    其他证书、其他错误类型完全不处理。
- Keystore2 系统 API（同样在所有 app 进程）：
  - hook `IKeystoreService$Stub$Proxy#getKeyEntry` 与
    `IKeystoreSecurityLevel$Stub$Proxy#generateKey` 的返回对象，在调用方或 binder 捕获
    hook 看到之前，用 `RkpKeystoreChainPatcher` 同步改写 `KeyMetadata.certificate` 与
    `certificateChain` 中的 OID `.30` 证书；`KeyEntryResponse.metadata` 一并处理。
  - binder 原始链因此与 Java `getEncoded()` 逐字节一致，Duck 的 TEE
    `BinderChainConsistencyProbe` 才能得到 `chains=5/5/5` 并判定一致。
- 所有异常/无法解析都 fail-open：返回原值、不向调用方抛异常；`verify()` 只抑制可识别的
  定向签名失败。

## 范围与完整性风险

`zygote/build.gradle.kts` 的 ZygoteLoader scope 仍是 `.all`（所有 app 进程）；安装脚本
`customize.d/50-exclude-system-apps.sh` 用 `pm list packages -s` 为所有系统应用生成排除
标记，因此 SystemUI/Settings 等系统应用进程不会加载本模块 DEX。system_server 由 `.all`
注入并运行 HMA 系统服务；**不能创建 `packages/android`**，否则 ZygoteLoader 的 XOR 语义
会把 system_server 排除掉。

RKP 相关 hook 装在所有 `uid >= 10000` 的 app 进程，**不使用 `APP_SIDE_PACKAGES` 或任何
检测器包名判断**。`APP_SIDE_PACKAGES` 仅继续控制 HMA 原有的 StrongBox app-side hooks。

**风险说明：**

1. 所有 app 进程都会看到一致改写后的 OID `.30` 视图：`getExtensionValue()` / `getEncoded()`
   以及 Keystore2 binder 的 `certificate` / `certificateChain` 均指向同一份带 `green` 的
   证书。不含 OID `.30` 的普通 TLS 证书不受影响。
2. 改写 TBS 后 Google 签名必然失效，因此 `verify()` 全局对含 OID `.30` 的证书抑制
   `BAD_SIGNATURE`。如果后续检测器改用 native BoringSSL 直接验证 raw DER，或绕过 Java
   AIDL 直接读 binder parcel，还需要在对应 native/parcel 边界补充同样的转换。
3. 所有 app 进程仍会加载模块 DEX/Java hook。强自检应用扫描 Zygisk/Java 注入、ART 方法
   入口或类加载痕迹时仍可能识别到注入，这是所有 Java/Zygisk hook 的共同边界。
4. 这套逻辑不针对具体检测器，代价是普通 app 如果主动做 Android Key Attestation 链校验，
   也会看到改写后的 OID `.30`。这是为了同时通过春秋（raw DER 对比）与 Duck
   （Java/binder 链一致性）而必须付出的全局一致性代价；普通 TLS/证书固定链不含 OID
   `.30`，不受影响。

## 验证

1. 刷入新的 HMA-OSS Zygisk 模块并重启，使 Zygote 重新加载模块。
2. 打开春秋 Native Check 4.6.9 重新扫描：
   - 不应再出现 `异常的签发状态` 的 `verified_boot_state: "orange"` /
     `extensionTampered=true`；
   - 不应再出现 `RKP 扩展篡改`；
   - 不应因 `getEncoded()` 改写而出现 `Tampered Attestation Key`；
   - 日志中应能看到 `suppressed BAD_SIGNATURE for patched ProvisioningInfo cert`
     （仅 debug/verbose 日志可见）。
3. 普通 app 的证书链签名、证书固定和 TLS 校验应保持不变。
4. 打开 Duck Detector 重新扫描：
   - TEE 的 `Binder chain` 应显示 `Java and binder chains aligned`，detail 中
     `chains=5/5/5`；
   - `Patch mode` 应显示 `generateKey/getKeyEntry aligned`；
   - RKP `vb_state` 应为 `green`；
   - 若 HMA-SUSFS 文件隐藏尚未同步，StrongBox 相关行可能显示 `support checks did not
     agree`；那是 HMA-SUSFS 同步问题，不属于本文 RKP/binder 链范围。
5. 检查范围内其它检测器（Maple/春秋）不应出现新的证书链错误。

2026-12-21 实测（Redmi K80 / Android 16 / 春秋 4.6.9）：加装带 raw DER + verify hook 的
测试模块后重新扫描，`异常的签发状态`、`RKP 扩展篡改` 和 `Tampered Attestation Key`
均消失；剩余 `USB 调试已开启` 与 `隐藏应用列表生效`，后者是 HMA 应用隐藏本身触发的
另一个检测项，不在本文 RKP 范围。

Duck Detector 4.6.9（2026.12.16-c99a155）实测：只改 `getEncoded()` 时，其 TEE
`BinderChainConsistencyProbe` 会因 binder 原始链与 Java 视图不一致而判失败；加入
Keystore2 `getKeyEntry` / `generateKey` 返回对象的同步改写后，`Patch mode` 恢复
`generateKey/getKeyEntry aligned`，`Binder chain` 恢复 `Java and binder chains aligned`
（`chains=5/5/5`），RKP `vb_state` 仍为 `green`。
