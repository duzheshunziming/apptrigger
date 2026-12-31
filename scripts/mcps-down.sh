#!/data/data/com.termux/files/usr/bin/bash
# apptrigger v0.16：停掉 mcps 服务 + 无条件释放唤醒锁
# 参数：$1=opId  $2=generation
# 退出码：0 确认已停止；1 没杀干净/其它失败；4 STALE；23 镜像不可用
TAG=down
. "$HOME/ml/mcps-common.sh"
OPID="${1:-}"; AGEN="${2:-}"

lock_acquire
read_and_validate DOWN -
set_body_deadline 2500

if pgrep_mcps >/dev/null 2>&1; then
    logx "收到 down，清理进程"
    if stop_python; then
        termux-wake-unlock >> "$LOG" 2>&1
        lock_state_write "$AGEN" false
        logx "已停止并释放唤醒锁（锁状态文件 gen=$AGEN locked=false）"
        exit 0
    else
        termux-wake-unlock >> "$LOG" 2>&1
        lock_state_write "$AGEN" false
        logx "进程没能杀干净 → FAILED"
        exit 1
    fi
else
    termux-wake-unlock >> "$LOG" 2>&1
    lock_state_write "$AGEN" false
    logx "本来就没在跑（确认已停止）并释放唤醒锁（锁状态文件 gen=$AGEN locked=false）"
    exit 0
fi
