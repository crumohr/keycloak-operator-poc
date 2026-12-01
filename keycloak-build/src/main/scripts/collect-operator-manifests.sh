#!/usr/bin/env bash
# Copies the operator's generated CRDs and deployment manifests to a stable path for the
# integration-tests module, then verifies the deployment was built with this PoC's image
# coordinates: a wrong image reference here would silently deploy upstream images later.
set -euo pipefail

source_dir=$1
dest_dir=$2
operator_image=$3
keycloak_image=$4
skipped_build=$5

if [ ! -d "$source_dir" ]; then
  echo ">>> [keycloak-build] ERROR: operator manifests not found at $source_dir" >&2
  if [ "$skipped_build" = true ]; then
    echo ">>> [keycloak-build] ERROR: build once without -Pskip-keycloak to produce them" >&2
  else
    echo ">>> [keycloak-build] ERROR: the Keycloak reactor build did not generate them" >&2
  fi
  exit 1
fi

rm -rf "$dest_dir"
mkdir -p "$dest_dir"
cp -R "$source_dir"/. "$dest_dir"/

manifest=$dest_dir/kubernetes.yml
if [ ! -f "$manifest" ]; then
  echo ">>> [keycloak-build] ERROR: kubernetes.yml not found among the copied manifests" >&2
  exit 1
fi

# Match the container image field itself (anchored), allowing the docker.io/ prefix the
# generator adds; a mention elsewhere, such as in an annotation, must not count.
re_escape() { printf '%s' "$1" | sed -E 's/[][\\*.^$/+?(){}|]/\\&/g'; }
if ! grep -qE -- "^[[:space:]]*(- )?image: (docker\.io/)?$(re_escape "$operator_image")$" "$manifest"; then
  echo ">>> [keycloak-build] ERROR: kubernetes.yml does not reference the operator image $operator_image" >&2
  exit 1
fi

if ! grep -A1 -F -- '- name: RELATED_IMAGE_KEYCLOAK' "$manifest" | grep -qE -- "^[[:space:]]*value: \"?$(re_escape "$keycloak_image")\"?\$"; then
  echo ">>> [keycloak-build] ERROR: kubernetes.yml does not set RELATED_IMAGE_KEYCLOAK to $keycloak_image" >&2
  exit 1
fi

echo ">>> [keycloak-build] 3/4 operator manifests collected and verified in $dest_dir"
