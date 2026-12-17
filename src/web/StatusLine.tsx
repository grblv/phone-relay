import { useRef } from 'react';
import styled from '@emotion/styled';
import * as Collapsible from '@radix-ui/react-collapsible';
import { RelativeTime } from './RelativeTime.js';
import { Button } from './ui.js';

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
      stroke={`var(--tone-${tone})`}
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      <circle cx="12" cy="12" r="9.25" strokeWidth="2" />
      <path d={marks[tone]} strokeWidth="2.2" />
    </svg>
  );
}

/**
 * One status, laid out by the header's three-column grid: tone icon and headline in the middle column, opening
 * the reason, when it last changed and at most one action on a row below. A changed headline or tone is
 * announced politely and restarts the time.
 */
export function StatusLine({ status }: { status: Status }) {
  const shown = useRef<{ headline: string; tone: Tone; at: number }>(null);
  if (
    shown.current?.headline !== status.headline ||
    shown.current.tone !== status.tone
  ) {
    shown.current = {
      headline: status.headline,
      tone: status.tone,
      at: Date.now(),
    };
  }
  const { reason, action } = status.details;
  return (
    <Root>
      {/* Outside the button: a live region inside one is not announced. */}
      <VisuallyHidden role="status" aria-live="polite">
        {toneNames[status.tone]}: {status.headline}
      </VisuallyHidden>
      <Collapsible.Trigger asChild>
        <Toggle variant="ghost" tone={status.tone}>
          <ToneIcon tone={status.tone} size={16} />
          <span>
            {status.headline}
            <VisuallyHidden> details</VisuallyHidden>
          </span>
          <Chevron
            width="14"
            height="14"
            viewBox="0 0 24 24"
            aria-hidden="true"
          >
            <path d="m6 9 6 6 6-6" />
          </Chevron>
        </Toggle>
      </Collapsible.Trigger>
      <Details>
        <Reason>{reason}</Reason>
        <Changed>
          <RelativeTime timestamp={shown.current.at} label="Changed" />
        </Changed>
        {action && <Button onClick={action.run}>{action.label}</Button>}
      </Details>
    </Root>
  );
}

const Root = styled(Collapsible.Root)({ display: 'contents' });
// Fine reads in the text colour; any other tone colours the headline too.
const Toggle = styled(Button)<{ tone: Tone }>(({ tone }) => ({
  gridColumn: 2,
  justifySelf: 'end',
  display: 'flex',
  alignItems: 'center',
  gap: 8,
  minHeight: 44,
  lineHeight: 1.3,
  textAlign: 'left',
  fontVariantNumeric: 'tabular-nums',
  '&, &:enabled:hover': { color: `var(--tone-${tone})` },
  '& > svg': { flex: 'none' },
}));
const Chevron = styled.svg({
  fill: 'none',
  stroke: 'var(--faint-foreground)',
  strokeWidth: 2,
  strokeLinecap: 'round',
  strokeLinejoin: 'round',
  '[data-state="open"] > &': { transform: 'rotate(180deg)' },
});
// Negative margins take the row to the panel's edges, past the header's padding.
const Details = styled(Collapsible.Content)({
  gridColumn: '1 / -1',
  gridRow: 2,
  display: 'grid',
  justifyItems: 'start',
  gap: 4,
  margin: '4px -6px -4px',
  padding: '14px 18px',
  borderTop: '1px solid var(--divider)',
  '& > button': { marginTop: 6 },
});
const Reason = styled.p({
  margin: 0,
  color: 'var(--muted-foreground)',
  fontSize: '0.8125rem',
  overflowWrap: 'anywhere',
});
const Changed = styled.p({
  margin: 0,
  color: 'var(--faint-foreground)',
  fontSize: '0.75rem',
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
