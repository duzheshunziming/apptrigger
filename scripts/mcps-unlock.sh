#!/data/data/com.termux/files/usr/bin/bash
# apptrigger v0.16：放唤醒锁（维护操作；只放锁，不停服务；校验 generation + wakeLockMode=UNLOCKED）
# 参数：$1=opId  $2=generation
# 退出码：0 成功；1 失败；4 STALE；23 镜像不可用
TAG=unlock
. "$HOME/ml/mcps-common.sh"
OPID="${1:-}"; AGEN="${2:-}"

lock_acquire
read_and_validate - UNLOCKED
set_body_deadline 2000

if termux-wake-unlock >> "$LOG" 2>&1; then
    lock_state_write "$AGEN" false
    logx "唤醒锁已放（锁状态文件 gen=$AGEN locked=false）"
    exit 0
else
    logx "termux-wake-unlock 失败 → FAILED"
    exit 1
fi
