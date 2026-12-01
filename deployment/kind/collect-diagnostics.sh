#!/usr/bin/env bash
#
# Collect cluster diagnostics into DIAG_DIR/<UTC timestamp>/: node, pod and
# event listings, pod descriptions, container logs of every non-kube-system
# namespace, the kubelet journal of the node, kind's own node-level log export,
# and a check that names the token-rotation stall signature if it is present.
#
# This script must never fail the build: every command is guarded and a failed
# capture leaves a note in its output file instead. Deploy scripts call it on
# their own failure, so it must also work when the cluster is broken.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
project_dir="$(cd "$script_dir/../.." && pwd)"

kind_bin="${KIND_BIN:-kind}"
kubectl_bin="${KUBECTL_BIN:-kubectl}"
kubeconfig="${KUBECONFIG:-$project_dir/integration-tests/target/kind/kubeconfig}"
cluster_name="${KIND_CLUSTER_NAME:-keycloak-poc}"
# One directory per run: a later run must never overwrite the evidence of an
# intermittent failure. The 2026-09-28 token-renewal failure's diagnostics were
# lost exactly that way, which is why its root cause stayed unknown.
diag_dir="${DIAG_DIR:-$project_dir/integration-tests/target/diagnostics}/$(date -u +%Y%m%dT%H%M%SZ)"

kc() { KUBECONFIG="$kubeconfig" "$kubectl_bin" "$@"; }

# This script must never fail the build; if its output directory cannot be
# created, say so and return successfully.
if ! mkdir -p "$diag_dir" 2>/dev/null; then
    echo "[collect-diagnostics] cannot create $diag_dir" >&2
    exit 0
fi

# Run a command, redirect both streams into diag_dir/<file>; on failure append
# a note and carry on.
capture() {
    local out="$diag_dir/$1"
    shift
    if ! "$@" >"$out" 2>&1; then
        echo "[collect-diagnostics] command failed: $*" >>"$out"
    fi
}

capture nodes.txt kc get nodes -o wide
capture pods.txt kc get pods -A -o wide
capture events.txt kc get events -A --sort-by=.lastTimestamp
capture describe-pods.txt kc describe pods -A

# Clock and load evidence: the token-renewal failure investigation needed all of
# it and the cluster alone could not provide it. Host and node wall time show a
# VM clock skew, docker stats the memory pressure on the shared daemon, uptime
# the host load during the run. Nothing here may fail the build.
node_name="${KIND_CLUSTER_NAME:-keycloak-poc}-control-plane"
{
    echo "host: $(date 2>/dev/null || echo 'date failed')"
    echo "host utc: $(date -u 2>/dev/null || echo 'date -u failed')"
    echo "host uptime: $(uptime 2>/dev/null || echo 'uptime failed')"
    echo "node utc: $(docker exec "$node_name" date -u 2>/dev/null || echo "docker exec $node_name failed")"
} >"$diag_dir/clocks.txt" 2>&1
if command -v docker >/dev/null 2>&1; then
    capture docker-stats.txt docker stats --no-stream
else
    echo "[collect-diagnostics] docker not available" >"$diag_dir/docker-stats.txt"
fi

# The kubelet journal is where a stalled token rotation leaves its signature; kind's
# export below includes its own copy, but only when the export itself succeeds.
capture kubelet.log docker exec "$node_name" journalctl -u kubelet --no-pager

# The stall signature of the intermittent token-renewal failure: the kubelet
# rewrites the demo's projected volume roughly every 470-555 s (80 % of its
# 600 s TTL plus the pod-resync grid). A last write far beyond that means the
# rotation is stalled.
# With 'Couldn't update token' errors the cause is failing TokenRequests; without
# them it is a hung in-flight remount silently suppressing later ones. This reads
# only the node, never the API server, so it works with a broken cluster too.
demo_volume="${DEMO_PROJECTED_VOLUME:-keycloak-identity}"
# Healthy rotation is 470-555 s; 900 s (TTL + 300 s) means a full window was missed.
stall_threshold_seconds=900
(
    set +e
    node_now=$(docker exec "$node_name" date +%s 2>/dev/null)
    token_errs=$(docker exec "$node_name" journalctl -u kubelet --no-pager 2>/dev/null | grep -c "Couldn't update token")
    echo "node utc: $(docker exec "$node_name" date -u '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || echo unavailable)"

    # Source of the last write, in order of precision: the journal's "performed
    # write of new data" line (kubelet verbosity 4 and up), else the name of the
    # volume's newest ..timestamped data directory, which carries the same instant
    # at any verbosity (pkg/volume/util/atomic_writer.go, newTimestampDir).
    last_write_line=$(docker exec "$node_name" journalctl -u kubelet --no-pager 2>/dev/null \
        | grep "performed write of new data" | grep "$demo_volume" | tail -1)
    write_epoch=""
    if [ -n "$last_write_line" ]; then
        echo "last successful write of $demo_volume (kubelet journal): $last_write_line"
        write_time=$(printf '%s\n' "$last_write_line" | grep -oE '^[A-Za-z]{3} [0-9]{1,2} [0-9:]{8}')
        write_epoch=$(docker exec "$node_name" date -d "$write_time" +%s 2>/dev/null)
    else
        echo "kubelet journal has no write lines for $demo_volume (expected below verbosity 4)"
        ts_dir=$(docker exec "$node_name" sh -c \
            "ls -1d /var/lib/kubelet/pods/*/volumes/kubernetes.io~projected/$demo_volume/..2* 2>/dev/null | sort | tail -1")
        if [ -n "$ts_dir" ]; then
            echo "newest timestamped data directory of $demo_volume: $ts_dir"
            ts_name="${ts_dir##*/}"              # ..2026_09_30_07_42_25.2508446211
            ts_name="${ts_name#..}"; ts_name="${ts_name%%.*}"
            write_time="${ts_name:0:4}-${ts_name:5:2}-${ts_name:8:2} ${ts_name:11:2}:${ts_name:14:2}:${ts_name:17:2}"
            write_epoch=$(docker exec "$node_name" date -d "$write_time" +%s 2>/dev/null)
        fi
    fi

    if [ -n "$write_epoch" ] && [ -n "$node_now" ]; then
        age=$((node_now - write_epoch))
        echo "seconds since last write: $age"
        if [ "$age" -gt "$stall_threshold_seconds" ]; then
            echo "STALL SIGNATURE: $demo_volume was last written ${age} s ago, far beyond the healthy rotation of 470-555 s; the kubelet's token rotation is stalled."
            if [ "${token_errs:-0}" -eq 0 ]; then
                echo "no 'Couldn't update token' errors: consistent with a hung in-flight remount suppressing later ones (invisible at default kubelet verbosity)."
            else
                echo "${token_errs} 'Couldn't update token' errors: consistent with failing TokenRequests."
            fi
        else
            echo "no stall signature: the last write is within the healthy rotation window."
        fi
    else
        echo "cannot determine the last write of $demo_volume (volume not mounted, or the node is unreachable)."
    fi
    echo "'Couldn't update token' errors in the kubelet journal: ${token_errs:-0}"
) >"$diag_dir/token-stall-check.txt" 2>&1 || true

# Current logs of every container of every pod outside kube-system, be it a
# regular, init or ephemeral container, plus the previous instance where one
# exists (kc logs --previous fails when none does).
for ns in $(kc get namespaces -o jsonpath='{.items[*].metadata.name}' 2>/dev/null || true); do
    [ "$ns" = "kube-system" ] && continue
    ns_dir="$diag_dir/logs/$ns"
    if ! mkdir -p "$ns_dir" 2>/dev/null; then
        echo "[collect-diagnostics] cannot create $ns_dir" >&2
        continue
    fi
    for pod in $(kc get pods -n "$ns" -o name 2>/dev/null || true); do
        pod_name="${pod#pod/}"
        for ctr in $(kc get pod -n "$ns" "$pod_name" -o jsonpath='{.spec.containers[*].name} {.spec.initContainers[*].name} {.spec.ephemeralContainers[*].name}' 2>/dev/null || true); do
            capture "logs/$ns/${pod_name}-${ctr}.log" kc logs -n "$ns" "$pod_name" -c "$ctr"
            if kc logs -n "$ns" "$pod_name" -c "$ctr" --previous >/dev/null 2>&1; then
                capture "logs/$ns/${pod_name}-${ctr}.previous.log" kc logs -n "$ns" "$pod_name" -c "$ctr" --previous
            fi
        done
    done
done

# kind's export covers the node itself: kubelet, container runtime, API server
# and all containers, including kube-system.
if ! "$kind_bin" export logs "$diag_dir/kind-export" --name "$cluster_name" >/dev/null 2>&1; then
    echo "[collect-diagnostics] kind export logs failed" >"$diag_dir/kind-export.failed.txt"
fi

echo "collect-diagnostics: wrote diagnostics to $diag_dir"
