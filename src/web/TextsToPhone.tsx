import { useEffect, useState } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import styled from '@emotion/styled';
import { textToPhoneLimits } from '../tailnet/contracts.js';
import { Backdrop, DialogPanel, DialogTitle } from './BlockingDialog.js';
import type { MirroringLifetime } from './mirroringLifetime.js';
import {
  Age,
  AppName,
  End,
  Item,
  List,
  Meta,
  PushedBody,
  PushedIcon,
  RowButton,
} from './NotificationSnapshot.js';
import { LinkedText } from './PushedText.js';
import { RelativeTime } from './RelativeTime.js';
import type { TextItem } from './textToPhone.js';
import { Actions, Alert, Button, Icon, WithTooltip } from './ui.js';
import { useMirroringView } from './useMirroringLifetime.js';

const newDraft = (text: string) => ({ id: crypto.randomUUID(), text });
const reason = (error: unknown) =>
  (error instanceof Error && error.message) ||
  'the connection to the receiver changed. Try again.';

/** **Push text**: opens a box whose text goes to the phone. An unsent text stays in it. */
export function PushText({
  owner,
  onUnsent,
}: {
  owner: MirroringLifetime;
  onUnsent?: (unsent: boolean) => void;
}) {
  const available = useMirroringView(
    owner,
    (view) => view.notifications.status === 'synced' && view.texts.canPush,
  );
  const waiting = useMirroringView(
    owner,
    (view) => view.texts.items.filter((item) => !item.expired).length,
  );
  const [open, setOpen] = useState(false);
  const [draft, setDraft] = useState(() => newDraft(''));
  const [pushing, setPushing] = useState(false);
  const [failure, setFailure] = useState('');
  const unsent = draft.text.trim() !== '';
  useEffect(() => onUnsent?.(unsent), [onUnsent, unsent]);
  const length = Array.from(draft.text).length;
  const refusal =
    length > textToPhoneLimits.characters
      ? `${length.toLocaleString()} characters. The limit is ${textToPhoneLimits.characters.toLocaleString()}.`
      : waiting >= textToPhoneLimits.waiting
        ? `${waiting} texts are already waiting for the phone.`
        : '';
  const push = async () => {
    setPushing(true);
    setFailure('');
    try {
      await owner.pushText(draft.id, draft.text);
      setDraft(newDraft(''));
      setOpen(false);
    } catch (error) {
      setFailure(`Couldn’t push the text: ${reason(error)}`);
      // The box may have been closed meanwhile.
      setOpen(true);
    } finally {
      setPushing(false);
    }
  };
  return (
    <Dialog.Root open={open} onOpenChange={setOpen}>
      {available && (
        <Dialog.Trigger asChild>
          <Button variant="ghost">Push text</Button>
        </Dialog.Trigger>
      )}
      <Dialog.Portal>
        <Backdrop />
        <Panel aria-describedby={undefined}>
          <DialogTitle>Push text</DialogTitle>
          <Field
            aria-label="Text or link"
            placeholder="Text or link"
            rows={6}
            value={draft.text}
            disabled={pushing}
            onChange={(event) => {
              setDraft(newDraft(event.target.value));
              setFailure('');
            }}
          />
          {(refusal || failure) && (
            <Alert role="alert">{refusal || failure}</Alert>
          )}
          <Buttons>
            <Dialog.Close asChild>
              <Button variant="secondary">Close</Button>
            </Dialog.Close>
            <Button disabled={pushing || !unsent || !!refusal} onClick={push}>
              Push
            </Button>
          </Buttons>
        </Panel>
      </Dialog.Portal>
    </Dialog.Root>
  );
}

/** The texts this browser pushed that the phone doesn't have yet. */
export function TextsToPhone({ owner }: { owner: MirroringLifetime }) {
  const items = useMirroringView(owner, (view) => view.texts.items);
  const off = useMirroringView(
    owner,
    (view) => view.notifications.status === 'stopped',
  );
  if (!items.length) return null;
  return (
    <Rows aria-label="Texts for the phone">
      {items.map((item) => (
        <Row
          key={item.id}
          item={item}
          state={
            item.expired
              ? 'Not delivered'
              : off
                ? 'Waiting · mirroring off on the phone'
                : 'Waiting for phone'
          }
          onRemove={() => owner.removeText(item.id)}
        />
      ))}
    </Rows>
  );
}

function Row({
  item,
  state,
  onRemove,
}: {
  item: TextItem;
  state: string;
  onRemove: () => Promise<void>;
}) {
  const [failure, setFailure] = useState('');
  return (
    <Item>
      <Meta>
        <PushedIcon>
          <Icon path="M20 12H6M11 6l-6 6 6 6" size={14} />
        </PushedIcon>
        <AppName>{state}</AppName>
        <End>
          <WithTooltip label="Remove">
            <RowButton
              variant="ghost"
              aria-label="Remove"
              onClick={() => {
                setFailure('');
                onRemove().catch((error: unknown) =>
                  setFailure(`Couldn’t remove the text: ${reason(error)}`),
                );
              }}
            >
              <Icon path="M6 6l12 12M18 6L6 18" size={14} />
            </RowButton>
          </WithTooltip>
          <Age>
            <RelativeTime timestamp={item.sentAt} />
          </Age>
        </End>
      </Meta>
      {item.text && (
        <Clamped>
          <LinkedText text={item.text} />
        </Clamped>
      )}
      {failure && <Alert role="alert">{failure}</Alert>}
    </Item>
  );
}

const Panel = styled(DialogPanel)({
  justifyItems: 'stretch',
  width: 'min(480px, calc(100vw - 32px))',
});
const Field = styled.textarea({
  font: 'inherit',
  fontSize: '0.875rem',
  lineHeight: 1.5,
  padding: '10px 12px',
  border: '1px solid var(--border)',
  borderRadius: 8,
  background: 'var(--surface)',
  color: 'var(--foreground)',
  resize: 'vertical',
});
const Buttons = styled(Actions)({ justifyContent: 'flex-end' });
const Rows = styled(List)({ borderBottom: '1px solid var(--divider)' });
const Clamped = styled(PushedBody)({
  display: '-webkit-box',
  WebkitBoxOrient: 'vertical',
  WebkitLineClamp: 2,
  overflow: 'hidden',
  marginTop: 6,
  paddingLeft: 30,
});
