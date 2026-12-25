# 更新日志

本仓库包含 SUSFS per-target 隐藏的内核补丁、`ksu_susfs` CLI 构建，以及 HMA-OSS 设备侧同步脚本。
条目按日期倒序，按「修复 / 新增 / 文档 / 构建」分类。

## 2026-12-24

### 新增

- **全局 `/proc` 进程过滤（内核 mode 6）+ 非 stock 模块路径隐藏。**
  - HMA manager 的 `SusfsSyncer` 新增 `proc_visible.txt`（`<flags>\t<uid>\t<pkg>`）：
    - flags 3：系统 / preinstalled app（`FLAG_SYSTEM`、`FLAG_UPDATED_SYSTEM_APP`、
      system / product / vendor / odm / cust / apex 来源、`packagesShouldNotHide`），
      普通应用可见且自身保持完整视图；
    - flags 1：全局白名单模板 W + `alwaysVisible()`，普通应用可见，但自身仍按过滤规则；
    - **不写死 root 工具列表**：root app 的完整视图只由 root 管理器授权决定
      （KernelSU 的 manager UID / `allow_su` allowlist，由内核
      `__ksu_is_allow_uid_for_current()` 判定）；HMA 不为 HMA / Scene / KSU 管理器等
      生成任何 full-view flag。
  - `ConfigManager` 新增 `whitelistPackages`，取所有 `isWhitelist=true` 模板的并集。
  - `device/susfs_sync.sh`：
    - 将 `proc_visible.txt` 转成内核 policy `6|uid|flags`；只接受 flags 1 / 3，
      legacy flags 2 与硬编码 root 工具列表一律忽略；模块路径豁免也只使用 flags 3
      + KSU allowlist 解析结果；KSU manager UID 通过 `ksud debug package` 动态解析，
      不写死管理器包名；
    - 枚举 stock `.ko`（含 kernel-version 子目录、flatten、product/odm/cust）与无 `(O)`
      的 in-tree 模块作为基线；其余 out-of-tree 已加载模块，用 policy mode 1 将
      `/sys/module/<name>` 从普通 app UID 隐藏，系统 / root / KSU allowlist 保持可见。
  - 内核侧由 ABK `patch_abk_proc_visible.py` 接入 `proc_pid_readdir` / `proc_pid_lookup` /
    `proc_pid_permission`；根 daemon 以 `/data` 的 s_dev 识别并隐藏。
  - `/proc/kallsyms`、`/proc/modules`、`/proc/devices`、`/proc/misc`、`/proc/config.gz`
    仍由既有 SELinux 对 app 拒绝，本次不改整文件权限。
- 构建：HMA run `51538211395`（commit `fd744ca`）成功；产物
  `HMA-OSS-ZYGISK--fd744ca-release.zip` 和 `HMA-OSS--fd744ca-release.apk`。
  随后 run `51540278232`（commit `b1d73c4`）补充了“`proc_visible.txt` 不存在时不隐藏
  模块路径”的保护，产物为 `HMA-OSS-ZYGISK--b1d73c4-release.zip` 和
  `HMA-OSS--b1d73c4-release.apk`。最终 run `51734845890`（commit `8b0cdb7`）移除
  root 工具硬编码并动态解析 KSU manager，产物为
  `HMA-OSS-ZYGISK--8b0cdb7-release.zip`（SHA-256
  `de3a9a39d271b88fb5786a01f4dbd21b5e7c07f72a4dcd8f83c1afad00812e6b`）和
  `HMA-OSS--8b0cdb7-release.apk`（SHA-256
  `f84ae8fef244e8ba5ea7180b8c0e422bfc5b7ade5f802202048f885786b8a5e9`）。

## 2026-12-21

### 修复

- **StrongBox：隐藏只伪装 VINTF 片段后仍被 Chunqiu 4.6.9 判为「StrongBox 特性被遮蔽」。**
  - `openat` 跟踪确认检测器的 `detectLineageInitService` 探针会直接打开并成功读取
    `/odm/etc/init/android.hardware.security.keymint3-service.strongbox.nxp.rc`；另外
    `detectLineagePermissions` 会读 `/odm/etc/permissions/android.hardware.hardware_keystore.jc-strongbox-keymint3.nxp.xml`，
    `detectLineageVintf` 读两个 VINTF 片段。声明仍在磁盘上，特性表却已被删，检测器据此判定
    「特性被遮蔽」。
  - `SusfsSyncer.STRONGBOX_DECLARATION_PATHS` 扩展为五个文件：两个 VINTF 片段、permissions XML、
    init 服务 rc、StrongBox HAL 可执行文件。`hideStrongBox` 打开时一并写入 `extra_paths`，
    由 SUSFS 对目标 UID（含隔离 worker）隐藏。
  - `device/susfs_sync.sh` 的豁免判断从只匹配 `*.strongbox.nxp.xml` 改为匹配整个 `*strongbox*`
    声明文件家族，避免新增文件绕过 `strongbox_exempt.txt`。
  - `device/hmaoss.sh` 的开机重放也接入同一豁免判断：此前它只按 `targets.txt` 隐藏额外路径，
    开机阶段会把 StrongBox 声明文件也隐藏给 `strongbox_exempt.txt` 里的应用；现在与手动同步
    的语义一致。
  - 实测：只补隐藏 init rc（加双保险隐藏 permissions/binary）后，Chunqiu 4.6.9 的
    「StrongBox 特性被遮蔽」项消失，剩余项与 StrongBox 无关。

- **RKP：检测器更新后 `vb_state="orange"` 通过 `X509Certificate#getEncoded()` 的原始 DER 泄露。**
  - 春秋 4.6.9 的探针在调用 `getExtensionValue(".30")` 之外，还会重新解析
    `X509Certificate#getEncoded()` 的证书 DER，并与 API 返回值比对；只 hook
    `getExtensionValue()` 会得到 `extensionTampered=true`，并且 4.6.9 的详情会显示原始
    ProvisioningInfo `verified_boot_state=orange`。
  - 在**所有注入的 app 进程**中 hook `OpenSSLX509Certificate#getEncoded()` 与
    `getTBSCertificate()`，在 DER/TBSCertificate 中同步改写 OID `.30` 的 CBOR key 8，
    并重算所有外层 DER 长度；不再按检测器包名过滤。
  - 检测器会把改写后的 DER 重新解析成证书并调用 `X509Certificate#verify()`，因 TBS 被改
    而抛出 `BAD_SIGNATURE`。verify hook 在全局只在证书确实包含 OID `.30` 且错误为
    `BAD_SIGNATURE` 时抑制该异常，其他证书/错误保持原样。
  - 实测：春秋 `异常的签发状态`、`RKP 扩展篡改` 与 `Tampered Attestation Key(9)` 均消失；
    剩余 `USB 调试已开启` / `隐藏应用列表生效` 是其它检测项，不在 RKP 范围。

- **Duck Detector TEE：Keystore2 binder 链与 Java X509 DER 必须一致（全局系统 API，无检测器包名特判）。**
  - Duck 的 `BinderCertificateMaterial.parse()` 会对 Keystore2 binder 返回的
    `KeyMetadata.certificate` / `certificateChain` 做严格逐字节校验。只改写
    `X509Certificate#getEncoded()` 时，binder 原始链仍含 `orange`，严格校验失败，链被
    判为空（`chains=5/0/0`），TEE `BinderChainConsistencyProbe` 报
    `Repeated active probe failed`。
  - 修复：全局 hook `IKeystoreService$Stub$Proxy#getKeyEntry` 与
    `IKeystoreSecurityLevel$Stub$Proxy#generateKey`，在返回对象交给调用方或 binder 捕获
    hook 之前，用同一套 `RkpCertificateDer` 同步改写 `KeyMetadata.certificate` /
    `certificateChain`；配合既有的全局 `getEncoded()` / `verify()` 处理，使 Java 与
    binder 两条系统 API 视图逐字节一致。
  - 这不是检测器包名特判；`APP_SIDE_PACKAGES` 仅继续控制 HMA 原有的 StrongBox
    app-side hooks，RKP/TEE hook 对所有 app 进程生效。
  - 实测：Duck Detector TEE 卡片恢复绿色「无异常」；`Binder chain` 为
    `Java and binder chains aligned`（`chains=5/5/5`，两轮均通过），`Patch mode` 为
    `generateKey/getKeyEntry aligned`；RKP `vb_state` 保持 `green`；同步后
    `StrongBox: All checks report no StrongBox support`。

### 文档

- `docs/STRONGBOX.md` 补充五个磁盘声明文件、检测器探针行为、zorn 上的完整路径集合与
  2026-12-21 实测记录。
- `docs/RKP-VB-STATE.md` 更新：记录 `getEncoded()` 原始 DER 泄露点、Keystore2 binder
  链与 Java X509 视图的一致性要求、全局 raw DER/verify/Keystore2 改写逻辑及春秋/Duck
  的验证结果。

### 构建

- 2026-12-21 云端构建 `209ce62` 成功（`build-hma-susfs.yml` run `50825753866`），产物
  为 HMA APK 与 HMA Zygisk 模块。

## 2026-12-19

### 新增

- **系统 API 级 RKP `vb_state` 伪装（全局框架 hook）。** Duck 的
  `RKP provisioning recorded vb_state="orange" (key 8)` 来自 RKP 证书链
  ProvisioningInfo 扩展（OID `1.3.6.1.4.1.11129.2.1.30`）的 CBOR key 8，
  是 Google 签名的历史 provisioning 状态，不是当前启动状态。
  - 在 app 进程 hook 系统 Conscrypt 的
    `X509Certificate#getExtensionValue`，只改写该 OID 的返回值，将 key 8
    改成 `green`，保留其他 CBOR 字段并重新编码外层 DER；
  - 不改证书 DER、不 hook `X509Certificate.verify()`/`Signature.verify()`，
    因此证书链签名和 binder 原始链对比保持有效；
  - ZygoteLoader 注入范围改为 `.all`，不对 RKP hook 做任何包名过滤或排除；
    所有 app 调用同一系统 API 时看到一致的返回值；HMA 自己的 app-side hooks
    仍只给三个检测器包安装；
  - 修复 `.all` 注入后 uid 1000 的系统应用进程（SystemUI/Settings 等）被误判为
    system_server、在其进程执行 SystemServerHook 导致系统应用崩溃并触发 LSPosed
    安全模式的问题；system_server 改用 ZygoteLoader 包名/进程名判定；
  - 模块安装脚本 `customize.d/50-exclude-system-apps.sh` 在安装时读取
    `pm list packages -s`，为所有系统应用生成 ZygoteLoader 排除标记；系统应用
    进程不再加载模块 DEX，system_server 仍通过 `.all` 注入 HMA 服务；
  - 修复 `.all` 与 `packages/android` 的 XOR 语义导致 system_server 被排除、
    HMA 管理器显示“模块未激活/系统服务未运行”的问题：构建和安装脚本都不再
    创建名为 `android` 的 marker；
  - 设计、完整性与验证步骤见 `docs/RKP-VB-STATE.md`。

## 2026-12-15

### 升级

- SUSFS pin 更新为 **v2.4.0（`fda3dab6d5a65fbd7e883760d49c311bdf8313d9`）**，与 ABK 内核同步。
- 旧的 `60_add_per_uid_sus_path.patch` + `patch_susfs_hide_from_uid.py` +
  `patch_susfs_hidden_uid.py` + `patch_susfs_hidden_uid_from.py`（CLI 部分）合并为一份
  `patches/abk_susfs_v240.patch`（三方合并旧 ABK 改动到 v2.4.0 源码）。
- 为避开 SUSFS 2.4.0 新占用的 `CMD_SUSFS_SET_SUS_PATH_UID_FILTER = 0x55554`，命令号改为：
  `add_sus_path_hide_from = 0x55557`、`add_hidden_uid = 0x55558`、
  `add_hidden_uid_from = 0x55559`（内核与 `ksu_susfs` CLI 同步）。
- 修正 `ksu_susfs` CLI 内的命令常量：此前 CLI 仍发送 `0x55554`，导致新内核上
  `sync.sh` 探测 `add_sus_path_hide_from` 失败并跳过 per-target（但脚本仍打印
  `SUSFS_SYNC_OK`），春秋报“隐藏应用列表已生效”。重建后探测恢复正常。

### 构建

- `ksu_susfs`：run `49498086855`，artifact `ksu_susfs-per-target`
- HMA APK + Zygisk 模块：run `49498090276`，artifact `hma-susfs-apk-and-module`
- 内核侧由 ABK 构建（run `49489733224`，BakaSU `963810b` / SUSFS `2.4.0`）。

## 2026-12-05

### 新增

- **StrongBox：移植 OhMyKeymint 的「系统不再声明 keystore2」逻辑。**
  OhMyKeymint 的 `omk.strongbox.StrongBoxFeatureMask` 在 system_server 里挂
  `com.android.server.SystemConfig#getAvailableFeatures()`，把
  `android.hardware.strongbox_keystore` 从返回的特性表里删掉。`PackageManagerService` 启动时复制的
  就是这张表，所以系统在特性层面不再声明 StrongBox：任何调用方（含 shell）的
  `hasSystemFeature()` 都是 false，`getSystemAvailableFeatures()` 与 `pm list features` 也不再列出它。
  本次把它搬进 HMA 自己的 zygote 模块，与现有开关联动：
  - 新增 `StrongBoxDeclarationHook`，在 `SystemServerHook.onSystemServer()` 里装机，位置必须在
    **`PackageManagerService` 启动之前**；放到后台等 `package` 服务的线程里就太晚了，那时特性表已经
    被复制，之后再删也不会生效。
  - 开关沿用现有的 `hideStrongBox`。system_server 此刻还读不到管理器的 provider，所以直接读它自己写
    的 `/data/misc/hide_my_applist_*/config.json`（带 `configVersion` 校验），读取或解析失败一律
    fail-open：不隐藏，不会因此开不了机。
  - 特性表是开机快照，**切换开关后需要重启**；设置页拨动该开关会提示重启（`ServiceManager` 与 VINTF
    两条仍是 per-target，立即生效）。
  - 豁免名单继续有效：被豁免的应用在 `hasSystemFeature()` 上恢复 `true`；其余应用看到的是「系统没有
    StrongBox」，与 VINTF、服务表两条一致。
  - 只动声明层，TEE 与 StrongBox HAL 本身不受影响。

- **StrongBox：接管 keystore2 的 `getSecurityLevel(STRONGBOX)`，不再依赖 OhMyKeymint 兜底。**
  上一版只把 VINTF / PackageManager / ServiceManager 三个声明源压成 false，Duck Detector 仍报
  `StrongBox support checks did not agree … Keystore2=true`：它直接向 keystore2 要 StrongBox 安全级别，
  拿到真实接口。本次在 app 侧补上第四项：
  - `AppSideHook` 新增 `IKeystoreService$Stub$Proxy#getSecurityLevel(int)` 的 hook：参数等于
    `SECURITY_LEVEL_STRONGBOX(2)` 且本应用在隐藏范围内时，抛恰好是
    `android.os.ServiceSpecificException`、`errorCode = -68` 的异常，与「本机没有 StrongBox KeyMint」
    时 keystore2 的答案完全一致（检测器按类名 + `errorCode` 识别）。该异常是隐藏 API，反射构造。
  - **只掩 StrongBox 级别**：TEE 级别、`getKeyEntry`、`generateKey`、grant 等其它事务保持真实，
    普通 Keystore 用途不受影响。
  - 开关与豁免沿用 `hideStrongBox` / `strongBoxExempt`（经 `Settings.Global` 镜像到 app 进程）；
    豁免的应用完全跳过这一条。
  - 仍受注入范围限制：只有被 Zygisk 注入的目标应用才有这条 hook；原生 raw binder 不受覆盖。
  - 从此 StrongBox 伪装的四个声明源全部在 HMA 内闭环，OhMyKeymint 的 `mask_strongbox_feature`
    可以关闭，OMK 升级不会再影响这套伪装。

### 文档

- 新增 `docs/STRONGBOX.md`：四个声明源、每个源对应的实现与粒度、开关语义、
  时机约束（`SystemConfig` 必须在 PMS 启动前 hook；删表项是全局的、需重启）与验收命令。

### 构建

- 2026-12-05 实测（Redmi K80 / zorn，Duck Detector 2026.12.01）：开关打开、
  OhMyKeymint `mask_strongbox_feature` 关闭，扫描结果 **0 危险**，StrongBox 四项一致为 false；
  `pm list features | grep -i strongbox` 为空。

## 2026-11-30

### 修复

- **隐藏 uid 的「权限面」：补 `checkUidPermission` 过滤。** Duck Detector 2026-11-30 加了一项
  实验检测：对每个普通应用 uid 用 raw binder 同时问
  `IPackageManager.getPackagesForUid(uid)` 和 `IPackageManager.checkUidPermission(perm, uid)`。
  包关联已经被 HMA 过滤成空，但权限答案没有，于是隐藏应用表现为「uid 有权限、却没有任何包」，
  本机命中 6 个（10278/10295/10307/10340/10341/10342），报 `Experimental UID discrepancy`。
  - 新增 `PmsHookTargetBase.applyUidPermissionHiding()`：只把 `GRANTED` 降级为 `DENIED`，
    跳过 system uid 与自身；`shouldHideUidFromCaller()` 用 `binderLocalScope` 取未过滤的
    uid→包列表，再逐个 `shouldHide()`，共享 uid 下任一包被隐藏即降级。
  - `HMAServiceDataHolder` 新增按 `(callerUid, targetUid)` 的缓存，`clearUidCache()` 随配置重载清空。
  - **hook 目标类修正**：Android 14+ 的 `PackageManagerService` 已改为继承 `Object`，真正接 binder
    的是 `com.android.server.pm.IPackageManagerBase`（`checkUidPermission(String,int)` PUBLIC FINAL，
    已用 `dexdump` 核对）；第一版挂在 PMS 上会打印
    `Invalid hook removed: … PackageManagerService -> checkUidPermission(2)` 且不生效。

### 构建

- `971bb37`（run `46400096553`）产物：`HMA-OSS--971bb37-release.apk` 3.59 MB、
  `HMA-OSS-ZYGISK--971bb37-release.zip` 2.65 MB；验证后 Duck 的
  `UID permission visibility (experimental)` 变为 `CONSISTENT`。
## 2026-11-24

### 文档

- **记录内核加载器「只增不删」的短板。** 改小隐藏集合（把应用加进白名单模板）后，
  被移出的应用在内核 `SUS_PATH_UID_HLIST` 与 `LH_SUS_PATH_LOOP` 里的旧行不会被清除，
  loop worker 还会在每次 app 启动时重新置位；结果是 PM 层已可见、磁盘层仍隐藏，
  检测器判「隐藏应用列表生效」，直到重启。约定：**改模板并同步后先重启再判定**。
  详见 `docs/SUSFS-SYNC.md` §四；修复草案（已回退）见 ABK `docs/susfs-sync.md` §3.6。

### 构建

- 内核回退到 `490614b`（干净版，带挂载一致性修复，无诊断、无整表重建）；
  当天的诊断提交与重建草案均已 revert，`dev` 分支与 `490614b` 内容一致。

## 2026-10-26

### 修复

- **同步只使用 `/data/adb/hma_susfs/bin/ksu_susfs`。**
  KernelSU 的 `ksud` 是多调用程序，会在开机以及每次打开管理器时把
  `/data/adb/ksu/bin/ksu_susfs` 重链到自身；该 applet 不认
  `add_hidden_uid_from` / `add_sus_path_hide_from`（实测报
  `unrecognized subcommand`，二进制 5,955,504 B）。此前任何通过 `PATH`
  或 `/data/adb/ksu/bin` 解析工具的同步都会静默失败，表现为「隐藏过又复现」。
  - `device/hmaoss.sh`（及 `hma-oss/zygote/src/main/assets/hmaoss.sh`）：
    不再写入 `/data/adb/ksu/bin`，不再使用 `command -v` 回退；部署只写私有路径；
    同步前用 `add_hidden_uid_from` 做能力探测，不通过则输出日志并跳过。
  - `device/susfs_sync.sh`（及 `hma-oss/app/src/main/assets/susfs_sync.sh`）：
    删除 6 条路径的搜索与 `command -v` 回退；工具缺失时只从模块挂载点补部署，
    绝不回退到 ksud applet；自检失败输出 `SUSFS_SYNC_ERROR` 并以 3 退出。

### 说明

- 两类失败容易混淆，排查时先看时间线：若 `targets.txt` 在开机同步之后才由管理器写入，
  内核里不会有任何 per-target 条目，重启或手动重跑 `susfs_sync.sh` 即可恢复；
  而工具路径被 `ksud` 顶替属于下一次必然踩到的坑，本次一并堵死。
- 手动重跑同步的成功标志：`sync.sh` 输出 `SUSFS_SYNC_OK`。

## 2026-10-21

### 文档

- 新增故障排查：容器运行时（Droidspaces / Anland）在 `/dev/<x>/<y>` 挂载 debugfs
  造成的「挂载间隙」，以及 SUSFS 同步失败的判定方法。

## 2026-10-18

### 新增

- 以 vendored 方式引入 HMA-OSS 源码（`hma-oss/`），APK 与模块均由本仓库构建，
  不再依赖上游不存在的提交。
- `patches/apply-all.sh` 固定补丁顺序：行尾归一化 →
  `60_add_per_uid_sus_path.patch` → `patch_susfs_hide_from_uid.py`（`0x55554`）→
  `patch_susfs_hidden_uid.py`（`0x55555`）→ `patch_susfs_hidden_uid_oracle.py` →
  `patch_susfs_hidden_uid_from.py`（`0x55556`，CLI 走 `ABK_CLI_ONLY=1`）。

### 构建

- CI 改用 runner 预装的 NDK（`nttld/setup-ndk@v1` 恒 404）。
- `apply-all.sh` 改为经 `bash` 调用（上传后的权限是 0644）。
- 修正 `gradlew` 的 chmod 行不再引用 `patches/`。

### 文档

- 记录构建拆分、补丁顺序与 Windows 上 CRLF 导致锚点失配的陷阱。

## 2026-11-06 — 内核侧整表加载 + per-app 视角定版

### 内核（ABK）
- **`patch_susfs_policy_file.py`（新）**：`ksu_susfs add_sus_path_hide_from /data/adb/hma_susfs/.abk-policy 0`
  让内核读取 `policy.tsv`（`mode|uid|path`），在**一次系统调用**里建好整张 per-target sus_path 表；
  实测 `policy: applied 3439 entries`，替代原先数千次用户态调用。
- **`patch_susfs_mount_per_uid.py`（新）**：挂载视图按 uid 门控（`4|uid|1` 位图），
  并让 `fs/namespace.c`（路径解析）与 `fs/proc/fd.c`（fdinfo）使用**同一判据**，
  修复「挂载视图不一致」类检测。
- **isolated 进程自动受管**：`90000–99999` 视为受管，修复以 WebView 沙箱进程为 baseline 的
  「cross-process mount tables diverge」。
- 经验：`proc_namespace.c` 三处入口只能**改条件**，不能守护 return（否则 `-Werror=return-type`）；
  头文件不保证可见时需就地 `extern`。

### 模块 / APK
- `sync.sh` 改为「收集 → 写 `policy.tsv` → 一次下发」，旧内核自动回退逐条；并下发 `4|<uid>|1` 受管 uid。
- 模块自带 `sync.sh`，开机脚本先安装再执行；开机同步固定在 **开机 120s 且用户存储就绪之后**。
- **白名单语义（spec-v2）**：`visible(T) = W ∪ {T} ∪ alwaysVisible`，`hidden(T) = pool − visible(T)`；
  白名单模式**隐式**看见 `W`；永不自隐藏；两层（磁盘/PM）同源。
- 修复：`shouldHide()` 内重入 PM 查询导致卡死（改为启动时一次性建集合）；
  属性声明顺序导致 hook 未安装（`preinstalledApps` 必须在 `init{}` 之前）。
- 磁盘层补上 WebView/默认浏览器豁免，与 API 层对齐。

### 验收
- 春秋：仅「USB 调试已开启」（开机同步的「挂载间隙」为瞬态，同步结束自愈）
- 鸭子：0 Danger
- Maple：ALL CLEAR（258/258）
## 2026-11-14 — 磁盘层隐藏闭环 + 内核并发/失败语义修正

### 根因修复（此前「三件套全绿但磁盘层没生效」）
- **策略加载器对所有规则入队**（原来只投 `mode 2`，而 `sync.sh` 生成的全是 `mode 1`）：
  inode 被回收后 `AS_FLAGS_SUS_PATH_HIDE_FROM` 再没人重新置位，谓词 `flag && denied` 永不成立。
  修复后加载时新增 **2369** 条 loop 队列，探针实测 `denied=1` 命中、`dataMissing` 出现 HMA/HyperCeiler/Scene。
- **FUSE `ino == 0`**：用 `get_fuse_inode()` 解析真实 inode；解析不到计 `deferred` 并投队列，
  不再计 `failed`（此前每次同步以 `-EIO` 收场，用户态误判「内核无 loader」）。
- **`sync.sh` 不再把「内核拒绝」当「内核不支持」**：空策略文件探测 loader，被拒报
  `SUSFS_SYNC_ERROR` 并非 0 退出；只有真不支持才逐条回退。

### 内核（ABK）
- 策略加载加**专用互斥量**（可睡眠操作，全部返回路径释放锁）。
- 受管 uid 集合：**双缓冲 + RCU 发布**（读者不再看到半清空集合）；4096 槽开放寻址支持多用户 uid；
  `statfs` 与 mountinfo/路径/fdinfo 统一判据；isolated（90000–99999）自动受管。
- Review 修复：readdir 缓存命中分支查表、oracle 钩子加 `CONFIG_KSU_SUSFS_SUS_PATH` 守卫、
  CLI 补 `CMD_SUSFS_ADD_HIDDEN_UID_FROM` 宏、kstat 锚点容错且只伪装身份字段、
  `add_sus_path` 的 `uid < 0` 现会撤销旧可见 uid（RCU 安全批量删除）。

### 验收
春秋 4.6.3 仅「USB 调试」；鸭子 0 Danger / 2 Warning；Maple 2.3.0 ALL CLEAR 260/260。
内核 `ab10000045`（tag `known-good-kernel-ab10000045`），模块/APK `a9258e4`，HMA tag `known-good-2026-11-14`。
## 2026-11-17 — 应用侧可见性加固（内核侧）+ CONFIG_USER_NS

配合内核 `1f706fe`（tag `known-good-kernel-abk-vis-2026-11-17`），详见
`ABK/docs/APP-VISIBILITY.md`。

- **目录遮蔽**：`/data/local/tmp` 对 app 可见但内容为空——`link_path_walk()` 对遮蔽目录
  的子项返回 `ENOENT`，目录本身仍可 `stat`。仅做 readdir 屏蔽无效（0771 已禁止列表，
  真正的泄漏是 stat 已知文件名）。
- **devpts 属主**：`/dev/pts/N` 仅对拥有者可见；`/dev/pts/ptmx`（字符 5:2）显式放行，
  否则应用无法分配 PTY。
- **`/dev` 外来挂载**：挂载点属主 root、文件系统非设备类（白名单见文档）的挂载对 app 隐藏；
  droidspace 的 f2fs/erofs 镜像挂载不再出现在 app 的 mountinfo。
- **CONFIG_USER_NS=y + CONFIG_NAMESPACES=y**，真实 defconfig 与 `/proc/config.gz`
  伪装配置同步修改。

验证：droidspace 运行时 Duck Detector 通过；手工在 `/dev` 下 bind 三个挂载
（f2fs×2、erofs×1），app 视角全不可见、root 视角全可见。

## 2026-11-23 — 目标清单改为实时枚举 + 拒绝写空清单

### 修复

`SusfsSyncer.buildTargetsList()` 原来只读 `PackageHelper.packageCache.replayCache`：

- 管理器冷进程时该缓存为空 → 返回 `emptyList()`；
- `sync()` 随后把 **空内容** 写进 `/data/adb/hma_susfs/targets.txt`；
- 开机脚本重放空清单 → **磁盘层整体失效**，而 API 层仍在隐藏。

改动：

1. 目标清单改为 `PackageManager.getInstalledPackages(0)` 实时枚举（system/user/preinstalled
   分类与原来一致，`Constants.packagesShouldNotHide` 仍然跳过），replay cache 只在查询抛异常时兜底；
2. `sync()` 增加 `NO_EMPTY_TARGETS_ABK` 守卫：`susfsSyncEnabled` 时若清单为空，
   拒绝写入并返回失败信息，保留上一份可用文件。

### 复盘：为什么 Duck 报 `bin.mt.termex` 泄漏

不是内核/sus_path 的问题，而是**装完没同步**：

| 事实 | 值 |
|---|---|
| `bin.mt.termex` 安装时间 | 11-19 |
| `targets.txt` mtime | 11-05 |
| `policy.tsv` 中该包条目 | 0（对照 `bin.mt.plus` 有 6 条） |

API 层实时计算 → 立刻隐藏；磁盘层是快照 → 没有规则。排查口诀：
`stat -c %y targets.txt` 与目标包安装时间对比。

详见 `docs/SUSFS-SYNC.md`。

### 发布产物（release，云编译）

- Release：<https://github.com/lmnduy/HMA-susfs/releases/tag/hma-oss-release-2026-11-23>
  - `HMA-OSS--fe7bc18-release.apk`（3.6 MB，R8 精简）
  - `HMA-OSS-ZYGISK--fe7bc18-release.zip`（2.7 MB，内含同一版 `manager.apk`）
  - `ksu_susfs`（per-target 工具）
- 工作流：`.github/workflows/build-hma-susfs.yml`，新增 `build_type` 输入（release|debug，默认 release）。
- 签名：release 由 CI runner 的 debug keystore 签名（SHA-256 `fd927afd…`）。设备上现装的是
  本地构建（`main-ac7cfeb+1`，签名 `0484…`），两者不能互相覆盖升级——换装时先导出配置、
  卸载、安装、再还原。
## 2026-11-23（续）— 挂载间隙根因：空策略文件探测失败导致 managed uid 丢失

### 现象

春秋 4.6.3 报「挂载间隙」，鸭子不报。diag 内核日志显示同一时刻：

- `uid=10284`（春秋主进程 / 叶子进程）→ `view=RAW-mountinfo`（原始表）
- `uid=99001`（春秋 isolated 助手）→ `view=filtered-mountinfo`（过滤表）

### 根因（确定性，不是偶发）

1. 内核加载器把 `len == 0`（空策略文件）当成读取错误，返回 `-EINVAL`；
2. `sync.sh` 用空文件探测加载器，约定 `0` 或 `-ENOENT`(254) 才算「支持」→ 每次探测都被判成「没有加载器」；
3. 于是同步走逐条回退，而回退路径无法注册 mode 4（managed uid）；
4. 内核的 managed 集合保持为空 → 目标 app 的普通进程读原始表；
5. 但 isolated 进程（uid 90000–99999）在内核里被硬编码为「永远受管」→ 读过滤表；
6. 同一个 app 的两个进程看到两套表 → 春秋判定「挂载间隙」。

鸭子没有「同 app 跨进程对比」，所以扫不到。

### 修复

- **内核**：空策略文件返回 `-ENOENT`（不是 `-EINVAL`），探测恢复正常，mode 4 每次都能落地；
- **内核（失败安全）**：首次 publish 之前，`susfs_uid_is_managed()` 对所有 app uid 返回 true，
  保证同一个 app 的进程在「集合尚未建立」的窗口里也永远一致；
- **用户态**：若真的走了逐条回退且策略里有 mode 4 行，打印
  `SUSFS_SYNC_WARN: managed uids (mode 4) need the policy loader...`，不再静默漂移。

### 验证（内核 ab10032512）

- 同步：`kernel applied 3694 policy entries in one supercall` + `SUSFS_SYNC_OK`；
- 春秋扫描期视图：`filtered-mountinfo` / `filtered-mounts`，RAW 计数 = 0（主进程与 isolated 一致）；
- 春秋：异常 1 项（仅 USB 调试）；鸭子：0 危险 / 2 警告。
