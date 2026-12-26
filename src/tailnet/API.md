# Receiver API

This is the HTTP interface between the receiver, the Android app and the dashboard. It is
internal: it can change with any version, and the app and the dashboard are the only clients
it is made for. [The receiver guide](README.md#the-protocol-at-a-glance) shows how the
calls fit together, and [`contracts.ts`](contracts.ts) defines the types named here.

## Every request

- Paths below start with `/api/mirroring`. Every other path serves the dashboard's files.
- The request must come through Tailscale Serve with the owner's Tailscale login, except
  `POST /reset`. The receiver doesn't tell the owner's devices apart, as
  [Owner identity and its trust limit](README.md#owner-identity-and-its-trust-limit) explains.
- `Host` must be the receiver's own address. So must `Origin`, if there is one, and a request
  that a browser marks as coming from another site is refused.
- A `POST` takes a JSON object with `Content-Type: application/json`, of at most 512 KiB for
  `/records`, `/snapshots`, `/texts` and `/texts/collected`, and 32 KiB for the others.
- Answers are JSON. Times are in milliseconds since 1970, and `serverNow` is the receiver's
  clock.

**Signed** in the tables means that the body is `{ jws }`: a command signed with the enrolled
phone's key (compact JWS, ES256, with `phone-relay-pairing/1` as its `typ`). It names the
receiver's address, the owner and the phone installation, so it is worth nothing elsewhere.
Repeating a signed command unchanged after a lost answer is safe: the receiver doesn't act
twice.

**Paired browser** means that the `browserId` in the request must be one of the paired
browsers. It is an identity, not a secret: what protects the content is its encryption.

## Session

| Route                              | Called by        | Answer                                                                                                                                                                                 |
| ---------------------------------- | ---------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `GET /session`                     | Phone, dashboard | The enrolled phone, every paired browser with when it was paired and last seen, and the current revisions. The dashboard uses it to check the login.                                   |
| `GET /session?browserId=…&after=…` | Browser          | `PairingSession` with `serverNow`: the enrolled phone, and only this browser's pairing and what it left for the phone. An empty `browserId` is for a browser that has no identity yet. |

With `after`, set to the `version` of the last answer, the receiver holds the request until
something changes, for up to 25 seconds. It holds at most eight at a time and answers the others
at once.

## Enrollment and pairing

| Route                               | Called by          | Requires                    | Body                                                                                                                         | Answer                                                                                      |
| ----------------------------------- | ------------------ | --------------------------- | ---------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------- |
| `POST /enroll`                      | Phone              | Enrollment code             | `{ token, jws }`, where `jws` is an `Enrollment` signed with the new phone's key                                             | `{ phone, serverNow }`. Replaces any earlier phone, with its pairings and notifications.    |
| `POST /pairings`                    | Browser            | An enrolled phone           | `{ browserId, publicKey, commitment, confirmationCommitment }`; the last two are SHA-256 hashes of the browser's two secrets | `PairingResult`. The request lasts five minutes, and at most eight can be open.             |
| `GET /pairings/{requestId}`         | Phone, browser     |                             |                                                                                                                              | `PairingResult`                                                                             |
| `POST /approvals`                   | Phone              | Signed                      | `Approval`                                                                                                                   | `PairingResult`, now `approved`                                                             |
| `POST /confirmations`               | Browser            | The browser's second secret | `{ requestId, token }`                                                                                                       | `PairingResult`, now `paired`                                                               |
| `POST /pairings/{requestId}/cancel` | Nothing at present |                             | `{}`                                                                                                                         | `PairingResult`, now `cancelled`. A browser that is already paired must be revoked instead. |
| `POST /revocations`                 | Phone              | Signed                      | `BrowserRevocation`                                                                                                          | `{ jws, browserId, sequence, epoch }`. Removes the browser and what it left for the phone.  |
| `POST /reset`                       | Phone              | Signed, but no login        | `PhoneReset`                                                                                                                 | `{ installation, reset }`. Forgets the phone, its pairings and its notifications.           |

`Approval` and `BrowserRevocation` carry the next `sequence` and `epoch` of the phone, so that an
old one can't be used later.

## Notifications

The phone sends each new or changed notification, then a list of all current ones, which makes
them visible to the browsers in one step.

| Route                           | Called by | Requires       | Body                                                                | Answer                                                                                                     |
| ------------------------------- | --------- | -------------- | ------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| `POST /records`                 | Phone     | Signed         | `NotificationRecord`, encrypted for exactly the paired browsers     | `{ staged }`. Browsers can't read it yet.                                                                  |
| `POST /snapshots`               | Phone     | Signed         | `NotificationManifest`, naming at most 200 records and their hashes | `AcceptedSnapshot`. Replaces the previous list, and records it doesn't name are deleted.                   |
| `GET /snapshots?browserId=…`    | Browser   | Paired browser |                                                                     | `SnapshotResponse`; its `snapshot` is `null` before the first sync                                         |
| `GET /records/{id}?browserId=…` | Browser   | Paired browser |                                                                     | `{ jws }`, the phone's signed `NotificationRecord` from the current list, for 24 hours after the last sync |

## From a browser to the phone

| Route                     | Called by      | Requires       | Body                                                                     | Answer                                                                                                                                                |
| ------------------------- | -------------- | -------------- | ------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------- |
| `POST /texts`             | Browser        | Paired browser | `{ id, browserId, jwe }`, holding a `TextToPhoneContent`                 | `{ waiting }`. At most 20 per browser wait.                                                                                                           |
| `POST /texts/{id}/remove` | Browser        | Paired browser | `{ browserId }`                                                          | `{ removed }`, also when the phone already has it                                                                                                     |
| `POST /dismissals`        | Browser        | Paired browser | `{ id, browserId, jwe, record, revision }`, holding a `DismissalContent` | `{ waiting }`. At most 200 per browser wait.                                                                                                          |
| `POST /mutes`             | Browser        | Paired browser | `{ id, browserId, jwe }`, holding a `MuteContent`                        | `{ waiting }`. At most 200 per browser wait.                                                                                                          |
| `GET /texts?after=…`      | Phone          |                |                                                                          | `WaitingTexts`: the waiting dismissals and mutes, and the IDs of the texts. What doesn't fit into 512 KiB follows once the phone has collected these. |
| `GET /texts/{id}`         | Phone, browser |                |                                                                          | `{ jwe }`, one waiting text                                                                                                                           |
| `POST /texts/collected`   | Phone          | Signed         | `TextCollection`                                                         | `{ collected }`. Deletes the texts, dismissals and mutes it names.                                                                                    |

The `jwe` is encrypted with the key that the phone gave this browser in its last sync. What the
phone doesn't collect is deleted after 24 hours. `after` works as it does for `/session`, but
the receiver holds the request for up to ten minutes.

## Errors

An error is `{ "error": "…" }` with a message for people. Only a refused Tailscale login also
has a `code`, `tailscale-login`.

| Status | Meaning                                                                                                              |
| ------ | -------------------------------------------------------------------------------------------------------------------- |
| 400    | Something in the request is missing or malformed.                                                                    |
| 401    | No Tailscale login, no enrolled phone, or a signature that isn't the phone's.                                        |
| 403    | Another Tailscale login, a wrong address or site, a browser that isn't paired, or a wrong code, secret or reset key. |
| 404    | Unknown route, pairing request, notification or text.                                                                |
| 405    | Unknown `GET` route, or a method other than `GET` and `POST`.                                                        |
| 409    | The request doesn't fit the current state: something changed in between, was used already or is full.                |
| 410    | The enrollment code, pairing request or last sync has expired.                                                       |
| 413    | The body is too large, or a sync has more than 200 notifications.                                                    |
| 415    | The body isn't JSON.                                                                                                 |
| 429    | Eight pairing requests are open already.                                                                             |
| 500    | Unexpected; the receiver's log has the reason.                                                                       |
