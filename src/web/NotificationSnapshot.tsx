import {
  useEffect,
  useId,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import type { WaitingDismissal } from '../tailnet/contracts.js';
import { flushSync } from 'react-dom';
import type { NotificationView, PairingView } from './mirroringViews.js';
import { relayBroken, relayHops, syncTime } from './dashboardStatus.js';
import { RelativeTime } from './RelativeTime.js';
import { RelayLine } from './RelayLine.js';
import { useDesktopNotifications } from './desktopNotifications.js';
import { listedItems, type ListedItem } from './listedItems.js';
import { LinkedText, useCopy } from './PushedText.js';
import { Alert, Badge, Button, Icon, Muted, WithTooltip } from './ui.js';
import styled from '@emotion/styled';

const pairedView: PairingView = { status: 'paired', phoneEnrolled: true };

/** The relay dots on a break, then one compact list, newest first. Its items also show on the desktop. */
export function NotificationSnapshot({
  view,
  pairing = pairedView,
  dormant = false,
  dismissals = noDismissals,
  onDismiss = async () => {},
}: {
  view: NotificationView;
  pairing?: PairingView;
  dormant?: boolean;
  /** What waits for the phone to dismiss, so it isn't listed. */
  dismissals?: readonly WaitingDismissal[];
  /** Asks the phone to dismiss the record; it lists the dismissal at once. */
  onDismiss?: (record: { id: string; revision: number }) => Promise<void>;
}) {
  const { items, omitted, newest } = useMemo(
    () => listedItems(view, dismissals),
    [view, dismissals],
  );
  useDesktopNotifications(view, items, dormant);
  // shortcut: deletes what dismissing in one browser saved before dismissals reached the phone; drop once every browser has loaded this.
  useEffect(() => {
    try {
      localStorage.removeItem('phone-relay-dismissed-items');
    } catch {}
  }, []);
  const [failure, setFailure] = useState('');
  const list = useRef<HTMLUListElement>(null);
  const relay = relayHops(view, pairing);
  const empty = items.length === 0;
  const dismissButton = (index: number) =>
    list.current?.children[index]?.querySelector<HTMLElement>('[data-dismiss]');
  return (
    <Notifications aria-label="Notifications">
      {relayBroken(relay) && (
        <RelayRow>
          <RelayLine relay={relay} />
          {view.status === 'unavailable' && view.acceptedAt && !empty && (
            <LastSync>
              Last verified sync · {syncTime(view.acceptedAt)}
            </LastSync>
          )}
        </RelayRow>
      )}
      {failure && <Failure role="alert">{failure}</Failure>}
      {items.length > 0 && (
        <List ref={list}>
          {items.map((item, index) => (
            <NotificationItem
              key={item.id}
              item={item}
              onDismiss={() => {
                setFailure('');
                let dismissing: Promise<void> | undefined;
                flushSync(() => {
                  dismissing = onDismiss(item);
                });
                // The next item takes this one's place, then the one before it.
                (dismissButton(index) ?? dismissButton(index - 1))?.focus();
                dismissing!.catch((error: unknown) =>
                  setFailure(
                    `Couldn’t dismiss ${item.label}: ${
                      (error instanceof Error && error.message) ||
                      'the connection to the receiver changed. Try again.'
                    }`,
                  ),
                );
              }}
            />
          ))}
        </List>
      )}
      {view.status === 'synced' && empty && <Empty>No notifications</Empty>}
      {omitted > 0 && (
        <Note>
          {omitted} older notification{omitted === 1 ? '' : 's'} omitted; only
          the newest {newest} are synchronized.
        </Note>
      )}
    </Notifications>
  );
}

/** One compact notification: app icon, name and time, title, and the text clamped to two lines until expanded. */
function NotificationItem({
  item,
  onDismiss,
}: {
  item: ListedItem;
  onDismiss: () => void;
}) {
  const bodyId = useId();
  const body = useRef<HTMLDivElement>(null);
  const [expanded, setExpanded] = useState(false);
  const [overflowing, setOverflowing] = useState(false);
  const copy = useCopy(item.copyText);
  const Paragraph = item.pushedText ? PushedBody : Text;
  // biome-ignore lint/correctness/useExhaustiveDependencies: a new item re-measures the body.
  useLayoutEffect(() => {
    const element = body.current;
    if (!element) return;
    // Measure only while clamped: an expanded body always fits.
    const measure = () => {
      if (element.dataset.expanded === 'false')
        setOverflowing(element.scrollHeight > element.clientHeight + 1);
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    return () => observer.disconnect();
  }, [item]);
  return (
    <Item>
      <Meta>
        {item.pushedText ? (
          <PushedIcon data-testid="pushed-icon">
            <Icon path="M4 12h14M13 6l6 6-6 6" size={14} />
          </PushedIcon>
        ) : item.icon ? (
          <AppIcon
            data-testid="app-icon"
            src={item.icon}
            alt=""
            width={20}
            height={20}
          />
        ) : (
          <IconPlaceholder data-testid="app-icon" aria-hidden="true" />
        )}
        <AppName data-testid="app-name">{item.name}</AppName>
        {item.truncated && (
          <Badge title="The text was too long and was cut on the phone.">
            Text truncated
          </Badge>
        )}
        {item.redacted && (
          <Badge title="Android hid this notification’s text from Phone Relay because it looked like a one-time code or other sensitive content">
            Hidden by Android
          </Badge>
        )}
        <End>
          {copy.text && (
            <WithTooltip label={copy.copied ? 'Copied' : 'Copy'}>
              <RowButton
                variant="ghost"
                aria-label={copy.copied ? 'Copied' : `Copy ${item.label}`}
                onClick={copy.copy}
              >
                <Icon
                  path={
                    copy.copied
                      ? 'M5 12.5l4.5 4.5L19 7.5'
                      : 'M9 9h11v11H9zM5 15H4V4h11v1'
                  }
                  size={14}
                />
              </RowButton>
            </WithTooltip>
          )}
          {item.dismissable && (
            <WithTooltip label="Dismiss">
              <RowButton
                data-dismiss
                variant="ghost"
                aria-label={`Dismiss ${item.label}`}
                onClick={onDismiss}
              >
                <Icon path="M6 6l12 12M18 6L6 18" size={14} />
              </RowButton>
            </WithTooltip>
          )}
          {item.time > 0 && (
            <Age>
              <RelativeTime timestamp={item.time} />
            </Age>
          )}
        </End>
      </Meta>
      {item.titles.map((title) => (
        <Title key={title}>{title}</Title>
      ))}
      <Body
        id={bodyId}
        ref={body}
        data-expanded={String(expanded)}
        data-untitled={item.titles.length === 0}
      >
        {item.paragraphs.map((text, index) => (
          // biome-ignore lint/suspicious/noArrayIndexKey: paragraphs have no identity and may repeat.
          <Paragraph key={index}>
            <LinkedText text={text} />
          </Paragraph>
        ))}
      </Body>
      {(overflowing || expanded) && (
        <More
          type="button"
          aria-expanded={expanded}
          aria-controls={bodyId}
          onClick={() => setExpanded(!expanded)}
        >
          {expanded ? 'Show less' : 'Show more'}
        </More>
      )}
      {copy.error && <Alert role="alert">Couldn’t copy: {copy.error}</Alert>}
    </Item>
  );
}

const Notifications = styled.section({ display: 'grid' });
const RelayRow = styled.div({
  display: 'grid',
  gap: 8,
  padding: '14px 18px',
  borderBottom: '1px solid var(--divider)',
});
const LastSync = styled.p({
  margin: 0,
  fontSize: '0.75rem',
  fontVariantNumeric: 'tabular-nums',
  color: 'var(--faint-foreground)',
});
export const List = styled.ul({ listStyle: 'none', margin: 0, padding: 0 });
export const Item = styled.li({
  padding: '14px 18px',
  borderTop: '1px solid var(--divider)',
  overflowWrap: 'anywhere',
  '&:first-of-type': { borderTop: 0 },
});
export const Meta = styled.div({
  display: 'flex',
  flexWrap: 'wrap',
  alignItems: 'center',
  gap: 10,
  color: 'var(--muted-foreground)',
  fontSize: '0.8125rem',
});
// The app name beside the icon is its text alternative.
const AppIcon = styled.img({ display: 'block', borderRadius: 5 });
const IconPlaceholder = styled.span({
  display: 'block',
  width: 20,
  height: 20,
  borderRadius: 5,
  background: 'var(--border)',
});
export const PushedIcon = styled.span({
  display: 'grid',
  placeItems: 'center',
  width: 20,
  height: 20,
  borderRadius: 5,
  background: 'var(--primary)',
  color: 'var(--primary-foreground)',
});
export const AppName = styled.span({ fontWeight: 500 });
export const End = styled.span({
  display: 'flex',
  alignItems: 'center',
  gap: 4,
  marginLeft: 'auto',
});
export const Age = styled.span({
  marginLeft: 4,
  fontSize: '0.75rem',
  color: 'var(--faint-foreground)',
  // An underline on every row would be noise.
  '& time': { textDecoration: 'none' },
});
// Every row has these, so they wait for the pointer or the keyboard; they keep their place so the age never moves.
export const RowButton = styled(Button)({
  display: 'grid',
  placeItems: 'center',
  width: 24,
  minHeight: 24,
  margin: '-2px 0',
  padding: 0,
  borderRadius: 6,
  '@media (hover: hover)': {
    opacity: 0,
    'li:hover &, &:focus-visible': { opacity: 1 },
  },
});
// Title and text line up with the app name, past the icon.
const Title = styled.h3({
  margin: '6px 0 0',
  paddingLeft: 30,
  fontSize: '0.875rem',
  fontWeight: 500,
  lineHeight: 1.5,
});
// Two lines of 1.5 line height while clamped.
const Body = styled.div({
  paddingLeft: 30,
  color: 'var(--muted-foreground)',
  lineHeight: 1.5,
  '&[data-expanded="false"]': { maxHeight: '3em', overflow: 'hidden' },
  '&[data-untitled="true"]': { marginTop: 6 },
});
const Text = styled.p({ margin: 0, whiteSpace: 'pre-wrap', lineHeight: 1.5 });
// Pushed text has no title, so it reads in the title's colour.
export const PushedBody = styled(Text)({
  color: 'var(--foreground)',
  '& a': { color: 'var(--focus)' },
});
const More = styled.button({
  margin: '2px 0 0 24px',
  padding: '0 6px',
  minHeight: 32,
  border: 0,
  borderRadius: 6,
  background: 'none',
  color: 'var(--foreground)',
  font: 'inherit',
  fontSize: '0.75rem',
  cursor: 'pointer',
});
const Empty = styled.p({
  margin: 0,
  padding: '20px 18px',
  color: 'var(--muted-foreground)',
  textAlign: 'center',
});
const Failure = styled(Alert)({ margin: '14px 18px 0' });
const noDismissals: readonly WaitingDismissal[] = [];
const Note = styled(Muted)({ margin: 0, padding: '0 18px 14px' });
