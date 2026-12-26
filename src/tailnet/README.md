# Private tailnet receiver: pairing and live notifications

The receiver serves the private
dashboard and implements trusted phone enrollment, browser pairing and
revocation, encrypted notification publication with bounded atomic staging,
24-hour expiry and maintenance, encrypted text, dismissals and mutes from browsers to the
phone, and destruction-only phone reset.

## The protocol at a glance

Dashed arrows are QR codes on your computer's screen, which the phone's camera reads. Solid
arrows are HTTPS inside your Tailscale network. The receiver never calls the phone or the
browser: they ask, and it answers once it has something new.

```mermaid
sequenceDiagram
    participant P as Phone
    participant R as Receiver
    participant B as Browser

    Note over P,B: 1. Enrollment, once per phone
    R-->>P: Enrollment code
    P->>R: Phone's public key and the code, signed
    Note over R: Pins the phone's key

    Note over P,B: 2. Pairing, once per browser
    B->>R: Browser's public key, hashes of two secrets
    B-->>P: Browser's public key, first secret
    Note over P: You approve, and the phone<br/>pins the browser's key
    P->>R: Signed approval with an encrypted proof
    R->>B: Approval
    Note over B: Decrypts the proof, finds its<br/>first secret, pins the phone's key
    B->>R: Second secret
    Note over R: Checks its hash,<br/>pairs the browser

    Note over P,B: 3. Every sync
    P->>R: New or changed notifications,<br/>encrypted per browser and signed
    P->>R: Signed list of current notifications
    R->>B: List and encrypted notifications
    Note over B: Checks the signatures,<br/>decrypts and shows them

    Note over P,B: 4. Text, dismissal or mute from a browser
    B->>R: Encrypted with a key from the phone's sync
    R->>P: The same, still encrypted
    P->>R: Signed receipt
    Note over R: Deletes it
```

## How content is protected

The receiver is trusted for availability, request lifetime and time. It gets no key to
content: it sees routing, timing and size, and can delay or drop data. The protocol is
self-reviewed, not externally audited. [The API](API.md) lists its requests, and
`contracts.ts` defines their types.

It also serves the dashboard's JavaScript, and a browser runs what it gets. Whoever
controls the receiver could serve changed code that, from the next page load, reads every
notification in that browser and pushes texts as that browser. Encryption protects against
a copied database or backup, not against that.

- **Enrollment.** A local operator issues a random 32-byte code that expires in ten
  minutes; the receiver stores only its SHA-256. The phone creates a signing key in its
  Keystore, and the receiver pins that key when the phone redeems the code. Every phone
  command is then signed with it (JWS, ES256). Replacing the phone needs a code issued
  for the current installation and clears all pairings and notifications.
- **Pairing.** A browser creates a non-extractable P-256 key and shows a QR code holding
  a secret the receiver never gets. The owner scans it on the phone and approves, and the
  phone pins the browser's key. The browser trusts the phone only after decrypting a
  proof bound to that secret. A pairing request lasts five minutes.
- **Publication.** The phone encrypts each notification separately for every paired
  browser (compact JWE, `ECDH-ES+A128KW` with `A128GCM`), and only for keys it has
  pinned; an unknown key pauses uploads. It stages records one at a time, then commits
  them atomically with a signed manifest of at most 200 records. Unchanged records are
  reused.
- **Expiry and removal.** Browsers stop showing content 24 hours after the last accepted
  sync, and the receiver sweeps it at start and daily. Revoking a browser re-encrypts
  what remains for the others. Turning mirroring off clears the receiver's content.
- **Text to the phone.** A browser encrypts text with a key the phone gave it inside its
  encrypted notifications (compact JWE, `dir` with `A256GCM`). The receiver holds at most
  20 texts per browser, each for up to 24 hours, until the phone collects them with a
  signed command.
- **Dismissals.** A browser that dismisses a notification encrypts which one, at which
  revision, and the hash of the signed record it showed, with the same key. The phone
  dismisses only what matches all three. The receiver sees the notification's opaque
  identity and revision, not the hash, and holds the dismissal for up to 24 hours, until
  the phone collects it with a signed command.
- **Mutes.** A browser that mutes an app encrypts which one, with the same key. The receiver
  sees only which browser sent it and when, and holds it like a dismissal.
- **Reset.** A phone can destroy its own receiver state with a signature from its pinned
  key and nothing else. That signature cannot read, enroll, pair or publish.

## Phone command validation

`phoneCommands.ts` owns signed Phone command acceptance and the checks on what browsers
leave for the phone behind nine entry points:

- `validateEnrollment(data, context)` discovers the initially untrusted embedded
  key, verifies the signature and enrollment context, and returns the command with
  the original token and JWS.
- `validateApproval(data, context, phone)` verifies the enrolled phone signature,
  browser approval context and general-JWE proof shape, returning the command and
  original JWS.
- `validateNotification(data, context, phone, expectedType)` verifies the enrolled
  phone signature, expected command type, bounded metadata and compact-JWE
  envelopes, returning the record/snapshot command and original JWS.
- `validateRevocation(data, context, phone)` verifies the enrolled phone signature,
  exact recipient-change context and bounded sequence/epoch, returning the command
  and original JWS. Recipient authority and exact retry receipts remain transactional.
- `validateCollection(data, context, phone)` verifies the enrolled phone signature on
  the list of texts, dismissals and mutes it has collected.
- `validateText(data)`, `validateDismissal(data)` and `validateMute(data)` check the form
  and size of what a browser leaves for the phone. No phone signature is involved.
- `validateReset(data, context)` accepts only `{jws}`, discovers the embedded key,
  verifies the self-signature, reset context and destruction-only field set, and
  returns the command. The self-signature is not authority: `PairingStore.reset`
  compares the key with the installation's pinned key.

The context contains the trusted receiver origin and owner. Approval,
collection, notification and revocation validation also receive the current phone
installation/public key from the caller; a missing phone retains the existing
rejection. The module has
no HTTP or SQLite dependency. It preserves validation order and throws existing
`PairingError` statuses/messages; a validated command is not authorization to
change receiver state. Do not reconstruct its signed bytes for retries.

`server.ts` retains owner authentication, host/origin enforcement, request limits,
unsigned pairing operations, dispatch and responses. `PairingStore` retains
transactional enrollment authority, current installation/recipient/generation
checks, exact retries and publication consistency. For the store, `WaitingForPhone`
(`waitingForPhone.ts`) owns the texts, dismissals and mutes that browsers left for the
phone: how many may wait, what is listed, and when they are deleted.
Notification grammar is private to the Phone command module, not a second independently
called interface.

## Local checks

Use Node >=24.12.0 and the repository lockfile. The pairing suite uses real
JWE/JWS with local test keys, SQLite and Chromium. Tests send
the owner's login in the `Tailscale-User-Login` header, as Serve would.

```bash
npm ci
npx playwright install chromium --only-shell
npm run test:pairing
npm run typecheck
npm run build
```

Use normal repository lint/format commands. `npm test` runs these tests together
with the dashboard's. Run heavy builds and browser suites serially.

## First deployment

`scripts/receiver` sets up a Linux host with systemd and deploys to it over SSH from a
Linux workstation with Git, Node and rootless Podman. The host needs Tailscale with
MagicDNS and HTTPS certificates enabled, and must be signed in as the owner, not tagged.

Podman must be 4.4 or newer; `podman --version` shows it. `install` gets it for the host
through pacman or dnf; on another distribution install it and `curl` first.

Run `ssh user@receiver-host true` once and answer `yes`, so that the workstation accepts the
host's key. The script can't enter an SSH password, so this must then succeed without asking
for one:

```bash
ssh -o BatchMode=yes user@receiver-host true
```

If it doesn't, make a key with `ssh-keygen`, unless you have one, and copy it to the host
with `ssh-copy-id user@receiver-host`.

1. On the workstation, copy `deploy.env.example` to `deploy.env` and fill it in. This shows
   the two names it needs:

   ```bash
   ssh user@receiver-host 'tailscale whois "$(tailscale ip -4)"'
   ```

   - `RECEIVER_SSH` is the same `user@receiver-host` that you used above.
   - `RECEIVER_ORIGIN` is `https://` and the name under `Machine`.
   - `RECEIVER_OWNER_LOGIN` is the name under `User`, your Tailscale login.
   - `RECEIVER_OWNER_ID` is any name of 1 to 128 letters, digits, `_` or `-`; it is bound
     into every pairing, so choose it once.
   - `RECEIVER_DATA_DIR` is an absolute path in your home folder on the host, for the
     receiver's private files. `install` creates it.

2. Prepare the host:

   ```bash
   scripts/receiver install
   ```

3. On the host, point private HTTPS at the receiver, before the first deploy checks it:

   ```bash
   sudo tailscale serve --bg http://127.0.0.1:3000
   ```

4. Deploy. `HEAD` must be clean and on a remote branch:

   ```bash
   scripts/receiver deploy
   ```

Then [install the app and enroll the phone](../../README.md#setup).

[Receiver image](#receiver-image) explains each step and the later commands. To run the
receiver from source instead, use the configuration below.

## Receiver setup

Copy `config.example.json` outside Git and fill in the private origin, the owner ID
(`ownerId`, 1 to 128 letters, digits, `_` or `-`, bound into enrollment, pairing and
phone commands; an existing installation keeps its value), the
owner's Tailscale login (`ownerLogin`), absolute database path and built web
`dist` path.
The database parent must be private (0700); the database is set to 0600. Keep config
private too. Never serve a source directory containing local configuration. On
start the receiver adds any `recipients` columns a database from an older release
lacks (`paired_at`, `last_seen_at`), leaving existing rows without times, and drops
the `battery_*` tables a database from before the battery split still holds; there
is no other migration. A `pushKeyFile` left in an older configuration is ignored.
A browser's read of its session, a snapshot or a record writes its
`last_seen_at` at most once a minute. Waiting for a session change causes no other
write than deleting expired texts, dismissals and mutes. The
dashboard enables pairing controls only when opened on private tailnet HTTPS (or
loopback for development).

At start the receiver hashes the paths and contents of the files in `webDirectory`
into the dashboard version. It writes the version into the page as
`<meta name="dashboard-version">` and names it as `dashboard` in browser-scoped
sessions, whose own `version` covers it, so a tab waiting across a deploy hears of a
changed dashboard on its next request. A deploy that changes only the receiver keeps
the dashboard version. Restart the receiver after replacing the files in place.

The runtime image sets `MIRROR_COMMIT` and `MIRROR_BUILT_AT`. The receiver names them
as `build` in browser-scoped sessions, and the dashboard shows the commit and, as
its deploy time, the build time in its settings. A receiver run from source, or built
before this, names no build.

### Owner identity and its trust limit

The receiver recognizes the owner by the `Tailscale-User-Login` header that
Tailscale Serve attaches to each request; it must equal `ownerLogin` exactly. A
request without it, which includes one from a tagged device, is refused with 401,
and any other login with 403; both error bodies carry `"code": "tailscale-login"`,
which no other 401 or 403 does. There is no sign-in. Serve replaces any copy a
client sends, so the header is trustworthy only because the receiver listens on
its host's loopback (or the container's port published to host loopback) and is
reached through Serve. Never expose the receiver's port directly, and never enable
Funnel for it. Owner identity alone is not authority: paired-browser keys and phone
signatures still guard notification content and phone commands. A dashboard also hides
a notification only for a dismissal or mute that its own key opens.

Any process on that host can send the header itself, also one of another Unix user, who
can't open the database. It then counts as one of the owner's devices: it can fetch the
encrypted notifications, see when the phone and the browsers were active, and do what the
list below says. It can't read or forge content. If the receiver is stopped, another user
could also take its port and serve a dashboard of their own. Run the receiver only on a
host whose other users you trust.

Between the owner's devices the receiver doesn't tell which one is asking. A device signed in
as the owner can't read or forge content, but it can get in the way of any paired browser:

- It can withdraw a text that waits for the phone. The browser then shows it as **Delivered**.
- It can leave requests that nobody can open. They fill the queue, so that the browser's new
  texts, dismissals and mutes are refused or wait, for up to 24 hours.
- It can leave a mute again that the phone has already carried out, within 24 hours of the
  first time. The browser that muted the app then hides it until the phone has answered, and
  does so again each time. The phone doesn't turn the app off again.
- It can make a browser look recently seen.
- It can take all eight places for pairing requests, so that no new browser can pair.
- It can take all eight places for the phone's wait for texts. The phone then asks every three
  seconds instead, which uses more battery.

Remove the device from Tailscale if you no longer trust it. A web page on another site can't
use the API: the receiver refuses requests that a browser marks as coming from elsewhere.

```bash
npm run build --workspace @phone-relay/tailnet
MIRROR_CONFIG=/absolute/private/config.json npm start --workspace @phone-relay/tailnet
# Local operator only; writes a private payload without printing it:
npm run provision --workspace @phone-relay/tailnet -- /absolute/private/config.json
```

The receiver binds `MIRROR_BIND_HOST`, which defaults to 127.0.0.1 when unset or
empty, on the configured port (default 3000). Leave it unset outside a container;
private HTTPS reaches the receiver through Tailscale Serve on host loopback.
`npm run bundle --workspace @phone-relay/tailnet` writes self-contained
`dist/receiver.mjs` and `dist/provision.mjs` that import only Node built-ins.

Provisioning creates
`enrollment-code.json` and its scannable `enrollment-code.png` beside config (0600),
refusing to overwrite either. View the PNG only with a trusted local image viewer,
never through the dashboard or an HTTP file server. Safely remove only those previous
owned outputs before issuing another (including empty outputs from a failed attempt). Codes expire
in ten minutes and newer codes invalidate older ones. Never print, paste into
chat, serve, commit or log either payload; the Android scanner consumes the QR.
Replacement additionally requires the exact current installation ID as the final
`provision` argument. Tailnet access alone cannot replace trusted phone identity.

Every HTTP
operation requires the owner's Tailscale login, except `POST /api/mirroring/reset`,
which accepts only a destruction signature from the installation's pinned key.
Privileged actions additionally require phone-signature/bootstrap authority. No
admin or prototype role tokens.

An operator-managed persistent user service needs default-target startup and a bounded
restart policy. Starting without user login also
requires lingering, which affects the whole user manager. Preserve the
private configuration/live database and resource bounds during a service switch,
and never restore an older database to roll back hosting. Enabled startup alone
does not validate reboot recovery.

## Receiver image

The receiver ships as an app package, and the receiver host builds the image from
it. Both builds use the base in `src/tailnet/deploy/base-image`, `node:24-slim`
pinned by digest: change it there, deliberately, and it applies to both. The base
must stay on Node 24.12 or newer.

- **App package**, built on the workstation by `src/tailnet/deploy/package.sh`:
  the repository's `Dockerfile` installs dependencies and builds the Rolldown
  bundles `receiver.mjs` and `provision.mjs` and the dashboard's `web/`, with
  pairing enabled and no source maps, then exports just those. `.dockerignore`
  admits only the receiver and the dashboard to that build, so the package holds
  no `node_modules`, configuration or receiver state. The package adds the runtime
  Containerfile and a `manifest` of the commit, the commit time, the base and every
  file's SHA-256, as a reproducible gzip tarball of about 210 KB.
- **Runtime image**, built on the receiver host from
  `src/tailnet/deploy/runtime.Containerfile`: the package's files at
  `/app/receiver.mjs`, `/app/provision.mjs` and `/app/web` on the base. The host
  builds it offline (`--pull=never`, no network) with the commit time as every
  timestamp. It keeps the time of the first build from a received package in the
  release's `built-at` and sets it in the image, so rebuilding the release gives the
  same image ID. The image is labelled with the commit and the package hash and tagged
  `phone-relay-receiver:<short commit>`.

Keep both private: the package moves over SSH and the image never leaves the host
or reaches a registry. `npm run test:image` builds the package, builds the image
from it with the host's own steps, and checks both.

The image runs as `node` with `MIRROR_CONFIG=/config/config.json` and
`MIRROR_BIND_HOST=0.0.0.0`, the container's own interface. Its configuration is a
separate private `container-config.json` whose `databaseFile` is
`/data/receiver.sqlite` and whose `webDirectory` is `/app/web`. `install` writes
these values only into a new configuration; an existing one is left unchanged. The receiver
handles SIGTERM itself, so a stop closes it promptly without an init process.

### Deploying with `scripts/receiver`

`scripts/receiver` (also `npm run receiver -- <command>`) runs on the workstation
and drives the receiver host over SSH with `src/tailnet/deploy/remote.sh`. Copy
`deploy.env.example` to the git-ignored `deploy.env` and set the SSH target, the
host's private data directory and the private origin. The host runs the receiver
as a rootless Podman Quadlet user service rendered from
`src/tailnet/deploy/phone-relay-receiver.container.in`.

| Command                                | Effect                                                                                                                                                                             |
| -------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `install [--dry-run]`                  | Prepares a host: Podman (pacman or dnf, with sudo), a subuid/subgid range, lingering, private directories and, if missing, `container-config.json`. Prints the next steps.         |
| `deploy [--dry-run] [--yes]`           | Packages the pushed, clean `HEAD`, copies the package, builds the image on the host, smoke-tests it, backs up the database, switches the unit and verifies; rolls back on failure. |
| `enroll [--dry-run] [--yes]`           | Issues a phone enrollment code and opens its QR code on the workstation. If a phone is enrolled, asks before issuing one that can replace it.                                      |
| `status`                               | Read-only: service, running image, private HTTPS checks, database counters and whether the installed unit matches the template.                                                    |
| `rollback [--dry-run] [--yes]`         | Switches to the previously recorded image with the same backup and verification, rebuilding it from its kept package if it is missing.                                             |
| `prune [--keep N] [--dry-run] [--yes]` | Removes images, packages, archives and backups of releases outside the newest N (default 3), the current and the previous.                                                         |

`--dry-run` changes nothing on the host. For `deploy` it builds the package
locally and prints the plan, with the package's size and hash and whether the host
already has the base, and the unit diff.
Without `--yes`, every changing command asks for confirmation; `enroll` asks only when a
phone is already enrolled. Deploying, rolling back and pruning change the live receiver.

`enroll` opens the image with `xdg-open`, from the `xdg-utils` package; without it, open the
file it names yourself. The code is a secret until it is used or expires, so the host keeps
no copy, and the workstation's is deleted when you press Enter. Issuing a code cancels the
previous one. An enrolled phone stays enrolled until you approve the code in Phone Relay.

`deploy` refuses a dirty working tree, an unpushed commit and a missing host
configuration. Its steps are:

1. Build the app package from `git archive HEAD` with rootless Podman under
   `nice`/`ionice`, and hash it.
2. Copy it to `releases/image-<tag>/` (0700) on the host and verify it: the
   tarball's hash, then exactly the manifest's files, each with its hash, and no
   links. Pull the base only by its pinned digest and only if the host lacks it;
   if it cannot be pulled, stop before touching the receiver. The host never runs
   npm or fetches packages. Build `phone-relay-receiver:<short commit>` from the
   package and print its image ID, its files' hashes and its Node version.
3. Run the image on `RECEIVER_SMOKE_PORT` against a temporary database: dashboard,
   `no-store`, CSP nonce, anonymous 401, wrong Host 403, configuration and
   traversal 404, no off-loopback listener, private database file and a prompt stop.
4. Snapshot the live database read-only through the image's Node (`quick_check`,
   counters, file identity, truncated trust hashes) and back it up with
   `VACUUM INTO` into the release directory (0600).
5. Write the rendered unit, `daemon-reload` and restart; check the running image,
   loopback and private HTTPS, then compare a second snapshot. A session request
   over loopback carries no login and must get 401. Over private HTTPS, Serve
   attaches the host's own Tailscale login, so it must get the owner's session
   (200): a 401 means the login didn't arrive, a 403 that `ownerLogin` is not the
   host's login. Configuration and phone fingerprints and the file identity must not
   change and counters must not go backwards; a changed recipient set only warns.
6. Record the tag in `releases/deployments.log` and print a Markdown evidence
   block for your deployment records: the package's size and
   hash, the base, the host's image ID, file hashes and Node version, and the
   checks above.

Releases deployed before app packages keep their image archives, which `rollback`
loads if their image is missing. The host keeps each package, so `rollback` can
rebuild an image `prune` has not removed.

Each step prints statuses, counters and hashes only. Settings reach the host in
the uploaded script, not on the SSH command line, which tailscaled logs.

### Running the container by hand

Mount the configuration read-only and the private database directory at `/data`,
and publish only to host loopback. Never publish `3000:3000` without an address:
that exposes the receiver on every host interface. Rootless Podman's
`--userns=keep-id` keeps the database owned by the host user with its 0600/0700
modes; Docker uses `--user "$(id -u):$(id -g)"` instead. On SELinux hosts, the
shared `:z` label lets the service and the script's own containers use the
same database directory.

For a receiver deployed with the script, use `scripts/receiver enroll`. By hand,
provisioning runs as a one-off container that mounts the configuration's
directory read-write, because it writes the enrollment outputs beside the
configuration and issues the code in the live database. Append the current
installation ID for a replacement, as above:

```bash
podman run --rm --read-only --cap-drop=all --security-opt no-new-privileges \
  --userns=keep-id \
  -v /absolute/private/phone-relay:/config:z \
  -v /absolute/private/phone-relay/state:/data:z \
  --entrypoint node "localhost/phone-relay-receiver:<tag>" \
  /app/provision.mjs /config/container-config.json
```

### The Quadlet service

The template's unit, installed as
`~/.config/containers/systemd/phone-relay-receiver-container.container`, generates
`phone-relay-receiver-container.service`. Quadlet runs the container inside the service's control
group, so `MemoryMax=256M` and `CPUQuota=50%` bound the receiver with Podman's
helpers. `Restart=on-failure` restarts it five seconds after a crash, at most five
starts in five minutes; a clean stop exits 0 and stays stopped. Generated units
cannot be enabled or disabled: the `[Install]` section enables startup at each
`daemon-reload`, and lingering starts it at boot.

## Android and dashboard setup

1. Connect the phone to the owner's Tailscale account and open Phone Relay. Until
   its first sync the app guides you through these steps in place of the home
   screen. There is no sign-in: the phone takes the owner ID and the receiver's
   `https://host.tailnet.ts.net` address from the enrollment code. Scan the code
   (`scripts/receiver enroll` shows it for a deployed receiver), grant camera access,
   check that the address shown is your receiver's, and explicitly approve while
   unlocked. That check is what stops someone else's code. No image is saved.
2. Open the dashboard on that same private origin from a device signed in to the
   owner's Tailscale account, and choose
   **Pair this browser**. The app shows the address. Scan the QR in Phone Relay and approve the displayed
   origin/browser/request. Only the camera path accepts QR content; no Intent/ADB
   approval hook is exported.
3. The phone initially reports approval, not pairing. Keep the browser open for
   encrypted proof verification and confirmation. Both sides recover
   acknowledgements by themselves, and the app moves on once the browser confirms.
   Pairing acknowledgement alone does not claim capture has started.
4. **Forget this browser** deletes local keys, not
   receiver recipients. An abandoned approval reserves its epoch until completion
   or five-minute expiry. On Android, retry a saved operation unchanged after network
   loss. An approval the receiver hasn't acknowledged can be discarded locally without
   resetting counters or revoking anything. The phone forgets that browser's key, as it does
   when an approval is refused or runs out: if the browser finishes pairing anyway, it is
   flagged like any other unapproved one. An enrollment the receiver refused
   or no longer recognizes cannot be discarded that way: **Set up again** confirms,
   performs the same full installation reset as **Disconnect this phone**, and starts
   over with a new enrollment code. The phone can enroll again once the receiver has
   confirmed the reset, or after the owner chooses **Set up anyway**; it then keeps
   sending the old reset in the background.
   **Paired browsers** lists the profile IDs the receiver reports, flags keys the
   phone has not pinned, and offers individual unlocked revocation. The phone pins
   new keys by QR scan; installations paired before key pinning adopt the receiver's
   existing recipient list once. While a flagged browser is listed, uploads pause; revoke it to
   resume. Revoking drops a saved QR approval the receiver hasn't acknowledged. Saved revocation
   intent pauses uploads until acknowledged. Refresh/reopen management to retry;
   background recovery also retries saved intent. Final-browser removal clears
   remote content at acknowledgement.
5. Pairing the first browser turns mirroring on, and nothing is captured before
   notification access. Every app starts selected, so the app shows **Select apps**
   before it asks for access. To add a browser later, use **Pair a browser** in the
   app's **Settings**. Publication encrypts to every
   approved recipient key, including profiles that were only forgotten locally;
   revoke those under **Paired browsers**. Publication continues while the phone is
   locked unless **Sync only while unlocked** is on or the phone was paired before
   locked syncing. To stop, turn off **Mirror notifications**, verify the
   online list clears, then revoke notification access; pairing is retained.
