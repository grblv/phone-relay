import { useEffect, useState } from 'react';
import QRCode from 'qrcode';
import * as Collapsible from '@radix-ui/react-collapsible';
import type { MirroringLifetime } from './mirroringLifetime';
import { browserDescription } from './mirroringPairing';
import { useMirroringView } from './useMirroringLifetime';
import { pairingSteps, type StepState } from './dashboardStatus';
import { ToneIcon, VisuallyHidden, type Tone } from './StatusLine';
import styled from '@emotion/styled';
import { Actions, Alert, Button, headingStyle, Muted } from './ui';

const stepLabels = ['Show code', 'Approve on phone', 'Confirmed'];
const stepTones: Record<StepState, Tone> = {
  done: 'ok',
  current: 'action',
  'not-reached': 'off',
};
const stepNames: Record<StepState, string> = {
  done: 'done',
  current: 'current step',
  'not-reached': 'not reached',
};

/** Pairing as a guided step, shown in the notification list's place while this browser is not paired. */
export function MirroringPairing({ owner }: { owner: MirroringLifetime }) {
  const view = useMirroringView(owner, (view) => view.pairing);
  const [qr, setQr] = useState<{ code: string; url: string } | null>(null);
  const [qrError, setQrError] = useState('');
  const code = view.code ? JSON.stringify(view.code) : '';

  useEffect(() => {
    let live = true;
    setQr(null);
    setQrError('');
    if (code)
      void QRCode.toDataURL(code, {
        errorCorrectionLevel: 'M',
        margin: 4,
        width: 560,
      })
        .then((url) => {
          if (live) setQr({ code, url });
        })
        .catch(() => {
          if (live)
            setQrError(
              'Could not display the pairing QR. Forget and try again.',
            );
        });
    return () => {
      live = false;
    };
  }, [code]);

  const steps = pairingSteps(view);
  return (
    <PairingCard
      className="mirroring-pairing"
      aria-labelledby="pairing-heading"
    >
      <Heading id="pairing-heading">Pair this browser</Heading>
      <Steps>
        {steps.map((state, index) => (
          <Step key={stepLabels[index]} data-state={state}>
            <ToneIcon tone={stepTones[state]} />
            <span>
              {stepLabels[index]}
              <VisuallyHidden>: {stepNames[state]}</VisuallyHidden>
            </span>
          </Step>
        ))}
      </Steps>
      {qr && qr.code === code && (
        <PairingQr
          src={qr.url}
          alt="Pairing QR code. Scan it with Phone Relay on your unlocked phone."
        />
      )}
      {view.code && (
        <Muted>
          Valid for up to five minutes. Keep it private. Browser:{' '}
          <BrowserId>{view.code.browserId}</BrowserId>
        </Muted>
      )}
      <Actions>
        {view.status === 'unpaired' &&
          view.phoneEnrolled &&
          !view.mustForget && (
            <Button onClick={() => void owner.check(true)}>
              Pair this browser
            </Button>
          )}
        <Button variant="ghost" onClick={() => void owner.forget()}>
          Forget this browser
        </Button>
      </Actions>
      {view.error && <Alert role="alert">{view.error}</Alert>}
      {qrError && <Alert role="alert">{qrError}</Alert>}
      <AboutPairing />
    </PairingCard>
  );
}

function AboutPairing() {
  return (
    <Collapsible.Root>
      <Collapsible.Trigger asChild>
        <Button variant="ghost">About pairing</Button>
      </Collapsible.Trigger>
      <Collapsible.Content>
        <Muted>
          Keys stay in this browser. Your phone approves each browser that
          pairs. Forget removes this browser’s pairing; other browsers stay
          paired.
        </Muted>
      </Collapsible.Content>
    </Collapsible.Root>
  );
}

/** The settings panel's pairing row once paired: its ID and name, and forgetting it. */
export function PairingSettings({ owner }: { owner: MirroringLifetime }) {
  const pairing = useMirroringView(owner, (view) => view.pairing);
  const notifications = useMirroringView(owner, (view) => view.notifications);
  if (pairing.status !== 'paired' && notifications.records.length === 0)
    return null;
  return (
    <Row aria-labelledby="browser-pairing-heading">
      <RowHeading id="browser-pairing-heading">Browser pairing</RowHeading>
      {pairing.status !== 'paired' && pairing.error && (
        <Alert role="alert">{pairing.error}</Alert>
      )}
      {pairing.browser && (
        <Muted>
          This browser’s ID: <BrowserId>{pairing.browser.shortId}</BrowserId>
          {` · ${pairing.browser.name ?? browserDescription()}`}
        </Muted>
      )}
      <Actions>
        <Forget variant="secondary" onClick={() => void owner.forget()}>
          Forget this browser
        </Forget>
      </Actions>
    </Row>
  );
}

// A part of the panel under the status line, not a card of its own.
const PairingCard = styled.section({
  display: 'grid',
  gap: 14,
  padding: 18,
  borderTop: '1px solid var(--divider)',
  '& p': { margin: 0 },
});
const Heading = styled.h2({ margin: 0, fontSize: '0.875rem', fontWeight: 500 });
const Steps = styled.ol({
  display: 'grid',
  gridTemplateColumns: 'repeat(3, 1fr)',
  gap: 8,
  margin: 0,
  padding: 0,
  listStyle: 'none',
});
const Step = styled.li({
  display: 'grid',
  justifyItems: 'center',
  gap: 6,
  textAlign: 'center',
  color: 'var(--muted-foreground)',
  fontSize: '0.75rem',
});
const PairingQr = styled.img({
  display: 'block',
  width: 'min(100%, 240px)',
  borderRadius: 8,
  height: 'auto',
  margin: '0 auto',
  imageRendering: 'pixelated',
});
const Row = styled.section({
  display: 'grid',
  justifyItems: 'start',
  gap: 12,
  padding: '14px 18px 16px',
  borderBottom: '1px solid var(--divider)',
});
const RowHeading = styled.h2({ margin: 0, ...headingStyle });
/** Browser IDs stay monospace, to compare character by character. */
const BrowserId = styled.span({ fontFamily: 'var(--font-mono)' });
// Forgetting cannot be undone from this browser, so it reads as a warning.
const Forget = styled(Button)({
  color: 'var(--error)',
  '&:enabled:hover': { color: 'var(--error)' },
});
