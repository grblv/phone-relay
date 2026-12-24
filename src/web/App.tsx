import { ThemeControl } from './ThemeControl';
import { PairingSettings } from './MirroringPairing';
import { CheckingOwner, Dashboard } from './Dashboard';
import { relayHops } from './dashboardStatus';
import { RelayLine } from './RelayLine';
import { CentredCard } from './StateCard';
import { ConnectionDebug } from './ConnectionDebug';
import { DesktopNotificationControl } from './DesktopNotificationControl';
import { pairingOnPrivateOrigin } from './mirroringEnvironment';
import type { MirroringLifetime } from './mirroringLifetime';
import { useMirroringLifetime, useMirroringView } from './useMirroringLifetime';
import { useOwnerSession } from './useOwnerSession';
import { useActiveTab } from './useActiveTab';
import {
  Backdrop,
  BlockingDialog,
  DialogPanel,
  DialogTitle,
} from './BlockingDialog';
import { useState, type ReactNode } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import styled from '@emotion/styled';
import { Button, Icon, IconButton, WithTooltip } from './ui';

export function App() {
  const privateOrigin = pairingOnPrivateOrigin();
  const { access, problem, authorization, retry } =
    useOwnerSession(privateOrigin);
  const tab = useActiveTab(privateOrigin && Boolean(authorization.user));
  const dormant = tab.role !== 'active';
  const mirroring = useMirroringLifetime(authorization, privateOrigin, dormant);
  const [unsentText, setUnsentText] = useState(false);
  const owner = authorization.user && privateOrigin ? mirroring : null;

  return (
    <Page>
      <Header>
        <Brand>
          <img
            width="34"
            height="34"
            src="/favicon.svg"
            alt=""
            aria-hidden="true"
          />
          <span>Phone Relay</span>
        </Brand>
        <Settings owner={owner} />
      </Header>
      {owner ? (
        <Dashboard owner={owner} dormant={dormant} onUnsent={setUnsentText} />
      ) : privateOrigin && access !== 'refused' && access !== 'unavailable' ? (
        <CheckingOwner />
      ) : (
        <Centre>
          {!privateOrigin && (
            <CentredCard title="Phone Relay" tone="action">
              Open Phone Relay at its private tailnet address.
            </CentredCard>
          )}
          {access === 'refused' && (
            <CentredCard title="Not your Tailscale login" tone="action">
              Open the dashboard from a device signed in to your tailnet
              account.
            </CentredCard>
          )}
          {access === 'unavailable' && (
            <CentredCard
              title={
                problem
                  ? 'Unexpected answer from the receiver'
                  : 'Can’t reach the receiver'
              }
              tone="failed"
              action={
                <>
                  <RelayLine
                    relay={relayHops({
                      status: 'unavailable',
                      failure: {
                        kind: problem ? 'refused' : 'unreachable',
                        message: '',
                      },
                    })}
                  />
                  <Button onClick={retry}>Try again</Button>
                </>
              }
            >
              {problem ??
                'Check this device’s Tailscale connection, then try again.'}
            </CentredCard>
          )}
        </Centre>
      )}
      {/* Reloading would discard a text still in the push box. */}
      {owner && !dormant && !unsentText && <DashboardUpdate owner={owner} />}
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

/** Its button, which has the focus again once the dialog closes. */
function Settings({ owner }: { owner: MirroringLifetime | null }) {
  return (
    <Dialog.Root>
      <WithTooltip label="Settings">
        <Dialog.Trigger asChild>
          <IconButton variant="ghost" aria-label="Settings">
            <Icon path={settingsPath} size={20} />
          </IconButton>
        </Dialog.Trigger>
      </WithTooltip>
      <Dialog.Portal>
        <Backdrop />
        <SettingsPanel aria-describedby={undefined}>
          <SettingsTop>
            <DialogTitle>Settings</DialogTitle>
            <Dialog.Close asChild>
              <IconButton variant="ghost" aria-label="Close">
                <Icon path="M6 6l12 12M18 6L6 18" />
              </IconButton>
            </Dialog.Close>
          </SettingsTop>
          <ThemeRow>
            <ThemeControl />
          </ThemeRow>
          {owner && (
            <>
              <DesktopNotificationControl />
              <PairingSettings owner={owner} />
              <ReceiverBuild owner={owner} />
              <ConnectionDebug owner={owner} />
            </>
          )}
        </SettingsPanel>
      </Dialog.Portal>
    </Dialog.Root>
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

// Sliders.
const settingsPath: ReactNode = (
  <>
    <path d="M4 6h9M19 6h1M4 12h3M13 12h7M4 18h11M21 18h-1" />
    <circle cx="16" cy="6" r="2.2" />
    <circle cx="10" cy="12" r="2.2" />
    <circle cx="18" cy="18" r="2.2" />
  </>
);

const Page = styled.div({
  display: 'flex',
  flexDirection: 'column',
  height: '100vh',
});
const Header = styled.header({
  flex: 'none',
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  height: 68,
  padding: '0 20px 0 28px',
});
const Brand = styled.div({
  display: 'flex',
  alignItems: 'center',
  gap: 12,
  fontSize: 19,
  fontWeight: 600,
  '& img': { display: 'block' },
});
const Centre = styled.main({
  flex: 1,
  display: 'grid',
  placeItems: 'center',
  padding: '4px 28px 68px',
});
const SettingsPanel = styled(DialogPanel)({
  display: 'block',
  // Chromium applies the dialog's centring to a block's children too.
  justifyItems: 'normal',
  width: 'min(640px, calc(100vw - 32px))',
  maxHeight: 'calc(100vh - 48px)',
  overflowY: 'auto',
  padding: '12px 10px 14px',
});
const SettingsTop = styled.div({
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  padding: '6px 8px 6px 18px',
});
const BuildRow = styled.div({
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  minHeight: 56,
  padding: '10px 18px',
  borderBottom: '1px solid var(--divider)',
  fontWeight: 600,
  '& > span': { color: 'var(--muted-foreground)', fontWeight: 400 },
});
const ThemeRow = styled.div({
  padding: '10px 18px',
  borderBottom: '1px solid var(--divider)',
  '& > div': { justifyContent: 'space-between', fontWeight: 600 },
});
