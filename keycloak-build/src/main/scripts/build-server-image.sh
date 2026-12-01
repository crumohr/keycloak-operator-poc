#!/usr/bin/env bash
# Builds the Keycloak server image from the locally built distribution tarball.
#
# Upstream CI copies the tarball next to the Dockerfile inside quarkus/container/; that
# would dirty the Keycloak tree, so the build context is assembled under this module's
# target/ directory instead.
set -euo pipefail

keycloak_dir=$1
module_target=$2
image=$3

shopt -s nullglob
dists=("$keycloak_dir"/quarkus/dist/target/keycloak-*.tar.gz)
if [ ${#dists[@]} -eq 0 ]; then
  echo ">>> [keycloak-build] ERROR: no keycloak-*.tar.gz in $keycloak_dir/quarkus/dist/target/" >&2
  echo ">>> [keycloak-build] ERROR: the Keycloak reactor build did not produce a server distribution" >&2
  exit 1
fi
dist=${dists[0]}

context=$module_target/server-image-context
rm -rf "$context"
mkdir -p "$context"
cp "$keycloak_dir/quarkus/container/Dockerfile" "$keycloak_dir/quarkus/container/ubi-null.sh" "$dist" "$context/"

echo ">>> [keycloak-build] 2/4 building server image $image from $(basename "$dist")"
exec docker build --build-arg "KEYCLOAK_DIST=$(basename "$dist")" -t "$image" "$context"
