import styled from '@emotion/styled';
import {
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type KeyboardEvent,
  type ReactNode,
  type Ref,
} from 'react';
import { flushSync } from 'react-dom';
import { textToPhoneLimits } from '../tailnet/contracts.js';
import { Clamp } from './Clamp.js';
import type { ListedItem } from './listedItems.js';
import type { MirroringLifetime } from './mirroringLifetime.js';
import {
  type Dismiss,
  ItemActions,
  nearestDismiss,
} from './NotificationCards.js';
import { LinkedText, reason } from './PushedText.js';
import { ClockTime } from './RelativeTime.js';
import { VisuallyHidden } from './StatusLine.js';
import type { TextItem } from './textToPhone.js';
import {
  Alert,
  Card,
  flight,
  Icon,
  IconButton,
  lessMotion,
  WithTooltip,
} from './ui.js';

/** A text from the phone, or one from this browser. */
type ChatText = { id: string; at: number } & (
  | { received: ListedItem }
  | { sent: TextItem }
);

/** Texts in both directions, oldest first. */
export function chatTexts(
  received: readonly ListedItem[],
  sent: readonly TextItem[],
): ChatText[] {
  return [
    ...received.map((item) => ({ id: item.id, at: item.time, received: item })),
    ...sent.map((item) => ({ id: item.id, at: item.sentAt, sent: item })),
  ].sort((a, b) => a.at - b.at);
}

/** Why a text could not be removed. */
type Refusal = { id: string; message: string };

const newDraft = (text: string) => ({ id: crypto.randomUUID(), text });

/** **Your phone**: the status, the chat once there is a text, and the push box. Keeps its draft while hidden. */
export function PhoneChat({
  owner,
  texts,
  canPush,
  off,
  shown,
  status,
  onDismiss,
  onUnsent,
  ref,
}: {
  owner: Pick<MirroringLifetime, 'pushText' | 'removeText'>;
  texts: readonly ChatText[];
  canPush: boolean;
  /** Mirroring is off on the phone, which is why a text still waits. */
  off: boolean;
  shown: boolean;
  status: ReactNode;
  onDismiss: Dismiss;
  onUnsent: (unsent: boolean) => void;
  ref?: Ref<HTMLElement>;
}) {
  const [draft, setDraft] = useState(() => newDraft(''));
  const [pushing, setPushing] = useState(false);
  const [failure, setFailure] = useState('');
  // Kept here, as a refused dismissal brings back a text that had left the chat.
  const [refused, setRefused] = useState<Refusal>();
  const field = useRef<HTMLTextAreaElement>(null);
  const unsent = draft.text.trim() !== '';
  useEffect(() => onUnsent(unsent), [onUnsent, unsent]);
  if (!shown && !unsent) return null;

  const waiting = texts.filter(
    (text) => 'sent' in text && !text.sent.expired && !text.sent.delivered,
  ).length;
  const length = Array.from(draft.text).length;
  const refusal =
    length > textToPhoneLimits.characters
      ? `${length.toLocaleString()} characters. The limit is ${textToPhoneLimits.characters.toLocaleString()}.`
      : waiting >= textToPhoneLimits.waiting
        ? `${waiting} texts are already waiting for the phone.`
        : '';
  const blocked = pushing || !unsent || !!refusal;
  const push = async () => {
    if (blocked) return;
    setPushing(true);
    setFailure('');
    try {
      await owner.pushText(draft.id, draft.text);
      setDraft(newDraft(''));
    } catch (error) {
      setFailure(`Couldn’t push the text: ${reason(error)}`);
    } finally {
      setPushing(false);
      field.current?.focus();
    }
  };
  return (
    <Panel ref={ref} aria-label="Your phone">
      <Top>
        <PhoneIcon>
          <Icon
            size={20}
            path={
              <>
                <rect x="6.5" y="2.5" width="11" height="19" rx="2.5" />
                <path d="M11 18.5h2" />
              </>
            }
          />
        </PhoneIcon>
        <Name>Your phone</Name>
        {status}
      </Top>
      {texts.length > 0 && (
        <Thread
          owner={owner}
          texts={texts}
          off={off}
          refused={refused}
          onRefused={setRefused}
          onDismiss={onDismiss}
          onEmptied={() => field.current?.focus()}
        />
      )}
      {(canPush || unsent) && (
        <Foot>
          <Pill>
            <Field
              ref={field}
              text={draft.text}
              readOnly={pushing}
              onText={(text) => {
                setDraft(newDraft(text));
                setFailure('');
              }}
              onEnter={push}
            />
          </Pill>
          <WithTooltip label="Push">
            <Send
              aria-label="Push"
              data-loading={pushing}
              disabled={blocked}
              onClick={push}
            >
              <Icon
                size={20}
                path={
                  <PushArrow data-loading={pushing} d="M12 19V5M6 11l6-6 6 6" />
                }
              />
            </Send>
          </WithTooltip>
          {(refusal || failure) && (
            <Alert role="alert">{refusal || failure}</Alert>
          )}
        </Foot>
      )}
    </Panel>
  );
}

/** Grows with its text. Enter pushes and Shift+Enter starts a new line. */
function Field({
  text,
  readOnly,
  onText,
  onEnter,
  ref,
}: {
  text: string;
  readOnly: boolean;
  onText: (text: string) => void;
  onEnter: () => void;
  ref: { current: HTMLTextAreaElement | null };
}) {
  // biome-ignore lint/correctness/useExhaustiveDependencies: the height follows the text.
  useLayoutEffect(() => {
    const field = ref.current;
    if (!field) return;
    field.style.height = 'auto';
    field.style.height = `${field.scrollHeight}px`;
  }, [text]);
  return (
    <TextArea
      ref={ref}
      rows={1}
      aria-label="Text or link"
      placeholder="Text or link"
      // Firefox would save the text to disk to restore the session.
      autoComplete="off"
      value={text}
      // Not disabled, which would take the focus away.
      readOnly={readOnly}
      onChange={(event) => onText(event.target.value)}
      onKeyDown={(event: KeyboardEvent) => {
        // Safari ends a composition before this event and marks it only with 229.
        const composing =
          event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229;
        if (event.key !== 'Enter' || event.shiftKey || composing) return;
        event.preventDefault();
        onEnter();
      }}
    />
  );
}

function Thread({
  owner,
  texts,
  off,
  refused,
  onRefused,
  onDismiss,
  onEmptied,
}: {
  owner: Pick<MirroringLifetime, 'removeText'>;
  texts: readonly ChatText[];
  off: boolean;
  refused?: Refusal;
  onRefused: (refusal?: Refusal) => void;
  onDismiss: Dismiss;
  onEmptied: () => void;
}) {
  const list = useRef<HTMLOListElement>(null);
  const newest = texts.at(-1)?.id;
  // biome-ignore lint/correctness/useExhaustiveDependencies: only another newest text scrolls to it.
  useLayoutEffect(() => {
    // After its **Show more** has been added, and before the page is painted.
    queueMicrotask(() => {
      if (list.current) list.current.scrollTop = list.current.scrollHeight;
    });
  }, [newest]);
  const remove = async (text: ChatText, index: number) => {
    const row = list.current?.children[index];
    /** Once the text is gone, unless the owner has moved the focus since. */
    const moveFocus = () => {
      if (row?.isConnected || document.activeElement !== document.body) return;
      const next = nearestDismiss(list.current, index);
      if (next) next.focus();
      else onEmptied();
    };
    const received = 'received' in text;
    onRefused();
    try {
      let removing: Promise<void> | undefined;
      flushSync(() => {
        removing = received
          ? onDismiss(text.received)
          : owner.removeText(text.id);
      });
      moveFocus();
      await removing;
      moveFocus();
    } catch (error) {
      onRefused({
        id: text.id,
        message: `Couldn’t ${received ? 'dismiss' : 'remove'} the text: ${reason(error)}`,
      });
    }
  };
  return (
    <Texts ref={list} aria-label="Pushed texts">
      {texts.map((text, index) => (
        <Bubble
          key={text.id}
          text={text}
          off={off}
          failure={refused?.id === text.id ? refused.message : ''}
          onRemove={() => remove(text, index)}
        />
      ))}
    </Texts>
  );
}

function sentState({ delivered, expired }: TextItem, off: boolean) {
  if (delivered) return 'Delivered';
  if (expired) return 'Not delivered';
  return off ? 'Waiting · mirroring off on the phone' : 'Waiting for phone';
}

function Bubble({
  text,
  off,
  failure,
  onRemove,
}: {
  text: ChatText;
  off: boolean;
  failure: string;
  onRemove: () => Promise<void>;
}) {
  const [removing, setRemoving] = useState(false);
  const remove = async () => {
    setRemoving(true);
    await onRemove();
    setRemoving(false);
  };
  const received = 'received' in text ? text.received : undefined;
  const sent = 'sent' in text ? text.sent : undefined;
  const words = received ? received.paragraphs.join('\n') : sent?.text;
  return (
    <Row data-mine={!!sent}>
      <VisuallyHidden>
        {sent ? 'From this browser' : 'From your phone'}
      </VisuallyHidden>
      {words !== undefined && (
        <Words data-waiting={!!sent && !sent.delivered}>
          <Clamp>
            <p>
              <LinkedText text={words} />
            </p>
          </Clamp>
        </Words>
      )}
      <Under>
        <span>
          {(received || sent?.delivered) && text.at > 0 && (
            <ClockTime timestamp={text.at} />
          )}
          {received?.truncated && ' · Text truncated'}
          {sent?.delivered && ' · '}
          {sent && (removing ? 'Removing…' : sentState(sent, off))}
        </span>
        <ItemActions
          copyText={received ? received.copyText : (words ?? '')}
          label="pushed text"
          dismiss={received ? 'Dismiss' : 'Remove'}
          onDismiss={!received || received.dismissable ? remove : undefined}
        />
      </Under>
      {failure && <Alert role="alert">{failure}</Alert>}
    </Row>
  );
}

const Panel = styled(Card)({
  gridArea: 'phone',
  alignSelf: 'start',
  display: 'flex',
  flexDirection: 'column',
  minHeight: 0,
  maxHeight: '100%',
  borderRadius: 28,
  overflow: 'hidden',
});
// The status opens its details on a row of their own.
const Top = styled.div({
  flex: 'none',
  display: 'grid',
  gridTemplateColumns: '40px minmax(0, 1fr)',
  columnGap: 14,
  padding: '16px 20px 12px',
});
const PhoneIcon = styled.span({
  gridRow: '1 / 3',
  alignSelf: 'center',
  display: 'grid',
  placeItems: 'center',
  width: 40,
  height: 40,
  borderRadius: '50%',
  background: 'var(--soft)',
  color: 'var(--soft-foreground)',
});
const Name = styled.b({ fontSize: 16.5, fontWeight: 600, lineHeight: 1.3 });
const Texts = styled.ol({
  flex: '0 1 auto',
  minHeight: 0,
  overflowY: 'auto',
  scrollbarWidth: 'thin',
  display: 'flex',
  flexDirection: 'column',
  gap: 14,
  listStyle: 'none',
  margin: 0,
  padding: '16px 20px 4px',
  borderTop: '1px solid var(--divider)',
});
const Row = styled.li({
  position: 'relative',
  alignSelf: 'flex-start',
  maxWidth: '82%',
  '&[data-mine="true"]': { alignSelf: 'flex-end' },
});
const Words = styled.div({
  width: 'fit-content',
  padding: '11px 16px',
  borderRadius: '20px 20px 20px 6px',
  background: 'var(--well)',
  fontSize: 15.5,
  '[data-mine="true"] > &': {
    marginLeft: 'auto',
    borderRadius: '20px 20px 6px 20px',
    background: 'var(--primary)',
    color: 'var(--primary-foreground)',
  },
  // Not with the phone yet, so it doesn't look sent.
  '[data-mine="true"] > &[data-waiting="true"]': {
    background: 'var(--soft)',
    color: 'var(--soft-foreground)',
  },
});
const Under = styled.div({
  display: 'flex',
  alignItems: 'center',
  minHeight: 32,
  padding: '0 4px',
  color: 'var(--muted-foreground)',
  fontSize: 12.5,
  fontVariantNumeric: 'tabular-nums',
  '[data-mine="true"] > &': { justifyContent: 'flex-end' },
  '& > span:last-child': { margin: '0 0 0 4px' },
  '& button': { width: 32, minHeight: 32 },
  '& time': { textDecoration: 'none' },
});
const Foot = styled.div({
  flex: 'none',
  display: 'grid',
  gridTemplateColumns: 'minmax(0, 1fr) auto',
  alignItems: 'end',
  gap: 10,
  padding: '10px 16px 16px',
  '& > [role="alert"]': { gridColumn: '1 / -1', padding: '0 8px' },
});
const Pill = styled.div({
  padding: '12px 18px',
  borderRadius: 24,
  background: 'var(--well)',
  '&:focus-within': { outline: '2px solid var(--primary)' },
});
const TextArea = styled.textarea({
  display: 'block',
  width: '100%',
  maxHeight: 180,
  padding: 0,
  border: 0,
  background: 'none',
  color: 'inherit',
  font: 'inherit',
  fontSize: 16,
  lineHeight: 1.4,
  resize: 'none',
  // The box around it shows the focus.
  '&:focus-visible': { outline: 'none' },
  '&::placeholder': { color: 'var(--muted-foreground)', opacity: 1 },
});
const Send = styled(IconButton)({
  width: 46,
  minHeight: 46,
  borderRadius: 23,
  overflow: 'hidden',
  '& svg': { overflow: 'visible' },
  // Still at work, so not greyed out like a button that can't be used.
  '&[data-loading="true"]:disabled': {
    background: 'var(--primary)',
    color: 'var(--primary-foreground)',
  },
});
const up = flight('translateY(26px)', 'translateY(-26px)');
const PushArrow = styled.path({
  '&[data-loading="true"]': {
    animation: `${up} 1.1s infinite`,
    [lessMotion]: { animation: 'none' },
  },
});
