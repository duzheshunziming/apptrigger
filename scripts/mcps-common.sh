#!/data/data/com.termux/files/usr/bin/bash
# apptrigger v0.16 脚本公共部分：flock、读镜像、校验（DESIGN §4.6 / §6.3）
# 由 mcps-*.sh source；不要直接执行。
# 约束：整脚本总上限 ≤ 8s（含 flock 等待）；各脚本本体用 set_body_deadline 再收紧。

LOG="$HOME/ml/mcps.log"
SHARED_DIR="/storage/emulated/0/Download/ys/ml/pi_result"
MIRROR="$SHARED_DIR/apptrigger.desired"
LOCK_FILE="$HOME/ml/.mcps.lock"
LOCK_STATE="$HOME/ml/.wakelock.state"
PORT=4060

START_MS=$(date +%s%3N)
SCRIPT_DEADLINE_MS=$((START_MS + 8000))
BODY_DEADLINE=$SCRIPT_DEADLINE_MS

ts() { date '+%F %T'; }
log() { echo "$(ts) $*" >> "$LOG" 2>&1; }
logx() { log "[$TAG] $* op=${OPID:-?} gen=${AGEN:-?}"; }
now_ms() { date +%s%3N; }

# 进程年龄（秒）；拿不到输出空。PID 被重用时年龄偏小，只会让保护期多等一轮，不会误杀。
proc_age() { ps -o etimes= -p "$1" 2>/dev/null | tr -d ' '; }

# 启动保护期（v0.20）：进程年龄小于这个秒数、TCP 又还不通时，当作还在冷启动，不杀
PROTECT_AGE=25

# 唤醒锁状态文件（v0.20）：记录「某次 gen 的锁已经拿到」，让 up 不再重复调 termux-wake-lock。
# 只在 flock 临界区内读写（所有脚本都在 lock_acquire 之后才走到这里）。
# 格式两行：gen=<generation> / locked=true|false；原子写（临时文件 → rename）。
lock_state_write() {   # $1=generation  $2=true|false
    local tmp="${LOCK_STATE}.tmp.$$"
    printf 'gen=%s\nlocked=%s\n' "$1" "$2" > "$tmp" 2>/dev/null || { rm -f "$tmp"; return 1; }
    mv -f "$tmp" "$LOCK_STATE" 2>/dev/null || { rm -f "$tmp"; return 1; }
    return 0
}

# 锁状态文件说「gen 匹配且 locked=true」才返回 0
lock_state_is_held() {   # $1=generation（命令参数携带的那个）
    [ -f "$LOCK_STATE" ] || return 1
    local line lg="" ll=""
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            gen=*) lg="${line#gen=}" ;;
            locked=*) ll="${line#locked=}" ;;
        esac
    done < "$LOCK_STATE"
    [ "$lg" = "$1" ] && [ "$ll" = "true" ]
}

# 取锁：flock 等待 ≤3s（且不超过整脚本剩余时间）；整段执行期持锁（fd 9）
lock_acquire() {
    exec 9>"$LOCK_FILE" || { log "[$TAG] 打不开锁文件 $LOCK_FILE"; exit 1; }
    local left wait_s
    left=$((SCRIPT_DEADLINE_MS - $(now_ms)))
    if [ "$left" -le 0 ]; then
        logx "取锁前已超总时限 → FAILED"
        exit 1
    fi
    wait_s=$((left / 1000))
    [ "$wait_s" -gt 3 ] && wait_s=3
    if ! flock -w "$wait_s" 9; then
        logx "flock 等待超时（${wait_s}s）→ FAILED"
        exit 1
    fi
}

# 锁定本体时限：min(脚本起点+6s, 现在+limit)
set_body_deadline() {
    local limit="$1" dl
    dl=$(( $(now_ms) + limit ))
    [ "$dl" -gt "$SCRIPT_DEADLINE_MS" ] && dl=$SCRIPT_DEADLINE_MS
    BODY_DEADLINE=$dl
}

# 读镜像 + 校验（必须已设 OPID / AGEN）。
# $1 = 期望 desired（UP/DOWN/- 表示不限制）
# $2 = 期望 wakeLockMode（LOCKED/UNLOCKED/- 表示不限制）
# 校验不通过 exit 4 (STALE)；镜像缺失/格式坏 exit 23 (STATE_UNAVAILABLE, fail-closed)
read_and_validate() {
    local want_desired="$1" want_mode="$2" line
    if [ -z "$OPID" ] || [ -z "$AGEN" ]; then
        log "[$TAG] 参数缺失 op='$OPID' gen='$AGEN' → STALE"
        exit 4
    fi
    case "$AGEN" in
        ''|*[!0-9]*) log "[$TAG] gen 参数不是数字: '$AGEN' op=$OPID → STALE"; exit 4 ;;
    esac
    if [ ! -f "$MIRROR" ] || [ ! -r "$MIRROR" ]; then
        log "[$TAG] 镜像缺失/读不到: $MIRROR op=$OPID → STATE_UNAVAILABLE"
        exit 23
    fi
    MGEN=""; MDESIRED=""; MMODE=""
    while IFS= read -r line || [ -n "$line" ]; do
        line="${line%$'\r'}"
        case "$line" in
            gen=*) MGEN="${line#gen=}" ;;
            desired=*) MDESIRED="${line#desired=}" ;;
            wakeLockMode=*) MMODE="${line#wakeLockMode=}" ;;
        esac
    done < "$MIRROR"
    case "$MGEN" in
        ''|*[!0-9]*) log "[$TAG] 镜像 gen 格式不对: '$MGEN' op=$OPID → STATE_UNAVAILABLE"; exit 23 ;;
    esac
    case "$MDESIRED" in
        UP|DOWN) ;;
        *) log "[$TAG] 镜像 desired 格式不对: '$MDESIRED' op=$OPID → STATE_UNAVAILABLE"; exit 23 ;;
    esac
    case "$MMODE" in
        LOCKED|UNLOCKED) ;;
        *) log "[$TAG] 镜像 wakeLockMode 格式不对: '$MMODE' op=$OPID → STATE_UNAVAILABLE"; exit 23 ;;
    esac

    if [ "$AGEN" != "$MGEN" ]; then
        log "[$TAG] STALE gen 不匹配（参数 $AGEN ≠ 镜像 $MGEN）op=$OPID 未执行"
        exit 4
    fi
    if [ "$want_desired" != "-" ] && [ "$MDESIRED" != "$want_desired" ]; then
        log "[$TAG] STALE desired=$MDESIRED ≠ $want_desired op=$OPID gen=$AGEN 未执行"
        exit 4
    fi
    if [ "$want_mode" != "-" ] && [ "$MMODE" != "$want_mode" ]; then
        log "[$TAG] STALE wakeLockMode=$MMODE ≠ $want_mode op=$OPID gen=$AGEN 未执行"
        exit 4
    fi
}

# TCP connect 127.0.0.1:4060（ss / /proc/net/tcp 在这台机器上 Permission denied，见 DESIGN §6.6）
tcp_ok() {
    timeout 1 bash -c 'exec 3<>/dev/tcp/127.0.0.1/4060' >/dev/null 2>&1
}

pgrep_mcps() {
    pgrep -f "python3 .*/test_mcp\.py" 2>/dev/null
}

# 停掉 python（先 TERM 再 KILL；有上限，看 BODY_DEADLINE）；确认没了返回 0，还有残留返回 1
stop_python() {
    pgrep_mcps >/dev/null 2>&1 || return 0
    pkill -TERM -f "python3 .*/test_mcp\.py" 2>/dev/null
    local i
    for i in 1 2 3 4 5; do
        sleep 0.1
        pgrep_mcps >/dev/null 2>&1 || return 0
        [ "$(now_ms)" -ge "$BODY_DEADLINE" ] && break
    done
    pkill -9 -f "python3 .*/test_mcp\.py" 2>/dev/null
    for i in 1 2 3 4 5; do
        sleep 0.1
        pgrep_mcps >/dev/null 2>&1 || return 0
        [ "$(now_ms)" -ge "$BODY_DEADLINE" ] && break
    done
    pgrep_mcps >/dev/null 2>&1 && return 1
    return 0
}

# 新起的进程要三条件：进程在 + TCP 通 + 本次启动后 mcps.log 出现 uvicorn marker
# $1 = 新进程 pid  $2 = 启动前日志字节偏移
# 返回：0 就绪；1 超时（进程还在）；2 进程已退出
wait_ready_new() {
    local pid="$1" off="$2"
    while :; do
        kill -0 "$pid" 2>/dev/null || return 2
        if tcp_ok && tail -c +$((off + 1)) "$LOG" 2>/dev/null \
                | grep -q "Uvicorn running on http://127.0.0.1:4060"; then
            return 0
        fi
        [ "$(now_ms)" -ge "$BODY_DEADLINE" ] && break
        sleep 0.2
    done
    kill -0 "$pid" 2>/dev/null && return 1 || return 2
}
