# Phone Relay

A personal Android app, a private web dashboard and a private tailnet receiver that mirror a phone's notifications to paired browsers.

Opt-in, end-to-end encrypted [notification mirroring](#notification-mirroring) builds on private-tailnet pairing; it is not production rollout-ready. Phone Relay uses no Firebase or Google Play services.

It serves one owner with one phone. The receiver runs on a Linux host in the owner's
[Tailscale](https://tailscale.com) network, serves the dashboard there over private
HTTPS, and relays what it cannot read. Nothing is exposed to the public internet.

## Setup

You need a Tailscale network with MagicDNS and HTTPS certificates enabled, a Linux
host in it for the receiver, a workstation with this repository, and a phone with
Android 8 or newer. The host, the phone and each browser's computer must be signed in
to the same Tailscale account.

1. Prepare the workstation as in [Development](#development) and
   [Android tools](#android-tools). Packaging the receiver also needs rootless Podman.
2. Set up the receiver, as in
   [First deployment](src/tailnet/README.md#first-deployment).
3. [Install the app](#install-the-app) on the phone.
4. Enroll the phone, pair a browser and turn on mirroring, as in
   [Android and dashboard setup](src/tailnet/README.md#android-and-dashboard-setup).

### Android tools

`src/android/env.sh` activates Android tools kept outside Git, under
`${XDG_DATA_HOME:-$HOME/.local/share}/phone-relay/toolchains`, with this layout:

```text
toolchains/
  jdk21/bin/java
  jdk21/bin/javac
  android-sdk/cmdline-tools/latest/bin/sdkmanager
  android-sdk/platform-tools/adb
  android-sdk/platforms/android-36/
  android-sdk/build-tools/35.0.0/
```

Set `PHONE_RELAY_TOOLCHAINS` before sourcing it to use a different location. With an
SDK and JDK installed elsewhere, such as by Android Studio, skip the script and set
`JAVA_HOME` and `ANDROID_HOME` yourself.

Use official [Temurin JDK 21 releases](https://github.com/adoptium/temurin21-binaries/releases)
and [Android command-line tools](https://developer.android.com/studio#command-tools).
Verify downloaded archives against their published checksums. Extract the JDK into
`jdk21` and the command-line tools into `android-sdk/cmdline-tools/latest`, then
install the required packages from the repository root, accepting the SDK licenses:

```bash
source src/android/env.sh
sdkmanager --sdk_root="$ANDROID_HOME" 'platform-tools' 'platforms;android-36' 'build-tools;35.0.0'
```

Activate the installation in each new shell and check it:

```bash
source src/android/env.sh
java -version
adb version
sdkmanager --sdk_root="$ANDROID_HOME" --list_installed
```

### Install the app

Enable developer options and USB debugging on the phone, connect it, and accept its
debugging prompt. Then build and install the APK:

```bash
source src/android/env.sh
adb devices
cd src/android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Alternatively, transfer the APK and temporarily allow installation from the file
manager you use. Connect the phone to the owner's Tailscale account, open **Phone
Relay**, tap the **Phone connection** card and select **Set up this phone**, then
enroll it with an enrollment code from your receiver. Allow the notification
permission requested during setup: the connection-status prompt and the mirroring
test notification use it.

Enrolling a new installation replaces the single enrolled phone; there is no
multi-phone list. Keep the same installation to retain its generated identity:
clearing app data or reinstalling requires enrolling again. After a restart, unlock
the phone once. Settings force-stop requires reopening the app.

## Development

Use Node **24.12 or newer**, npm, JDK **21**, and Android SDK **36** with
Build Tools **35.0.0**.
The Gradle 8.11.1 wrapper is committed. Android Studio can install the SDK
and provides a compatible JDK. `JAVA_HOME` must point to a full JDK.
The web dashboard uses React, TypeScript, Vite, Radix Primitives, and Emotion;
Android uses native Kotlin. No Tailwind or shadcn tooling is required.

```bash
nvm install
nvm use
npm ci
npm run dev
```

Local configuration and credentials are ignored by Git. The dashboard has no
sign-in: on the private origin the receiver recognizes the owner by the Tailscale
login that Serve attaches, and shows any other login **Not your Tailscale login**.

```bash
npm run typecheck
npm run format
npm run lint
npm run build
npm run test:web
npm run test:pairing
npm run test:interop
npm run test:image
npm test
```

`npm run test:web` uses React Testing Library, user-event, and jest-dom to check
the rendered dashboard in a DOM environment, with the receiver's responses and
time controlled. It covers the owner refusal, the notifications-first panel, the
settings view and theme controls, and live relative timestamps.

### Web presentation

Radix supplies the Select, Tooltip, and Collapsible interactions. Shared
Emotion-styled semantic elements live in `src/web/ui.tsx`; domain-specific layout
stays beside its owning component. The shared light/dark semantic palette lives
in `src/web/theme.css`, loaded before React along with the saved theme script.
`src/web/style.css` contains only the system font stacks and document-wide defaults.

Use the primitive's standard API rather than adding behavior wrappers. To add a
new interaction, install only the required package, for example:

```bash
npm install --workspace @phone-relay/web @radix-ui/react-dialog
```

Only do this when a feature actually uses it; style it with Emotion and the
existing semantic tokens. Update an existing dependency explicitly, for example
`npm update --workspace @phone-relay/web @radix-ui/react-select`, then run
typechecking, web tests, pairing/browser tests, lint, and build. Commit the lockfile.
There is no component-generation command or utility-CSS build integration.

The private receiver issues a fresh style nonce per HTML response; `main.tsx`
passes it to Emotion's cache and Radix's scroll-lock stylesheet, and the Select
viewport receives the same nonce. This keeps the CSP free of `unsafe-inline` and
`unsafe-eval`. Do not reuse/cache the nonce-bearing HTML or authorize arbitrary
style tags. The Vite dev server has no style CSP and runs the same application
without a nonce.

### Debugging the private browser connection

Load the signed-in private dashboard with `?debugConnection=1` to opt into a
collapsible **Connection debug · this tab** part of the **Settings** view. It keeps the last 100 fixed-label
events in memory, newest first, with UTC timestamps and request durations: session
checks, long-poll waits, failures, retries/recovery, visibility cancellation and
verified notification states. It records no notification content, owner/browser IDs,
tokens or raw errors and sends/persists nothing. Reload, forgetting this
browser or a changed pairing generation clears it; a rejected pairing keeps it until
the browser is forgotten. Remove the query parameter and reload to disable it.

Normal long-poll waits last up to 25 seconds. A brief outage may produce no failed
request; a retry starting is not recovery until its response arrives. Transport
recovery is separate from verified notification synchronization or phone
connectivity.

### Tests

`npm run test:pairing` checks the tailnet receiver and the browser cryptography. It and the full `npm test` require Chromium: install
the pinned Playwright browser with `npx playwright install chromium --only-shell`.
See the [private tailnet receiver](src/tailnet/README.md) for private-origin setup.

`npm run test:pairing` and `npm test` build the web dashboard and the receiver
first. The real-browser setup test uses that production CSS with the
full dashboard and actual theme control, covering Light, Dark and both System
preferences. This catches minifier-only theme regressions that source-CSS tests
miss. Optional Firefox coverage uses the same test without your personal profile:

```bash
npx playwright install firefox
PAIRING_BROWSER=firefox npm run test:pairing
```

Both browser selections exercise pending and paired non-extractable keys through
full browser restart. The rendered setup also checks expired-confirmation recovery
and denied origin storage. Desktop Chromium/Firefox persistent profiles are tested;
private-session/site-data loss requires fresh approval, not exported-key recovery.
Safari and Android API 26/27 runtime behavior are not established by this trial.

`npm run test:image` builds the app package and, from it, the
[receiver image](src/tailnet/README.md#receiver-image) with Podman (or Docker, or
the engine named by `CONTAINER_ENGINE`), and runs it with deployment-style
hardening and a loopback-only published port. It checks the package's contents and
manifest, the dashboard, access rejections, file privacy, provisioning and
graceful stop. With Podman it builds through the receiver host's own steps and
checks that tampered packages are refused and a missing image is rebuilt. Run it
on its own; `npm test` does not include it.

`npm run test:interop` generates fresh Android JVM fixtures for ordinary, silent,
rich and maximum-size publications, then replays them through the receiver and
Chromium, and has Android code open a text that the dashboard's code encrypted. It requires the [Android tools](#android-tools) and pinned
Chromium, and fails unless **all four** browser tests pass. Fixtures and screenshots
are private to the run and cleaned up on exit. Run it on its own. It does not need
an emulator or install an APK. The listener and ranking/DND cases use separate
instrumentation exports. Ordinary `test:pairing` and `npm test` skip fixture-backed
cases when their exports are absent.

To opt into the versioned pre-push hook for this clone, run
`git config --local core.hooksPath .githooks` (this selects the repository's hooks
instead of your current hooks path). The hook runs typecheck, lint and dashboard
tests against the current working tree, stopping at the first failure. To return
to the default hooks path, run `git config --local --unset core.hooksPath`.

`npm run lint` uses Podman to run a digest-pinned ShellCheck on the receiver,
deployment helper, interop runner and pre-push hook. The receiver is installed
and deployed with
[`scripts/receiver`](src/tailnet/README.md#deploying-with-scriptsreceiver)
(`npm run receiver -- status`), configured by a git-ignored `deploy.env`.

`npm test` runs the default Vitest suites, the dashboard's and the receiver's,
after the same builds. The receiver's tests drive its real HTTP server and SQLite
database, with time controlled at the external boundary.

### Android

Android commands:

```bash
source src/android/env.sh
cd src/android
./gradlew :app:ktlintFormat
nice -n 15 ionice -c 3 ./gradlew :app:ktlintCheck :app:lintDebug :app:assembleDebug :app:testDebugUnitTest
./gradlew :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`src/android/env.sh` activates the [Android tools](#android-tools) for the current
shell. Gradle uses at most two workers, a 512 MiB JVM heap, a 256 MiB Kotlin daemon
heap, and no persistent Gradle daemon. Run builds and emulator suites serially.

`local.properties` may contain `sdk.dir=/absolute/path/to/Android/sdk` if
`ANDROID_HOME` is not configured. Dependency locks are committed; regenerate
them deliberately with `./gradlew :app:dependencies --write-locks` when updating
Android dependencies.

Native extraction tests use dependency-locked Robolectric 4.17 with framework
`Notification`/`Bundle` fixtures, including API 26/28 big-text coverage. The first
run also downloads Robolectric's versioned Android framework artifact from Maven
Central into its user cache. Tests keep the existing 128 MiB test JVM heap and run
one test class per fresh JVM, serially, to isolate Android/WorkManager
singletons and release Robolectric sandboxes before memory-bounded publication
fixtures. They do not install APKs or observe the phone's personal notifications.

The app-selection instrumentation APK contains a controlled non-launcher inventory
fixture and actual Android preferences checks. Building it does not install or run
it. `:app:connectedDebugAndroidTest` installs both APKs and changes selection settings
temporarily: run it only on a [disposable test emulator](#disposable-android-emulator)
that is not set up (no enrollment), with mirroring off and notification-listener
access denied. Do not run it on a phone you use.

#### Disposable Android emulator

For minimum-runtime checks on Linux, use KVM and the AOSP
`system-images;android-26;default;x86_64` image with the SDK's `emulator` package.
Store the disposable virtual device on the home filesystem: the default userdata
disk can be larger than the free space in `/tmp`. Check the **Avail** column
on the target filesystem before creating or starting the AVD. Allow room for
userdata (some profiles request 12 GB) as well as the other writable images.

```bash
source src/android/env.sh
sdkmanager --sdk_root="$ANDROID_HOME" 'emulator' 'system-images;android-26;default;x86_64'
export ANDROID_AVD_HOME="${XDG_DATA_HOME:-$HOME/.local/share}/phone-relay/avd"
mkdir -p "$ANDROID_AVD_HOME"
df -h "$ANDROID_AVD_HOME" /tmp
```

In the same shell, create a fresh device for the trial; it is not set up. The
following headless configuration uses two virtual cores, 1,536 MiB guest RAM,
software graphics and no snapshots:

```bash
avd="phone-relay-api26-$(date +%s)"
echo no | avdmanager create avd --name "$avd" --package 'system-images;android-26;default;x86_64'
"$ANDROID_HOME/emulator/emulator" -avd "$avd" -cores 2 -memory 1536 -no-window -no-snapshot -gpu swangle
```

Use `adb devices` to identify the emulator and `adb -s <emulator-serial>` for
targeted commands. After stopping the emulator, remove just this trial's AVD with
`avdmanager delete avd --name "$avd"` in the shell that created it.

## Dashboard

The dashboard is one panel centred on the page in the Night Line look: neutral
greys, near-black in dark mode and near-white in light mode, the system sans for
all text with tabular figures for times and the percentage, sentence-case headings
at medium weight in the muted colour, monospace only for browser IDs and the
connection debug log, no text larger than 15 px, and colour only where something
needs the owner. It loads no remote fonts. **Settings**, the sliders in
the panel header's top-right corner, opens the settings view inside the panel in
place of the notifications, which stay loaded underneath; **Back to
notifications** returns to them and to the button that opened the view. Settings
hold the theme (Light, Dark, and System, saved in this browser); on the private
origin they also hold **Desktop notifications**, on by default, the connection
diagnostics and, once paired, this browser's ID, followed by its name on the phone or
its own description such as "Firefox on Linux", and **Forget this browser**. They also
show the receiver and dashboard version: its commit and when it was deployed. One tab
per browser is active. Any other is blurred under **Phone Relay is open in another tab**,
keeps what it last showed and asks the receiver for nothing, until **Use this tab** makes
it the active one or the active tab closes, when the longest-waiting tab takes over.
Reloading the active tab keeps it active. On the private origin the owner's
dashboard leads with notifications. Its status sits in the header, between the
title and the settings button: a tone icon and a short headline such as
**Paired & synced · 22:14** or **Pair this browser**, coloured when it is not OK. Clicking
it opens the explanation, in at most three sentences, and when the status last
changed. While some part of the relay is not OK, three relay dots under the
header, phone, receiver and this browser, show
which part is broken: a filled neutral dot is OK, a coloured dot with a dashed
line beside it is Waiting, Action needed, Failed or Off, and a hollow ring is a
part this browser cannot see. The phone dot means the phone synced recently, not
that it is online now; screen readers hear the row as one sentence, such as
"Phone: Failed, receiver: OK, this browser: OK". While every part is OK the row is
hidden and the status alone carries the state. While the receiver can't be
reached, **Last verified sync · _time_** under the dots dates the notifications.
After a deploy that changes the dashboard, the active tab is blurred under **Dashboard
updated** with **Reload**; a tab never reloads by itself.
Below comes one compact, newest-first list, each notification showing its app's
20 px icon, name and age with its text clamped to two lines and **Show more** to
expand it. The phone
sends each app's launcher icon as a small PNG inside the encrypted notification; an app without one shows a neutral
square. Pointing at an item, or reaching it with the keyboard, shows **Copy** and
**Dismiss**. Copy takes the text under the title, or the title when there is none.
A dismissed item leaves this browser's list only, and its desktop notification closes.
It returns when its content or time changes, and sometimes once unchanged, such as after
a browser is paired or revoked; while any are dismissed, a line such as **2 dismissed**
with **Restore** ends the list. [Pushed text](#notification-mirroring) has an arrow icon
and the name **Pushed text**, and its web links open in a new tab.
**Desktop notifications** shows each notification that arrives, and each new message in a
chat, on this computer's desktop while you are not looking at the dashboard; clicking one
brings the dashboard to the front. The first click on a synced dashboard asks for the
browser's permission, and anything but allowing it turns the setting off. The tab must
stay open, and keeps checking in the
background. The desktop keeps the text in its own notification list and may show it on
the lock screen.
While this browser is not paired, a pairing step card (show code, approve
on phone, confirmed) takes the list's place. System follows the device's appearance
preference. Times show their age in one unit, such as **< 1m ago**, **5m ago**,
**3h ago** or **2d ago**, and update while the page is open. Hover or focus a time
to reveal its full local date and time with its timezone; Escape dismisses the
tooltip.

Android follows the system light/dark appearance with a Material 3 theme in the
dashboard's Night Line colours: neutral greys, the text colour as the accent, and
colour only on tones that need the owner. All text uses the offline system
sans-serif font (Roboto on standard Android), no larger than 15 sp, with tabular
figures for times; monospace is kept for the receiver address field. Headings are
sentence case at medium weight in the muted colour, and copy uses the owner's
words, with guidance of at most three sentences.
The app opens to a home screen with the logo at 22 dp beside "Phone Relay", the
**Notification mirroring** status card and the phone connection. A connected
phone is a plain **Phone connection** row that opens its settings; the **Phone
connection** card takes its place whenever the phone needs setting up, a
connection check fails or a phone reset is in progress or failed. A relay row above them appears only when some part of the relay is not
OK. It shows this phone, the receiver and the browsers as three dots: a filled
neutral dot is OK, a coloured dot with a dashed line beside it is Waiting, Action
needed, Failed or Off, and a hollow ring is a part the phone cannot see. The
browsers are OK only once a sync has reached them, and a failed upload dashes the
line between two OK dots. Screen readers hear the row as one sentence, such as
"This phone OK, link to receiver Failed, receiver OK, browsers unknown". A card
shows a tone icon, a headline in its tone's colour (OK stays the text colour) and
one small line with any note and when it last changed; tapping it opens the
full reason and one action, the fix where there is one, such as setting up the
phone or opening notification access, and otherwise the mirroring settings. A
phone security reset in progress overrides the mirroring status.
**Notification mirroring** settings lead with the same status card, followed by
each setting as a row with a short subtitle and an information button that opens
its full explanation, the rows grouped on panels separated by spacing. **Phone
connection** settings show the connection status and **Disconnect this phone**.
Connection errors expose underlying causes and
available error codes, such as the receiver's HTTP status, instead of generic
task-wrapper messages. **Browser pairing** shows
its status and three steps, **Set up phone**, **Approve browser** and **Browser
confirms**, with its guidance behind an information button. **Paired browsers**
lists each browser with when it was paired and last seen, and marks only a
browser this phone did not approve. The dashboard header, favicon, and adaptive launcher share the circular
arrow mark. Phone notifications have a separate monochrome icon with transparent
negative space.
The web uses the system sans and monospace stacks and requests no font from any
host. See [font sources and artwork attribution](assets/fonts/README.md).

The phone has no sign-in. Scanning an enrollment code from the receiver is its
only setup step: the phone takes the owner ID from that code, and the receiver
recognizes the owner by the Tailscale login that Serve attaches, so requests carry
no bearer token. The connection is checked quietly after enrollment, on app open
and by a unique daily background job, which Android idle state and force-stop can
delay: the phone reads the receiver's session and confirms it names this
installation and its key. Connected means the receiver holds this enrollment, not
that the phone is online. A **Retry connection check** action appears only after a
failed check.
Background problems requiring user action produce one recovery notification, in its
own **Connection status** channel; if Android blocks it, the reason remains visible
on the next app open. It clears after recovery, and
an enrolled phone that loses its enrollment, or that the receiver no longer
knows, asks to be set up again; temporary network failures retry quietly.
**Disconnect this phone** clears the prompt and cancels checks. It is also
offered for a first enrollment the receiver refused for good, the only way to
scan a new code without clearing the app's data.

The receiver and the dashboard share protocol types and limits in
`src/tailnet/contracts.ts`, which imports no server libraries.

## Notification mirroring

Mirroring is opt-in and off by default. The phone encrypts each notification to
approved browser profiles and publishes it through a private tailnet receiver;
the receiver cannot read notification content. See
[how content is protected](src/tailnet/README.md#how-content-is-protected).

**Pairing.** Native camera/Keystore enrollment and dashboard QR approval pair a
browser profile with the phone. Native setup/approval, browser management and
saved-revocation recovery share one durable-command implementation behind
restricted task interfaces.

**Publication.** Live post/update/removal publishes bounded incremental snapshots
that reuse unchanged encrypted records and commit atomically, up to 200 records of
16,000 codepoints each.

**Select apps.** **Notification mirroring** settings open **Select apps**, where
each app has its icon, when Android provides one, and a switch. A search matches
app names and package names, and **Select all** and **Deselect all** apply to the
apps shown, becoming **Select matches** and **Deselect matches** while a search is
active. Icons and the inventory stay on the phone. The full personal-profile installed-app inventory includes non-launcher apps. All apps start
selected; locally saved exclusions also apply to Phone Relay and ongoing
notifications. Changes reconcile current state without another notification post;
offline browsers retain an explicitly last-synced view until synchronization.

**Skip silent notifications** is one toggle, off by default and saved on the phone.
Its subtitle reads **Leaves out Low and Min importance notifications**: only effective
Android Low/Min ranking is excluded, not Default-or-higher notifications muted by DND or volume.
Unknown ranking remains eligible. Settings and ranking changes reconcile active
notifications before encryption/upload, independently of browser presentation.

**Expanded and grouped content.** Supported Android expanded text/headings, style summary text, MessagingStyle sender/
conversation/message lines and InboxStyle lines remain encrypted through
publication. The browser shows one newest-first list. As in the phone's drawer, a
group summary is hidden while one of its app's notifications in the same Android
group is listed, and shows only when none is.

**Pushed text.** **Push text** on the phone's home screen, shown while mirroring is
on, sends typed text to the paired browsers. Sharing text or a link to Phone Relay
from another app opens the same screen filled in; only **Push** sends it. A text of
up to 16,000 characters stays until the first sync after 24 hours, or until
**Remove**; a twenty-first push drops the oldest. While more than one browser is
paired, **Send to** picks one of them or **All browsers**, where the screen starts; only
the chosen browser can decrypt the text, the choice stays until the screen is closed,
and revoking that browser erases it from the
phone. The list shows where each text goes. It travels as a record of the
notification sync, so it needs mirroring on, notification access and a paired
browser; without them the screen shows the reason in place of **Push**. A text that
can't sync yet is saved encrypted, marked **Waiting to sync**, and goes out with the
next successful sync. Turning mirroring off or disconnecting the phone erases the
saved texts.

**Pushed text to the phone.** **Push text** in the dashboard, shown while the browser is
synced, sends typed text of up to 16,000 characters to the phone. The dashboard lists it
as **Waiting for phone**, with **Remove**, until the phone has it; only the browser that
sent it lists it. A phone in use, unlocked with its screen on, gets the text within
seconds. Otherwise it arrives with the next sync, such as at the unlock. After 24 hours
the row reads **Not delivered**. At most 20 texts wait per browser.

The phone shows a notification with **Copy** and, when the text has a web link,
**Open**. A locked screen never shows it, whatever Android's setting; when a text arrives
there, it shows **Text from your dashboard** without the text or the browser's name, until
the unlock. Neither is mirrored back. Tapping a text's notification opens it in full on the
**Push text** screen, which lists texts in both directions and keeps a received one, at most
20, for 24 hours from sending. Turning mirroring off, revoking the browser or disconnecting
the phone erases received texts. The
receiver never holds readable text.

**Paired browsers.** Phone settings lead with a status card and list each profile
by its browser name, or "Unnamed browser" for one paired before names, then when
it was paired and last seen and the first eight characters of its browser ID. The
dashboard shows the same short ID and its own name beside **this browser**. A
profile this phone did not approve is marked so. Tapping an approved profile
renames it on the phone; the dashboard keeps the name from its approval until it
pairs again. Each profile has individual unlocked-owner revocation. Revocation intent is saved
before networking; uploads pause until the receiver acknowledges the cutover.
Remaining profiles keep their pairings, and current records are freshly encrypted
for the new recipient generation. Removing the last profile stops capture and
clears remote content on acknowledgement, without erasing previously copied data.
The phone pins new browser keys by QR scan. Installations paired before key pinning
adopt the receiver's existing recipient list once. After that, an unrecognized
recipient key pauses uploads and is flagged for revocation.

**Recovery.** The phone saves a bounded encrypted publication checkpoint in
no-backup storage and schedules network-constrained WorkManager retries.
Every retry first checks readiness and re-observes the active listener with current
filters; removed offline notifications are not replayed from disk. Pending approved
revocation intent is retried before notification publication. The phone publishes
while locked once it has been unlocked since boot, unless **Sync only while
unlocked** is on or the installation was paired before locked syncing. Unlock-required,
rejected credentials and transient failures have distinct phone states.

**Stop and access loss.** Turning mirroring off or losing notification access discards encrypted pending
content and durably requests online cleanup, without forgetting browser pairings.
Offline cleanup survives restart; re-enable/regrant completes that clear before
rebuilding current eligible notifications. Pending cleanup and actual failures are
shown separately. Disconnected browsers may retain their last-synced view until a
verified clear arrives or the 24-hour display boundary is reached.

**Security reset.** **Disconnect this phone** performs a full local mirroring security reset and saves only
installation-bound destruction authority for deferred remote cleanup. Local keys/
checkpoints are deleted before any network retry; all approvals are invalidated
when the receiver acknowledges reset. Replacement requires new enrollment and
browser approval, and old reset/upload authority cannot affect it. Pending/failing
remote cleanup is shown separately from the local reset.

**Browser lifetime.** Browser pairing and notifications share one authorized-lifetime owner.
IndexedDB upgrades to guarded version 2 without replacing keys; close/reload old
tabs if they block the upgrade. Atomic transitions preserve replay metadata and
fence forgotten generations. Real cross-tab messaging is required; committed key
deletion is distinguished from cross-tab notification failure when forgetting.

**Renewal and expiry.** An independent, network-constrained 12-hour phone check re-observes the active
listener through durable recovery. Unchanged observations renew a signed manifest
without rewriting records; within an hour of acknowledging an identical snapshot
the phone sends nothing. Browser display expires 24 hours after server-accepted
sync, including empty snapshots, without needing another event. Receiver startup
and daily maintenance sweep expired content and abandoned staging. Android can
delay renewal; expiry is not proof that the phone is offline, and daily cleanup
is not an exact physical-deletion deadline.

**Send test notification** posts an ordinary, potentially audible Phone Relay
sample from **Notification mirroring** settings. Its progress shows three steps,
**Posted**, **Observed** and **Uploaded**, marks the step that stopped with a
one-line reason, and opens the full explanation on tap. It respects posting/channel settings,
master/readiness, app selection and Low/Min filtering. Latest-attempt progress is
process-local; **Uploaded** requires acknowledgement of a snapshot containing that
attempt. Only once it is reached do its details say, in one sentence, that an
upload doesn't mean a browser has shown it. Offline recovery uses current state,
not archived arrivals.

## Documentation

- [Private tailnet receiver](src/tailnet/README.md): receiver setup, deployment and
  how content is protected
- [Domain glossary](GLOSSARY.md)
- [Font sources and artwork attribution](assets/fonts/README.md)

## License

[MIT](LICENSE). The branding arrow comes from DM Sans, under its own
[Open Font License](assets/fonts/DM-Sans-OFL.txt).
