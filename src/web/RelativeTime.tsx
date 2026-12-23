import { useEffect, useState, type ReactNode } from 'react';
import styled from '@emotion/styled';
import { WithTooltip } from './ui.js';

/** How long ago `timestamp` was, such as "< 1m ago", "6m ago" or "2d ago", kept current while the page is open. */
export function useAge(timestamp: number) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout>;
    function update() {
      const current = Date.now();
      setNow(current);
      clearTimeout(timer);
      timer = setTimeout(
        update,
        60_000 - (Math.max(0, current - timestamp) % 60_000),
      );
    }
    function visible() {
      if (!document.hidden) update();
    }
    update();
    window.addEventListener('focus', update);
    document.addEventListener('visibilitychange', visible);
    return () => {
      clearTimeout(timer);
      window.removeEventListener('focus', update);
      document.removeEventListener('visibilitychange', visible);
    };
  }, [timestamp]);
  const minutes = Math.max(0, Math.floor((now - timestamp) / 60_000));
  if (minutes < 1) return '< 1m ago';
  if (minutes < 60) return `${minutes}m ago`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours}h ago`;
  const days = Math.floor(hours / 24);
  return days < 7 ? `${days}d ago` : `${Math.floor(days / 7)}w ago`;
}

export function RelativeTime({
  timestamp,
  label,
}: {
  timestamp: number;
  label?: string;
}) {
  const age = useAge(timestamp);
  return (
    <Stamp timestamp={timestamp}>
      {label && `${label} `}
      {age}
    </Stamp>
  );
}

export function clockTime(timestamp: number) {
  return new Date(timestamp).toLocaleTimeString([], {
    hour: 'numeric',
    minute: '2-digit',
  });
}

/** The time of day at `timestamp`. */
export function ClockTime({ timestamp }: { timestamp: number }) {
  return <Stamp timestamp={timestamp}>{clockTime(timestamp)}</Stamp>;
}

/** A time that shows its full date and zone on hover. */
function Stamp({
  timestamp,
  children,
}: {
  timestamp: number;
  children: ReactNode;
}) {
  return (
    <WithTooltip
      label={new Date(timestamp).toLocaleString([], { timeZoneName: 'short' })}
    >
      <Time dateTime={new Date(timestamp).toISOString()} tabIndex={0}>
        {children}
      </Time>
    </WithTooltip>
  );
}

const Time = styled.time({
  fontVariantNumeric: 'tabular-nums',
  cursor: 'help',
  textDecoration: 'underline dotted',
  textUnderlineOffset: 4,
  borderRadius: 2,
});
