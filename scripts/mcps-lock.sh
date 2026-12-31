#!/data/data/com.termux/files/usr/bin/bash
# apptrigger v0.16：拿唤醒锁（维护操作；校验 generation + wakeLockMode=LOCKED）
# 参数：$1=opId  $2=generation
# 退出码：0 成功；1 失败；4 STALE；23 镜像不可用
TAG=lock
. "$HOME/ml/mcps-common.sh"
OPID="${1:-}"; AGEN="${2:-}"

lock_acquire
read_and_validate - LOCKED
set_body_deadline 2000

if termux-wake-lock >> "$LOG" 2>&1; then
    lock_state_write "$AGEN" true
    logx "唤醒锁已拿（锁状态文件 gen=$AGEN locked=true）"
    exit 0
else
    logx "termux-wake-lock 失败 → FAILED"
    exit 1
fi
