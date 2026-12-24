# Changelog

## Unreleased

### Features

- Web links in notifications and in texts waiting for the phone open in a new tab, like
  links in pushed text.
- Dismissing a notification in the dashboard removes it from the phone too.
- Pushed texts and dismissals reach the phone while it is locked.
- The dashboard has a new look, with notifications as cards and pushed texts as a chat.
- Texts sent from the dashboard stay for 24 hours and say when the phone has them.
- A notification with a one-time code offers to copy just the code.

### Bug fixes

- The phone offers only paired browsers for pushed texts, not a browser the receiver lists
  under an approved ID with another key.
- The dashboard shows the receiver's own reason when it refuses a request.
- A pushed text carries the receiver's time, so a wrong browser clock can't make the phone
  refuse it.
- The phone picks up a text from a browser it hasn't listed yet.
- Turning mirroring off no longer leaves a received text's notification behind.
- Text pushed from the dashboard just after the computer wakes is no longer lost. The
  dashboard asks the receiver for the time first, and keeps the text if that fails.
- A push from the dashboard that fails keeps the text and gives the reason, and **Dashboard updated** waits while the box holds an unsent text.
- The dashboard blames Tailscale only when the receiver can't be reached. Other failed checks
  give their own reason, and so does a refused Tailscale login while pushing or dismissing.
- Desktop notifications no longer show your own reply in a chat, and show a second message
  with the same text.
- A notification that the phone couldn't remove shows its row again.
- Links leave out a closing curly quote or an ellipsis, and two addresses joined by a comma
  are two links. A text full of brackets no longer freezes the dashboard.
- The Push text field takes no typing while a push is in flight.
- An open dashboard no longer says **Paired & synced** while the receiver is down. It gives the
  reason after ten seconds of failed requests, and recovers by itself.
- The Push text heading no longer leaves a gap above the field.
- The phone syncs as soon as the receiver is back after an outage. It could take up to five
  hours.
- A failed sync shows its cause on the phone.
- Notifications from apps that are turned off no longer make the phone sync.

### Changes

- The home screen holds the Push text field, its texts and a Mirroring settings row. The
  Phone connection row moved into Mirroring settings; its problem card still shows on home.

## 0.1.0 (2026-12-17)

First release.

### Features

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
