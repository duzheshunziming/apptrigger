#!/data/data/com.termux/files/usr/bin/bash
# apptrigger v0.20：宽限 = -1（只拉不停）用：不碰唤醒锁；超过 MAX_AGE 会换一个新进程
# 参数：$1=opId  $2=generation
# 退出码同 mcps-up.sh（含 12 STARTING）
TAG=up-nolock
. "$HOME/ml/mcps-common.sh"
OPID="${1:-}"; AGEN="${2:-}"

lock_acquire
read_and_validate UP UNLOCKED
set_body_deadline 6000   # uvicorn 冷启动实测 ~3s，慢时 8~10s；总时长仍被 8s 硬顶兜住
MAX_AGE=1800

pid=$(pgrep_mcps | head -1)
if [ -n "$pid" ]; then
    age=$(proc_age "$pid")
    if [ -n "$age" ] && [ "$age" -lt "$MAX_AGE" ]; then
        # 已在运行分支：只判 pgrep + TCP
        if tcp_ok; then
            logx "已在运行 ${age}s 且健康，跳过（无锁模式）"
            exit 0
        fi
        if [ -n "$age" ] && [ "$age" -lt "$PROTECT_AGE" ]; then
            logx "进程 pid=$pid 年龄 ${age}s < ${PROTECT_AGE}s 且 TCP 不通 → 还在启动（STARTING），不杀"
            exit 12
        fi
        logx "已运行 ${age}s 但 TCP 不通 → 清理后重启（无锁模式）"
    else
        logx "已运行 ${age:-?}s，超过 ${MAX_AGE}s → 换新（无锁模式）"
    fi
    if ! stop_python; then
        logx "清理失败，进程还在 → PROCESS_PRESENT"
        exit 10
    fi
fi

if [ -f "$LOG" ]; then off=$(wc -c < "$LOG"); else off=0; fi
# 9>&-：别让后台 python 继承 flock 的 fd 9，不然锁会被一直占着（后续脚本全超时）
nohup python3 "$HOME/test_mcp.py" >> "$LOG" 2>&1 9>&- &
newpid=$!
logx "已启动 pid=$newpid（无唤醒锁模式），等健康检查"

wait_ready_new "$newpid" "$off"
rc=$?
if [ "$rc" = 0 ]; then
    logx "启动成功（无锁模式）"
    exit 0
elif [ "$rc" = 2 ]; then
    logx "进程启动后立刻退出 → START_FAILED"
    exit 21
else
    logx "超时未就绪 → START_TIMEOUT"
    exit 22
fi
