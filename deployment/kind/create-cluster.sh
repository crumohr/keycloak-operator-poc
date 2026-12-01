#!/usr/bin/env bash
#
# Create the PoC KIND cluster and smoke-check that it is usable.
#
# All inputs come from environment variables; integration-tests/pom.xml passes
# them, hand users get defaults matching deployment/kind/cluster.yaml.
#
# Sourcing lib.sh installs the failure trap: armed just before the cluster is
# created, it covers a failed create and the smoke check below, so no run
# leaves a cluster behind without diagnostics.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
project_dir="$(cd "$script_dir/../.." && pwd)"

kind_bin="${KIND_BIN:-kind}"
kubectl_bin="${KUBECTL_BIN:-kubectl}"
kubeconfig="${KUBECONFIG:-$project_dir/integration-tests/target/kind/kubeconfig}"
cluster_name="${KIND_CLUSTER_NAME:-keycloak-poc}"
config_template="${KIND_CONFIG:-$script_dir/cluster.yaml}"
keycloak_host_port="${KIND_KEYCLOAK_HOST_PORT:-30080}"
keycloak_node_port="${KIND_KEYCLOAK_NODE_PORT:-18080}"
demo_host_port="${KIND_DEMO_HOST_PORT:-30081}"
demo_node_port="${KIND_DEMO_NODE_PORT:-18081}"
node_image="${KIND_NODE_IMAGE:-kindest/node:v1.37.0@sha256:a1ed56cfb0e7b93589bdf97c8cd566405a265939e3620fc4f5de89adff580ae5}"
kubelet_verbosity="${KIND_KUBELET_VERBOSITY:-}"

kc() { KUBECONFIG="$kubeconfig" "$kubectl_bin" "$@"; }

work_dir="$(dirname "$kubeconfig")"
mkdir -p "$work_dir"

# A previous run may have died before its teardown; remove the leftover cluster
# so the port mappings and kubeconfig start from a clean slate.
if "$kind_bin" get clusters 2>/dev/null | grep -qx "$cluster_name"; then
    echo "create-cluster: deleting leftover cluster '$cluster_name'"
    "$kind_bin" delete cluster --name "$cluster_name"
fi

# Keep the resolved config in target/ so a failed create can be debugged from
# what was actually sent to kind. The kubelet-verbosity patch is filled in only
# when a verbosity is requested; otherwise it is dropped from the config so the
# kubelet runs at its own default.
config_resolved="$work_dir/cluster.yaml"
if [ -n "$kubelet_verbosity" ]; then
    kubelet_sed=( -e "s|__KUBELET_VERBOSITY__|$kubelet_verbosity|" )
else
    kubelet_sed=( -e '/^  # kubelet-verbosity:begin$/,/^  # kubelet-verbosity:end$/d' )
fi
sed -e "s|__CLUSTER_NAME__|$cluster_name|" \
    -e "s|__KIND_NODE_IMAGE__|$node_image|" \
    -e "s|__KEYCLOAK_HOST_PORT__|$keycloak_host_port|" \
    -e "s|__KEYCLOAK_NODE_PORT__|$keycloak_node_port|" \
    -e "s|__DEMO_HOST_PORT__|$demo_host_port|" \
    -e "s|__DEMO_NODE_PORT__|$demo_node_port|" \
    "${kubelet_sed[@]}" \
    "$config_template" > "$config_resolved"

echo "create-cluster: creating cluster '$cluster_name' (kubeconfig: $kubeconfig)"
kind_arm_cleanup
"$kind_bin" create cluster --name "$cluster_name" --config "$config_resolved" --kubeconfig "$kubeconfig"

# The node object only appears once the API server accepts requests.
node_deadline=$((SECONDS + 300))
until kc get nodes -o name 2>/dev/null | grep -q .; do
    if (( SECONDS > node_deadline )); then
        echo "create-cluster: timed out waiting for the node object to appear" >&2
        exit 1
    fi
    sleep 2
done
kc wait --for=condition=Ready nodes --all --timeout=300s

# Smoke check: the API server's ServiceAccount issuer discovery must answer
# with a JSON key set; later slices validate projected SA JWTs against it.
jwks_deadline=$((SECONDS + 60))
until jwks="$(kc get --raw /openid/v1/jwks 2>/dev/null)" && grep -q '"keys"' <<<"$jwks"; do
    if (( SECONDS > jwks_deadline )); then
        echo "create-cluster: /openid/v1/jwks did not answer with a JSON key set" >&2
        exit 1
    fi
    sleep 2
done

echo "create-cluster: cluster '$cluster_name' is ready (node Ready, /openid/v1/jwks served)"
