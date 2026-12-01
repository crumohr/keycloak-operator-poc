#!/usr/bin/env bash
#
# Deploy the PoC into the KIND cluster: operator, Keycloak, realm, demo workload.
#
# Renders the templates in templates/ (placeholders __*__) into RENDER_DIR with the
# image, ports, realm URL, the cluster's ServiceAccount issuer and the operator's
# ServiceAccount, then applies them in dependency order, waiting for each stage. The
# keycloaks CRD is about 500 KB, too
# large for client-side kubectl apply, so the operator manifests (CRDs and kubernetes.yml
# together, as in upstream's operator CI `kubectl apply -k`) go in with --server-side.
#
# Sourcing lib.sh installs the failure trap: after kind_arm_cleanup, any failure of this
# script collects diagnostics and then deletes the cluster.
#
# All inputs come from environment variables; integration-tests/pom.xml passes them,
# hand users get defaults matching the templates and deployment/kind/cluster.yaml.
#
# Bash 3.2 compatible (macOS /bin/bash): no mapfile, no associative arrays.
. "$(dirname "${BASH_SOURCE[0]}")/../kind/lib.sh"

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
project_dir="$(cd "$script_dir/../.." && pwd)"

kubectl_bin="${KUBECTL_BIN:-kubectl}"
kubeconfig="${KUBECONFIG:-$project_dir/integration-tests/target/kind/kubeconfig}"
cluster_name="${KIND_CLUSTER_NAME:-keycloak-poc}"
operator_manifests_dir="${OPERATOR_MANIFESTS_DIR:-$project_dir/keycloak-build/target/operator-manifests}"
render_dir="${RENDER_DIR:-$project_dir/integration-tests/target/kubernetes}"
templates_dir="$script_dir/templates"

keycloak_namespace="${KEYCLOAK_NAMESPACE:-keycloak}"
keycloak_hostname="${KEYCLOAK_HOSTNAME:-http://keycloak-service.keycloak.svc:8080}"
keycloak_realm_name="${KEYCLOAK_REALM_NAME:-platform}"
keycloak_realm_url="${KEYCLOAK_REALM_URL:-$keycloak_hostname/realms/$keycloak_realm_name}"
demo_image="${DEMO_IMAGE:?DEMO_IMAGE must name the demo application image}"
keycloak_node_port="${KEYCLOAK_NODE_PORT:-18080}"
demo_node_port="${DEMO_NODE_PORT:-18081}"
demo_host_port="${KIND_DEMO_HOST_PORT:-30081}"
# Keycloak as reachable from this host: the NodePort above, mapped to the loopback by
# KIND. Used only to verify the operator-created client through the Admin REST API;
# the workloads always use the in-cluster hostname above.
keycloak_host_port="${KIND_KEYCLOAK_HOST_PORT:-30080}"
# The operator re-checks consent for a federated-jwt client on every poll
# (kc.operator.keycloak.poll-interval-seconds, default 60). Short for this deployment
# so granting or withdrawing consent converges within seconds; the E2E waits and the
# revocation guarantees under test (ADR 0002) must not depend on a production poll
# window. Set on the operator Deployment below, after the manifests are applied.
operator_poll_interval_seconds="${OPERATOR_POLL_INTERVAL_SECONDS:-5}"

kc() { KUBECONFIG="$kubeconfig" "$kubectl_bin" "$@"; }

# The cluster already exists (create-cluster.sh ran earlier in the same phase), so every
# failure from here on – including the checks below – must collect diagnostics and then
# delete it: arm the trap before the first fallible step, not after.
kind_arm_cleanup

# Wait for something with a timeout and a message naming what was waited for.
wait_for() {
    description=$1
    shift
    echo "deploy: waiting for $description"
    if ! kc "$@"; then
        echo "deploy: timed out waiting for $description" >&2
        exit 1
    fi
}

# --- checks and inputs -----------------------------------------------------

# Without the generated CRDs and kubernetes.yml there is nothing to deploy: a worktree
# starts with an empty keycloak-build/target, so say so instead of failing obscurely.
if [ ! -f "$operator_manifests_dir/kustomization.yml" ] || [ ! -f "$operator_manifests_dir/kubernetes.yml" ]; then
    echo "deploy: operator manifests not found in '$operator_manifests_dir'" >&2
    echo "deploy: build once without -Pskip-keycloak (or include the keycloak-build module) to produce them" >&2
    exit 1
fi

# The ServiceAccount issuer of this cluster, read from the API server's OIDC discovery
# endpoint; the Kubernetes identity provider must be configured with exactly this value.
k8s_issuer="$(kc get --raw /.well-known/openid-configuration 2>/dev/null | sed -n 's/.*"issuer"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
if [ -z "$k8s_issuer" ]; then
    echo "deploy: could not read the ServiceAccount issuer from /.well-known/openid-configuration" >&2
    exit 1
fi
echo "deploy: cluster ServiceAccount issuer: $k8s_issuer"

# --- operator --------------------------------------------------------------

# get-or-create, so a re-run against a live cluster (-Pdev) does not fail
kc create namespace "$keycloak_namespace" --dry-run=client -o yaml | kc apply -f - >/dev/null

echo "deploy: installing CRDs and the operator Deployment (server-side apply)"
kc apply --server-side -k "$operator_manifests_dir"

# The poll interval env var uses the property name itself, the same spelling the
# generated operator Deployment uses for kc.operator.keycloak.image.
echo "deploy: setting the client poll interval of the operator to ${operator_poll_interval_seconds}s"
kc patch deployment keycloak-operator -n "$keycloak_namespace" --type=strategic \
    -p "{\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"name\":\"keycloak-operator\",\"env\":[{\"name\":\"kc.operator.keycloak.poll-interval-seconds\",\"value\":\"$operator_poll_interval_seconds\"}]}]}}}}"

# rollout status waits for the patched generation specifically; an Available-condition
# wait could be satisfied by the pre-patch pod while the new one is still starting.
wait_for "the operator Deployment (with the poll interval patch) to be rolled out" \
    rollout status deployment/keycloak-operator -n "$keycloak_namespace" --timeout=300s

# The RoleBinding in the orders namespace names the operator's ServiceAccount; read
# its name and namespace from the operator Deployment just rolled out, do not assume.
operator_sa_name="$(kc get deployment keycloak-operator -n "$keycloak_namespace" -o jsonpath='{.spec.template.spec.serviceAccountName}')"
operator_sa_namespace="$(kc get deployment keycloak-operator -n "$keycloak_namespace" -o jsonpath='{.metadata.namespace}')"
if [ -z "$operator_sa_name" ] || [ -z "$operator_sa_namespace" ]; then
    echo "deploy: could not read the operator's ServiceAccount from deployment $keycloak_namespace/keycloak-operator" >&2
    exit 1
fi
echo "deploy: operator ServiceAccount: $operator_sa_namespace/$operator_sa_name"

# --- render ----------------------------------------------------------------

rm -rf "$render_dir"
mkdir -p "$render_dir"
for template in "$templates_dir"/*.yaml; do
    sed -e "s|__DEMO_IMAGE__|$demo_image|g" \
        -e "s|__KEYCLOAK_NAMESPACE__|$keycloak_namespace|g" \
        -e "s|__KEYCLOAK_HOSTNAME__|$keycloak_hostname|g" \
        -e "s|__KEYCLOAK_REALM_NAME__|$keycloak_realm_name|g" \
        -e "s|__KEYCLOAK_REALM_URL__|$keycloak_realm_url|g" \
        -e "s|__KEYCLOAK_NODE_PORT__|$keycloak_node_port|g" \
        -e "s|__DEMO_NODE_PORT__|$demo_node_port|g" \
        -e "s|__K8S_ISSUER__|$k8s_issuer|g" \
        -e "s|__OPERATOR_SA_NAME__|$operator_sa_name|g" \
        -e "s|__OPERATOR_SA_NAMESPACE__|$operator_sa_namespace|g" \
        "$template" > "$render_dir/$(basename "$template")"
done
echo "deploy: rendered manifests into $render_dir"

# --- database, Keycloak, realm --------------------------------------------

echo "deploy: applying the PostgreSQL manifests"
kc apply -f "$render_dir/00-postgres.yaml"
wait_for "the PostgreSQL database to be rolled out" \
    rollout status statefulset/postgresql-db -n "$keycloak_namespace" --timeout=300s

# The operator's client controllers authenticate to the Admin API as this bootstrap
# admin service client; the Secret carries its credentials (client-id/client-secret)
# and the Keycloak CR references it (bootstrapAdmin.service.secret). Generated here:
# a fresh random secret per deployment, never checked in.
echo "deploy: creating the bootstrap admin service client Secret 'keycloak-admin'"
# keep an existing Secret on re-run: Keycloak was bootstrapped with its value
kc get secret keycloak-admin -n "$keycloak_namespace" >/dev/null 2>&1 || kc create secret generic keycloak-admin -n "$keycloak_namespace" \
    --from-literal=client-id=keycloak-operator-admin \
    --from-literal=client-secret="$(openssl rand -hex 32)"

echo "deploy: applying the Keycloak CR and its NodePort Service"
kc apply -f "$render_dir/01-keycloak.yaml"
wait_for "the Keycloak CR '$keycloak_namespace/keycloak' to become Ready" \
    wait --for=condition=Ready keycloak/keycloak -n "$keycloak_namespace" --timeout=900s

echo "deploy: applying the realm import"
kc apply -f "$render_dir/02-realm-import.yaml"
wait_for "the realm import '$keycloak_namespace/platform' to complete" \
    wait --for=condition=Done keycloakrealmimport/platform -n "$keycloak_namespace" --timeout=600s

# --- demo workload ---------------------------------------------------------

echo "deploy: applying the orders namespace manifests"
kc apply -f "$render_dir/03-orders.yaml"
wait_for "the demo Deployment 'orders/orders-api' to become Available" \
    wait --for=condition=Available deployment/orders-api -n orders --timeout=300s

# --- the PoC client through the CRD ---------------------------------------

echo "deploy: applying the KeycloakOIDCClient '$keycloak_namespace/orders-api'"
kc apply -f "$render_dir/04-oidc-client.yaml"
wait_for "the KeycloakOIDCClient '$keycloak_namespace/orders-api' to report no errors (condition HasErrors=False)" \
    wait --for=condition=HasErrors=false keycloakoidcclient/orders-api -n "$keycloak_namespace" --timeout=300s

# The CR says the operator reconciled without errors; verify the Keycloak client
# itself exists, through the Admin REST API with the initial admin Secret. Only the
# deploy script uses that Secret; the workload path never does.
keycloak_url="http://127.0.0.1:$keycloak_host_port"
# The operator names the Secret "<Keycloak CR name>-initial-admin"; the CR is "keycloak".
admin_secret_name="keycloak-initial-admin"
admin_username="$(kc get secret "$admin_secret_name" -n "$keycloak_namespace" -o jsonpath='{.data.username}' | base64 --decode)"
admin_password="$(kc get secret "$admin_secret_name" -n "$keycloak_namespace" -o jsonpath='{.data.password}' | base64 --decode)"
client_search_url="$keycloak_url/admin/realms/$keycloak_realm_name/clients?clientId=orders-api"
client_deadline=$((SECONDS + 180))
until [ "$(curl -fsS --max-time 30 \
        -H "Authorization: Bearer $(curl -fsS --max-time 30 \
            --data-urlencode "grant_type=password" \
            --data-urlencode "client_id=admin-cli" \
            --data-urlencode "username=$admin_username" \
            --data-urlencode "password=$admin_password" \
            "$keycloak_url/realms/master/protocol/openid-connect/token" \
            | sed -n 's/.*"access_token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')" \
        "$client_search_url" 2>/dev/null | grep -c orders-api)" -ge 1 ]; do
    if (( SECONDS > client_deadline )); then
        echo "deploy: timed out waiting for the orders-api client to exist in realm '$keycloak_realm_name' (Admin API)" >&2
        exit 1
    fi
    sleep 3
done
echo "deploy: the orders-api client exists in the Keycloak realm (Admin API)"

# Smoke check through the NodePort: one successful grant proves the whole path
# (demo, projected token, Keycloak, identity provider, client) before the tests run.
smoke_url="http://127.0.0.1:$demo_host_port/demo/token"
smoke_deadline=$((SECONDS + 180))
until curl -fsS --max-time 30 "$smoke_url" >/dev/null 2>&1; do
    if (( SECONDS > smoke_deadline )); then
        echo "deploy: timed out waiting for a successful token grant at $smoke_url" >&2
        exit 1
    fi
    sleep 3
done
echo "deploy: demo obtained an access token through $smoke_url"
echo "deploy: deployment complete"
