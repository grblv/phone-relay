# Changelog

## Unreleased

### Features

- Web links in notifications and in texts waiting for the phone open in a new tab, like
  links in pushed text.

### Bug fixes

- The phone offers only paired browsers for pushed texts, not a browser the receiver lists
  under an approved ID with another key.
- The dashboard shows the receiver's own reason when it refuses a request.
- A pushed text carries the receiver's time, so a wrong browser clock can't make the phone
  refuse it.
- The phone picks up a text from a browser it hasn't listed yet.
- Turning mirroring off no longer leaves a received text's notification behind.
- The Push text field takes no typing while a push is in flight.
- The Push text heading no longer leaves a gap above the field.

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
