import styled from '@emotion/styled';
import * as Select from '@radix-ui/react-select';
import * as Tooltip from '@radix-ui/react-tooltip';
import type { ReactNode } from 'react';

// Radix supplies behavior, not appearance. Keep the shared visual vocabulary
// here, using the same semantic tokens as the render-blocking theme stylesheet.
export const Button = styled.button<{ variant?: 'secondary' | 'ghost' }>(
  ({ variant }) => ({
    font: 'inherit',
    fontSize: '0.8125rem',
    fontWeight: variant === 'ghost' ? 500 : 600,
    padding: variant === 'ghost' ? '0 10px' : '0 14px',
    minHeight: variant === 'ghost' ? 36 : 40,
    border:
      variant === 'secondary'
        ? '1px solid var(--border)'
        : '1px solid transparent',
    borderRadius: 8,
    cursor: 'pointer',
    background: variant ? 'transparent' : 'var(--primary)',
    color:
      variant === 'ghost'
        ? 'var(--muted-foreground)'
        : variant
          ? 'var(--foreground)'
          : 'var(--primary-foreground)',
    '&:enabled:hover': variant
      ? { color: 'var(--foreground)', background: 'var(--divider)' }
      : { filter: 'brightness(0.9)' },
    '&:disabled': { opacity: 0.5, cursor: 'default' },
  }),
);

export function Icon({ path, size = 18 }: { path: ReactNode; size?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.7"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      {typeof path === 'string' ? <path d={path} /> : path}
    </svg>
  );
}

export const Alert = styled.p({
  margin: 0,
  padding: '10px 14px',
  border: '1px solid currentColor',
  borderRadius: 8,
  color: 'var(--error)',
  overflowWrap: 'anywhere',
});

export const Badge = styled.span({
  display: 'inline-block',
  padding: '1px 6px',
  border: '1px solid var(--border)',
  borderRadius: 6,
  fontSize: '0.6875rem',
});

export const Section = styled.section({
  display: 'grid',
  justifyItems: 'start',
  gap: 8,
  padding: 18,
  '& p': { margin: 0 },
});
export const Muted = styled.p({
  color: 'var(--muted-foreground)',
  fontSize: '0.8125rem',
});
/** A small label above a group, such as "Latest successful reading". */
export const Overline = styled.p({
  margin: 0,
  fontSize: '0.75rem',
  fontWeight: 500,
  color: 'var(--faint-foreground)',
});
export const Actions = styled.div({
  display: 'flex',
  alignItems: 'center',
  flexWrap: 'wrap',
  gap: 8,
});

export const SelectTrigger = styled(Select.Trigger)({
  display: 'inline-flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  gap: 12,
  font: 'inherit',
  fontSize: '0.8125rem',
  minHeight: 36,
  padding: '0 12px',
  border: '1px solid var(--border)',
  borderRadius: 8,
  background: 'var(--surface)',
  color: 'var(--foreground)',
  cursor: 'pointer',
});
export const SelectContent = styled(Select.Content)({
  zIndex: 10,
  padding: 4,
  border: '1px solid var(--border)',
  borderRadius: 8,
  background: 'var(--surface)',
  color: 'var(--foreground)',
  boxShadow: '0 4px 16px #0003',
  maxHeight: 'var(--radix-select-content-available-height)',
  overflowY: 'auto',
});
export const SelectItem = styled(Select.Item)({
  padding: '8px 10px',
  borderRadius: 6,
  fontSize: '0.8125rem',
  cursor: 'pointer',
  '&[data-highlighted]': {
    background: 'var(--primary)',
    color: 'var(--primary-foreground)',
    outline: 'none',
  },
});
const TooltipContent = styled(Tooltip.Content)({
  zIndex: 20,
  maxWidth: 'min(260px, calc(100vw - 32px))',
  padding: '6px 10px',
  border: '1px solid var(--border)',
  borderRadius: 8,
  background: 'var(--surface)',
  color: 'var(--foreground)',
  fontSize: '0.75rem',
  fontVariantNumeric: 'tabular-nums',
  lineHeight: 1.5,
  boxShadow: '0 4px 16px #0003',
});
/** Shows `label` at once while its one child is hovered or focused from the keyboard. */
export function WithTooltip({
  label,
  children,
}: {
  label: string;
  children: ReactNode;
}) {
  return (
    <Tooltip.Provider delayDuration={0}>
      <Tooltip.Root>
        <Tooltip.Trigger
          asChild
          onFocus={(event) => {
            // Radix opens on any focus, such as a click on Back moving it to Settings.
            if (!event.currentTarget.matches(':focus-visible'))
              event.preventDefault();
          }}
        >
          {children}
        </Tooltip.Trigger>
        <Tooltip.Portal>
          <TooltipContent sideOffset={8} collisionPadding={16}>
            {label}
          </TooltipContent>
        </Tooltip.Portal>
      </Tooltip.Root>
    </Tooltip.Provider>
  );
}

/** Section headings and page titles: sentence case, medium weight, muted. */
export const headingStyle = {
  fontSize: '0.8125rem',
  fontWeight: 500,
  color: 'var(--muted-foreground)',
} as const;

/** A small heading whose one button opens and closes the part below it. */
export const DisclosureHeading = styled.h2({
  margin: 0,
  padding: '2px 6px',
  '& > button': {
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'space-between',
    width: '100%',
    minHeight: 44,
    padding: '0 12px',
    ...headingStyle,
  },
  '& > button[aria-expanded="true"] svg': { transform: 'rotate(180deg)' },
});

/** The disclosure's open state; rotated by DisclosureHeading. */
export function Chevron() {
  return (
    <svg
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="m6 9 6 6 6-6" />
    </svg>
  );
}
