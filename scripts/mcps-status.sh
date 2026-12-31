#!/data/data/com.termux/files/usr/bin/bash
# apptrigger v0.16：查询 mcps 状态（只校验 generation；desired / wakeLockMode 不限制）
# 参数：$1=opId  $2=generation
# 退出码：0 运行且健康；3 没在跑；10 进程在但 TCP 不通；1 其它失败；4 STALE；23 镜像不可用
TAG=status
. "$HOME/ml/mcps-common.sh"
OPID="${1:-}"; AGEN="${2:-}"

lock_acquire
read_and_validate - -
set_body_deadline 3000

if ! pgrep_mcps >/dev/null 2>&1; then
    logx "status：没在跑"
    exit 3
fi
if tcp_ok; then
    logx "status：运行且健康"
    exit 0
fi
logx "status：进程在但 TCP 不通"
exit 10
