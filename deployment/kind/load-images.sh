#!/usr/bin/env bash
#
# Load locally built Docker images into the PoC KIND cluster.
#
# KIND_IMAGES is a comma-separated list of image references and may be empty.
#
# Sourcing lib.sh installs the failure trap: if this script fails, the
# cluster (created earlier in the same phase) does not get orphaned.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

kind_bin="${KIND_BIN:-kind}"
cluster_name="${KIND_CLUSTER_NAME:-keycloak-poc}"
images="${KIND_IMAGES:-}"

# The cluster already exists (create-cluster.sh ran first); a failure here
# must trigger the cleanup trap.
kind_arm_cleanup

if [ -z "$images" ]; then
    echo "load-images: KIND_IMAGES is empty, nothing to load"
    exit 0
fi

IFS=',' read -ra image_list <<<"$images"
for image in "${image_list[@]}"; do
    # Tolerate "a, b" spelling.
    image="$(xargs <<<"$image")"
    [ -z "$image" ] && continue
    if ! docker image inspect "$image" >/dev/null 2>&1; then
        echo "load-images: image '$image' (from kind.images / KIND_IMAGES) does not exist locally; build it first" >&2
        exit 1
    fi
    echo "load-images: loading '$image' into cluster '$cluster_name'"
    "$kind_bin" load docker-image "$image" --name "$cluster_name"
done
