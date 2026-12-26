# Development

How to build, run and test Phone Relay. The [README](README.md) says what it does and how
to set it up.

## Getting started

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
time controlled. It covers the owner refusal, the layouts with and without texts, the
state cards, the Settings dialog and theme controls, and live relative timestamps.

## Android tools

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

## Web dashboard code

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

## Debugging the browser connection

Load the private dashboard with `?debugConnection=1` to opt into a
collapsible **Connection debug · this tab** part of the **Settings** dialog. It keeps the last 100 fixed-label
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

## Tests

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
Safari is untested.

Parts of the Android app have been tried on an Android 8.0 emulator, but never on a real
Android 8 phone or on Android 8.1.

`npm run test:image` builds the app package and, from it, the
[receiver image](src/tailnet/README.md#receiver-image) with Podman (or Docker, or
the engine named by `CONTAINER_ENGINE`), and runs it with deployment-style
hardening and a loopback-only published port. It checks the package's contents and
manifest, the dashboard, access rejections, file privacy, provisioning and
graceful stop. With Podman it builds through the receiver host's own steps and
checks that tampered packages are refused, a missing image is rebuilt and an
enrollment code leaves no copy on the host. Run it on its own; `npm test` does not
include it.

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

`npm test` runs the default Vitest suites, the dashboard's, the receiver's and the scripts',
after the same builds. The receiver's tests drive its real HTTP server and SQLite
database, with time controlled at the external boundary.

### README screenshots

The dashboard images in `assets/screenshots` use made-up notifications. To take them
again, build the dashboard and overwrite them:

```bash
npm run build
DASHBOARD_SCREENSHOTS=assets/screenshots npx vitest run tests/tailnet/pairing-ui.test.ts -t captures
```

## Android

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

### Disposable Android emulator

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
