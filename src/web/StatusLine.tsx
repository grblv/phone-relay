import { useRef } from 'react';
import styled from '@emotion/styled';
import * as Collapsible from '@radix-ui/react-collapsible';
import { RelativeTime } from './RelativeTime.js';
import { Button, Chevron } from './ui.js';

/** How much a status needs the owner, as in the Android app. */
export const tones = ['ok', 'waiting', 'action', 'failed', 'off'] as const;
export type Tone = (typeof tones)[number];

export const toneNames: Record<Tone, string> = {
  ok: 'OK',
  waiting: 'Waiting',
  action: 'Action needed',
  failed: 'Failed',
  off: 'Off',
};

/** A headline of at most 40 characters; longer text belongs in `details`. */
export interface Status {
  headline: string;
  tone: Tone;
  details: {
    reason: string;
    action?: { label: string; run: () => void };
  };
}

// The same shapes as the Android tone icons: a ring with a mark inside.
const marks: Record<Tone, string> = {
  ok: 'M7.5 12.4l3 3 6-6.6',
  waiting: 'M12 7v5.2l3.4 2',
  action: 'M12 7v6.2M12 16.9v0.1',
  failed: 'M8.8 8.8l6.4 6.4M15.2 8.8l-6.4 6.4',
  off: 'M7.8 12h8.4',
};

export function ToneIcon({ tone, size = 18 }: { tone: Tone; size?: number }) {
  return (
    <svg
      data-tone={tone}
      aria-hidden="true"
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke={tone === 'failed' ? 'var(--error)' : 'currentColor'}
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      <circle cx="12" cy="12" r="9.25" strokeWidth="2" />
      <path d={marks[tone]} strokeWidth="2.2" />
    </svg>
  );
}

/** When the headline or tone last changed. */
export function useSince({ headline, tone }: Status) {
  const shown = useRef<{ headline: string; tone: Tone; at: number }>(null);
  if (shown.current?.headline !== headline || shown.current.tone !== tone)
    shown.current = { headline, tone, at: Date.now() };
  return shown.current.at;
}

/** Announces a changed status politely. Always on the page, wherever the status itself shows. */
export function StatusAnnouncement({ status }: { status: Status }) {
  return (
    <VisuallyHidden role="status" aria-live="polite">
      {toneNames[status.tone]}: {status.headline}
    </VisuallyHidden>
  );
}

/** One status: tone icon and headline, opening the reason, when it last changed and at most one action. */
export function StatusLine({
  status,
  since,
}: {
  status: Status;
  since: number;
}) {
  const { reason, action } = status.details;
  return (
    <Collapsible.Root>
      <Collapsible.Trigger asChild>
        <Toggle data-failed={status.tone === 'failed'}>
          <ToneIcon tone={status.tone} size={16} />
          <span>
            {status.headline}
            <VisuallyHidden> details</VisuallyHidden>
          </span>
          <Chevron />
        </Toggle>
      </Collapsible.Trigger>
      <Details>
        <p>{reason}</p>
        <p>
          <RelativeTime timestamp={since} label="Changed" />
        </p>
        {action && <Button onClick={action.run}>{action.label}</Button>}
      </Details>
    </Collapsible.Root>
  );
}

const Toggle = styled.button({
  display: 'inline-flex',
  alignItems: 'center',
  gap: 7,
  minHeight: 28,
  padding: 0,
  border: 0,
  borderRadius: 6,
  background: 'none',
  color: 'var(--muted-foreground)',
  font: 'inherit',
  fontSize: 13.5,
  lineHeight: 1.3,
  textAlign: 'left',
  fontVariantNumeric: 'tabular-nums',
  cursor: 'pointer',
  '&:hover': { color: 'var(--foreground)' },
  '&[data-failed="true"]': { color: 'var(--error)' },
  '& > svg': { flex: 'none' },
  '&[data-state="open"] > svg:last-child': { transform: 'rotate(180deg)' },
});
const Details = styled(Collapsible.Content)({
  color: 'var(--muted-foreground)',
  fontSize: 13.5,
  overflowWrap: 'anywhere',
  '& p': { margin: '4px 0 0' },
  '& > button': { marginTop: 10 },
});
export const VisuallyHidden = styled.span({
  position: 'absolute',
  width: 1,
  height: 1,
  padding: 0,
  margin: -1,
  overflow: 'hidden',
  clip: 'rect(0 0 0 0)',
  whiteSpace: 'nowrap',
  border: 0,
});
