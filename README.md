# SUSFS per-target UID hiding

让 **uid 隐藏与路径隐藏都只对指定的应用生效**，而不是全局生效。

面向的场景：检测器（例如春秋 Native Check）会把 PackageManager 的可见性
与 `getpriority(PRIO_USER, uid)` 这类"uid 是否存在"的探针交叉比对。
SUSFS 自带的 `add_hidden_uid` 是**全局**表，隐藏一个包会让所有进程都看不到
它的 uid —— 既会暴露"有东西被隐藏"，也可能把检测器自己的 uid 一起藏掉，
导致整个扫描以 "incomplete" 收场。

本仓库提供内核侧的 per-target 表 + 用户态工具 + 设备脚本，使：

* 隐藏 X 于 A：只有 A 看到 "uid 不存在"
* 隐藏 X 于 A 不影响 B、C
* 目标永远不会"隐藏自己"（除非显式配置）

变更记录见 [CHANGELOG.md](CHANGELOG.md)。

## 组件

| 位置 | 内容 |
|---|---|
| `patches/abk_susfs_v240.patch` | **合并补丁**：SUSFS v2.4.0 上的 per-UID sus_path、`hide_from`、`hidden_uid`、`hidden_uid_from`（内核源码 + CLI，命令号 `0x55557/0x55558/0x55559`） |
| `patches/patch_susfs_hidden_uid_oracle.py` | 仅内核：getpriority/setpriority 钩子 + `0x55558` 派发 |
| `patches/patch_susfs_hidden_uid_from.py` | 仅内核：per-target hidden-uid 的 sys.c 改写 + `0x55559` 派发（CLI 改动已在合并补丁） |
| `patches/60_add_per_uid_sus_path.patch`、`patch_hide_from_cli_only.py`、`patch_susfs_hide_from_uid.py`、`patch_susfs_hidden_uid.py` | 旧 v2.3.0 补丁链，仅保留作回退参考 |
| `cli/build-cli.sh` | 用 NDK 从 SUSFS 源码重编 `ksu_susfs` |
| `device/hmaoss.sh` | HMA-OSS zygote 资产：开机按 `targets.txt` 成对同步 |
| `device/susfs_sync.sh` | HMA-OSS app 资产：手动同步版本 |
| `device/hma_late_sync.sh` | `service.d` 延迟补跑（CE 解锁后） |
| `.github/workflows/build-ksu-susfs.yml` | CI：拉取指定 SUSFS 版本 → 打补丁 → 编 CLI → 出 artifact |

## 内核侧 ABI

```c
#define CMD_SUSFS_ADD_HIDDEN_UID        0x55558  /* 全局，慎用 */
#define CMD_SUSFS_ADD_HIDDEN_UID_FROM   0x55559  /* per-target */

struct st_susfs_hidden_uid_from { uid_t uid; uid_t target_uid; int err; };
```

`getpriority()` / `setpriority()` 的钩子改成：

```c
if (which == PRIO_USER && who >= 0 &&
    (susfs_uid_is_hidden_from((uid_t)who, current_uid().val) ||
     susfs_uid_is_hidden((uid_t)who)))
        return -ESRCH;
```

细节见 `docs/ARCHITECTURE.md`。

## StrongBox / keystore2 伪装

开关「隐藏 StrongBox」打开后，隐藏范围内的应用看不到本机有 StrongBox：磁盘声明文件（VINTF 片段、
permissions XML、init 服务 rc 与 StrongBox HAL 可执行文件）、PackageManager 特性、
ServiceManager 服务表、keystore2 的 StrongBox 安全级别同时隐藏。特性表是全局的开机快照，
因此切换开关需要重启；声明文件随 SUSFS 同步写入，服务表与 keystore2 在应用进程启动时生效。
豁免名单里的应用保留真实能力。

实现、粒度、时机约束与验收命令见 **[docs/STRONGBOX.md](docs/STRONGBOX.md)**。

## 系统 API 级 RKP `vb_state` 伪装

HMA-OSS 的 Zygisk 模块注入所有 app 进程，全局 hook 系统 Conscrypt 的
`X509Certificate#getExtensionValue("1.3.6.1.4.1.11129.2.1.30")`：只把 RKP
ProvisioningInfo 的 CBOR key 8（`vb_state`）改写为 `green`，保留其余字段，证书链
签名与普通 app 的证书校验不受影响。

2026-12-21 春秋检测器更新后还发现它会重新解析 `X509Certificate#getEncoded()` 的原始
DER，再把该扩展与 `getExtensionValue()` 对比并报告 `extensionTampered`。同一个问题也
影响 Duck Detector 的 TEE `BinderChainConsistencyProbe`：它会把 Java 证书链
`getEncoded()` 与 Keystore2 binder 捕获的原始证书链逐字节比较。因此不再按检测器包
过滤，而是在所有注入的 app 进程执行同一套系统 API 变换：

- 在 `getEncoded()` / `getTBSCertificate()` 返回的 DER 中同步改写该扩展；
- hook Keystore2 的 `IKeystoreService$Stub$Proxy#getKeyEntry` 与
  `IKeystoreSecurityLevel$Stub$Proxy#generateKey`，在返回对象被调用方或 binder 捕获
  hook 看到之前，同步改写 `KeyMetadata.certificate` / `certificateChain`，使 binder
  原始链与 Java `getEncoded()` 逐字节一致；
- 全局 `verify()` 只在证书包含该 OID、且错误为 `BAD_SIGNATURE` 时抑制由改写 TBS 产生
  的异常。

所有 app 都经过这套系统 API 变换；不修改磁盘文件或 keystore2 守护进程本身。`APP_SIDE_PACKAGES`
现在只限制 HMA 原有的 StrongBox app-side hooks，不再用于 RKP。

设计、完整性与验证步骤见 **[docs/RKP-VB-STATE.md](docs/RKP-VB-STATE.md)**。

> 该 hook 是框架层行为，不是针对某检测器的专用 hook，也没有检测器包名判断。任何 app
> 读取该 OID 或读取含该 OID 的 Keystore2 证书链都会拿到一致改写后的视图；不含该 OID
> 的普通 TLS 证书行为不变。HMA 原有的 app-side hooks（StrongBox 等）仍只对原来的检测器
> 包生效。
>
> 模块安装时会用 `pm list packages -s` 为所有系统应用生成 ZygoteLoader 排除标记，
> 因此系统应用进程不会加载本模块的 DEX；system_server 通过 `.all` 注入以运行 HMA 的
> 系统服务（不要创建 `packages/android`，XOR 语义下它会反向排除 system_server）。
> 只有普通用户应用进程会安装 RKP hook。

## 快速开始

1. **内核**：应用 `patches/abk_susfs_v240.patch`，再依次运行
   `patches/patch_susfs_hidden_uid_oracle.py <kernel_root>` 与
   `patches/patch_susfs_hidden_uid_from.py <susfs4ksu_dir> <kernel_root>`
   （ABK 的 `build.yml` 会自动完成这些步骤）。

2. **CLI**：`cli/build-cli.sh`（NDK）会应用合并补丁并编译 `ksu_susfs`。
   **不要用 SUSFS release 里的预编译二进制**，它没有新命令（也没有 `0x55557/58/59`）。

3. **设备**：把 `device/hmaoss.sh`、`device/susfs_sync.sh` 放回 HMA-OSS 对应 assets
   重编安装；`device/hma_late_sync.sh` 放 `/data/adb/service.d/`。

4. **验证**

   ```sh
   dmesg | grep CMD_SUSFS_ADD_HIDDEN_UID_FROM | grep -c "target: '<检测器 uid>'"   # 期望 >0
   dmesg | grep -c "CMD_SUSFS_ADD_HIDDEN_UID ->"                                   # 期望 0
   ```

## 已验证环境

| 项 | 版本 |
|---|---|
| 内核 | 6.1.138-android14-11（BakaSU 963810b，SUSFS v2.4.0 基线 fda3dab） |
| SUSFS | simonpunk/susfs4ksu `gki-android14-6.1` |
| HMA-OSS | 5c287a4+8 |
| NDK | 26.0.10792818 |

## 上游更新后

见 **[docs/UPGRADE.md](docs/UPGRADE.md)**：锚点变了会硬失败（`::error::`），按清单逐项复检即可。

## 上游来源

完整署名、许可与基线说明见 **[NOTICE.md](NOTICE.md)**。一句话版本：

| 上游 | 用途 | 许可 |
|---|---|---|
| [HMA-OSS](https://github.com/frknkrc44/HMA-OSS)（作者 frknkrc44） | 隐藏列表模块，源码 vendored 于 `hma-oss/` | AGPL-3.0 |
| [susfs4ksu](https://gitlab.com/simonpunk/susfs4ksu) | 内核补丁与 CLI 的构建输入 | GPL-2.0 |
| [KernelSU](https://github.com/tiann/KernelSU) / [BakaSU](https://github.com/Baka-SU/BakaSU) | supercall 派发注入目标 | GPL-2.0 |

> `hma-oss/` 基于上游 **oss-173**（tag `1fe86ce2`）快照；快照中的 `5c287a4`
> 是本地提交，不是上游 commit。我们的改动只涉及两个 assets 脚本，见 NOTICE.md。

## 许可

设备脚本衍生自 **HMA-OSS（AGPL-3.0）**，本仓库整体按 AGPL-3.0 发布；
出处与第三方项目见 `NOTICE.md`。

## 版本锁定与构建产物

| 位置 | 内容 | 锁定方式 |
|---|---|---|
| `hma-oss/` | 隐藏列表模块（HMA-OSS）源码 | **vendored**，版本 = 本仓库 commit |
| `upstream/hma-oss.env` | 来源说明（base commit `5c287a42…`，仅供追溯） | — |
| `upstream/susfs.env` | SUSFS 仓库 + 分支 + commit | commit pin |

当前 SUSFS pin：

```
SUSFS  gki-android14-6.1  fda3dab6d5a65fbd7e883760d49c311bdf8313d9
```

### 一键产出 APK + 模块 zip

```sh
./scripts/fetch-susfs.sh /tmp/up/susfs          # 按 pin 拉 SUSFS
./cli/build-cli.sh /tmp/up/susfs /tmp/out        # 编 ksu_susfs（三补丁）
./scripts/overlay-device.sh ./hma-oss /tmp/out/ksu_susfs

cd hma-oss && ./gradlew :app:assembleDebug
rm -f zygote/src/main/assets/manager.apk && ./gradlew :zygote:assembleDebug
```

产物：

- `hma-oss/app/build/outputs/apk/debug/*.apk` —— 管理器 APK
- `hma-oss/zygote/build/outputs/magisk/debug/*.zip` —— Zygisk 模块（内含 `manager.apk` 与 `susfs/ksu_susfs`）

GitHub Actions 手动跑 **Build HMA-susfs (APK + Zygisk module)**，可选输入 `susfs_commit` 覆盖 SUSFS pin。

> HMA 的 `versionName/versionCode` 由 git 提交数推导；源码已随本仓库提交，
> 因此版本号稳定可复现，不再依赖上游是否仍有那个 commit。

## 构建分工（重要）

| 产物 | 在哪个仓库构建 | 原因 |
|---|---|---|
| **内核**（0x55557 / 0x55558 / 0x55559） | **`lmnduy/ABK`** | 只有它带合并补丁 `patches/abk_susfs_v240.patch`、内核侧 SUSFS 补丁步骤与 dispatch 注入 |
| `ksu_susfs` CLI | 本仓库 `cli/build-cli.sh` / 本仓库 CI | 只要 SUSFS 源码 + NDK；也可复用 ABK 的 CLI 产物 |
| 管理器 APK + Zygisk 模块 | 本仓库 `build-hma-susfs.yml` | HMA-OSS 源码已 vendored |

**为什么不能用原作者的 ABK**：上游 ABK 没有这些补丁与步骤，编出来的内核不认识
`0x55557/0x55559`，设备侧脚本会静默跳过 —— 表现为"设了隐藏但 uid 层没生效"。

## 补丁顺序（漏一步就失败）

```sh
./patches/apply-all.sh <susfs_dir>            # 仅 CLI
./patches/apply-all.sh <susfs_dir> <kern_root> # 内核 + CLI
```

1. `abk_susfs_v240.patch` —— **合并补丁**：SUSFS v2.4.0 上的 per-UID sus_path / hide_from / hidden_uid / hidden_uid_from
2. `patch_susfs_hidden_uid_oracle.py` —— 仅内核：getpriority/setpriority 钩子 + 0x55558 派发
3. `patch_susfs_hidden_uid_from.py` —— 仅内核：per-target hidden-uid 的 sys.c 改写 + 0x55559 派发

> 旧链（`60_add_per_uid_sus_path.patch` → `patch_susfs_hide_from_uid.py` → `patch_susfs_hidden_uid.py`）
> 只适用于 SUSFS v2.3.0 及以前，不要在新版上使用。

## Windows 上跑补丁的坑

`git apply` / `git checkout` 会按 `core.autocrlf` 把文件写回 **CRLF**，而所有补丁锚点都是 `\n`，
于是全部报 "matched 0 times"。`apply-all.sh` 已内置行尾归一化；手工跑时先执行：

```sh
find <susfs_dir> -type f \( -name '*.c' -o -name '*.h' -o -name '*.patch' \) -exec sed -i 's/\r$//' {} +
```

CI（Linux）不受影响。

> 排障：**挂载间隙 / 同步失败** 的判定与处置见 [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md)。
