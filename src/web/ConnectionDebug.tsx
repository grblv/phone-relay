import * as Collapsible from '@radix-ui/react-collapsible';
import styled from '@emotion/styled';
import type { MirroringLifetime } from './mirroringLifetime';
import { useMirroringView } from './useMirroringLifetime';
import { Button, Chevron, DisclosureHeading, Muted } from './ui';

export function ConnectionDebug({ owner }: { owner: MirroringLifetime }) {
  const connectionDebug = useMirroringView(
    owner,
    (view) => view.connectionDebug,
  );
  if (!connectionDebug) return null;
  return (
    <Debug aria-labelledby="connection-debug-title">
      <Collapsible.Root defaultOpen>
        <DisclosureHeading id="connection-debug-title">
          <Collapsible.Trigger asChild>
            <Button variant="ghost">
              Connection debug · this tab
              <Chevron />
            </Button>
          </Collapsible.Trigger>
        </DisclosureHeading>
        <DebugBody>
          <Muted>
            Last 100 events, newest first, in memory only. Times are UTC.
            Reload, forgetting this browser or a changed pairing clears this
            log. Remove ?debugConnection=1 to disable it.
          </Muted>
          <Muted>
            A normal long-poll waits up to 25 seconds; a brief outage may not
            produce a failed request. Browser online/offline signals are hints.
            Request recovery is not proof of verified notification
            synchronization or phone connectivity.
          </Muted>
          {/* Newest first; `reversed` keeps the list numbers counting down. */}
          <Events reversed tabIndex={0} aria-label="Connection debug events">
            {[...connectionDebug].reverse().map((event) => (
              <li key={event.id}>
                <time dateTime={new Date(event.at).toISOString()}>
                  {new Date(event.at).toISOString().slice(11, 23)}
                </time>{' '}
                {event.message}
                {event.notificationStatus && ` · ${event.notificationStatus}`}
                {event.durationMs !== undefined && ` · ${event.durationMs} ms`}
              </li>
            ))}
          </Events>
        </DebugBody>
      </Collapsible.Root>
    </Debug>
  );
}

const Debug = styled.section({ '& p': { margin: 0 } });
const DebugBody = styled(Collapsible.Content)({
  display: 'grid',
  gap: 10,
  padding: '0 18px 16px',
});
const Events = styled.ol({
  maxHeight: '16rem',
  overflowY: 'auto',
  margin: 0,
  padding: '10px 12px 10px 2.25rem',
  border: '1px solid var(--divider)',
  borderRadius: 8,
  background: 'var(--surface-raised)',
  fontFamily: 'var(--font-mono)',
  fontSize: '0.75rem',
  overflowWrap: 'anywhere',
  '& li': { marginBottom: 8 },
  '& time': { fontVariantNumeric: 'tabular-nums' },
});
