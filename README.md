# Phone Relay

See your Android phone's notifications in the browser on your computer, without sending
them through anyone else's server.

<p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/dashboard-dark.png">
    <img src="assets/screenshots/dashboard-light.png" alt="The dashboard with notifications as cards on the left, one offering to copy a sign-in code, and a chat of texts between the phone and the browser on the right" width="840">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/phone-home-dark.png">
    <img src="assets/screenshots/phone-home-light.png" alt="The Phone Relay app: the sync status under its name, a chat of texts between the phone and its browsers, and the push box at the bottom" width="280">
  </picture>
</p>

Phone Relay is a personal project for one person with one phone. It is not ready for
production use.

## What it does

- **Shows your phone's notifications** in a private web dashboard, newest first, and on
  your computer's desktop as they arrive.
- **Sends text both ways.** Push a link or a note from the phone to your browsers, or from
  a browser to the phone.
- **Leaves out what you choose.** Pick which apps are sent, and skip silent notifications.
- **Keeps it private.** Notifications are encrypted on the phone for the browsers you paired.

## How it works

Phone Relay has three parts, all inside your own [Tailscale](https://tailscale.com)
network:

1. **The Android app** encrypts each notification for your paired browsers and sends it to
   the receiver.
2. **The receiver**, a small server on a Linux machine of yours, stores the encrypted
   notifications and serves the dashboard. It has no key to read them. But someone who takes
   over that machine could change the dashboard so that it sends them what you see there.
3. **The dashboard** decrypts them in your browser.

Nothing is exposed to the public internet, and there is no Firebase or Google Play
services. [How content is protected](src/tailnet/README.md#how-content-is-protected) has
the details.

## Setup

You need:

- a Tailscale network with MagicDNS and HTTPS certificates turned on, under
  [DNS](https://login.tailscale.com/admin/dns) in its admin console
- a Linux server in it to run the receiver, which you can reach over SSH with a key
- a Linux computer, to build the receiver and send it to the server
- a phone with Android 8 or newer

Sign the phone, the server and your computers in to the same Tailscale account.

1. **Prepare your computer.** Install Git, Node and Podman 4.4 or newer from your package
   manager, then get Phone Relay:

   ```bash
   git clone https://github.com/grblv/phone-relay.git
   cd phone-relay
   ```

2. **Set up the receiver**, as in
   [First deployment](src/tailnet/README.md#first-deployment).
3. **Install the app.** On the phone, download the APK from the
   [latest release](https://github.com/grblv/phone-relay/releases/latest) and open it.
   If Android doesn't allow apps from your browser yet, tap **Settings**, turn on **Allow
   from this source** and go back.
   [Google Play Protect](https://support.google.com/android/answer/2812853) may offer to
   scan the app first. In some countries it blocks downloaded apps that read notifications;
   then try `adb install` from a computer.

   To build it yourself instead, install the [Android tools](DEVELOPMENT.md#android-tools),
   turn on USB debugging, connect the phone and run:

   ```bash
   source src/android/env.sh
   cd src/android
   ./gradlew :app:assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

4. **Show the enrollment code** on your computer. Run this from the repository's folder;
   the code lasts ten minutes:

   ```bash
   scripts/receiver enroll
   ```

5. **Open Phone Relay** and follow its five steps: scan the enrollment code, pair a
   browser, choose your apps, allow notification access and wait for the first sync. Your
   notifications then appear in the dashboard.

If Android won't let you allow notification access, see
[When nothing arrives](#when-nothing-arrives).

If you leave partway, the app continues where you stopped.
[Android and dashboard setup](src/tailnet/README.md#android-and-dashboard-setup) covers
each step in more detail.

## Using it

### Choose what is sent

Mirroring starts once a browser is paired and the phone has notification access. In the
app, open **Settings** to change it:

- **Mirror notifications** pauses everything. It clears the dashboard, keeps your browsers
  paired, and stays off until you turn it back on.
- **Select apps** chooses which apps are sent. New apps start selected.
- **Skip silent notifications** leaves out the ones Android delivers silently.
- **Sync only while unlocked** waits until you unlock the phone.

### Read notifications in the dashboard

The status at the top says whether everything is working; click it for the reason when it
isn't. Each notification can be copied or dismissed, and one with a one-time code offers to
copy just the code. Dismissing removes it from the phone too. What the phone can't remove, such as music or navigation, offers only a
copy.

**Mute** on a notification stops its app's notifications from being sent to your browsers. Turn
the app back on in **Select apps** on the phone, which still shows its notifications as before.

**Desktop notifications** are on by default and need the dashboard open in a tab. Turn
them off in **Settings**.

Notifications disappear from the dashboard 24 hours after the phone's last sync.

### Push text

Use **Push text** on the phone, or share to Phone Relay from another app, to send text to
your browsers. To send it to the phone, type in the box under **Your phone** in the
dashboard and press Enter. Both directions show there as a chat. Texts are kept for about a
day.

### Remove a browser or the phone

**Paired browsers** in the app removes one browser. **Disconnect this phone**, under
**Settings** › **Phone connection**, deletes the phone's keys and removes every
browser; to use Phone Relay again, set the phone up again.

### When nothing arrives

- Check that Tailscale is connected on the phone and the computer.
- After restarting the phone, unlock it once.
- If you force-stopped the app, open it again.
- If Android won't let you allow notification access, open **Settings → Apps → Phone
  Relay**, then **Allow restricted settings** in the ⋮ menu, as
  [Google describes](https://support.google.com/android/answer/12623953). On Android 13, go
  there from Android's settings: **Open app info** in the app can lead to a page without
  that menu.
- **Send test notification**, in **Settings**, shows how far a notification gets.

Reinstalling the app or clearing its data means setting the phone up again, with a new code
from `scripts/receiver enroll`.

### Show sensitive notifications

Android 15 and later hide one-time codes and other sensitive content from apps like this
one. The dashboard marks those notifications **Hidden by Android**. To show their content
too, connect the phone to your computer with USB debugging on and run:

```bash
adb shell appops set io.github.grblv.phonerelay RECEIVE_SENSITIVE_NOTIFICATIONS allow
```

Every paired browser can then read your one-time codes. To hide them again, run the command
with `default` instead of `allow`. Updates keep the setting, but reinstalling the app clears
it.

## More

- [Development](DEVELOPMENT.md): build, run and test it
- [Receiver](src/tailnet/README.md): deploy and operate it, and how content is protected
- [Glossary](GLOSSARY.md): the terms used in the code

## License

[MIT](LICENSE). The branding arrow comes from DM Sans, under its own
[Open Font License](assets/fonts/DM-Sans-OFL.txt).
