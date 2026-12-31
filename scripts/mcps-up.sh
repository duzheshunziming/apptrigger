#!/data/data/com.termux/files/usr/bin/bash
# apptrigger v0.20：确保 mcps 在跑且健康（正常模式 LOCKED）
# 参数：$1=opId  $2=generation
# 退出码：0 确认可用；10 进程在但未健康且清理没成功；12 进程在、年龄<25s 还在冷启动（STARTING）；
#         21 启动失败；22 起了但超时未就绪；4 STALE；23 镜像不可用
TAG=up
. "$HOME/ml/mcps-common.sh"
OPID="${1:-}"; AGEN="${2:-}"

lock_acquire
read_and_validate UP LOCKED
set_body_deadline 6000   # uvicorn 冷启动实测 ~3s，慢时 8~10s；总时长仍被 8s 硬顶兜住

# 唤醒锁：锁状态文件说本 gen 的锁已拿就不再调 termux-wake-lock（省下 1~3s 启动预算）
if lock_state_is_held "$AGEN"; then
    logx "wake-lock 已拿（锁状态文件 gen=$AGEN，跳过 termux-wake-lock）"
else
    termux-wake-lock >> "$LOG" 2>&1
    logx "wake-lock 已拿"
    lock_state_write "$AGEN" true
fi

pid=$(pgrep_mcps | head -1)
if [ -n "$pid" ]; then
    # 已在运行分支：只判 pgrep + TCP（不看日志 marker）
    if tcp_ok; then
        logx "已在运行且健康，跳过"
        exit 0
    fi
    age=$(proc_age "$pid")
    if [ -n "$age" ] && [ "$age" -lt "$PROTECT_AGE" ]; then
        logx "进程 pid=$pid 年龄 ${age}s < ${PROTECT_AGE}s 且 TCP 不通 → 还在启动（STARTING），不杀"
        exit 12
    fi
    logx "进程在但 TCP 不通（pid=$pid 年龄 ${age:-?}s ≥ ${PROTECT_AGE}s）→ 清理后重启"
    if ! stop_python; then
        logx "清理失败，进程还在 → PROCESS_PRESENT"
        exit 10
    fi
fi

if [ -f "$LOG" ]; then off=$(wc -c < "$LOG"); else off=0; fi
# 9>&-：别让后台 python 继承 flock 的 fd 9，不然锁会被一直占着（后续脚本全超时）
nohup python3 "$HOME/test_mcp.py" >> "$LOG" 2>&1 9>&- &
pid=$!
logx "已启动 pid=$pid，等健康检查（进程+TCP+日志 marker）"

wait_ready_new "$pid" "$off"
rc=$?
if [ "$rc" = 0 ]; then
    logx "启动成功：三条件都确认"
    exit 0
elif [ "$rc" = 2 ]; then
    logx "进程启动后立刻退出 → START_FAILED"
    exit 21
else
    logx "超时未就绪（进程仍是刚起的，年龄在保护期内）→ START_TIMEOUT(22)"
    exit 22
fi
