# 应用跟随 · apptrigger

打开指定的 App 时，自动在 Termux 里拉起一个本地服务；离开该 App 满宽限（默认 5 分钟）或熄屏宽限到点后自动收掉。**不开无障碍**，前台检测走 Shizuku，命令与回执走 Termux。

个人是配合 RikkaHub（一个 AI 聊天前端）用的：每次打开这个 App 后自动拉起 Termux 里的 MCP 服务，离开后过了宽限时间、且对话已经结束，再把它收掉。

> 个人自用项目（v0.20 / 1533）。代码与设计文档开放出来供参考；作者只维护自己手机上的那套配置，**没有做通用化适配的承诺**。想用在你自己机器上，请看下面「改成你自己的配置」。
>
> 无网络请求、无统计、数据都留在本机。

## 它做什么

- **前台检测**：通过 Shizuku 的 UserService 在 shell 身份下读 `logcat -b events` 的 `wm_set_resumed_activity` 事件，零轮询；Shizuku 断开时可回落到 3 秒轮询（开关可关）
- **拉起 / 收掉**：通过 Termux 的 `RUN_COMMAND` intent 执行 Termux 里的脚本（默认 `~/ml/mcps-up.sh` / `mcps-down.sh`），结果靠 `RUN_COMMAND_RESULT_DIRECTORY` 分文件回执 + FileObserver 监听，不用广播、不用 socket
- **状态机**：`desired`（期望）与 `phase`（实际，六态）分离，`generation` 贯穿校验；命令幂等、可重复、允许迟到回执，最终收敛到期望状态
- **两个可选的附加行为**（针对 RikkaHub 写的，通用场景可忽略）：
  - 检测某个 App 的前台服务（`ChatGenerationForegroundService`）在跑时先不收，等它结束（最长 40 分钟）
  - 熄屏后不再查前台，按离开计时

## 前提条件（缺一不可）

- Android 11+（**只在 iQOO Neo9s Pro / Android 16 / vivo 上实测过**）
- [Shizuku](https://shizuku.rikka.app/)（或兼容的 fork，已授权本应用）
- [Termux](https://github.com/termux/termux-app) 0.118+（应用签名的「Termux 应用」版本）
- 权限：`com.termux.permission.RUN_COMMAND`（需 pm grant）、`MANAGE_EXTERNAL_STORAGE`（结果目录/镜像文件）、「使用情况访问」（仅轮询兜底用）
- 手机要允许它在后台活着（自启动、后台耗电白名单等）——国产 ROM 尤其

## 目录结构

```
src/com/ys/apptrigger/   App 源码（Java，无 AndroidX）
src/com/ys/kit/          Logs（环形日志 + 文件）、Ui（颜色）
res/                     资源（图标、字符串）
libs/                    Shizuku API/AIDL/Provider 13.1.5
scripts/                 Termux 侧脚本（7 个 mcps-*.sh），放到 ~/ml/ 使用
docs/DESIGN.md           设计文档（架构、状态机、协议、踩过的坑）
build.sh                 打包脚本（aapt2 + javac + d8 + apksigner）
```

## 改成你自己的配置

代码里有几处是作者个人约定，用之前要改：

| 位置 | 内容 | 说明 |
|---|---|---|
| `src/com/ys/apptrigger/TermuxRunner.java` | `HOME` + `/ml/mcps-*.sh` | 你的 Termux 脚本路径 |
| `src/com/ys/apptrigger/ResultScanner.java` | `SHARED_DIR`、`LOG_FILE` | 结果目录 / 镜像文件 / 日志位置（记得 Termux 也能读写） |
| `scripts/mcps-common.sh` | `LOG`、`SHARED_DIR`、`MIRROR`、`LOCK_FILE`、`PORT` | 与上面保持一致 |
| `scripts/mcps-common.sh` 等 | `pgrep -f "python3 .*/test_mcp\.py"`、`/dev/tcp/127.0.0.1/4060` | 换成你服务的进程匹配方式与端口 |
| `scripts/mcps-up.sh` | `nohup python3 "$HOME/test_mcp.py"` | 启动命令，换成你要拉起的服务 |
| `FgUserService.java` | `RIKKA_PKG`、`GEN_SVC_NAME` | 「生成中不收」用的；不想要这套行为可以把相关判断去掉 |
| `AndroidManifest.xml` | `package`、`<queries>` | 包名随意 |

> 说明：`scripts/` 里这 7 个脚本默认配的是作者自己的 `~/ml/test_mcp.py`（一个本地 MCP 服务，监听 4060，7 个工具）——**那个服务不在本仓库里**。脚本里真正通用、能抄的是协议和状态机：flock 串行、`generation` 校验、退出码语义、三条件健康检查；换成你自己的服务时改上面表里那几行即可。

**脚本协议**（设计文档 §5/§6 有完整说明）：

- 脚本收到参数 `[opId, generation]`；flock 串行；读共享目录的 `apptrigger.desired`（三行 `gen=` / `desired=` / `wakeLockMode=`）校验，不符 `exit 4`，镜像坏了 `exit 23`
- 退出码：`0` 成功/就绪、`3` 没在跑、`10` 进程在但未就绪、`12` 还在冷启动、`21` 启动失败、`22` 起超时未就绪、`1` 失败、`4` STALE、`23` 镜像不可用
- 结果文件落在 `SHARED_DIR`：`err-<opId>`（最后写）、`errmsg-`、`exit_code-`、`stdout-`、`stderr-`；`err=-1` 才看 `exit_code`

## 构建与安装

没有 Gradle。`build.sh` 直接调 `aapt2` / `javac` / `d8` / `zipalign` / `apksigner`：

```bash
# 需要：JDK（javac 8 target）、Android build-tools（aapt2、zipalign、apksigner；d8 一般和 build-tools 一起）
#       android.jar（platform 35）
# 没有的话用 Android Studio 的 SDK Manager 装，或命令行：
#   sdkmanager "platforms;android-35" "build-tools;35.0.0"
export ANDROID_JAR=/path/to/android-35/android.jar
export AAPT2=/path/to/aapt2
# 可选：签名（不设就只产 unsigned.apk）
export KEYSTORE=/path/to/your.p12 ALIAS=xxx KPASS=xxx
bash build.sh                       # → out/apptrigger.apk
```

安装（手机本地 / adb 均可）：

```bash
adb install -r out/apptrigger.apk
adb shell pm grant com.ys.apptrigger com.termux.permission.RUN_COMMAND
# 再给：所有文件访问权限（MANAGE_EXTERNAL_STORAGE）、使用情况访问、Shizuku 授权
```

Termux 侧：把 `scripts/mcps-*.sh` 放到 `~/ml/`，`chmod 700`（Termux 的 RUN_COMMAND 要求脚本可执行）；Termux 里 `allow-external-apps` 相关设置按官方 wiki 配好。

## 文档

- [`docs/DESIGN.md`](docs/DESIGN.md)：完整设计（架构、状态机、回执协议、脚本退出码、时间预算、熄屏/亮屏语义、事件通道，以及实测踩过的坑）。**文中路径和包名是作者机器上的约定**，看规则就好。

## 已知限制

- 只在 vivo / Android 16 上测过；不同 ROM 的后台策略、`logcat -T` 行为可能不同（本机近几十秒的 `-T` 会 `Unexpected EOF`，已在代码里绕开）
- Shizuku UserService 单独死亡时不会自动重连（只置 `connected=false`），这是已知待办
- 「生成中不收」是 RikkaHub 专属逻辑；别的 App 没有对应前台服务，不影响主流程
- 界面与文档都是中文

## License

本仓库自家代码 MIT，见 [LICENSE](LICENSE)。

`libs/` 下的三个 Shizuku jar（`shizuku-api` / `shizuku-aidl` / `shizuku-provider` 13.1.5）来自
[RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)，采用 Apache License 2.0，
见 [libs/NOTICE](libs/NOTICE) 和 [libs/LICENSE-APACHE-2.0](libs/LICENSE-APACHE-2.0)。
