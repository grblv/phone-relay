import { keyframes } from '@emotion/react';
import styled from '@emotion/styled';
import * as Select from '@radix-ui/react-select';
import * as Tooltip from '@radix-ui/react-tooltip';
import type { ReactNode } from 'react';

// Radix supplies behavior, not appearance. Keep the shared visual vocabulary
// here, using the same semantic tokens as the render-blocking theme stylesheet.
type Variant = 'primary' | 'secondary' | 'soft' | 'ghost' | 'danger';
const variants: Record<Variant, { background: string; color: string }> = {
  primary: { background: 'var(--primary)', color: 'var(--primary-foreground)' },
  secondary: { background: 'var(--well)', color: 'var(--foreground)' },
  soft: { background: 'var(--soft)', color: 'var(--soft-foreground)' },
  ghost: { background: 'transparent', color: 'var(--muted-foreground)' },
  danger: { background: 'transparent', color: 'var(--error)' },
};
export const Button = styled.button<{ variant?: Variant }>(
  ({ variant = 'primary' }) => ({
    display: 'inline-flex',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 8,
    font: 'inherit',
    fontSize: 14.5,
    fontWeight: 600,
    minHeight: 40,
    padding: '0 18px',
    border: `1px solid ${variant === 'danger' ? 'currentColor' : 'transparent'}`,
    borderRadius: 20,
    cursor: 'pointer',
    ...variants[variant],
    '&:enabled:hover':
      variant === 'ghost'
        ? { color: 'var(--foreground)', background: 'var(--well)' }
        : { filter: 'brightness(0.95)' },
    '&:disabled': {
      background: 'var(--well)',
      color: 'var(--muted-foreground)',
      cursor: 'default',
    },
  }),
);
export const IconButton = styled(Button)({
  flex: 'none',
  width: 40,
  padding: 0,
});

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

export const lessMotion = '@media (prefers-reduced-motion: reduce)';

/** The logo's arrow in flight: in, a short rest, and out on the other side. */
export const flight = (from: string, to: string) =>
  keyframes({
    '0%': {
      transform: from,
      animationTimingFunction: 'cubic-bezier(0.1, 0.7, 0.3, 1)',
    },
    '45%, 58%': {
      transform: 'none',
      animationTimingFunction: 'cubic-bezier(0.6, 0, 0.9, 0.4)',
    },
    '100%': { transform: to },
  });

export const Alert = styled.p({
  margin: 0,
  color: 'var(--error)',
  fontSize: 13.5,
  overflowWrap: 'anywhere',
});

/** A white, rounded part of the page. */
export const Card = styled.section({
  borderRadius: 20,
  background: 'var(--surface)',
  boxShadow: 'var(--lift)',
});
export const Muted = styled.p({
  margin: 0,
  color: 'var(--muted-foreground)',
  fontSize: 14,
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
  fontSize: 14,
  minHeight: 36,
  padding: '0 12px',
  border: 0,
  borderRadius: 10,
  background: 'var(--well)',
  color: 'var(--foreground)',
  cursor: 'pointer',
});
export const SelectContent = styled(Select.Content)({
  zIndex: 40,
  padding: 4,
  border: '1px solid var(--divider)',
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
  fontSize: 14,
  cursor: 'pointer',
  '&[data-highlighted]': {
    background: 'var(--well)',
    outline: 'none',
  },
});
const TooltipContent = styled(Tooltip.Content)({
  zIndex: 50,
  maxWidth: 'min(260px, calc(100vw - 32px))',
  padding: '6px 10px',
  border: '1px solid var(--divider)',
  borderRadius: 8,
  background: 'var(--surface)',
  color: 'var(--foreground)',
  fontSize: 13,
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
            // Radix opens on any focus, such as closing a dialog returning it to Settings.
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

/** Section headings: sentence case, medium weight. */
export const headingStyle = {
  fontSize: 14,
  fontWeight: 600,
  color: 'var(--foreground)',
} as const;

/** A small heading whose one button opens and closes the part below it. */
export const DisclosureHeading = styled.h2({
  margin: 0,
  '& > button': {
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'space-between',
    width: '100%',
    minHeight: 56,
    padding: '0 18px',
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
