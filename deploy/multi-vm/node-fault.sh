#!/bin/sh
# E5 fault injector that runs ON THE TARGET VM (vm-3), as root (sudo).
#   node-fault.sh crash                         # E5a: abrupt kernel reset (sysrq 'b': no sync, no shutdown) -> VM reboots
#   node-fault.sh partition <hold_s> <ip>...    # E5b: drop all traffic to/from the peer VMs (SSH kept), self-heals after hold_s
#   node-fault.sh heal                          #      remove the partition now
#   node-fault.sh agent-stop | agent-start      # E5c: only the DSMon agent of this node
# Every action appends "<action> <epoch>" to $LOG so the runner can read the exact heal time afterwards.
set -u
LOG=/var/log/dsmon-node-fault.log
AGENT=${AGENT:-dsmon-agent-node-3}
TAG=dsmon-part
now() { date +%s.%N; }

drop_tagged() {
  for ch in INPUT OUTPUT; do
    while iptables -S "$ch" | grep -q -- "$TAG"; do
      rule=$(iptables -S "$ch" | grep -- "$TAG" | head -1 | sed 's/^-A /-D /')
      # shellcheck disable=SC2086
      iptables $rule || break
    done
  done
}

case "${1:-}" in
  crash)
    echo 1 > /proc/sys/kernel/sysrq
    echo "crash $(now)" >> "$LOG"; sync
    # detach so the SSH session that started us can return before the machine disappears
    nohup sh -c 'sleep 0.5; echo b > /proc/sysrq-trigger' >/dev/null 2>&1 &
    echo "crash scheduled"
    ;;
  partition)
    hold=$2; shift 2
    drop_tagged
    for ip in "$@"; do
      iptables -I INPUT  -s "$ip" -m comment --comment "$TAG" -j DROP
      iptables -I OUTPUT -d "$ip" -m comment --comment "$TAG" -j DROP
    done
    # management plane stays reachable (inserted last = evaluated first)
    iptables -I INPUT  -p tcp --dport 22 -m comment --comment "$TAG" -j ACCEPT
    iptables -I OUTPUT -p tcp --sport 22 -m comment --comment "$TAG" -j ACCEPT
    echo "partition $(now)" >> "$LOG"
    # safety net: heal even if the runner dies
    nohup sh -c "sleep $hold; '$0' heal" >/dev/null 2>&1 &
    echo "partitioned from $* for ${hold}s"
    ;;
  heal)
    drop_tagged
    echo "heal $(now)" >> "$LOG"
    echo "healed"
    ;;
  agent-stop)
    docker stop -t 1 "$AGENT" >/dev/null && echo "agent-stop $(now)" >> "$LOG" && echo "stopped $AGENT"
    ;;
  agent-start)
    docker start "$AGENT" >/dev/null && echo "agent-start $(now)" >> "$LOG" && echo "started $AGENT"
    ;;
  last)
    tail -n "${2:-5}" "$LOG"
    ;;
  *)
    echo "usage: $0 crash | partition <hold_s> <ip>... | heal | agent-stop | agent-start | last [n]" >&2; exit 2
    ;;
esac
