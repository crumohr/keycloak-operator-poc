#!/usr/bin/env bash
#
# Delete the PoC KIND cluster, unless KIND_KEEP=true (-Pdev), in which case
# print the kubeconfig to use for manual inspection.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
project_dir="$(cd "$script_dir/../.." && pwd)"

kind_bin="${KIND_BIN:-kind}"
kubeconfig="${KUBECONFIG:-$project_dir/integration-tests/target/kind/kubeconfig}"
cluster_name="${KIND_CLUSTER_NAME:-keycloak-poc}"

if [ "${KIND_KEEP:-false}" = "true" ]; then
    echo "delete-cluster: KIND_KEEP=true, keeping cluster '$cluster_name'"
    echo "delete-cluster: inspect it with: KUBECONFIG=$kubeconfig kubectl get pods -A"
    exit 0
fi

echo "delete-cluster: deleting cluster '$cluster_name'"
"$kind_bin" delete cluster --name "$cluster_name"
