#!/usr/bin/env bash
set -eu

cg=/sys/fs/cgroup
if [ -r "$cg/memory.max" ]; then
    memory=$(cat "$cg/memory.max")
    swap=$(cat "$cg/memory.swap.max")
    read -r quota period < "$cg/cpu.max"
    peak="$cg/memory.peak"
    oom="$cg/memory.events"
else
    memory=$(cat "$cg/memory/memory.limit_in_bytes")
    memory_and_swap=$(cat "$cg/memory/memory.memsw.limit_in_bytes")
    swap=$((memory_and_swap - memory))
    quota=$(cat "$cg/cpu/cpu.cfs_quota_us")
    period=$(cat "$cg/cpu/cpu.cfs_period_us")
    peak="$cg/memory/memory.max_usage_in_bytes"
    oom="$cg/memory/memory.oom_control"
fi

printf 'memory_bytes=%s\nswap_bytes=%s\ncpu_quota=%s\ncpu_period=%s\n' \
    "$memory" "$swap" "$quota" "$period" > /job/limits.next
if [[ -n "${4:-}" ]]; then
    if [[ "${PYTHONHASHSEED:-}" != "$4" ]]; then
        echo "Unexpected Viper PYTHONHASHSEED" >&2
        exit 1
    fi
    printf 'viper_hash_seed=%s\n' "$PYTHONHASHSEED" >> /job/limits.next
fi
mv /job/limits.next /job/limits.txt
if [[ "$memory" != "$3" || "$swap" != 0 || "$quota" == max ]] || (( quota != $1 * period )); then
    echo "The cgroup does not match the requested experiment budget" >&2
    exit 1
fi

oom_counter() {
    if [ -r "$cg/memory.events" ]; then
        awk '$1 == "oom_kill" {print $2}' "$cg/memory.events" 2>/dev/null || true
    elif [ -r "$oom" ]; then
        awk '$1 == "oom_kill" {print $2}' "$oom" 2>/dev/null || true
    fi
}

oom_before=$(oom_counter)
status=0
java "-XX:ActiveProcessorCount=$1" -XX:MaxRAMPercentage=75 -jar "$2" /job/check.properties || status=$?

# Telemetry collection must never override Java's real exit status, even when counters are absent.
: > /job/usage.next
if [ -r "$peak" ]; then
    printf 'peak_bytes=%s\n' "$(cat "$peak" 2>/dev/null || echo 0)" >> /job/usage.next || true
fi
if [ -r "$cg/cpu.stat" ]; then
    awk '$1 == "usage_usec" {printf "cpu_ms=%.0f\n", $2 / 1000}' "$cg/cpu.stat" >> /job/usage.next 2>/dev/null || true
elif [ -r "$cg/cpuacct/cpuacct.usage" ]; then
    awk '{printf "cpu_ms=%.0f\n", $1 / 1000000}' "$cg/cpuacct/cpuacct.usage" >> /job/usage.next 2>/dev/null || true
fi
oom_after=$(oom_counter)
if [ -n "$oom_after" ]; then
    base=${oom_before:-0}
    printf 'oom_kill=%s\noom_counter_available=1\n' "$((oom_after - base))" >> /job/usage.next
else
    printf 'oom_counter_available=0\n' >> /job/usage.next
fi
# Jobs run in a dedicated per-job container cgroup; flag shared cgroups explicitly (0 = shared).
printf 'cgroup_exclusive=1\n' >> /job/usage.next
mv /job/usage.next /job/usage.txt
exit "$status"
