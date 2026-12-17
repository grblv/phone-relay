import styled from '@emotion/styled';
import {
  relayLabel,
  type HopState,
  type RelayHops,
} from './dashboardStatus.js';

/** Phone, receiver and this browser as three dots; a coloured dot and a dashed link mark where the relay breaks. */
export function RelayLine({ relay }: { relay: RelayHops }) {
  return (
    <Relay role="img" aria-label={relayLabel(relay)}>
      <Hop data-hop="phone" data-state={relay.phone} state={relay.phone}>
        phone
      </Hop>
      <Link
        data-hop="phone-link"
        data-state={relay.phoneLink}
        state={relay.phoneLink}
      />
      <Hop
        data-hop="receiver"
        data-state={relay.receiver}
        state={relay.receiver}
      >
        receiver
      </Hop>
      <Link
        data-hop="browser-link"
        data-state={relay.browserLink}
        state={relay.browserLink}
      />
      <Hop data-hop="browser" data-state={relay.browser} state={relay.browser}>
        this browser
      </Hop>
    </Relay>
  );
}

const colour = (state: HopState) =>
  state === 'unknown' ? 'var(--unknown)' : `var(--tone-${state})`;

const Relay = styled.div({
  display: 'flex',
  alignItems: 'center',
  gap: 10,
  fontSize: '0.75rem',
  color: 'var(--muted-foreground)',
});
const Hop = styled.span<{ state: HopState }>(({ state }) => ({
  display: 'inline-flex',
  alignItems: 'center',
  gap: 7,
  whiteSpace: 'nowrap',
  '&::before': {
    content: '""',
    width: 8,
    height: 8,
    boxSizing: 'border-box',
    borderRadius: '50%',
    border: `1.5px solid ${colour(state)}`,
    background: state === 'unknown' ? 'transparent' : colour(state),
  },
}));
// Solid where the link works, dashed in the tone where it breaks, faintly dashed where it cannot be seen.
const Link = styled.span<{ state: HopState }>(({ state }) => ({
  flex: 1,
  minWidth: 16,
  borderTop:
    state === 'ok'
      ? '1px solid var(--line)'
      : state === 'unknown'
        ? '1px dashed var(--line)'
        : `2px dashed ${colour(state)}`,
}));
