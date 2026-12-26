#!/usr/bin/env bash
# Receiver-host half of scripts/receiver. It is streamed over SSH (or copied for
# interactive `install`) and runs as the receiver's user. It prints statuses,
# counters and hashes only: never configuration values, keys or payloads. Only
# `enroll` writes a secret, the QR code image, to its output.
#
# Environment (set by scripts/receiver): RECEIVER_DATA_DIR, RECEIVER_ORIGIN,
# RECEIVER_PORT, RECEIVER_SMOKE_PORT, RECEIVER_UNIT.
set -euo pipefail

export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
data=${RECEIVER_DATA_DIR:?}
origin=${RECEIVER_ORIGIN:?}
port=${RECEIVER_PORT:?}
smoke_port=${RECEIVER_SMOKE_PORT:?}
unit=${RECEIVER_UNIT:?}
host=${origin#https://}
image_name=localhost/phone-relay-receiver
container=phone-relay-receiver
releases=$data/releases
history=$releases/deployments.log
unit_file=$HOME/.config/containers/systemd/$unit.container

# Creates directories (and missing parents) readable only by this user.
private_dir() {
  (umask 077 && mkdir -p "$@")
  chmod 700 "$@"
}

die() {
  echo "error: $*" >&2
  exit 1
}

valid_tag() {
  [[ $1 =~ ^[0-9a-f]{7,40}$ ]] || die "invalid tag: $1"
}

installed_tag() {
  [[ -f $unit_file ]] || return 0
  sed -n "s#^Image=$image_name:##p" "$unit_file"
}

# Read-only database observation, run with the image's own Node so the host
# needs none. Prints one JSON line of counters, file identity and truncated hashes.
snapshot_json() {
  local tag=$1
  podman run --rm -i --network=none --read-only --cap-drop=all \
    --security-opt no-new-privileges --userns=keep-id \
    -v "$data/state:/data:z" --entrypoint node "$image_name:$tag" \
    --input-type=module - <<'JS'
import { DatabaseSync } from 'node:sqlite';
import { createHash } from 'node:crypto';
import { existsSync, statSync } from 'node:fs';
const file = '/data/receiver.sqlite';
if (!existsSync(file)) {
  console.log(JSON.stringify({ database: 'absent' }));
  process.exit(0);
}
const db = new DatabaseSync(file, { readOnly: true });
const one = (sql) => db.prepare(sql).get() ?? null;
const all = (sql) => db.prepare(sql).all();
const hash = (rows) =>
  createHash('sha256').update(JSON.stringify(rows)).digest('hex').slice(0, 16);
const st = statSync(file);
console.log(
  JSON.stringify({
    quickCheck: one('PRAGMA quick_check').quick_check,
    file: { dev: st.dev, ino: st.ino, mode: (st.mode & 0o777).toString(8) },
    phone: one('SELECT sequence, epoch FROM phones WHERE active = 1'),
    recipients: one('SELECT count(*) n FROM recipients').n,
    snapshot: one('SELECT revision, epoch, accepted_at FROM notification_snapshot'),
    records: one('SELECT count(*) n FROM notification_records').n,
    publication: one('SELECT revision, epoch, open FROM notification_publication'),
    trust: {
      configuration: hash(all('SELECT origin, owner FROM configuration')),
      phones: hash(all('SELECT id, key, active FROM phones ORDER BY id')),
      recipients: hash(
        all('SELECT installation, browser_id, key FROM recipients ORDER BY 1, 2'),
      ),
    },
  }),
);
db.close();
JS
}

# HTTP checks against one base URL; prints `check <name> ok|FAIL ...` lines.
http_checks() {
  local base=$1 failed=0 tmp nonce script code
  tmp=$(mktemp -d)
  check() {
    if [[ $2 == "$3" ]]; then
      echo "check $1 ok"
    else
      echo "check $1 FAIL expected $2 got $3"
      failed=1
    fi
  }
  code=$(curl -s -m 10 -H "Host: $host" -D "$tmp/headers" -o "$tmp/index.html" \
    -w '%{http_code}' "$base/" || true)
  check dashboard 200 "$code"
  check no-store no-store \
    "$(grep -i '^cache-control:' "$tmp/headers" | tr -d '\r' | cut -d' ' -f2)"
  nonce=$(grep -o 'name="style-nonce" content="[^"]*"' "$tmp/index.html" |
    sed 's/.*content="//;s/"$//' || true)
  if [[ -n $nonce ]] &&
    grep -i '^content-security-policy:' "$tmp/headers" | grep -qF "'nonce-$nonce'"; then
    check csp-nonce match match
  else
    check csp-nonce match mismatch
  fi
  script=$(grep -o 'src="/assets/[^"]*\.js"' "$tmp/index.html" | head -1 |
    sed 's/src="//;s/"$//' || true)
  if [[ -n $script ]]; then
    curl -s -m 10 -H "Host: $host" -o "$tmp/main.js" "$base$script" || true
    echo "main $script $(sha256sum <"$tmp/main.js" | cut -d' ' -f1)"
  fi
  code=$(curl -s -m 10 -H "Host: $host" -o /dev/null \
    -w '%{http_code}' "$base/api/mirroring/session?browserId=deploy-check" || true)
  # Loopback carries no Tailscale login, so the session is refused. Through Serve this
  # host's own login is attached: 401 means it didn't arrive, 403 that ownerLogin is another.
  if [[ $base == "$origin" ]]; then
    check owner-session 200 "$code"
  else
    check anonymous-session 401 "$code"
  fi
  check wrong-host 403 "$(curl -s -m 10 -H 'Host: wrong-host.invalid' -o /dev/null \
    -w '%{http_code}' "$base/" || true)"
  check adjacent-config 404 "$(curl -s -m 10 -H "Host: $host" -o /dev/null \
    -w '%{http_code}' "$base/config.json" || true)"
  check traversal 404 "$(curl -s -m 10 --path-as-is -H "Host: $host" -o /dev/null \
    -w '%{http_code}' "$base/../config.json" || true)"
  rm -rf "$tmp"
  return "$failed"
}

wait_ready() {
  local base=$1
  for _ in $(seq 120); do
    [[ $(curl -s -m 1 -o /dev/null -w '%{http_code}' -H "Host: $host" "$base/" ||
      true) == 200 ]] && return 0
    sleep 0.25
  done
  return 1
}

off_loopback_refused() {
  local p=$1 ip
  ip=$(tailscale ip -4 2>/dev/null | head -1 || true)
  [[ -n $ip ]] || {
    echo "check off-loopback skipped (no tailnet IPv4)"
    return 0
  }
  if curl -s -m 3 -o /dev/null "http://$ip:$p/"; then
    echo "check off-loopback FAIL port $p reachable on tailnet IP"
    return 1
  fi
  echo "check off-loopback ok"
}

seed_history() {
  local current
  current=$(installed_tag)
  if [[ ! -s $history && -n $current ]]; then
    printf '%s %s seeded\n' "$(date -u +%FT%TZ)" "$current" >>"$history"
  fi
}

cmd_preflight() {
  local tag=${1:-}
  echo "podman=$(podman --version 2>/dev/null | awk '{print $3}' || echo missing)"
  echo "linger=$(loginctl show-user "$(id -un)" -p Linger --value 2>/dev/null || echo unknown)"
  echo "data_dir=$([[ -d $data ]] && stat -c %a "$data" || echo missing)"
  echo "container_config=$([[ -f $data/container-config.json ]] &&
    stat -c %a "$data/container-config.json" || echo missing)"
  echo "unit_file=$([[ -f $unit_file ]] && echo present || echo missing)"
  # Existence and readability only: the key's content never leaves the host.
  echo "current_tag=$(installed_tag)"
  echo "service=$(systemctl --user show "$unit.service" -p ActiveState --value 2>/dev/null || true)"
  echo "restarts=$(systemctl --user show "$unit.service" -p NRestarts --value 2>/dev/null || true)"
  if [[ -n $tag ]]; then
    valid_tag "$tag"
    echo "release_dir=$([[ -d $releases/image-$tag ]] && echo present || echo missing)"
    echo "image_loaded=$(podman image exists "$image_name:$tag" && echo yes || echo no)"
  fi
  echo "previous_tag=$(cmd_previous)"
}

cmd_unit() {
  [[ -f $unit_file ]] && cat "$unit_file"
  return 0
}

# Most recent recorded tag other than the installed one.
cmd_previous() {
  local current
  current=$(installed_tag)
  [[ -f $history ]] || return 0
  awk -v cur="$current" '$2 != cur {tag = $2} END {print tag}' "$history"
}

cmd_receive() {
  local tag=$1
  valid_tag "$tag"
  private_dir "$releases"
  mkdir -m 700 "$releases/image-$tag" 2>/dev/null || true
  echo "$releases/image-$tag"
}

valid_base() {
  [[ $1 =~ ^[a-z0-9.-]+(/[a-z0-9._-]+)+(:[A-Za-z0-9._-]+)?@sha256:[0-9a-f]{64}$ ]] ||
    die "base image is not pinned by digest: $1"
}

# Whether the digest-pinned base image is already on this host.
cmd_base() {
  valid_base "$1"
  echo "base_image=$(podman image exists "$1" && echo present || echo missing)"
}

# Exactly the files the manifest lists, each with its hash; no links or devices.
verify_package() {
  local dir=$1 listed found
  [[ -f $dir/manifest ]] || die "package has no manifest"
  [[ -z $(find "$dir" -mindepth 1 ! -type f ! -type d) ]] ||
    die "package holds links or special files"
  listed=$(sed -n 's/^file [0-9a-f]\{64\}  //p' "$dir/manifest" | LC_ALL=C sort)
  found=$(cd "$dir" && find . -type f ! -path ./manifest -printf '%P\n' | LC_ALL=C sort)
  [[ -n $listed && $listed == "$found" ]] || die "package files differ from its manifest"
  (cd "$dir" && sed -n 's/^file \([0-9a-f]\{64\}\)  \(.*\)$/\1  \2/p' manifest |
    sha256sum -c --quiet --strict) || die "package file hash mismatch"
}

# Builds the runtime image from the release's verified package, offline, on the
# manifest's digest-pinned base. Pulls that base, by digest only, when missing;
# the host never runs npm or fetches packages. Fails before touching the receiver.
build_image() (
  local tag=$1 release package dir commit epoch base built_at
  release=$releases/image-$tag
  package=$release/phone-relay-receiver-$tag.tar.gz
  [[ -f $release/package.sha256 ]] || die "package hash for $tag was not recorded"
  echo "$(<"$release/package.sha256")  $package" | sha256sum -c --quiet ||
    die "package hash mismatch"
  dir=$(mktemp -d "$release/package.XXXXXX")
  trap 'rm -rf "$dir"' EXIT
  tar --no-same-owner --no-same-permissions -xzf "$package" -C "$dir"
  verify_package "$dir"
  commit=$(sed -n 's/^commit //p' "$dir/manifest")
  epoch=$(sed -n 's/^epoch //p' "$dir/manifest")
  base=$(sed -n 's/^base //p' "$dir/manifest")
  [[ $commit =~ ^[0-9a-f]{40}$ && $commit == "$tag"* ]] ||
    die "package is for commit $commit, not $tag"
  [[ $epoch =~ ^[0-9]+$ ]] || die "invalid package epoch"
  valid_base "$base"
  # Kept with the release, so a rebuild gives the same image; releases from before it have none.
  built_at=$(cat "$release/built-at" 2>/dev/null || true)
  if podman image exists "$base"; then
    echo "pulled_base=no"
  else
    podman pull -q "$base" >/dev/null || die "cannot pull the base image $base"
    echo "pulled_base=yes"
  fi
  nice -n 15 podman build -q --pull=never --network=none --timestamp "$epoch" \
    --build-arg "BASE_IMAGE=$base" --build-arg "COMMIT=$commit" \
    --build-arg "BUILT_AT=$built_at" --label "dev.phonerelay.commit=$commit" \
    --label "dev.phonerelay.package=$(<"$release/package.sha256")" \
    -f "$dir/Containerfile" -t "$image_name:$tag" "$dir" >/dev/null
  echo "image_id=$(podman image inspect "$image_name:$tag" --format '{{.Id}}')"
  podman run --rm --network=none --entrypoint sh "$image_name:$tag" -c \
    'cd /app && sha256sum receiver.mjs provision.mjs web/assets/*.js && node --version' |
    sed 's/^/image /'
)

cmd_build() {
  local tag=$1 sha=$2 package
  valid_tag "$tag"
  [[ $sha =~ ^[0-9a-f]{64}$ ]] || die "invalid package hash"
  package=$releases/image-$tag/phone-relay-receiver-$tag.tar.gz
  [[ -f $package ]] || die "package for $tag was not received"
  chmod 600 "$package"
  (umask 077 && echo "$sha" >"$releases/image-$tag/package.sha256" &&
    date -u +%FT%TZ >"$releases/image-$tag/built-at")
  build_image "$tag"
}

# Rollback needs the image: rebuild it from its package, or load the image archive
# of a release deployed before packages.
cmd_ensure_image() {
  local tag=$1 release archive
  valid_tag "$tag"
  podman image exists "$image_name:$tag" && return 0
  release=$releases/image-$tag
  if [[ -f $release/phone-relay-receiver-$tag.tar.gz ]]; then
    build_image "$tag" >/dev/null
    echo "built $image_name:$tag from its release package"
    return 0
  fi
  archive=$release/phone-relay-receiver-$tag.tar
  [[ -f $archive ]] || die "image $tag has neither a package nor an archive"
  podman load -q -i "$archive" >/dev/null
  echo "loaded $image_name:$tag from its release archive"
}

cmd_smoke() {
  local tag=$1 dir name rc=0 started
  valid_tag "$tag"
  dir=$(mktemp -d "$releases/image-$tag/smoke.XXXXXX")
  name=phone-relay-smoke-$tag
  mkdir -m 700 "$dir/state"
  printf '{"origin":"%s","ownerId":"deploy-smoke","ownerLogin":"deploy-smoke@example.com","databaseFile":"/data/receiver.sqlite","webDirectory":"/app/web","port":3000}' \
    "$origin" >"$dir/config.json"
  chmod 600 "$dir/config.json"
  podman rm -f -i "$name" >/dev/null
  podman run -d --name "$name" --read-only --cap-drop=all \
    --security-opt no-new-privileges --userns=keep-id \
    -v "$dir/config.json:/config/config.json:ro,z" -v "$dir/state:/data:z" \
    -p "127.0.0.1:$smoke_port:3000" "$image_name:$tag" >/dev/null
  if wait_ready "http://127.0.0.1:$smoke_port"; then
    http_checks "http://127.0.0.1:$smoke_port" || rc=1
    off_loopback_refused "$smoke_port" || rc=1
    if [[ $(stat -c '%a %u' "$dir/state/receiver.sqlite") == "600 $(id -u)" ]]; then
      echo "check database-private ok"
    else
      echo "check database-private FAIL"
      rc=1
    fi
    started=$(date +%s%N)
    podman stop -t 10 "$name" >/dev/null
    echo "smoke_stop_ms $((($(date +%s%N) - started) / 1000000))"
  else
    echo "check ready FAIL"
    rc=1
  fi
  podman rm -f -i "$name" >/dev/null
  rm -rf "$dir"
  return "$rc"
}

cmd_snapshot() {
  echo "snapshot=$(snapshot_json "$1")"
}

cmd_backup() {
  local tag=$1 target name
  valid_tag "$tag"
  target=$releases/image-$tag
  private_dir "$target"
  name=receiver.before-$(date -u +%Y%m%dT%H%M%SZ).sqlite
  [[ -f $data/state/receiver.sqlite ]] || {
    echo "backup none (no database yet)"
    return 0
  }
  podman run --rm -i --network=none --read-only --cap-drop=all \
    --security-opt no-new-privileges --userns=keep-id \
    -v "$data/state:/data:z" -v "$target:/backup:z" \
    --entrypoint node "$image_name:$tag" --input-type=module - "/backup/$name" <<'JS'
import { DatabaseSync } from 'node:sqlite';
const db = new DatabaseSync('/data/receiver.sqlite', { readOnly: true });
db.exec(`VACUUM INTO '${process.argv[2]}'`);
db.close();
JS
  chmod 600 "$target/$name"
  echo "backup $target/$name"
}

# Issues an enrollment code and writes its QR code image to stdout, keeping no copy here.
# With --replace, the phone that uses it may replace the enrolled one.
cmd_enroll() {
  local tag=$1 id=''
  valid_tag "$tag"
  trap 'rm -f "$data"/enrollment-code.{json,png}' EXIT
  rm -f "$data"/enrollment-code.{json,png}
  local in_image=(podman run --rm -i --network=none --read-only --cap-drop=all
    --security-opt no-new-privileges --userns=keep-id
    -v "$data:/config:z" -v "$data/state:/data:z" --entrypoint node "$image_name:$tag")
  if [[ ${2:-} == --replace ]]; then
    id=$("${in_image[@]}" --input-type=module - <<'JS'
import { DatabaseSync } from 'node:sqlite';
const db = new DatabaseSync('/data/receiver.sqlite', { readOnly: true });
console.log(db.prepare('SELECT id FROM phones WHERE active = 1').get()?.id ?? '');
db.close();
JS
    )
  fi
  "${in_image[@]}" /app/provision.mjs /config/container-config.json ${id:+"$id"} >&2
  cat "$data/enrollment-code.png"
}

cmd_switch() {
  local tag=$1 unit_b64=$2 rc=0 started tmp running
  valid_tag "$tag"
  podman image exists "$image_name:$tag" || die "image $tag is not loaded"
  # Record the tag being replaced before the unit names the new one.
  private_dir "$releases"
  seed_history
  private_dir "$(dirname "$unit_file")"
  tmp=$(mktemp "$unit_file.XXXXXX")
  base64 -d <<<"$unit_b64" >"$tmp"
  chmod 600 "$tmp"
  mv "$tmp" "$unit_file"
  systemctl --user daemon-reload
  systemctl --user reset-failed "$unit.service" 2>/dev/null || true
  started=$(date +%s%N)
  systemctl --user restart "$unit.service" || rc=1
  if [[ $rc == 0 ]] && wait_ready "http://127.0.0.1:$port"; then
    echo "interruption_ms $((($(date +%s%N) - started) / 1000000))"
  else
    echo "check ready FAIL"
    return 1
  fi
  running=$(podman inspect "$container" --format '{{.ImageName}}' 2>/dev/null || true)
  if [[ $running == "$image_name:$tag" ]]; then
    echo "check running-image ok"
  else
    echo "check running-image FAIL $running"
    rc=1
  fi
  echo "== loopback"
  http_checks "http://127.0.0.1:$port" || rc=1
  echo "== private https"
  http_checks "$origin" || rc=1
  off_loopback_refused "$port" || rc=1
  systemctl --user show "$unit.service" -p ActiveState -p NRestarts -p MemoryCurrent |
    sed 's/^/service /'
  return "$rc"
}

cmd_record() {
  valid_tag "$1"
  private_dir "$releases"
  seed_history
  printf '%s %s %s\n' "$(date -u +%FT%TZ)" "$1" "${2:-deploy}" >>"$history"
}

cmd_status() {
  cmd_preflight
  echo "running_image=$(podman inspect "$container" --format '{{.ImageName}}' 2>/dev/null || echo none)"
  systemctl --user show "$unit.service" -p MemoryCurrent -p ExecMainStartTimestamp |
    sed 's/^/service /'
  echo "== private https"
  http_checks "$origin" || true
  local tag
  tag=$(installed_tag)
  [[ -n $tag ]] && podman image exists "$image_name:$tag" && cmd_snapshot "$tag"
  return 0
}

cmd_prune() {
  local keep=$1 apply=${2:-} current previous t
  current=$(installed_tag)
  previous=$(cmd_previous)
  [[ -f $history ]] || die "no deployment history"
  mapfile -t kept < <(awk '{print $2}' "$history" | tac | awk '!seen[$0]++' | head -n "$keep")
  kept+=("$current" "$previous")
  is_kept() {
    local k
    for k in "${kept[@]}"; do [[ -n $k && $k == "$1" ]] && return 0; done
    return 1
  }
  mapfile -t tags < <({
    find "$releases" -maxdepth 1 -type d -name 'image-*' -printf '%f\n' | sed 's/^image-//'
    podman images --format '{{.Repository}}:{{.Tag}}' | sed -n "s#^$image_name:##p"
  } | sort -u)
  for t in "${tags[@]}"; do
    [[ $t =~ ^[0-9a-f]{7,40}$ ]] || continue
    is_kept "$t" && continue
    if [[ $apply == --apply ]]; then
      podman rmi -i "$image_name:$t" >/dev/null
      rm -rf "${releases:?}/image-$t"
      echo "removed $t"
    else
      echo "candidate $t"
    fi
  done
}

cmd_install() {
  local owner=${RECEIVER_OWNER_ID:-} login=${RECEIVER_OWNER_LOGIN:-} missing=0
  if ! command -v podman >/dev/null; then
    if command -v pacman >/dev/null; then
      sudo pacman -S --needed podman
    elif command -v dnf >/dev/null; then
      sudo dnf install -y podman
    else
      echo "Install Podman 4.4 or newer with your package manager, then rerun install."
      exit 1
    fi
  fi
  echo "podman $(podman --version | awk '{print $3}')"
  if ! grep -q "^$(id -un):" /etc/subuid || ! grep -q "^$(id -un):" /etc/subgid; then
    sudo usermod --add-subuids 100000-165535 --add-subgids 100000-165535 "$(id -un)"
    podman system migrate
  fi
  echo "subuid $(grep "^$(id -un):" /etc/subuid | cut -d: -f2-)"
  if [[ $(loginctl show-user "$(id -un)" -p Linger --value) != yes ]]; then
    loginctl enable-linger "$(id -un)" 2>/dev/null || sudo loginctl enable-linger "$(id -un)"
  fi
  echo "linger $(loginctl show-user "$(id -un)" -p Linger --value)"
  private_dir "$data" "$data/state" "$releases"
  if [[ ! -f $data/container-config.json ]]; then
    [[ -n $owner && -n $login ]] || {
      echo "container-config.json missing: set RECEIVER_OWNER_ID and RECEIVER_OWNER_LOGIN"
      missing=1
    }
    if [[ $missing == 0 ]]; then
      (
        umask 077
        printf '{\n  "origin": "%s",\n  "ownerId": "%s",\n  "ownerLogin": "%s",\n  "databaseFile": "/data/receiver.sqlite",\n  "webDirectory": "/app/web",\n  "port": 3000\n}\n' \
          "$origin" "$owner" "$login" >"$data/container-config.json"
      )
      echo "created container-config.json"
    fi
  else
    echo "container-config.json present (unchanged)"
  fi
  echo "data $(stat -c %a "$data") state $(stat -c %a "$data/state")"
  return "$missing"
}

command=${1:?command required}
shift
case $command in
preflight | unit | previous | base | receive | build | ensure-image | smoke | snapshot | backup | switch | record | status | prune | install | enroll)
  "cmd_${command//-/_}" "$@"
  ;;
*) die "unknown command: $command" ;;
esac
