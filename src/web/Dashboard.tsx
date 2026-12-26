import styled from '@emotion/styled';
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  notificationStatus,
  pairingCardShown,
  relayHops,
} from './dashboardStatus.js';
import { useDesktopNotifications } from './desktopNotifications.js';
import { listedItems } from './listedItems.js';
import type { MirroringLifetime } from './mirroringLifetime.js';
import { MirroringPairing } from './MirroringPairing.js';
import { NotificationCards } from './NotificationCards.js';
import { chatTexts, PhoneChat } from './PhoneChat.js';
import { clockTime } from './RelativeTime.js';
import { RelayLine } from './RelayLine.js';
import { CentredCard } from './StateCard.js';
import {
  StatusAnnouncement,
  StatusLine,
  ToneIcon,
  useSince,
} from './StatusLine.js';
import { Button, Card, Icon, Muted } from './ui.js';
import { useMirroringView } from './useMirroringLifetime.js';

/** One column until there is a text; then the chat stands beside the notifications, or alone in the centre. */
type Layout = 'column' | 'split' | 'chat';

/** Notifications as cards, pushed text as a chat, and whatever needs the owner as a card of its own. */
export function Dashboard({
  owner,
  dormant = false,
  onUnsent,
}: {
  owner: MirroringLifetime;
  dormant?: boolean;
  onUnsent?: (unsent: boolean) => void;
}) {
  const view = useMirroringView(owner, (view) => view.notifications);
  const sent = useMirroringView(owner, (view) => view.texts);
  const dismissals = useMirroringView(owner, (view) => view.dismissals);
  const mutes = useMirroringView(owner, (view) => view.mutes);
  // Primitives only: a re-shown pairing slice with equal content must not re-render the list.
  const pairingStatus = useMirroringView(owner, (view) => view.pairing.status);
  const phoneEnrolled = useMirroringView(
    owner,
    (view) => view.pairing.phoneEnrolled,
  );
  const pairing = { status: pairingStatus, phoneEnrolled };
  const [unsent, setUnsent] = useState(false);
  useEffect(() => onUnsent?.(unsent), [onUnsent, unsent]);

  const { items, omitted, newest } = useMemo(
    () => listedItems(view, dismissals, mutes),
    [view, dismissals, mutes],
  );
  useDesktopNotifications(view, items, dormant);
  // shortcut: deletes what dismissing in one browser saved before dismissals reached the phone; drop once every browser has loaded this.
  useEffect(() => {
    try {
      localStorage.removeItem('phone-relay-dismissed-items');
    } catch {}
  }, []);

  const unpaired = pairingCardShown(pairing, view);
  const checking =
    view.status === 'loading' || (view.status === 'unpaired' && !unpaired);
  const synced = view.status === 'synced';
  const cards = items.filter((item) => !item.pushedText);
  const texts = checking
    ? []
    : chatTexts(
        items.filter((item) => item.pushedText),
        sent.items,
      );
  const phoneShown = synced || texts.length > 0;
  const layout: Layout =
    texts.length === 0 ? 'column' : cards.length === 0 ? 'chat' : 'split';

  const status = notificationStatus(view, pairing);
  const since = useSince(status);
  const line = (
    <StatusLine
      // A dormant tab asks the receiver nothing.
      status={dormant ? { ...status, loading: false } : status}
      since={since}
    />
  );
  const { reason } = status.details;
  const failed = status.tone === 'failed';

  const phone = useRef<HTMLElement>(null);
  const notes = useRef<HTMLElement>(null);
  useGlide(layout, phone, notes);
  return (
    <Main
      data-layout={layout}
      data-centred={!synced && !checking && cards.length === 0}
    >
      <StatusAnnouncement status={status} />
      <Problem>
        {checking && !unsent && line}
        {unpaired && <MirroringPairing owner={owner} />}
        {(view.status === 'pending' ||
          view.status === 'authorization-required') && (
          <CentredCard title={status.headline} tone={status.tone}>
            {reason}
          </CentredCard>
        )}
        {(failed ||
          view.status === 'stopped' ||
          view.status === 'setup-required') && (
          <Banner data-failed={failed}>
            <ToneIcon tone={status.tone} size={26} />
            <div>
              <h2>{status.headline}</h2>
              <p>{reason}</p>
              {view.status === 'unavailable' &&
                view.acceptedAt &&
                (cards.length > 0 || texts.length > 0) && (
                  <p>Last verified sync · {clockTime(view.acceptedAt)}</p>
                )}
              {view.failure?.kind === 'storage' && (
                <Button variant="danger" onClick={() => void owner.forget()}>
                  Forget this browser
                </Button>
              )}
            </div>
            {failed && <RelayLine relay={relayHops(view)} />}
          </Banner>
        )}
      </Problem>
      <PhoneChat
        ref={phone}
        owner={owner}
        texts={texts}
        canPush={synced && sent.canPush}
        off={view.status === 'stopped'}
        shown={phoneShown}
        status={line}
        onDismiss={owner.dismiss}
        onUnsent={setUnsent}
      />
      <Notifications ref={notes} aria-label="Notifications">
        {layout === 'split' && <h2>Notifications</h2>}
        <NotificationCards
          items={cards}
          onDismiss={owner.dismiss}
          onMute={owner.mute}
        />
        {synced && cards.length === 0 && (
          <Empty>
            <Icon
              size={20}
              path="M6 8.5a6 6 0 1 1 12 0c0 6 2.5 8 2.5 8h-17S6 14.5 6 8.5M10.3 20a2 2 0 0 0 3.4 0"
            />
            No notifications
          </Empty>
        )}
        {omitted > 0 && (
          <Muted>
            {omitted} notification{omitted === 1 ? '' : 's'} omitted. The phone
            sends the newest {newest} it can read.
          </Muted>
        )}
      </Notifications>
    </Main>
  );
}

/** The page before the receiver has said who the owner is, as it looks while the first check runs. */
export function CheckingOwner() {
  const status = notificationStatus(
    { status: 'loading', records: [] },
    { status: 'loading', phoneEnrolled: null },
  );
  return (
    <Main data-layout="column">
      <Problem>
        <StatusLine status={status} since={useSince(status)} />
      </Problem>
    </Main>
  );
}

/** Moves both parts to their new places when the layout changes, unless the owner asked for less motion. */
function useGlide(
  layout: Layout,
  ...parts: { readonly current: HTMLElement | null }[]
) {
  const before = useRef<{ layout: Layout; places: (DOMRect | undefined)[] }>(
    null,
  );
  // After every render, as the places to start from are those shown last.
  useLayoutEffect(() => {
    const places = parts.map(({ current }) => current?.getBoundingClientRect());
    const changed = before.current && before.current.layout !== layout;
    if (changed && !matchMedia('(prefers-reduced-motion: reduce)').matches)
      for (const [index, { current }] of parts.entries()) {
        const from = before.current?.places[index];
        const to = places[index];
        // A part that was or is hidden has nowhere to move from or to.
        if (from?.width && to?.width)
          current?.animate?.(
            {
              translate: [
                `${from.left - to.left}px ${from.top - to.top}px`,
                '0 0',
              ],
            },
            { duration: 250, easing: 'cubic-bezier(0.2, 0.8, 0.2, 1)' },
          );
      }
    before.current = { layout, places };
  });
}

// The parts keep their place in the document in every layout, so the box keeps its focus, cursor and text.
const Main = styled.main({
  flex: 1,
  minHeight: 0,
  display: 'grid',
  justifyContent: 'center',
  padding: '4px 28px 28px',
  '&[data-layout="column"]': {
    overflowY: 'auto',
    alignContent: 'start',
    gridTemplateColumns: 'minmax(0, 640px)',
    // The phone's card clips its corners, so an auto row would squeeze it instead of scrolling.
    gridTemplateRows: 'auto max-content auto',
    gridTemplateAreas: '"problem" "phone" "notes"',
  },
  '&[data-layout="split"]': {
    gridTemplateColumns: 'minmax(0, 800px) minmax(0, 480px)',
    gridTemplateRows: 'auto minmax(0, 1fr)',
    gridTemplateAreas: '"problem problem" "notes phone"',
    columnGap: 24,
    // The notifications scroll to the window's edge; the chat ends above it.
    paddingBottom: 0,
    '& > section:first-of-type': { maxHeight: 'calc(100% - 28px)' },
  },
  '&[data-layout="chat"]': {
    alignContent: 'center',
    gridTemplateColumns: 'minmax(0, 680px)',
    gridTemplateRows: 'auto auto minmax(0, max-content)',
    gridTemplateAreas: '"problem" "notes" "phone"',
  },
  '&[data-centred="true"]': { alignContent: 'center' },
});
const Problem = styled.div({
  gridArea: 'problem',
  display: 'grid',
  justifyItems: 'center',
  '& > *': { marginBottom: 14 },
});
const Banner = styled(Card)({
  justifySelf: 'stretch',
  display: 'flex',
  alignItems: 'center',
  gap: 16,
  padding: '16px 20px',
  '& > svg': { flex: 'none' },
  '& > div:first-of-type': { flex: 1, minWidth: 0 },
  '& h2': { margin: 0, fontSize: 16.5, fontWeight: 600, lineHeight: 1.35 },
  '& p': { margin: 0, overflowWrap: 'anywhere' },
  '& button': { marginTop: 12 },
  '&[data-failed="true"]': {
    background: 'var(--error-surface)',
    boxShadow: 'none',
    '& h2': { color: 'var(--error)' },
  },
});
const Notifications = styled.section({
  gridArea: 'notes',
  display: 'grid',
  alignContent: 'start',
  gap: 12,
  '&:empty': { display: 'none' },
  '& > h2': {
    margin: '0 0 4px',
    fontSize: 24,
    fontWeight: 600,
    lineHeight: 1.3,
  },
  '[data-layout="column"] > &': { marginTop: 14 },
  '[data-layout="chat"] > &': { marginBottom: 14 },
  // Scrolls on its own, with room for the shadows of its cards.
  '[data-layout="split"] > &': {
    minHeight: 0,
    overflowY: 'auto',
    scrollbarWidth: 'thin',
    margin: '-4px -8px 0',
    padding: '4px 8px 28px',
  },
});
const Empty = styled.p({
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'center',
  gap: 10,
  margin: 0,
  padding: '28px 0',
  color: 'var(--muted-foreground)',
  fontSize: 15.5,
});
