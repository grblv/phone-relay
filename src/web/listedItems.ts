import {
  notificationLimits,
  type NotificationContent,
} from '../tailnet/contracts.js';
import type { NotificationView } from './mirroringViews.js';

/** A mirrored notification or pushed text, ready to show in the list and on the desktop. */
export type ListedItem = {
  readonly id: string;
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
  /** 0 when unavailable. */
  readonly time: number;
  readonly desktop: { readonly title: string; readonly body: string };
};

/** The records the owner dismissed in this browser from one phone installation's list, never their text. */
export type DismissedMarks = {
  readonly installation: string;
  readonly marks: readonly string[];
};

/** The phone gives changed content a new revision, and sometimes unchanged content too; either way the item returns. */
const mark = ({ id, revision }: NotificationContent) => `${id}:${revision}`;

/** What the dashboard lists, newest first, and what it leaves out. */
export function listedItems(
  { status, records, omitted = 0 }: NotificationView,
  marks: DismissedMarks | null,
) {
  // A dismissed notification still covers its group's summary, as on the phone.
  const uncovered =
    status === 'synced' || status === 'unavailable'
      ? records.filter(
          (record) => !record.otherBrowser && !coveredSummary(record, records),
        )
      : [];
  const listed = uncovered.filter(
    (record) =>
      marks?.installation !== record.installation ||
      !marks.marks.includes(mark(record)),
  );
  return {
    items: listed
      .sort(
        (a, b) =>
          b.notificationTime - a.notificationTime ||
          (a.id < b.id ? -1 : a.id > b.id ? 1 : 0),
      )
      .map(listedItem),
    dismissed: uncovered.length - listed.length,
    /** Older notifications the phone left out, and how many of the newest it had room for beside every pushed text. */
    omitted,
    newest:
      notificationLimits.records -
      records.filter((record) => record.pushedText).length,
  };
}

/** The marks once the owner dismisses one more record. */
export function dismissing(
  id: string,
  records: readonly NotificationContent[],
  previous: DismissedMarks | null,
): DismissedMarks | null {
  const record = records.find((record) => record.id === id);
  if (!record) return previous;
  const { installation } = record;
  const kept = previous?.installation === installation ? previous.marks : [];
  return {
    installation,
    // Only records still in the list can keep a mark.
    marks: [
      ...records.map(mark).filter((item) => kept.includes(item)),
      mark(record),
    ],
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
  return items.filter(({ id }) => before.get(id) !== now.get(id));
}

/** A chat reuses its notification for each message; others, such as a download, also change without news. */
function message(record: NotificationContent) {
  return record.sender ? listedItem(record).desktop.body : '';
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
    time: record.notificationTime,
    desktop: {
      title: title || (pushedText ? 'Pushed text' : appName),
      body: [sender, text.join('\n')].filter(Boolean).join(': '),
    },
  };
}

const shown = (part: string | undefined): part is string => Boolean(part);
