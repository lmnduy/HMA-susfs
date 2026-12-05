# StrongBox / keystore2 伪装（2026-12-05）

> 目标：开关打开后，隐藏范围内的应用**看不到本机有 StrongBox**；范围外与豁免名单里的应用
> 保持真实能力。检测器（Duck Detector 等）会把下面四个「声明源」互相对比，四者必须一致。

## 1. 四个声明源与对应实现

| # | 声明源 | 检测器怎么读 | HMA 在哪里回答 | 粒度 |
|---|---|---|---|---|
| 1 | VINTF | `/odm/etc/vintf/manifest/*strongbox*.xml`、merged manifest | SUSFS `sus_path`（`SusfsSyncer.STRONGBOX_VINTF_PATHS`） | per-target |
| 2 | PackageManager | `hasSystemFeature` / `getSystemAvailableFeatures` / `pm list features` | system_server `SystemConfig#getAvailableFeatures` 删表项 + `IPackageManagerBase#hasSystemFeature` | 全局（豁免者恢复 `true`） |
| 3 | ServiceManager | `listServices()` | app 进程 `ServiceManager#listServices` 过滤 | per-app |
| 4 | keystore2 | `IKeystoreService.getSecurityLevel(STRONGBOX)` | app 进程 `IKeystoreService$Stub$Proxy#getSecurityLevel` 抛 `ServiceSpecificException(-68)` | per-app |

- 1、3、4 只影响隐藏范围内的应用（app 侧 hook 只注入范围内的进程）。
- 2 是**全局**的：特性表在 `system_server` 启动时就被改写，任何调用方（含 shell）都问不到
  StrongBox；这是 OhMyKeymint `mask_strongbox_feature` 的做法，也是让 `pm list features` 干净的唯一途径。

## 2. 代码位置

| 作用 | 文件 |
|---|---|
| 系统特性表删表项（早期注入） | `hma-oss/zygote/.../hook/StrongBoxDeclarationHook.kt` |
| 装配时机（PMS 启动前） | `hma-oss/zygote/.../service/SystemServerHook.kt` → `onSystemServer()` |
| per-caller 特性答案 + 豁免恢复 | `hma-oss/zygote/.../hook/PmsHookTargetBase.kt` |
| 服务表过滤、keystore2 安全级别 | `hma-oss/zygote/.../AppSideHook.kt` |
| VINTF 片段隐藏 | `hma-oss/app/.../util/SusfsSyncer.kt` |

## 3. 开关语义

- 唯一开关：`hideStrongBox`（设置 → 模块 → 隐藏 StrongBox），默认关闭。
- 打开后：
  - 第 2 项在**下次开机的 system_server 启动阶段**生效，所以**切开关后必须重启**；设置页拨动时会提示。
  - 第 1 项在 SUSFS 同步时写入（同步一次即可，不需要重启）。
  - 第 3、4 项在**应用进程启动时**装 hook，作用于之后启动的进程；已运行的应用要重启进程。
- 豁免名单（`strongBoxExempt`）里的应用：
  - 第 3、4 项完全跳过（`listServices` 与 keystore2 都是真实答案）；
  - 第 2 项是全局删表项，无法 per-app 恢复，因此在 `hasSystemFeature` 上把 `true` 恢复回去
    （`StrongBoxDeclarationHook.wasRemovedFromSystemMap()` 为真时）。枚举型接口
    （`getSystemAvailableFeatures`）对它仍然不列出 StrongBox。

## 4. 实现要点（改动前必读）

1. **时机**：`SystemConfig#getAvailableFeatures()` 返回的 `ArrayMap` 会被 `PackageManagerService`
   在构造时复制。hook 必须装在其构造之前，否则改了也没人看见。因此
   `StrongBoxDeclarationHook.install()` 在 `SystemServerHook.onSystemServer()` 里同步执行
   （注入线程），不要挪到等 `package` 服务的后台线程。
2. **开关来源**：那一刻管理器的 provider 还没起来，`SystemConfig` hook 只能读 system_server 自己
   写的 `/data/misc/hide_my_applist_<random>/config.json`（校验 `configVersion`），失败 fail-open。
   app 侧读 `Settings.Global` 的镜像值（`hma_oss_hide_strongbox` / `hma_oss_strongbox_exempt`）。
3. **keystore2 只掩 STRONGBOX 级别**：TEE 级别 `getSecurityLevel(1)` 必须保持真实，否则普通
   Keystore 用途会坏。异常类型必须是恰好 `android.os.ServiceSpecificException`、`errorCode = -68`，
   与「本机没有 StrongBox KeyMint」时 keystore2 的答案一致；检测器就是按类名与 `errorCode` 识别的。
   该类是隐藏 API，模块里反射构造。
4. **可检测性**：`getSecurityLevel` 是在调用真实接口之后才改写答案的（`hookAfter`），不改变 binder
   时序；空栈异常的清理沿用 `BulkHooker` 的既有逻辑。

## 5. 已知边界

- 原生代码里直接走 `libbinder_ndk` 的 raw binder 调用**不被**第 4 项覆盖（app 进程里没有 native hook）。
  Java/Kotlin 侧（`KeyStore2`、AndroidKeyStore provider、检测器的私有 binder 客户端）都走
  `IKeystoreService$Stub$Proxy`，因此都被覆盖。
- `getKeyEntry`、`generateKey`、grant 等其它 keystore2 事务不受影响；`KeyInfo` 对已存在的
  StrongBox 密钥仍会报 StrongBox（它来自密钥元数据，不是能力查询）。声明四项按上面的方式一致后，
  Duck Detector 不再报 `StrongBox support checks did not agree`。
- 依赖 system_server 与目标应用都被 Zygisk 注入（模块的注入范围）；未注入的进程没有第 2/3/4 项。

## 6. 验收

```bash
# 系统特性层（全局）
pm list features | grep -i strongbox        # 应为空

# 模块日志（每个注入的应用进程各一条）
logcat -s HMA-OSS | grep -E 'app-side hooks|reported StrongBox|removed android.hardware.strongbox'

# 检测器：Duck Detector → TEE → StrongBox
# 期望：All checks report no StrongBox support.（VINTF / PackageManager / ServiceManager / Keystore2 全 false）
```

2026-12-05 实测：Redmi K80（zorn）+ Duck Detector 2026.12.01，开关打开、未启用 OhMyKeymint 的
`mask_strongbox_feature`，扫描结果 `0 危险`，StrongBox 一项四项一致为 false。
