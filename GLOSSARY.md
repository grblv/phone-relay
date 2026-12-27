# Phone Relay

Mirror a personal phone's notifications to paired browsers on a private web interface.

## Language

### Notification mirroring

**Mirrored notification**:
A representation of a phone notification in the last-synchronized notification snapshot, updated or removed when phone changes are synchronized. It represents a notification, not an individual message or a historical arrival.

**Eligible notification**:
An active phone notification permitted by the owner's current app selection and silent-notification setting. The controls Google Play services posts while media is cast to another device are not eligible. Eligibility does not guarantee inclusion in the bounded notification snapshot.

**Muted app**:
An app the owner has turned off for mirroring, on the phone or from a paired browser. None of its notifications are eligible, so every browser stops listing them, while the phone still shows and sounds them as usual. Only the phone can turn it back on.
_Avoid_: Excluded, hidden, blocked, deselected, silent

**Notification snapshot**:
The bounded, last-synchronized set of mirrored notifications selected from the phone's eligible notifications, which may be empty. It is an observation of phone state, not a guaranteed current view or a notification archive.

**Last successful phone sync**:
The most recent accepted synchronization of the phone's observed eligible notification state, including an empty or unchanged observation. A browser fetch or an unsuccessful upload is not a successful phone sync.

**Expired notification snapshot**:
A notification snapshot whose last successful phone sync is 24 hours or more in the past by the receiver's clock. Browsers hide its content. It does not mean the phone is offline.
_Avoid_: Stale snapshot, snapshot lifetime

**Silent notification**:
A notification whose effective Android importance is Low or Min, regardless of temporary volume or Do Not Disturb settings. For mirroring, this does not mean an exact match to the Pixel notification shade's Silent section.

### Pushed text

**Pushed text**:
Text the owner deliberately sends between the phone and a paired browser: **to browsers**, all of them or one, or **to the phone**. It is never a mirrored notification and does not come from a phone notification.
_Avoid_: Push, pushed notification, message

**Web link**:
An address starting `http://` or `https://` in text from the phone or the owner. A bare domain such as `www.example.com` is not a web link, and neither is an address with a user name, a backslash or a character that changes the writing direction.

**Listed item**:
A mirrored notification or pushed text from the phone that the dashboard shows the owner. A group summary covered by its own notifications, a dismissed item, a notification of a muted app and a pushed text meant for another browser are not listed.

**Dismissed item**:
A listed item the owner dismissed in a paired browser, which the phone then removes, so no browser lists it: a notification as a swipe would, a pushed text from the phone's list. A dismissal applies only to the content the owner saw: an item the phone has since published anew is not dismissed, and nothing restores one.
_Avoid_: Cleared, deleted, seen, hidden

### Browser requests

**Browser request**:
Something a paired browser leaves for the phone to act on: a pushed text to the phone, a dismissal or a mute. It waits at the receiver until the phone has dealt with it, for at most 24 hours.
_Avoid_: Phone command, message, waiting text

### Distribution

**App release**:
A numbered version of the Android app the owner has published for others to install. A version of the receiver deployed on its host is not an app release.
_Avoid_: Build, release (on its own)

### Pairing and authority

**Owner**:
The one person Phone Relay serves, recognized by their Tailscale login. The owner ID names them inside Phone Relay and reaches the phone in its enrollment code. Owner identity permits owner actions but does not by itself pair a browser or authorize a phone command.

**Phone installation**:
A distinct instance of Phone Relay on a phone, recognized as a source and approval authority for notification mirroring. A replacement installation on the same physical phone has a separate mirroring identity.

**Setup**:
Everything from first opening Phone Relay on a phone to its first successful phone sync: phone enrollment, pairing the first browser, choosing apps and allowing notification access. A phone that is only enrolled is not set up.
_Avoid_: Onboarding, setup (for phone enrollment alone)

**Phone enrollment**:
The establishment of a phone installation as the trusted phone authority for notification mirroring.
_Avoid_: Phone registration, registered phone

**Paired browser**:
A browser profile whose pairing with a phone installation is complete: the phone approved it with the key it scanned, and the receiver lists it with that same key. Owner identity or phone approval alone does not make a browser paired, and a browser whose revocation has begun is no longer paired.

**Unapproved browser**:
A browser the receiver lists that the phone did not approve with that key, or whose approval was discarded, was refused or ran out. The phone syncs no content while one is listed, until the owner revokes it.

**Browser name**:
The name the owner confirms on the phone for a paired browser, starting from the name the browser suggests for itself. The phone keeps it and the browser learns it from the approval; the receiver never sees it.
_Avoid_: Device name, browser label

**Dashboard version**:
Which dashboard a tab runs or the receiver serves. Two versions are the same or different, never newer or older: a rollback is a different version too.
_Avoid_: New version, latest version, build

**Phone command**:
An instruction from a phone installation concerning enrollment, browser approval or revocation, notification publication or cleanup, or a security reset. Establishing its source does not by itself establish permission to carry it out.
