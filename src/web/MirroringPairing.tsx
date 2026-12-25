import { useEffect, useState } from 'react';
import QRCode from 'qrcode';
import * as Collapsible from '@radix-ui/react-collapsible';
import type { MirroringLifetime } from './mirroringLifetime.js';
import { browserDescription } from './mirroringPairing.js';
import { useMirroringView } from './useMirroringLifetime.js';
import {
  notificationStatus,
  pairingSteps,
  type StepState,
} from './dashboardStatus.js';
import { CardTitle, CentredCard } from './StateCard.js';
import { ToneIcon, VisuallyHidden, type Tone } from './StatusLine.js';
import styled from '@emotion/styled';
import { Actions, Alert, Button, Card, headingStyle, Muted } from './ui.js';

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
  const [asking, setAsking] = useState(false);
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

  const forget = (
    <Button variant="secondary" onClick={() => void owner.forget()}>
      Forget this browser
    </Button>
  );
  if (view.phoneEnrolled === false && view.status === 'unpaired') {
    const { headline, tone, details } = notificationStatus(
      { status: 'unpaired', records: [] },
      view,
    );
    return (
      <CentredCard
        title={headline}
        tone={tone}
        action={view.mustForget && forget}
      >
        {details.reason}
      </CentredCard>
    );
  }
  const pair = () => {
    setAsking(true);
    void owner.check(true).finally(() => setAsking(false));
  };
  const drawn = qr?.code === code ? qr : null;
  const steps = pairingSteps(view);
  return (
    <PairingCard aria-labelledby="pairing-heading">
      {drawn ? (
        <PairingQr
          src={drawn.url}
          alt="Pairing QR code. Scan it with Phone Relay on your unlocked phone."
        />
      ) : (
        (asking || (code && !qrError)) && (
          <QrPlace>
            <ToneIcon tone="waiting" size={48} loading />
          </QrPlace>
        )
      )}
      <Side>
        <CardTitle id="pairing-heading">Pair this browser</CardTitle>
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
        {view.code && (
          <Muted>
            Valid for up to five minutes. Keep it private. Browser:{' '}
            <BrowserId>{view.code.browserId}</BrowserId>
          </Muted>
        )}
        {view.error && <Alert role="alert">{view.error}</Alert>}
        {qrError && <Alert role="alert">{qrError}</Alert>}
        <Actions>
          {view.status === 'unpaired' &&
            view.phoneEnrolled &&
            !view.mustForget && (
              <Button disabled={asking} onClick={pair}>
                Pair this browser
              </Button>
            )}
          {forget}
        </Actions>
        <AboutPairing />
      </Side>
    </PairingCard>
  );
}

function AboutPairing() {
  return (
    <Collapsible.Root>
      <Collapsible.Trigger asChild>
        <About variant="ghost">About pairing</About>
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
  // Without a pairing, its own card has all of this.
  if (
    notifications.status === 'unpaired' ||
    notifications.status === 'authorization-required'
  )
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
        <Button variant="danger" onClick={() => void owner.forget()}>
          Forget this browser
        </Button>
      </Actions>
    </Row>
  );
}

const PairingCard = styled(Card)({
  display: 'flex',
  alignItems: 'center',
  gap: 44,
  maxWidth: '100%',
  padding: '40px 48px',
  borderRadius: 28,
});
const Side = styled.div({
  display: 'grid',
  justifyItems: 'start',
  gap: 16,
  maxWidth: 360,
});
// Its words, not its unseen edge, line up with the text above.
const About = styled(Button)({ marginLeft: -19 });
const Steps = styled.ol({
  display: 'grid',
  gap: 10,
  margin: 0,
  padding: 0,
  listStyle: 'none',
});
const Step = styled.li({
  display: 'flex',
  alignItems: 'center',
  gap: 10,
  color: 'var(--muted-foreground)',
  fontSize: 16,
  '&[data-state="current"]': { color: 'var(--foreground)', fontWeight: 600 },
});
const PairingQr = styled.img({
  flex: 'none',
  display: 'block',
  width: 260,
  height: 260,
  borderRadius: 20,
  imageRendering: 'pixelated',
});
const QrPlace = styled.div({
  flex: 'none',
  display: 'grid',
  placeItems: 'center',
  width: 260,
  height: 260,
  borderRadius: 20,
  background: 'var(--well)',
  color: 'var(--muted-foreground)',
});
const Row = styled.section({
  display: 'grid',
  justifyItems: 'start',
  gap: 12,
  padding: '14px 18px 16px',
  borderBottom: '1px solid var(--divider)',
});
const RowHeading = styled.h3({ margin: 0, ...headingStyle });
/** Browser IDs stay monospace, to compare character by character. */
const BrowserId = styled.span({ fontFamily: 'var(--font-mono)' });
