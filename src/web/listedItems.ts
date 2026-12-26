import {
  notificationLimits,
  type NotificationContent,
  type WaitingDismissal,
} from '../tailnet/contracts.js';
import type { NotificationView } from './mirroringViews.js';
import { oneTimeCode } from './oneTimeCode.js';

/** A mirrored notification or pushed text, ready to show in the list and on the desktop. */
export type ListedItem = {
  readonly id: string;
  readonly revision: number;
  /** The phone can dismiss it. */
  readonly dismissable: boolean;
  /** The app the phone can mute, when it names one. */
  readonly appId?: string;
  /** The app's name, or what stands in for it. */
  readonly name: string;
  /** Names the item in its buttons. */
  readonly label: string;
  readonly pushedText: boolean;
  /** The app's icon as a data URL. */
  readonly icon?: string;
  readonly truncated: boolean;
  readonly redacted: boolean;
  readonly titles: readonly string[];
  readonly paragraphs: readonly string[];
  /** Empty when there is nothing to copy. */
  readonly copyText: string;
  /** The digits of its one-time code, when it clearly has one. */
  readonly code?: string;
  /** 0 when unavailable. */
  readonly time: number;
  readonly desktop: { readonly title: string; readonly body: string };
};

/** What the dashboard lists, newest first, and what it leaves out. */
export function listedItems(
  { status, records, omitted = 0, canMute }: NotificationView,
  dismissals: readonly WaitingDismissal[] = [],
  mutes: readonly string[] = [],
) {
  // A dismissed notification still covers its group's summary, as on the phone.
  const uncovered =
    status === 'synced' || status === 'unavailable'
      ? records.filter(
          (record) => !record.otherBrowser && !coveredSummary(record, records),
        )
      : [];
  // The phone gives changed content a new revision, and sometimes unchanged content too; either way the item returns.
  const listed = uncovered.filter(
    (record) =>
      !(record.appId && mutes.includes(record.appId)) &&
      !dismissals.some(
        (dismissal) =>
          dismissal.record === record.id &&
          dismissal.revision === record.revision,
      ),
  );
  return {
    items: listed
      .sort(
        (a, b) =>
          b.notificationTime - a.notificationTime ||
          (a.id < b.id ? -1 : a.id > b.id ? 1 : 0),
      )
      .map((record) => ({
        ...listedItem(record),
        appId: canMute && record.appId ? record.appId : undefined,
      })),
    /** Notifications the phone left out, too old or unreadable, and how many of the newest it had room for beside every pushed text. */
    omitted,
    newest:
      notificationLimits.records -
      records.filter((record) => record.pushedText).length,
  };
}

/** The listed items that are news since the previous sync: a new record, or a chat's next message. */
export function arrivals(
  items: readonly ListedItem[],
  records: readonly NotificationContent[],
  previous: readonly NotificationContent[],
): ListedItem[] {
  const messages = (from: readonly NotificationContent[]) =>
    new Map(from.map((record) => [record.id, message(record)]));
  const now = messages(records);
  const before = messages(previous);
  return items.filter(
    ({ id }) =>
      !before.has(id) || (now.get(id) && before.get(id) !== now.get(id)),
  );
}

/**
 * A chat reuses its notification for each message, and its lines tell two equal messages apart. Empty for the
 * owner's own reply, which names no sender, and for others, such as a download, that also change without news.
 */
function message(record: NotificationContent) {
  return record.sender
    ? [listedItem(record).desktop.body, ...(record.lines ?? [])].join('\n')
    : '';
}

/**
 * A group summary stands in for its group, so it hides while one of its app's notifications in the same
 * Android group is listed, as in the phone's drawer. A summary whose group has none listed stays visible.
 */
function coveredSummary(
  record: NotificationContent,
  records: readonly NotificationContent[],
): boolean {
  if (!record.groupSummary || !record.groupId) return false;
  return records.some(
    (child) =>
      !child.groupSummary &&
      child.groupId === record.groupId &&
      appKey(child) === appKey(record),
  );
}

function appKey(record: NotificationContent) {
  return record.appId ? `id:${record.appId}` : `label:${record.appName}`;
}

/** Shows each part of a record once. */
function listedItem(record: NotificationContent): ListedItem {
  const { appName, body, conversation, expandedText, expandedTitle } = record;
  const pushedText = record.pushedText ?? false;
  // Android titles a message in a named conversation "conversation: sender"; the phone shows them apart.
  const title =
    conversation && record.title === `${conversation}: ${record.sender}`
      ? conversation
      : record.title;
  // A chat message arrives as title, sender, body and a "sender: text" line at once; show each once.
  const sender = [title, expandedTitle, conversation].includes(record.sender)
    ? ''
    : record.sender;
  const lines = (record.lines ?? []).filter(
    (line) => !body || (line !== body && !line.endsWith(`: ${body}`)),
  );
  const text = [
    // Gmail's expanded text starts with the body (the subject), so it stands in for it.
    expandedText?.startsWith(body.trim()) ? '' : body,
    expandedText,
    lines.join('\n'),
    record.summaryText,
  ].filter((part) => part?.trim());
  const titles = [title, expandedTitle === title ? '' : expandedTitle];
  const paragraphs = [
    conversation === title ? '' : conversation,
    sender,
    ...text,
  ];
  return {
    id: record.id,
    revision: record.revision,
    dismissable: record.dismissable ?? false,
    name: pushedText ? 'Pushed text' : appName || 'Unknown app',
    label: pushedText ? 'pushed text' : title || appName || 'notification',
    pushedText,
    icon: record.appIcon && `data:image/png;base64,${record.appIcon}`,
    truncated: record.truncated,
    redacted: record.redacted ?? false,
    titles: titles.filter(shown),
    paragraphs: [...titles, ...paragraphs].some((part) => part?.trim())
      ? paragraphs.filter(shown)
      : ['Content unavailable'],
    copyText: text.join('\n') || title || expandedTitle || '',
    // A message's title may be its sender's number.
    code: pushedText
      ? undefined
      : oneTimeCode(
          [...titles.filter((part) => part !== record.sender), ...text].join(
            '\n',
          ),
        ),
    time: record.notificationTime,
    desktop: {
      title: title || (pushedText ? 'Pushed text' : appName),
      body: [sender, text.join('\n')].filter(Boolean).join(': '),
    },
  };
}

const shown = (part: string | undefined): part is string => Boolean(part);
