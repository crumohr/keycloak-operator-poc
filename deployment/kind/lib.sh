#!/usr/bin/env bash
#
# Shared helpers for the KIND lifecycle scripts.
#
# A pre-integration-test script that fails after the cluster exists stops
# Maven before post-integration-test ever runs: no diagnostics are written
# and the cluster is left behind. Scripts that source this file get an EXIT
# trap instead: once kind_arm_cleanup has been called, any failure of the
# sourcing script collects diagnostics and then deletes the cluster
# (KIND_KEEP=true still wins, so -Pdev keeps the cluster). On success the
# trap does nothing; the regular post-integration-test executions in
# integration-tests/pom.xml are unchanged.
#
# Later deploy scripts use it the same way:
#
#     . "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
#     kind_arm_cleanup                       # once the cluster exists
#     ... deploy steps ...                   # any failure triggers cleanup
#
set -euo pipefail

kind_scripts_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
project_dir="$(cd "$kind_scripts_dir/../.." && pwd)"

kind_step="$(basename "$0")"
cluster_name="${KIND_CLUSTER_NAME:-keycloak-poc}"

KIND_CLEANUP_ARMED=false

# Call once the cluster may exist, so a later failure cleans it up.
kind_arm_cleanup() {
    KIND_CLEANUP_ARMED=true
}

# Failure cleanup: capture the state of the cluster, then remove it. Both
# helpers tolerate a half-created or already-deleted cluster and must not
# mask the original failure.
kind_failure_cleanup() {
    echo "$kind_step: step failed; collecting diagnostics, then deleting cluster '$cluster_name' (KIND_KEEP=${KIND_KEEP:-false})" >&2
    "$kind_scripts_dir/collect-diagnostics.sh" >&2 || true
    "$kind_scripts_dir/delete-cluster.sh" >&2 || true
}

kind_exit_trap() {
    status=$?
    if [ "$status" -ne 0 ] && [ "$KIND_CLEANUP_ARMED" = "true" ]; then
        kind_failure_cleanup
    fi
}
trap kind_exit_trap EXIT
