import * as Dialog from '@radix-ui/react-dialog';
import styled from '@emotion/styled';
import { useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { Backdrop, DialogPanel, DialogTitle } from './BlockingDialog.js';
import { Clamp } from './Clamp.js';
import type { ListedItem } from './listedItems.js';
import { LinkedText, reason, useCopy } from './PushedText.js';
import { RelativeTime } from './RelativeTime.js';
import {
  Actions,
  Alert,
  Button,
  Card,
  Icon,
  IconButton,
  WithTooltip,
} from './ui.js';

export type Dismiss = (record: {
  id: string;
  revision: number;
}) => Promise<void>;

/** The button to focus once the item at `index` is gone: the item that took its place, then the one before it. */
export function nearestDismiss(list: HTMLElement | null, index: number) {
  const button = (at: number) =>
    list?.children[at]?.querySelector<HTMLElement>('[data-dismiss]');
  return button(index) ?? button(index - 1);
}

/** The mirrored notifications as cards, newest first. */
export function NotificationCards({
  items,
  onDismiss,
  onMute,
}: {
  items: readonly ListedItem[];
  onDismiss: Dismiss;
  onMute: (appId: string) => Promise<void>;
}) {
  const [failure, setFailure] = useState('');
  /** The notification whose app the owner is asked about. It may go meanwhile. */
  const [asked, setAsked] = useState<ListedItem>();
  const askedFrom = useRef<HTMLElement>(null);
  const list = useRef<HTMLUListElement>(null);
  const mute = ({ id, appId, name }: ListedItem) => {
    setFailure('');
    const before = items.slice(
      0,
      items.findIndex((item) => item.id === id) + 1,
    );
    let muting: Promise<void> | undefined;
    flushSync(() => {
      setAsked(undefined);
      muting = onMute(appId!);
    });
    // The card that took its place, once every card of the app is gone, or the one before it.
    const index = before.filter((item) => item.appId !== appId).length;
    const cards = list.current?.children;
    const card = cards?.[index] ?? cards?.[index - 1];
    (
      card?.querySelector<HTMLElement>('[data-dismiss]') ??
      card?.querySelector('button')
    )?.focus();
    muting!.catch((error: unknown) =>
      setFailure(`Couldn’t mute ${name}: ${reason(error)}`),
    );
  };
  return (
    <>
      {failure && <Alert role="alert">{failure}</Alert>}
      {items.length > 0 && (
        <List ref={list}>
          {items.map((item, index) => (
            <NotificationCard
              key={item.id}
              item={item}
              onDismiss={() => {
                setFailure('');
                let dismissing: Promise<void> | undefined;
                flushSync(() => {
                  dismissing = onDismiss(item);
                });
                nearestDismiss(list.current, index)?.focus();
                dismissing!.catch((error: unknown) =>
                  setFailure(
                    `Couldn’t dismiss ${item.label}: ${reason(error)}`,
                  ),
                );
              }}
              onMute={(button) => {
                askedFrom.current = button;
                setAsked(item);
              }}
            />
          ))}
        </List>
      )}
      {asked && (
        <Dialog.Root open onOpenChange={() => setAsked(undefined)}>
          <Dialog.Portal>
            <Backdrop />
            <DialogPanel onCloseAutoFocus={() => askedFrom.current?.focus()}>
              <DialogTitle>Mute {asked.name}?</DialogTitle>
              <Question>
                You can turn it back on in Select apps on the phone.
              </Question>
              <Actions>
                <Dialog.Close asChild>
                  <Button variant="secondary">Cancel</Button>
                </Dialog.Close>
                <Button onClick={() => mute(asked)}>Mute</Button>
              </Actions>
            </DialogPanel>
          </Dialog.Portal>
        </Dialog.Root>
      )}
    </>
  );
}

function NotificationCard({
  item,
  onDismiss,
  onMute,
}: {
  item: ListedItem;
  onDismiss: () => void;
  onMute: (button: HTMLElement) => void;
}) {
  const code = useCopy(item.code ?? '');
  return (
    <Item as="li">
      {item.icon ? (
        <AppIcon
          data-testid="app-icon"
          src={item.icon}
          alt=""
          width={40}
          height={40}
        />
      ) : (
        <Initial data-testid="app-icon" aria-hidden="true">
          {Array.from(item.name)[0]}
        </Initial>
      )}
      <div>
        <Meta>
          <span data-testid="app-name">{item.name}</span>
          {item.time > 0 && (
            <>
              {' · '}
              <RelativeTime timestamp={item.time} />
            </>
          )}
          {item.truncated && (
            <>
              {' · '}
              <span title="The text was too long and was cut on the phone.">
                Text truncated
              </span>
            </>
          )}
          {item.redacted && (
            <>
              {' · '}
              <span title="Android hid this notification’s text from Phone Relay because it looked like a one-time code or other sensitive content">
                Hidden by Android
              </span>
            </>
          )}
        </Meta>
        {item.titles.map((title) => (
          <Title key={title}>{title}</Title>
        ))}
        <Clamp>
          {item.paragraphs.map((text, index) => (
            // biome-ignore lint/suspicious/noArrayIndexKey: paragraphs have no identity and may repeat.
            <p key={index}>
              <LinkedText text={text} />
            </p>
          ))}
        </Clamp>
        {code.text && (
          <Code variant="soft" onClick={code.copy}>
            {code.copied ? 'Copied' : `Copy ${code.text}`}
          </Code>
        )}
        {code.error && <Alert role="alert">Couldn’t copy: {code.error}</Alert>}
      </div>
      <ItemActions
        copyText={item.copyText}
        label={item.label}
        onDismiss={item.dismissable ? onDismiss : undefined}
        app={item.name}
        onMute={item.appId ? onMute : undefined}
      />
    </Item>
  );
}

/** Copy, Mute for a notification’s `app`, and Dismiss or Remove, for a notification or a text. */
export function ItemActions({
  copyText,
  label,
  onDismiss,
  dismiss = 'Dismiss',
  app,
  onMute,
}: {
  copyText: string;
  label: string;
  onDismiss?: () => void;
  dismiss?: 'Dismiss' | 'Remove';
  app?: string;
  onMute?: (button: HTMLElement) => void;
}) {
  const copy = useCopy(copyText);
  return (
    <ActionRow>
      {copy.text && (
        <WithTooltip label={copy.copied ? 'Copied' : 'Copy'}>
          <IconButton
            variant="ghost"
            aria-label={copy.copied ? 'Copied' : `Copy ${label}`}
            onClick={copy.copy}
          >
            <Icon
              path={
                copy.copied
                  ? 'M5 12.5l4.5 4.5L19 7.5'
                  : 'M9 9h11v11H9zM5 15H4V4h11v1'
              }
            />
          </IconButton>
        </WithTooltip>
      )}
      {onMute && (
        <WithTooltip label={`Mute ${app}`}>
          <IconButton
            variant="ghost"
            aria-label={`Mute ${app}`}
            onClick={(event) => onMute(event.currentTarget)}
          >
            <Icon path="M7 6a6 6 0 0 1 11 2.5c0 6 2.5 8 2.5 8H8M6 9c0 5.5-2.5 7.5-2.5 7.5M10.3 20a2 2 0 0 0 3.4 0M4 3l16 18" />
          </IconButton>
        </WithTooltip>
      )}
      {onDismiss && (
        <WithTooltip label={dismiss}>
          <IconButton
            data-dismiss
            variant="ghost"
            aria-label={`${dismiss} ${label}`}
            onClick={onDismiss}
          >
            <Icon path="M6 6l12 12M18 6L6 18" />
          </IconButton>
        </WithTooltip>
      )}
      {copy.error && <Alert role="alert">Couldn’t copy: {copy.error}</Alert>}
    </ActionRow>
  );
}

const Question = styled(Dialog.Description)({
  margin: 0,
  color: 'var(--muted-foreground)',
  textAlign: 'center',
  textWrap: 'balance',
});
const List = styled.ul({
  display: 'grid',
  gap: 12,
  listStyle: 'none',
  margin: 0,
  padding: 0,
});
const Item = styled(Card)({
  display: 'grid',
  gridTemplateColumns: '40px minmax(0, 1fr) auto',
  columnGap: 14,
  padding: '16px 10px 16px 18px',
  fontSize: 15.5,
});
const AppIcon = styled.img({ display: 'block', borderRadius: 10 });
const Initial = styled.span({
  display: 'grid',
  placeItems: 'center',
  width: 40,
  height: 40,
  borderRadius: '50%',
  background: 'var(--soft)',
  color: 'var(--soft-foreground)',
  fontSize: 17,
  fontWeight: 600,
});
const Meta = styled.div({
  color: 'var(--muted-foreground)',
  fontSize: 13.5,
  // An underline on every card would be noise.
  '& time': { textDecoration: 'none' },
});
const Title = styled.h3({
  margin: 0,
  fontSize: 16.5,
  fontWeight: 600,
  lineHeight: 1.35,
  overflowWrap: 'anywhere',
});
const Code = styled(Button)({
  marginTop: 12,
  fontVariantNumeric: 'tabular-nums',
});
const ActionRow = styled.span({
  display: 'flex',
  flexWrap: 'wrap',
  justifyContent: 'flex-end',
  alignContent: 'start',
  marginTop: -6,
});
