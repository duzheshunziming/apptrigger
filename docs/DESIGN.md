# apptrigger v0.20 设计文档（整合版）

- 记录时间：2026-12-31
- 现状版本：v0.20 / 1533（装机中）
- 来源：v0.16 定稿的设计文档 ＋ v0.17～v0.20 的全部改动（v0.16 原文是作者本地历史，未随仓库发布）
- 说明：**文中出现的路径/包名/目录是作者机器上的约定**（如 `~/ml/`、`/storage/emulated/0/Download/ys/ml/`、`me.rerere.rikkahub`），规则本身是通用的，用之前按 README「改成你自己的配置」改掉即可
- 原则：只写经过验证或有明确依据的东西；未验证的标【观察】

---

## 0. 它是什么

自己用的小安卓应用（包名 `com.ys.apptrigger`）：检测前台 App（目标 = RikkaHub），进入时通过 Termux 的 `RUN_COMMAND` 拉起一个 Python 服务（`~/test_mcp.py`，监听 127.0.0.1:4060），离开满宽限（默认 5 分钟）后收掉。不开无障碍。

- **目标 A（可靠性）**：最终收敛到正确的期望状态——允许命令重复执行、回执迟到、进程重建。
- **目标 B（12:57 根因）**：Termux 为什么偶尔没执行 RUN_COMMAND。与 A 独立，仍没结论（挂了任务/Intent 丢了就没送到）。

核心原则：**不是让每条命令恰好执行一次，而是让系统在重复、延迟、重建等情况下最终收敛到正确的期望状态。**

---

## 1. 已验证事实（地基）

| 事实 | 备注 |
|---|---|
| Termux 0.118.3 支持 `RUN_COMMAND_RESULT_DIRECTORY` 分文件回执；`err` 最后写、`err=-1` 成功、`err=0` 取消 | Spike 2；后台也写，脚本结束约 1.1s 后落盘 |
| PendingIntent 广播/服务在后台被 defer，作废 | Spike 1 |
| 读共享目录需 `MANAGE_EXTERNAL_STORAGE`（重装 APK 会重置） | Spike 2/2.5 |
| 白名单 + 前台服务下 FUSE 上 FileObserver 能跨 App 收事件，延迟 6~8ms | Spike 3（v0.17 起回执主通道） |
| 同一条件下 `ss -ltn`、读 `/proc/net/tcp` Permission denied；`timeout 1 bash -c 'exec 3<>/dev/tcp/127.0.0.1/4060'` 可用 | v0.16 实测 |
| `ps -o etimes=` 在 Termux 可用（进程年龄） | v0.20 实测 |
| `logcat -b events` 在 Shizuku 的 shell 身份下可读，事件有 `wm_set_resumed_activity`、`am_foreground_service_start/stop` | v0.16/v0.18 |
| `logcat -T` 支持 `MM-DD hh:mm:ss.mmm` / `YYYY-MM-DD hh:mm:ss.mmm` / `sssss.mmm`（epoch）且不隐含 `-d` | `logcat --help`（v0.20） |
| **本机坑**：`logcat -T` 取「当前或近几十秒」的时间会立刻 `Unexpected EOF`（offset 0~25s 全失败，≥30s 稳定） | v0.20 实测；所以 -T 只在连接前 30 秒处当起点 |
| RikkaHub 生成期间跑 `me.rerere.rikkahub/.service.ChatGenerationForegroundService`（整个 agent 工具循环算一个 job） | v0.18 依据 |

---

## 2. 总体架构

```
[WatchService（事件入口 + 计时 + 通知）]
   Shizuku 事件 / 亮灭屏 / 熄屏闹钟 / 生成上限闹钟 / 设置变化 / 服务生命周期 / ResultWatcher
        ▼
[CommandCoordinator（状态机全部逻辑）]
   desired · phase · generation · pendingOp 串行 · 重试链 · ERROR 重试链 · reconcile()
        │
   ┌────┴──────────────┬────────────────┬───────────────┐
   ▼                   ▼                ▼               ▼
TermuxRunner       ResultScanner    ResultWatcher   OperationJournal
   ▼                   │                │
Termux 脚本（flock + generation 校验 + 自超时 + 结果文件）
   ▼
pi_result/ 结果文件 ＋ apptrigger.desired 镜像
```

- `ShizukuFg` / `FgUserService`：事件通道（logcat 读前台变化 + 生成状态），见 §8
- 状态机全在 `CommandCoordinator`；`WatchService` 只管事件、计时（awayAt / 闹钟）和通知文案
- **文件当数据层，FileObserver / 回调只当通知层**：通知重复或丢一次都不影响数据，通知只负责叫 App 重扫目录

---

## 3. 状态与持久化

### 3.1 三个维度 + generation

- `desired`: `UP` | `DOWN` —— 期望服务处于什么状态
- `wakeLockMode`: `LOCKED` | `UNLOCKED` —— 政策要求的唤醒锁模式（由宽限推导：`grace ≥ 0 → LOCKED`，`grace = -1 → UNLOCKED`），不是实际持锁状态
- `phase`: `STOPPED` | `STARTING` | `RUNNING` | `STOPPING` | `UNKNOWN` | `ERROR` —— 实际状态
- `generation`：**期望配置版本号**，desired 或 wakeLockMode 任一变化 +1（持久化）

**phase 语义**

| phase | 含义 |
|---|---|
| STOPPED | 确认服务已停 |
| STARTING | **服务启动或就绪确认尚未完成**：可以有一条在途 up 命令，也可以是 python 已拉起、健康检查尚未通过（v0.20 起的定义） |
| RUNNING | up 确认可用（三条件）或 status 确认健康 |
| STOPPING | 有一条在途 down 命令 |
| UNKNOWN | 状态未确认。**不推断为已停，也不推断为失败** |
| ERROR | up/down 的 4 次重试链用完。由独立的 ERROR 重试链恢复（§10），或目标 App 重新进前台复位 |

`desired` 与 `phase` 独立：`desired=UP + phase=STARTING/ERROR`、`desired=DOWN + phase=STOPPING` 都合法。

### 3.2 操作标识

- `baseId = UUID`；`opId = "<kind>-<baseId>-a<attempt>"`；kind ∈ `up|down|status|lock|unlock`
- attempt 从 1 开始，重试换新 attempt（新 opId）但沿用同一 baseId（同一逻辑操作）

### 3.3 Operation Journal（持久化）

- 存储：独立 SharedPreferences `state`（entries 为 JSON 字符串数组），关键顺序处 `commit()` 同步落盘
- Entry：`baseId / opId / kind / attempt / dispatchTime / status / exitCode(可选) / updatedAt`
- status：`CREATED → DISPATCHED → COMPLETED → PROCESSED`，另有 `SUPERSEDED`
- 顺序：创建 CREATED → 发前 DISPATCHED（记 dispatchTime）→ 发 `startService` → 收到回执 COMPLETED(+exitCode) → 状态转换 → PROCESSED → **最后**删结果文件
- 另存：`desired / wakeLockMode / generation`（权威）、重试链 `retry`、v0.20 新增的 `errorRetry`（ERROR 重试计划）
- 清理：PROCESSED/SUPERSEDED 超 24h 且总数 >50 才清；未 PROCESSED 永不因数量删

**重建恢复**：phase=UNKNOWN；CREATED → SUPERSEDED；COMPLETED 补走状态处理；DISPATCHED 无回执 → SUPERSEDED 交给 reconcile；重建镜像；恢复重试链 / ERROR 计划；scanNow 补读；reconcile。

### 3.4 权威与镜像

- 权威：`state` prefs 里的 desired / wakeLockMode / generation
- 镜像：`/storage/emulated/0/Download/ys/ml/pi_result/apptrigger.desired`，三行纯文本 `gen=` / `desired=` / `wakeLockMode=`，tmp→rename 原子写
- 变化顺序：prefs commit → 写镜像 → 确认成功 → 才允许发命令；写不了镜像不发命令（reconcile 兜底重写）
- 重建时无条件按权威重写镜像

---

## 4. 状态机

### 4.1 主要转换

| 事件 | 条件 | 新 phase | 动作 |
|---|---|---|---|
| 目标 App 进前台 | STOPPED / UNKNOWN / ERROR | STARTING | desired=UP（变化则 gen+1 写镜像）；发 up（ERROR 复位限速 10s，并清 ERROR 计划） |
| 目标 App 进前台 | RUNNING | RUNNING | 无 |
| 目标 App 进前台 | STARTING / STOPPING | 不变 | 只记 desired=UP，不并发发命令 |
| 非目标前台 | RUNNING，宽限未到 | RUNNING | 记 awayAt / 倒计时 |
| 非目标前台 | RUNNING，宽限到 | STOPPING | 走 requestDown → desired=DOWN → 发 down |
| 熄屏 | grace≥0，非只拉不停 | 不变 | 见 §7 |
| 熄屏宽限到点 | — | — | 走 requestDown（生成中则等，§9） |
| up 回执 0 | — | RUNNING（desired=UP）/ UNKNOWN（desired=DOWN） | 清重试链与 ERROR 计划 |
| up 回执 **12 / 22** | — | **保持 STARTING** | 推进 attempt、5/15/60 退避、下次 up 再确认（v0.20） |
| up 回执 21 / 其他失败 / 超时 | — | UNKNOWN | 退避重试（同一条链） |
| down 回执 0 | — | STOPPED（desired=DOWN） | — |
| down 失败 / 超时 | — | UNKNOWN | 退避重试 |
| 回执 4（STALE） | — | UNKNOWN | 视为未执行 → reconcile |
| 回执 23（镜像不可用） | — | 同失败 | fail-closed |
| 重试用完（4 次） | — | ERROR | 写 `errorRetry`（count=0, nextAt=now+60s, gen）→ 排闹钟 |
| ERROR 重试到点 | gen 一致 | UNKNOWN | 先落盘「已消费」（count+1、下一 nextAt）再发命令（§10） |
| status 回执 | — | 0→RUNNING / 3→STOPPED / 10→UNKNOWN（进程在未就绪）/ 其他→UNKNOWN | — |
| 服务重建 | — | UNKNOWN | §3.3 恢复流程 |
| 改宽限 / 目标 | — | 不变 | 重算 wakeLockMode；若变则 gen+1、写镜像；wakeLock 补偿 + reconcile |
| 闹钟到点（见 §7/§9） | — | — | requestDown 或 生成上限强制 down |

### 4.2 reconcile()

```
pending != null → 排 opMaxLife 闹钟，返回
phase == ERROR → 有 errorRetry 就查是否到点（到点先落盘再 phase=UNKNOWN），否则补一份；仍 ERROR 就排下一次闹钟返回
retry 未到时间 → 排定时器返回
镜像没写好 → 重写，写不了返回
需要 WakeLock 补偿且过了 30s 限速 → 发 lock / unlock，返回
desired == UP：STOPPED / UNKNOWN → 发 up（按 wakeLockMode 选 up / up-nolock）
desired == DOWN：RUNNING / UNKNOWN → 发 down
```

### 4.3 在途操作串行

- 同时至多一个 pendingOp（含 lock/unlock/status）；在途期间期望变化只记录，不并发第二条命令
- 超时 / SUPERSEDED 不等于操作结束：迟到回执按 §5.4 处理，不覆盖新 pendingOp

### 4.4 WakeLock 补偿

- 内存标志 `wakeLockSatisfied`，服务重建后置 false
- 判定：`LOCKED && !satisfied && desired=UP` → 发 lock；`UNLOCKED && !satisfied` → 发 unlock（幂等）；`desired=DOWN` 不补锁
- 失败（1/超时/STALE/23）：不改 phase，satisfied 保持 false，下一次 reconcile 再补（两次尝试间隔 ≥30s）
- v0.20：lock 成功后写锁状态文件（§6.5），之后的 up 看到它跳过 `termux-wake-lock`

---

## 5. 回执协议

### 5.1 发送（TermuxRunner）

extras：`RUN_COMMAND_PATH`（按 kind 选脚本）/ `WORKDIR` / `BACKGROUND=true` / `ARGUMENTS=[opId, generation]` / `RESULT_DIRECTORY` / `RESULT_SINGLE_FILE=false` / `RESULT_FILES_SUFFIX="-<opId>"`；不传 PENDING_INTENT。

### 5.2 结果文件

`err-<opId>`（最后写）、`errmsg-<opId>`、`exit_code-<opId>`、`stdout-<opId>`、`stderr-<opId>`。

- Termux 写 err 时先写临时文件 `err-<yyyy-MM-dd_HH.mm.ss.SSS>-<suffix>` 再 rename → `ResultScanner` 必须按前缀 `^\d{4}-\d{2}-\d{2}_\d{2}\.\d{2}\.\d{2}\.\d{3}-` 跳过临时文件（v0.19）
- `err` 语义：`-1` 正常看 exit_code；`0` 取消 → 失败/UNKNOWN；其它 → Termux 内部错误 → UNKNOWN
- **err 存在但 exit_code 缺失 → 不得判成功**
- 处理顺序：读完整文件 → journal COMPLETED → 状态转换 → PROCESSED → **最后**删文件

### 5.3 三层语义

L1 请求已发出（startService 无异常，不作依据）→ L2 脚本执行完（拿到 exit_code，仍不等于服务好）→ L3 服务确认就绪（up 的 0）。只有 L3 进 RUNNING。

### 5.4 迟到 / 重复

- 重复（PROCESSED）→ 忽略并删文件
- 迟到（opId ≠ pendingOp）：入 journal；在途则有待其完成不受影响；无在途则按回执保守校正（不改 desired）；然后 reconcile

---

## 6. Termux 脚本（`~/ml/`）

`mcps-common.sh` + `mcps-up.sh` / `mcps-up-nolock.sh` / `mcps-down.sh` / `mcps-status.sh` / `mcps-lock.sh` / `mcps-unlock.sh`

### 6.1 退出码

| 码 | 名字 | 含义 |
|---|---|---|
| 0 | OK / READY | up：三条件确认可用；down：确认已停；status：运行且健康 |
| 3 | STOPPED | status：没在跑 |
| 10 | PROCESS_PRESENT | 进程在但未确认健康，且清理/重启也没成功；status：进程在但 TCP 不通 |
| **12** | **STARTING** | v0.20：进程在、年龄 <25s 且 TCP 不通 → 还在冷启动，不杀 |
| 21 | START_FAILED | up：拉起后进程自己退了 |
| 22 | START_TIMEOUT | up：本次刚起的进程到点未就绪（必然是 25s 内的新进程，与 12 同义） |
| 1 | FAILED | 其他失败（down 杀不掉等） |
| 4 | STALE | 校验不通过（gen/desired/wakeLockMode 不符），未执行 |
| 23 | STATE_UNAVAILABLE | 镜像缺失/读不出/格式坏，fail-closed |

### 6.2 骨架

所有脚本：`lock_acquire`（flock，fd 9，等待上限 3s，整段持锁；后台进程 9>&- 防继承）→ 读镜像并校验（按上表）→ 执行本体（自超时）→ exit 退出码。

| 脚本 | gen | desired | wakeLockMode |
|---|---|---|---|
| mcps-up.sh | 一致 | UP | LOCKED |
| mcps-up-nolock.sh | 一致 | UP | UNLOCKED |
| mcps-down.sh | 一致 | DOWN | 不限 |
| mcps-status.sh | 一致 | 不限 | 不限 |
| mcps-lock.sh | 一致 | 不限 | LOCKED |
| mcps-unlock.sh | 一致 | 不限 | UNLOCKED |

### 6.3 时间预算（v0.20）

| 项 | 值 |
|---|---|
| 脚本总上限（含 flock） | 8 秒 |
| flock 等待 | ≤3 秒 |
| up 健康检查 | ≤6 秒 |
| down / status / lock-unlock | 2.5s / 3s / 2s |
| App 回执超时 | 11 秒 |
| 约束 | 本体 + flock ≤ 8s；8s + 固定开销 ≈1.3s < 11s，避免误 SUPERSEDED |

### 6.4 健康检查与启动保护（v0.20）

- 新起进程三条件：`pgrep -f "python3 .*/test_mcp\.py"` 在 + TCP connect 127.0.0.1:4060 通 + 本次启动后 `mcps.log` 出现 `Uvicorn running on http://127.0.0.1:4060`；已在运行分支与 status 只判 pgrep + TCP
- **up 幂等**：不存在则启动；存在且健康 → 0；存在、TCP 不通、年龄 <25s（`PROTECT_AGE`，`ps -o etimes=`）→ 不杀，exit 12；年龄 ≥25s → 清理重启，再走三条件（0 / 21 / 22）
- up-nolock 额外：年龄 ≥1800s（`MAX_AGE`）换新进程

### 6.5 唤醒锁

- 常规：up-nolock 不碰锁；down 无条件 `termux-wake-unlock`；lock/unlock 维护脚本按 §4.4
- v0.20：锁状态文件 `~/.wakelock.state`（`gen=<gen>` + `locked=true|false`，tmp→rename 原子写）
  - 写入时机：`mcps-lock.sh` 真正拿到锁后写 true；`mcps-unlock.sh` / `mcps-down.sh` 放锁后写 false；up 自己拿锁后也写 true
  - 读取：`mcps-up.sh` 读到「gen 与本次命令参数一致且 locked=true」→ 跳过 `termux-wake-lock`（日志仍写「wake-lock 已拿（锁状态文件…跳过）」）；否则照常拿
  - 读、判、写都在 flock 临界区内；App 内存的 `wakeLockSatisfied` 仍是权威

---

## 7. 熄屏 / 亮屏语义

- **熄屏（grace≥0）**：不再查询前台，一律按离开计时——`awayAt` 若 0 取当前时刻，排 `awayAt+宽限` 的 `RTC_WAKEUP` 闹钟（`setAndAllowWhileIdle`），到点走 requestDown；与前台来源是否可用无关
- **v0.20**：熄屏时若 `desired=DOWN` 且 `phase=STOPPED` → 不排宽限闹钟（省掉空响；此前每次熄屏都排）
- **熄屏期间不周期扫描**：回执由目录事件照样收；opMaxLife 由 wakeup 闹钟检查
- **亮屏**：取消熄屏闹钟，不再无条件清 `awayAt`（v0.20；旧版会清零导致宽限重算）。亮屏立即补采样一次：确认回到目标 App → `awayAt=0`；不在 → 保留原倒计时续排
- **亮屏宽限到点但前台来源不可用**（Shizuku 断且轮询关，v0.20）：不 down、保留 awayAt，等下一次可靠前台事件（applyFg 里到期即收）
- **grace=-1（只拉不停）**：desired 一旦 UP 不再转 DOWN；不排闹钟；用 `mcps-up-nolock.sh`；wakeLockMode=UNLOCKED

---

## 8. 事件通道（Shizuku + logcat）

- `ShizukuFg`：绑 Shizuku 的 UserService（`fgwatch`），通过 binder 回调收事件；连上就停轮询，断开回落 3 秒轮询（开关 `pollfallback`，当前关）并补查一次前台
- `FgUserService`（跑在 Shizuku 的 shell 进程，uid 2000，能读 events 日志）：
  - 命令：`/system/bin/logcat -b events -v epoch -T <连接时刻-30s>.000 -s wm_set_resumed_activity am_foreground_service_start am_foreground_service_stop`
  - 读到的行用行首 epoch 与连接时刻比较，早于连接时刻的丢掉（`isHistory()`，v0.20）→ 解决历史重放误触发（曾 3 次误拉起、生成状态假闪）
  - `wm_set_resumed_activity` → 包名 → 事件通道前台变化
  - `am_foreground_service_start/stop` 且组件是 `ChatGenerationForegroundService` → 生成状态（§9）
  - TX_QUERY_GEN：`dumpsys activity services me.rerere.rikkahub` 查一次当前是否生成（初始状态用）
- 初始生成状态防竞态：**先起监听、再查 dumpsys**；dumpsys 回来期间若已收到新事件 → 丢弃 dumpsys 结果
- 生成状态三态 `UNKNOWN / IDLE / GENERATING`；断线 = UNKNOWN，不当 false

---

## 9. 生成中不收（v0.18）

- 目的：RikkaHub 对话还在流式生成 / 工具循环时，宽限到点也别收
- 拦截点：亮屏 awayTask 到期、熄屏宽限闹钟到期，都走 `requestDown()`：若 GENERATING → 进 `pendingDown` 等待，等 stop 事件到再 down（宽限已过立刻 down）；desired 保持 UP
- 保险：40 分钟一次性硬上限闹钟，带 `waitToken` 校验（到点仍 GENERATING 才强制 down）；回到目标 App → 撤销等待；Shizuku 断线 → 收不到 stop，不等了，按老逻辑 down
- 已知边界：等用户审批工具时 RikkaHub 会释放 FGS → 视为结束（重回 App 再拉起，可接受）

---

## 10. 超时与重试

- 回执超时 11s（亮屏计时，熄屏冻结），opMaxLife 90s（Handler + `setAndAllowWhileIdle` 闹钟兜底，不保证准点）
- up/down 重试链：第 1/2/3 次失败后等 5 / 15 / 60 秒（下一 attempt 沿用同一 baseId）；第 4 次失败 → ERROR；desired 改变 → 丢弃旧链
- **ERROR 独立重试链（v0.20）**：每次只试一次，连续失败 1/2/3/4+ 次后等 60 / 120 / 240 / 300 秒（封顶）；进入 RUNNING / STOPPED、目标 App 重新进前台、desired 改变 → 计数清零
  - 进入 ERROR 的同一处把 `errorRetry{count=0, nextAt=now+60s, generation}` commit 进 journal，再排闹钟
  - 到点校验：generation 一致；先落盘「本次已消费」（count+1、下一 nextAt）再发命令；不一致 → 计划作废
  - 描述串显示「ERROR Ns 后自动重试」
- lock/unlock 补偿限速 30s，不占 up/down 重试计数
- 不做周期扫描：兜底扫描只在有在途操作时（4s；监听没挂上 1s）；空闲 30s 扫描是开关（`idlescan`，用户关）

---

## 11. 回执接收：ResultWatcher / ResultScanner

- `ResultWatcher`（FileObserver 盯 `pi_result/`）：只认 CREATE/DELETE/CLOSE_WRITE/MOVED_*/MODIFY/ATTRIB 等，忽略 OPEN/ACCESS（防自激）；20ms 去抖 + 200ms 最小间隔；目录被删/挪走 5s 重挂；v0.18 处理 `IN_IGNORED`（标记未运行 + 5s 重挂 + 补扫）并用**代号**防旧 watcher / 旧重启任务踩新实例；`IN_Q_OVERFLOW` 到不了回调（wd=-1 分发不到），靠兜底扫描
- `ResultScanner`：扫目录、过滤 err 临时文件（v0.19）、解析、删文件（按 §5.2 顺序由 Coordinator 调）
- 扫描触发点：目录事件 / 前台变化 / 亮屏 / 重建 / Shizuku 重连 / wakeup 闹钟 / 兜底定时

---

## 12. 权限与界面

- 权限：`MANAGE_EXTERNAL_STORAGE`（重装 APK 会重置）+ `RUN_COMMAND`（pm grant）；使用情况访问（轮询兜底用）；**通知权限是用户自己关的**，提示走 App 日志 + 界面状态行
- 开机自启 / 后台白名单（vivo 允许后台耗电、deviceidle 白名单）
- 存活：前台服务、不显示最近任务卡片（`excludeFromRecents` + `stopWithTask=false`）、`onTaskRemoved` 2s 自恢复闹钟、JobScheduler 看门狗（开关 `watchdog`，当前关）
- 界面（深色）：Shizuku 通道 / 结果目录权限 / 看门狗 / 轮询兜底 / 空闲扫 / 目录监听（开·关·重启中三态）；
  Shizuku 未连接、结果目录不可读写 → 状态行标红

---

## 13. 已知取舍与不做的事

- 抽象 Unix Socket、localhost socket（targetSdk 37 再说）、termux-am 广播辅助通知：不做
- 回执不改成 JSON / 双阶段 result：exit code 已承载 L2/L3 分层
- 不为了可靠性引入周期轮询：事件驱动；只有事件通道失效时才考虑临时轮询
- SAF 暂不用（保证不了 tmp→rename 原子替换）
- 空闲兜底扫描可关（用户关）；在途兜底扫描不动

## 14. 未解决 / 观察

- **问题 5（观察中）**：Shizuku UserService 单独死亡不会自动重连（只置 connected=false）。将来做：退避重绑 5s/30s/2min/5min、单实例、连接 generation 防旧 binder 回调；区分三类故障（Shizuku 主通道断 / UserService 单独死 / logcat 子进程退出）
- 目标 B（12:57 根因）仍未查
- 小项：UserService 的 logcat 常驻、Logs.add 每条开关文件、`mcps-up.sh` 在「已在运行」判断前拿锁（v0.20 起锁状态文件已能省掉大部分）

---

## 15. 版本历程

| 版本 | 主要内容 |
|---|---|
| v0.16 | 可靠性改造：文件回执 + opId + generation 校验 + 六态 phase + flock + 自超时 + lock/unlock |
| v0.17 | ResultWatcher（FileObserver）做主通知源；空闲 30s 扫描开关；界面开关与三态 |
| v0.18 | 生成中不收（FGS 事件、40 分钟上限、token）；`IN_IGNORED` 重挂 + 代号；界面「目录监听」三态、状态行标红 |
| v0.19 | ResultScanner 跳过 Termux 的 err 临时文件 |
| v0.20 | logcat `-v epoch` + 连接时刻过滤；启动保护期 25s + exit 12/22 保持 STARTING；唤醒锁状态文件；脚本总上限 8s / App 超时 11s；ERROR 独立重试链（60/120/240/300）；亮屏不清 awayAt；亮屏到期但来源不可用不 down；熄屏 DOWN+STOPPED 不排闹钟；onFgEvent 回主线程 |

---

## 附录 A：代码地图与实现细节

### A.1 类与职责（`src/com/ys/apptrigger/`）

| 类 | 干什么 |
|---|---|
| `MainActivity` | 设置界面（A.3），读写 preferences、启停 WatchService、跳系统权限设置 |
| `WatchService` | 前台服务。事件入口 + 计时（`awayAt` / `awayTask` / 熄屏宽限闹钟 / 扫描调度）+ 通知文案 |
| `CommandCoordinator` | 状态机全部逻辑（§3/§4/§10） |
| `OperationJournal` | journal + 权威 desired/wakeLockMode/generation + retry / errorRetry + 写镜像 |
| `ResultScanner` | 扫 `pi_result/`、解析、过滤 err 临时文件、删文件 |
| `ResultWatcher` | FileObserver 通知层（去抖 20ms、最小间隔 200ms、`IN_IGNORED` 5s 重挂 + 代号、状态三态） |
| `TermuxRunner` | 拼 `RUN_COMMAND` intent（§5.1） |
| `ShizukuFg` | 绑 Shizuku UserService；收前台 / 生成事件；初始生成状态查询（先监听后 dumpsys）；断线回轮询 |
| `FgUserService` | 跑在 Shizuku 的 shell 进程里的 Binder（uid 2000）：读 logcat events、`isHistory` 过滤、TX_QUERY_GEN |
| `WatchdogJobService` | JobScheduler 看门狗（JOB_ID 7331，15 分钟，`setPersisted`）；服务不在就拉回来，受 `watchdog` 开关 |
| `DownReceiver` | 熄屏宽限闹钟 → `handleGraceExpired()`；服务实例没了就先写 desired=DOWN + 镜像再拉起服务 |
| `WakeReceiver` | opMaxLife / 重试 / ERROR 定时器的 wakeup 闹钟 → `onWakeupCheck()` |
| `GenCapReceiver` | 生成等待 40 分钟上限闹钟（带 token） |
| `RestartReceiver` | `onTaskRemoved` 后 2 秒的自恢复闹钟 |
| `BootReceiver` | 开机 / 包替换（`MY_PACKAGE_REPLACED`）后拉服务；没选目标 App 不拉 |
| `com.ys.kit`（`~/ml/kit/src/`） | 公共小件：`Logs`（环形日志 + 文件）、`Ui`（颜色 token dp/圆角） |

### A.2 偏好键

- `cfg`（`MainActivity.PREFS`）：`enabled`（启用跟随）、`target`（目标包名）、`grace`（宽限分钟，-1 = 只拉不停）、`watchdog`、`pollfallback`（Shizuku 断时 3s 轮询）、`idlescan`（空闲 30s 兜底扫描）
- `state`（`OperationJournal.PREFS_STATE`）：`desired`、`wakeLockMode`、`generation`、`entries`（journal JSON 数组）、`retry`、`errorRetry`

### A.3 界面

从上到下：标题「应用跟随 / Termux MCP · vX」→

1. **现在**：目标 App / RUN_COMMAND 权限 / 使用情况访问 / 结果目录权限 / 跟随·服务 / Shizuku 通道 / 目录监听（开·关·重启中），外加一行开关汇总（看门狗 / 轮询 / 空闲扫）。Shizuku 未连接、结果目录不可读写 → 标红
2. **目标与宽限**：选目标 App（列表）、手动填包名、宽限 分钟 + 存；提示「-1 = 只拉起、永不收回」
3. **开关**：启用跟随（常驻前台服务）/ 看门狗 / Shizuku 不可用时自动轮询 / 空闲时每 30 秒兜底扫一次
4. **手动做点什么**：测一次 up / 测一次 down / 打开目标 App / 连 Shizuku 通道 / 使用情况访问权限（跳设置）/ 所有文件访问权限（跳设置）
5. **日志（新的在上）**：复制日志 / 清空

外观全走 `Ui`：底色 `#1F1F25`、卡片 `#27272F`、卡片内控件 `#2F2F39`、主文字 `#ECEAF3`、次要 `#918F9A`、强调 `#9CAAFF`、正常 `#7ED6A6`、问题 `#E08C82`、图标底色 `#16161C`；无 AndroidX。

### A.4 日志

- `apptrigger.log`：格式 `MM-dd HH:mm:ss  <内容>`（UTF-8 一行一条），`Logs` 内存环形 500 条 + 文件 append；文件超 512KB 时旧文件改名 `.old` 再重写。位置 `/storage/emulated/0/Download/ys/ml/apptrigger.log`
- `mcps.log`：`YYYY-MM-DD HH:MM:SS [<tag>] <内容> op=<opId> gen=<gen>`（公共函数 `logx`）；位置 `~/ml/mcps.log`
- 界面「日志」卡片读的是内存环形

### A.5 构建环境

- `bash ~/ml/apptrigger/build.sh` 只是壳，真正是 `~/ml/kit/build.sh`（javac + d8 + aapt2 + zipalign + apksigner）
- 工具链 `~/reticle-tc`：`lib/android.jar`（platform 35）、`bin/aapt2`、d8（`LD_LIBRARY_PATH=$TC/bin`）
- 签名：`~/ml/kit/keys/ys.p12` + `key.env`（ys 统一钥匙，不换）
- `VERSION`：第一行 versionName（如 `0.20`），第二行 versionCode（如 `1533`）；只升不降
- minSdk 30 / targetSdk 35；无 AndroidX；依赖 jar 在 `libs/`（Shizuku api/aidl/provider 13.1.5）

### A.6 图标与其它

- 图标：`res/mipmap-*/ic_launcher(_fg)`（自适应图标 `mipmap-anydpi-v26/ic_launcher.xml`），图源 `/Pictures/file_00000000803c82069cd68937509d0f39.png`
- 只显示一个常驻通知（`CH_ID = "watch"`，低重要性）；通知权限被关时通知不可见但服务照跑
