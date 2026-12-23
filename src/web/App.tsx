import { ThemeControl } from './ThemeControl';
import { PairingSettings } from './MirroringPairing';
import {
  MirroringStatus,
  NotificationMirroring,
} from './NotificationMirroring';
import { ConnectionDebug } from './ConnectionDebug';
import { DesktopNotificationControl } from './DesktopNotificationControl';
import { pairingOnPrivateOrigin } from './mirroringEnvironment';
import type { MirroringLifetime } from './mirroringLifetime';
import { useMirroringLifetime, useMirroringView } from './useMirroringLifetime';
import { useOwnerSession } from './useOwnerSession';
import { PushText } from './TextsToPhone';
import { useActiveTab } from './useActiveTab';
import { BlockingDialog } from './BlockingDialog';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import styled from '@emotion/styled';
import { Button, headingStyle, Icon, Muted, Section, WithTooltip } from './ui';

export function App() {
  const privateOrigin = pairingOnPrivateOrigin();
  const { access, problem, authorization, retry } =
    useOwnerSession(privateOrigin);
  const tab = useActiveTab(privateOrigin && Boolean(authorization.user));
  const dormant = tab.role !== 'active';
  const mirroring = useMirroringLifetime(authorization, privateOrigin, dormant);
  // Settings opens as a view inside the panel; the status and notifications stay mounted underneath.
  const [view, setView] = useState<View>('home');
  const left = useRef<View>('home');
  const [unsentText, setUnsentText] = useState(false);
  const viewTitle = useRef<HTMLHeadingElement>(null);
  const settingsOpener = useRef<HTMLButtonElement>(null);
  const privateDashboard = Boolean(
    authorization.user && privateOrigin && mirroring,
  );
  useEffect(() => {
    if (view !== 'home') viewTitle.current?.focus();
    else if (left.current === 'settings') settingsOpener.current?.focus();
  }, [view]);
  const open = (next: View) => {
    left.current = next;
    setView(next);
  };

  return (
    <Page>
      <Panel>
        <Header>
          {view === 'home' ? (
            <Brand>
              <img
                width="28"
                height="28"
                src="/favicon.svg"
                alt=""
                aria-hidden="true"
              />
              <span>Phone Relay</span>
            </Brand>
          ) : (
            <>
              <WithTooltip label="Back to notifications">
                <IconButton
                  variant="ghost"
                  aria-label="Back to notifications"
                  onClick={() => setView('home')}
                >
                  <Icon path="m15 6-6 6 6 6" />
                </IconButton>
              </WithTooltip>
              <ViewTitle id="view-title" ref={viewTitle} tabIndex={-1}>
                Settings
              </ViewTitle>
            </>
          )}
          {privateDashboard && (
            <StatusSlot hidden={view !== 'home'}>
              <MirroringStatus owner={mirroring!} />
              <PushText owner={mirroring!} onUnsent={setUnsentText} />
            </StatusSlot>
          )}
          {view === 'home' && (
            <WithTooltip label="Settings">
              <SettingsButton
                ref={settingsOpener}
                variant="ghost"
                aria-label="Settings"
                onClick={() => open('settings')}
              >
                <Icon path={settingsPath} />
              </SettingsButton>
            </WithTooltip>
          )}
        </Header>
        <main>
          <div hidden={view !== 'home'}>
            {privateDashboard && (
              <NotificationMirroring owner={mirroring!} dormant={dormant} />
            )}
            {!privateOrigin && (
              <Section>
                <Muted>Open Phone Relay at its private tailnet address.</Muted>
              </Section>
            )}
            {access === 'refused' && (
              <Section>
                <Hero>Not your Tailscale login.</Hero>
                <Muted>
                  Open the dashboard from a device signed in to your tailnet
                  account.
                </Muted>
              </Section>
            )}
            {access === 'unavailable' && (
              <Section>
                <Hero>
                  {problem
                    ? 'Unexpected answer from the receiver.'
                    : 'Can’t reach the receiver.'}
                </Hero>
                <Muted>
                  {problem ??
                    'Check this device’s Tailscale connection, then try again.'}
                </Muted>
                <Button onClick={retry}>Try again</Button>
              </Section>
            )}
          </div>
          {view === 'settings' && (
            <section aria-labelledby="view-title">
              <ThemeRow>
                <ThemeControl />
              </ThemeRow>
              {privateDashboard && <DesktopNotificationControl />}
              {privateDashboard && <PairingSettings owner={mirroring!} />}
              {privateDashboard && <ReceiverBuild owner={mirroring!} />}
              {privateDashboard && <ConnectionDebug owner={mirroring!} />}
            </section>
          )}
        </main>
      </Panel>
      {/* Reloading would discard a text still in the Push text box. */}
      {privateDashboard && !dormant && !unsentText && (
        <DashboardUpdate owner={mirroring!} />
      )}
      {tab.role === 'waiting' && (
        <BlockingDialog
          title="Phone Relay is open in another tab"
          action="Use this tab"
          onAction={tab.takeOver}
        />
      )}
    </Page>
  );
}

/** Offers a reload while the receiver serves another dashboard than this tab runs, older ones included. */
function DashboardUpdate({ owner }: { owner: MirroringLifetime }) {
  const served = useMirroringView(owner, (view) => view.dashboard);
  // The receiver writes it into the page; the Vite dev server does not.
  const running = document.querySelector<HTMLMetaElement>(
    'meta[name="dashboard-version"]',
  )?.content;
  if (!running || served === undefined || served === running) return null;
  return (
    <BlockingDialog
      title="Dashboard updated"
      action="Reload"
      onAction={() => location.reload()}
    />
  );
}

/** The deployed commit, and when the host built its image, which is the first step of deploying it. */
function ReceiverBuild({ owner }: { owner: MirroringLifetime }) {
  const build = useMirroringView(owner, (view) => view.build);
  if (!build) return null;
  return (
    <BuildRow>
      Receiver & dashboard version
      <span>
        <span>{build.commit.slice(0, 7)}</span>
        {' · deployed '}
        <time dateTime={build.builtAt}>
          {new Date(build.builtAt).toLocaleString([], {
            dateStyle: 'medium',
            timeStyle: 'short',
          })}
        </time>
      </span>
    </BuildRow>
  );
}

type View = 'home' | 'settings';

// Sliders: the settings toggle in the panel's top-right corner.
const settingsPath: ReactNode = (
  <>
    <path d="M4 6h9M19 6h1M4 12h3M13 12h7M4 18h11M21 18h-1" />
    <circle cx="16" cy="6" r="2.2" />
    <circle cx="10" cy="12" r="2.2" />
    <circle cx="18" cy="18" r="2.2" />
  </>
);

// One panel centred on the page.
const Page = styled.div({
  display: 'flex',
  flexDirection: 'column',
  alignItems: 'center',
  minHeight: '100vh',
  padding: '72px 24px 48px',
});
const Panel = styled.div({
  width: '100%',
  maxWidth: 560,
  border: '1px solid var(--border)',
  borderRadius: 14,
  background: 'var(--surface)',
  overflow: 'hidden',
});
// Title, status, push text, settings; the status opens its details on a second row.
const Header = styled.header({
  display: 'grid',
  gridTemplateColumns: 'auto 1fr auto auto',
  alignItems: 'center',
  columnGap: 4,
  minHeight: 53,
  padding: '4px 6px',
  borderBottom: '1px solid var(--divider)',
});
const Brand = styled.div({
  display: 'flex',
  alignItems: 'center',
  gap: 10,
  paddingLeft: 12,
  fontSize: '0.8125rem',
  fontWeight: 500,
  '& img': { display: 'block' },
});
const StatusSlot = styled.div({ display: 'contents' });
const ViewTitle = styled.h1({
  margin: 0,
  ...headingStyle,
  '&:focus-visible': { outline: 'none' },
});
const IconButton = styled(Button)({
  display: 'grid',
  placeItems: 'center',
  width: 44,
  minHeight: 44,
  padding: 0,
});
const SettingsButton = styled(IconButton)({ gridColumn: 4, gridRow: 1 });
const Hero = styled.h1({
  margin: '6px 0 4px',
  fontSize: '0.9375rem',
  fontWeight: 500,
  lineHeight: 1.3,
});
const BuildRow = styled.div({
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  padding: '14px 18px',
  borderBottom: '1px solid var(--divider)',
  fontSize: '0.8125rem',
  fontWeight: 500,
  '& > span': { color: 'var(--muted-foreground)', fontWeight: 400 },
});
const ThemeRow = styled.div({
  padding: '10px 18px',
  borderBottom: '1px solid var(--divider)',
  '& > div': { justifyContent: 'space-between', fontWeight: 500 },
});
