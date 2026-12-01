#!/usr/bin/env bash
# With -Pskip-keycloak the images are not rebuilt; assert they are already present in the
# local Docker daemon so a later kind load fails here with the real cause, not downstream.
set -u

skipped_build=$1
[ "$skipped_build" = true ] || exit 0

shift
status=0
for image in "$@"; do
  if ! docker image inspect "$image" >/dev/null 2>&1; then
    echo ">>> [keycloak-build] ERROR: image $image not found in the Docker daemon" >&2
    echo ">>> [keycloak-build] ERROR: build once without -Pskip-keycloak to produce it" >&2
    status=1
  fi
done
if [ $status -eq 0 ]; then
  echo ">>> [keycloak-build] 4/4 reusing existing images: $*"
fi
exit $status
