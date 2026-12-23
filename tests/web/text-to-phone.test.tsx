// @vitest-environment happy-dom
import { act, cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import '@testing-library/jest-dom/vitest';
import { afterEach, expect, test, vi } from 'vitest';
import type { MirroringLifetime } from '../../src/web/mirroringLifetime';
import type { NotificationView } from '../../src/web/mirroringViews';
import type { TextItem } from '../../src/web/textToPhone';
import { PushText, TextsToPhone } from '../../src/web/TextsToPhone';

afterEach(cleanup);

function tab(
  items: TextItem[] = [],
  { canPush = true, status = 'synced' as NotificationView['status'] } = {},
) {
  const view = {
    pairing: { status: 'paired', phoneEnrolled: true },
    notifications: { status, records: [] },
    texts: { canPush, items },
  };
  return {
    subscribe: () => () => {},
    getSnapshot: () => view,
    pushText: vi.fn<MirroringLifetime['pushText']>(async () => {}),
    removeText: vi.fn<MirroringLifetime['removeText']>(async () => {}),
  } as unknown as MirroringLifetime & {
    pushText: ReturnType<typeof vi.fn>;
    removeText: ReturnType<typeof vi.fn>;
  };
}
const sent = (id: string, more: Partial<TextItem> = {}): TextItem => ({
  id,
  sentAt: Date.now() - 60_000,
  expired: false,
  ...more,
});
async function open(owner: MirroringLifetime) {
  const user = userEvent.setup();
  render(<PushText owner={owner} />);
  await user.click(screen.getByRole('button', { name: 'Push text' }));
  const dialog = screen.getByRole('dialog', { name: 'Push text' });
  return {
    user,
    dialog,
    field: within(dialog).getByRole('textbox', { name: 'Text or link' }),
    push: within(dialog).getByRole('button', { name: 'Push' }),
  };
}

test('pushes the exact text and closes the box', async () => {
  const owner = tab();
  const { user, dialog, field, push } = await open(owner);
  expect(push).toBeDisabled();
  await user.click(field);
  await user.paste('  https://example.com\nsecond  ');
  await user.click(push);
  expect(owner.pushText).toHaveBeenCalledExactlyOnceWith(
    expect.any(String),
    '  https://example.com\nsecond  ',
  );
  expect(dialog).not.toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: 'Push text' }));
  expect(screen.getByRole('textbox')).toHaveValue('');
});

test('a failed push keeps the text, gives the reason and retries as the same text', async () => {
  const owner = tab();
  owner.pushText.mockRejectedValueOnce(new Error('Receiver unavailable.'));
  const { user, dialog, field, push } = await open(owner);
  await user.type(field, 'Buy milk');
  await user.click(push);
  expect(within(dialog).getByRole('alert')).toHaveTextContent(
    'Couldn’t push the text: Receiver unavailable.',
  );
  expect(field).toHaveValue('Buy milk');
  await user.click(push);
  expect(owner.pushText.mock.calls[1]).toEqual(owner.pushText.mock.calls[0]);
});

test('a push that fails after its box was closed opens it again with the text and the reason', async () => {
  const owner = tab();
  let fail = (_: Error) => {};
  owner.pushText.mockReturnValueOnce(
    new Promise<void>((_, reject) => {
      fail = reject;
    }),
  );
  const { user, field, push } = await open(owner);
  await user.type(field, 'Buy milk');
  await user.click(push);
  await user.keyboard('{Escape}');
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  await act(async () => fail(new Error('Can’t reach the receiver.')));
  expect(
    within(screen.getByRole('dialog', { name: 'Push text' })).getByRole(
      'alert',
    ),
  ).toHaveTextContent('Couldn’t push the text: Can’t reach the receiver.');
  expect(screen.getByRole('textbox')).toHaveValue('Buy milk');
});

test('closing the box keeps an unsent text', async () => {
  const { user, field } = await open(tab());
  await user.type(field, 'Buy milk');
  await user.keyboard('{Escape}');
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: 'Push text' }));
  expect(screen.getByRole('textbox')).toHaveValue('Buy milk');
});

test('refuses a text over the limit with its length', async () => {
  const { user, dialog, field, push } = await open(tab());
  await user.click(field);
  // Characters, not UTF-16 units.
  await user.paste('😀'.repeat(16_000));
  expect(push).toBeEnabled();
  await user.paste('x');
  expect(push).toBeDisabled();
  expect(within(dialog).getByRole('alert')).toHaveTextContent(
    `${(16_001).toLocaleString()} characters. The limit is ${(16_000).toLocaleString()}.`,
  );
});

test('refuses a 21st waiting text, not counting undelivered ones', async () => {
  const items = Array.from({ length: 19 }, (_, index) => sent(`t${index}`));
  const expired = sent('old', { expired: true });
  const first = await open(tab([...items, expired]));
  await first.user.type(first.field, 'x');
  expect(first.push).toBeEnabled();
  cleanup();
  const { user, dialog, field, push } = await open(tab([...items, sent('t')]));
  await user.type(field, 'x');
  expect(push).toBeDisabled();
  expect(within(dialog).getByRole('alert')).toHaveTextContent(
    '20 texts are already waiting for the phone.',
  );
});

test('offers no push unless synced with a phone that can take text', () => {
  render(<PushText owner={tab([], { status: 'stopped' })} />);
  render(<PushText owner={tab([], { status: 'unavailable' })} />);
  render(<PushText owner={tab([], { canPush: false })} />);
  expect(screen.queryByRole('button')).not.toBeInTheDocument();
});

test('lists what the phone doesn’t have yet, and removes it', async () => {
  const user = userEvent.setup();
  const owner = tab([
    sent('new', { text: 'Buy milk' }),
    sent('old', { expired: true }),
  ]);
  render(<TextsToPhone owner={owner} />);
  const [waiting, undelivered] = screen.getAllByRole('listitem');
  expect(waiting).toHaveTextContent('Waiting for phone');
  expect(waiting).toHaveTextContent('Buy milk');
  expect(undelivered).toHaveTextContent('Not delivered');
  await user.click(
    within(undelivered!).getByRole('button', { name: 'Remove' }),
  );
  expect(owner.removeText).toHaveBeenCalledExactlyOnceWith('old');

  owner.removeText.mockRejectedValueOnce(new Error('Receiver unavailable.'));
  await user.click(within(waiting!).getByRole('button', { name: 'Remove' }));
  expect(within(waiting!).getByRole('alert')).toHaveTextContent(
    'Couldn’t remove the text: Receiver unavailable.',
  );
});

test('web links in a waiting text open in a new tab', () => {
  render(
    <TextsToPhone
      owner={tab([sent('new', { text: 'Read https://example.com/a.' })])}
    />,
  );
  const link = within(screen.getByRole('listitem')).getByRole('link');
  expect(link).toHaveAttribute('href', 'https://example.com/a');
  expect(link).toHaveAttribute('target', '_blank');
  expect(link).toHaveAttribute('rel', 'noopener noreferrer');
});

test('a waiting text says when mirroring is off', () => {
  render(<TextsToPhone owner={tab([sent('new')], { status: 'stopped' })} />);
  expect(screen.getByRole('listitem')).toHaveTextContent(
    'Waiting · mirroring off on the phone',
  );
});

test('shows nothing when no text waits', () => {
  const { container } = render(<TextsToPhone owner={tab()} />);
  expect(container).toBeEmptyDOMElement();
});
