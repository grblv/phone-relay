#!/usr/bin/env bash
# Builds the receiver's app package from a source tree, for the receiver host to
# build its runtime image from. See src/tailnet/README.md, "Receiver image".
#
#   src/tailnet/deploy/package.sh <source-dir> <output.tar.gz> <commit> <epoch>
#
# The gzip tarball holds receiver.mjs, provision.mjs and web/ from the Dockerfile's
# build stage, the runtime Containerfile, and a manifest: the commit, the epoch
# (seconds, for reproducible timestamps), the digest-pinned base image and every
# other file's SHA-256. Equal inputs give an identical tarball.
set -euo pipefail

source_dir=${1:?source directory required}
output=${2:?output file required}
commit=${3:?commit required}
epoch=${4:?epoch required}
[[ $epoch =~ ^[0-9]+$ ]] || {
  echo "error: epoch must be whole seconds" >&2
  exit 1
}
deploy=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
engine=${CONTAINER_ENGINE:-podman}
base=$(<"$deploy/base-image")
work=$(mktemp -d "${TMPDIR:-/var/tmp}/phone-relay-package.XXXXXX")
trap 'rm -rf "$work"' EXIT

if ! nice -n 15 ionice -c 3 "$engine" build --build-arg "BASE_IMAGE=$base" \
  --target package --output "type=local,dest=$work/package" \
  --file "$source_dir/Dockerfile" "$source_dir" >"$work/build.log" 2>&1; then
  tail -n 20 "$work/build.log" >&2
  echo "error: package build failed" >&2
  exit 1
fi
cp "$deploy/runtime.Containerfile" "$work/package/Containerfile"
(
  cd "$work/package"
  printf 'commit %s\nepoch %s\nbase %s\n' "$commit" "$epoch" "$base"
  find . -type f -printf '%P\n' | LC_ALL=C sort | while read -r file; do
    printf 'file %s  %s\n' "$(sha256sum <"$file" | cut -d' ' -f1)" "$file"
  done
) >"$work/manifest"
mv "$work/manifest" "$work/package/manifest"
tar --sort=name --mtime="@$epoch" --owner=0 --group=0 --numeric-owner \
  --mode=u=rwX,go=rX -C "$work/package" -cf - . | gzip -n -9 >"$output"
