// Shared pairing and encrypted current-notification wire contracts.
export const protocol = 'phone-relay-pairing/1' as const;
export const pairingLifetimeMs = 5 * 60_000;
export const enrollmentLifetimeMs = 10 * 60_000;

export type PublicKey = {
  kty: 'EC';
  crv: 'P-256';
  x: string;
  y: string;
  kid: string;
};

export type EnrollmentCode = {
  protocol: typeof protocol;
  type: 'enroll-phone';
  origin: string;
  owner: string;
  token: string;
  expiresAt: number;
};

export type Enrollment = {
  protocol: typeof protocol;
  type: 'enroll-phone';
  origin: string;
  owner: string;
  installation: string;
  publicKey: PublicKey;
  tokenHash: string;
};

export type PairingRequest = {
  protocol: typeof protocol;
  origin: string;
  owner: string;
  installation: string;
  requestId: string;
  browserId: string;
  publicKey: PublicKey;
  commitment: string;
  confirmationCommitment: string;
  expiresAt: number;
};

export type BrowserCode = PairingRequest & {
  type: 'pair-browser';
  secret: string;
  /** The name this browser suggests for itself, such as "Chrome on Linux"; only the phone reads it. */
  description?: string;
};

export type Approval = PairingRequest & {
  type: 'approve-browser';
  sequence: number;
  epoch: number;
  proof: string;
};

export type ApprovalProof = {
  protocol: typeof protocol;
  origin: string;
  owner: string;
  installation: string;
  requestId: string;
  browserId: string;
  secret: string;
  phoneKey: PublicKey;
  /** The name the owner confirmed on the phone for this browser. */
  name?: string;
};

export type PairingResult = PairingRequest & {
  status: 'pending' | 'approved' | 'paired' | 'cancelled';
  approvalJws: string | null;
  serverNow: number;
};

export type PhoneIdentity = {
  installation: string;
  publicKey: PublicKey;
  sequence: number;
  epoch: number;
};

/** The full commit, and when the host built its image as an ISO 8601 time. */
export type ReceiverBuild = { commit: string; builtAt: string };

/** `GET /session?browserId=`: what this browser's pairing and mirroring checks read. */
export type PairingSession = {
  protocol: string;
  origin: string;
  owner: string;
  phone: PhoneIdentity | null;
  recipients: { browserId: string; publicKey: PublicKey }[];
  /** Committed snapshot revision; absent from older receivers. */
  snapshotRevision?: number;
  /** The dashboard this receiver serves, as its page's `dashboard-version`; absent from older receivers. */
  dashboard?: string;
  /** The running receiver's build; absent from older receivers and outside the image. */
  build?: ReceiverBuild;
  /** This browser's latest pairing request. */
  pairing: { requestId: string; status: string } | null;
  /** This browser's texts that the phone has not collected; absent from older receivers. */
  texts?: TextToPhone[];
  /**
   * This browser's dismissals that the phone has not collected, to open again: anyone with the owner's login can leave
   * one, so only the sealed part counts. Absent from older receivers.
   */
  dismissals?: { id: string; jwe: string }[];
  /** This browser's mutes that the phone has not collected, to open again; absent from older receivers. */
  mutes?: WaitingMute[];
  /** Change marker that `after=` waits on. */
  version: string;
};

/** `expired`: the phone never collected it, and the receiver deleted its content. */
export type TextToPhone = { id: string; sentAt: number; expired: boolean };
/** `GET /texts`: what waits for the phone; `after=` waits on `version`. */
export type WaitingTexts = {
  texts: { id: string; browserId: string }[];
  dismissals: (WaitingDismissal & {
    id: string;
    browserId: string;
    jwe: string;
  })[];
  mutes: (WaitingMute & { browserId: string })[];
  version: string;
};
/** A record the owner dismissed, at the revision they saw. */
export type WaitingDismissal = { record: string; revision: number };
/**
 * What a dismissal's JWE holds, sealed like a text with the browser's text key. `hash` is the signed record's, as its
 * snapshot names it: the receiver chooses revisions, so only the hash proves what the owner saw.
 */
export type DismissalContent = Omit<TextToPhoneContent, 'type' | 'text'> &
  WaitingDismissal & { type: 'dismissal'; hash: string };
export const dismissalLimits = {
  /** Dismissals one browser may have waiting: a snapshot holds no more records. */
  waiting: 200,
  /** Fits the content's identifiers with room to spare. */
  jweCharacters: 2_000,
} as const;
/** A mute as the receiver knows it: which app it names is only inside `jwe`. */
export type WaitingMute = { id: string; jwe: string };
/** What a mute's JWE holds, sealed like a text with the browser's text key. `appId` is the one its records carry. */
export type MuteContent = Omit<TextToPhoneContent, 'type' | 'text'> & {
  type: 'mute';
  appId: string;
};
export const muteLimits = {
  /** Mutes one browser may have waiting. */
  waiting: 200,
  /** Fits the content's identifiers with room to spare. */
  jweCharacters: 2_000,
} as const;
/** What a text's JWE holds. `sentAt` is the receiver's time, as the browser last read it. */
export type TextToPhoneContent = {
  protocol: typeof protocol;
  type: 'text-to-phone';
  origin: string;
  owner: string;
  installation: string;
  browserId: string;
  id: string;
  text: string;
  sentAt: number;
};
/** The phone has saved these texts; the receiver deletes them. */
export type TextCollection = {
  protocol: typeof protocol;
  type: 'collect-texts';
  origin: string;
  owner: string;
  installation: string;
  ids: string[];
};
export const textToPhoneLimits = {
  /** Unicode code points in one text. */
  characters: 16_000,
  /** Texts one browser may have waiting. */
  waiting: 20,
  /** Fits the longest text with every character escaped. */
  jweCharacters: 150_000,
  lifetimeMs: 24 * 60 * 60_000,
  /** How long after sending the receiver still reports an uncollected text. */
  markerMs: 7 * 24 * 60 * 60_000,
} as const;

export type BrowserRevocation = {
  protocol: typeof protocol;
  type: 'revoke-browser';
  origin: string;
  owner: string;
  installation: string;
  browserId: string;
  sequence: number;
  epoch: number;
};

/** Marks an error body as a refused Tailscale login, unlike other 401 and 403 answers. */
export const loginRefusedCode = 'tailscale-login';

export const notificationLimits = {
  records: 200,
  text: 16_000,
  /** Raw bytes of a notification's PNG app icon. */
  appIconBytes: 8_192,
  /** Width and height limit of an app icon, in pixels. */
  appIconPixels: 96,
  requestBytes: 524_288,
  stagingLifetimeMs: 60 * 60_000,
  snapshotLifetimeMs: 24 * 60 * 60_000,
} as const;
/** The phone's `/texts?after=` wait, held whenever it may sync, locked too, so a text, a dismissal or a mute arrives at once. */
export const phoneWait = {
  /** Longest time the receiver holds an unchanged listing; the phone's read timeout adds a margin. */
  holdMs: 10 * 60_000,
  /** Most characters of texts, dismissals and mutes in one listing: the phone and the dashboard refuse an answer over 524,288 bytes. */
  listedCharacters: 520_000,
} as const;
/** Browser-scoped `/session?after=` long-polling. */
export const sessionWait = {
  /** Longest time the receiver holds an unchanged session. */
  holdMs: 25_000,
  /** Most requests held at once, and as many again for the phone; further waits are answered immediately. */
  heldLimit: 8,
  /** Browser timeout for a held request: the hold plus a margin. */
  requestTimeoutMs: 40_000,
  /** Least time between the starts of two browser long-polls. */
  minIntervalMs: 3_000,
} as const;
export type NotificationContext = {
  protocol: typeof protocol;
  origin: string;
  owner: string;
  installation: string;
  epoch: number;
  revision: number;
};
export type NotificationRecord = NotificationContext & {
  type: 'notification-record';
  id: string;
  envelopes: { browserId: string; jwe: string }[];
};
export type NotificationManifest = NotificationContext & {
  type: 'notification-snapshot';
  state: 'synced' | 'stopped' | 'setup-required';
  // Missing revision is the issue-03 wire format (the manifest's own revision).
  records: { id: string; hash: string; revision?: number }[];
  details?: { browserId: string; jwe: string }[];
};
export type NotificationDetails = NotificationContext & {
  type: 'notification-details';
  omitted: number;
  /** This browser's key for text to the phone, 32 bytes as base64url; absent from older phones. */
  textKey?: string;
  /** True when the phone can mute an app for a browser; absent from older phones, which can't. */
  mutes?: boolean;
};
export type NotificationContent = NotificationContext & {
  id: string;
  appName: string;
  title: string;
  body: string;
  notificationTime: number;
  truncated: boolean;
  expandedText?: string;
  expandedTitle?: string;
  summaryText?: string;
  sender?: string;
  conversation?: string;
  lines?: string[];
  // Encrypted opaque identities; optional for older phone publications.
  appId?: string;
  groupId?: string | null;
  groupSummary?: boolean;
  // Base64 PNG of the app's launcher icon; absent when the phone has none to send.
  appIcon?: string;
  // True when Android 15+ replaced the text because it found sensitive content, such as a one-time code.
  redacted?: boolean;
  // True for text the owner pushed from the phone; `body` holds it and no app is named.
  pushedText?: boolean;
  // True on a pushed text the owner sent to another browser: this one gets no text, and shows nothing.
  otherBrowser?: boolean;
  // True when the phone can dismiss it; absent from older phones, which can't.
  dismissable?: boolean;
};
export type AcceptedSnapshot = { jws: string; acceptedAt: number };
export type SnapshotResponse = {
  snapshot: AcceptedSnapshot | null;
  revision: number;
  serverNow: number;
};
/** Installation-lifetime destruction authority; never authorizes other phone commands. */
export type PhoneReset = {
  protocol: typeof protocol;
  type: 'reset-phone';
  origin: string;
  owner: string;
  installation: string;
  publicKey: PublicKey;
  enrollmentHash?: string;
};
