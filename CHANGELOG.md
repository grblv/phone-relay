# Changelog

## Unreleased

### 📱 App

#### 🐛 Bug fixes

- The status no longer flickers from **Synced** to **Syncing…** and back when you open the app, and
  a problem stays in view while the app tries again by itself.
- A phone the receiver no longer recognizes gets one notification about it, not one a day.
- On Android 13, setup now leads to **Allow restricted settings** through Android's app list. It
  used to open app info directly, where Android 13 leaves that menu out.
- After you dismiss a notification or mute an app in the dashboard, the phone stays awake until it has
  confirmed that to the receiver, for up to 10 seconds. It could go back to sleep just before.
- The phone no longer asks the receiver over and over about a dismissal it can't carry out yet. That
  could happen with **Sync only while unlocked** on, after the screen went off and before the phone
  locked.
- Dismissing a notification in the dashboard no longer leaves it on the phone when an earlier dismissal of
  it had expired while the phone was offline. You had to dismiss it twice.
- An app you turn on again right after muting it in the dashboard stays on. With **Sync only while
  unlocked** on, turning the screen off and on at that moment could mute it a second time.
- Casting to a TV no longer lists a Google Play services notification that says **Content
  unavailable**. The controls for casting are left out.

### 🖥️ Receiver and dashboard

#### ✨ Features

- `scripts/receiver enroll` shows the enrollment code on your computer, and deletes it afterwards.

#### 🐛 Bug fixes

- **Show more** no longer appears on a text that has only blank space left to show.

## 0.2.0 (2026-12-26)

### 📱 App

Phone Relay has a new look, and the dashboard can now act on your phone: dismiss a notification
there or mute its app. Update your receiver and dashboard before the app, because these need both.

#### ✨ Features

- The app has a new look, with pushed texts as a chat.
- Dismissing a notification in the dashboard removes it from the phone too.
- Muting an app in the dashboard turns it off in **Select apps**.
- Pushed texts and dismissals reach the phone while it is locked.
- An arrow flies through the status icon while the app loads, checks or syncs.

#### 🐛 Bug fixes

- The phone offers only paired browsers for pushed texts, not a browser the receiver lists
  under an approved ID with another key.
- The phone picks up a text from a browser it hasn't listed yet.
- Turning mirroring off no longer leaves a received text's notification behind.
- The Push text field takes no typing while a push is in flight.
- The Push text heading no longer leaves a gap above the field.
- The phone finishes an interrupted pairing by itself.
- Setup no longer gets stuck on an old receiver that never answers. **Set up anyway** goes on
  without it.
- The phone syncs as soon as the receiver is back after an outage. It could take up to five
  hours.
- A failed sync shows its cause on the phone.
- Notifications from apps that are turned off no longer make the phone sync.
- After Android restarts the app, it no longer says for a moment that mirroring is off.
- The number of muted apps no longer includes uninstalled ones.
- A single notification that can't be read no longer stops every sync. It is left out.
- Data nested thousands of levels deep, in a text from a browser or an answer from the receiver,
  no longer crashes the app.
- The phone refuses texts, dismissals and mutes dated more than 24 hours ahead.
- A browser whose approval was discarded, refused or ran out is no longer trusted. If it finishes
  pairing anyway, syncing pauses until you revoke it.
- Approving a second browser while the first is still pairing says so instead of blaming Tailscale.
- While a browser you approved hasn't finished pairing, the home screen says so instead of
  **Sync failed**. Syncing resumes as soon as the browser finishes or its time runs out.

#### 🔧 Changes

- The home screen holds the Push text field and its texts. The icon at its top opens
  **Settings**, which now has the Phone connection row; its problem card still shows on home.
- **Settings** shows a status card only for a problem or something unfinished, and
  **Sync now** shows its progress and result in its own row.
- **Select apps** lists the muted apps first, or the selected ones if those are fewer.
- **Disconnect this phone** asks before it deletes anything.

### 🖥️ Receiver and dashboard

#### ✨ Features

- The dashboard has a new look, with notifications as cards and pushed texts as a chat.
- Dismissing a notification in the dashboard removes it from the phone too.
- **Mute** on a notification turns its app off on the phone.
- Texts sent from the dashboard stay for 24 hours and say when the phone has them.
- A notification with a one-time code offers to copy just the code.
- Web links in notifications and in texts waiting for the phone open in a new tab, like
  links in pushed text.
- Pushed texts and dismissals reach the phone while it is locked.
- An arrow flies through the status icon while the dashboard checks or gets a pairing code,
  and through the push button until the receiver has the text.

#### 🐛 Bug fixes

- The dashboard shows the receiver's own reason when it refuses a request.
- A pushed text carries the receiver's time, so a wrong browser clock can't make the phone
  refuse it.
- Text pushed from the dashboard just after the computer wakes is no longer lost. The
  dashboard asks the receiver for the time first, and keeps the text if that fails.
- A push from the dashboard that fails keeps the text and gives the reason, and **Dashboard updated** waits while the box holds an unsent text.
- The dashboard blames Tailscale only when the receiver can't be reached. Other failed checks
  give their own reason, and so does a refused Tailscale login while pushing or dismissing.
- Desktop notifications no longer show your own reply in a chat, and show a second message
  with the same text.
- A notification that the phone couldn't remove shows its row again.
- Links leave out a closing curly quote or an ellipsis, and two addresses joined by a comma
  are two links.
- Another device signed in to your Tailscale account can no longer hide notifications in the
  dashboard.
- Firefox no longer saves what you type in the push box to disk. It also no longer restores an
  unsent text with a closed tab.
- An address that could pass for another site's is no longer a link, and text before a link
  can't change how its address reads.
- A text full of brackets or of words joined by dots no longer freezes the dashboard.
- After you revoke a browser, all of its open tabs drop their notifications, not only the
  active one.
- A web page on another site, or many open dashboards, can no longer drain the phone's battery by
  making it ask the receiver over and over.
- A long queue of texts, dismissals and mutes no longer keeps the phone from collecting any.
- "Last seen" also counts a browser that only reads notifications.
- An open dashboard no longer says **Paired & synced** while the receiver is down. It gives the
  reason after ten seconds of failed requests, and recovers by itself.
- `scripts/receiver` stops when the host reports a version that isn't a commit. A host that someone
  had taken over could use it to run commands on the computer you deploy from.

#### 🔧 Changes

- The line about omitted notifications no longer calls them older, as the phone also leaves out
  ones it can't read.
- The dashboard's settings are wider, so their rows fit on one line.
- The receiver logs unexpected errors.

## 0.1.0 (2026-12-17)

First release.

### ✨ Features

- Shows the phone's notifications in a private web dashboard on your Tailscale network,
  newest first, with each app's icon, the notification's age, and expanded and grouped
  content.
- Encrypts notifications on the phone, so only the browsers you paired can read them. The
  receiver stores them without being able to read them.
- Shows notifications on the computer's desktop as they arrive.
- Pushes text both ways: from the phone to a chosen browser, and from the dashboard to the
  phone, with a lock screen line when a text arrives.
- Copies any item and dismisses items from the dashboard.
- Mirrors only the apps you pick, and skips silent notifications.
- Mirrors while the phone is locked, or only while it's unlocked.
- Pairs browsers by QR code, names them, shows when they were paired and last seen, and
  revokes them.
- Marks notifications Android hid as sensitive, and explains how to show them.
- Offers a reload when the deployed dashboard changes, and shows the receiver's version and
  build date.
- Guides the phone through setup step by step.
- Light and dark themes on the phone and the dashboard.
