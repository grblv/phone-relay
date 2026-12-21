import type { MirroringLifetime } from './mirroringLifetime';
import { useMirroringView } from './useMirroringLifetime';
import { NotificationSnapshot } from './NotificationSnapshot';
import { MirroringPairing } from './MirroringPairing';
import { notificationStatus, pairingCardShown } from './dashboardStatus';
import { StatusLine } from './StatusLine';
import { TextsToPhone } from './TextsToPhone';

function useNotificationView(owner: MirroringLifetime) {
  const view = useMirroringView(owner, (view) => view.notifications);
  // Primitives only: a re-shown pairing slice with equal content must not re-render the list.
  const status = useMirroringView(owner, (view) => view.pairing.status);
  const phoneEnrolled = useMirroringView(
    owner,
    (view) => view.pairing.phoneEnrolled,
  );
  return { view, pairing: { status, phoneEnrolled } };
}

/** The status, for the panel's header. */
export function MirroringStatus({ owner }: { owner: MirroringLifetime }) {
  const { view, pairing } = useNotificationView(owner);
  return <StatusLine status={notificationStatus(view, pairing)} />;
}

/** The notifications, or the pairing step while this browser is not paired. */
export function NotificationMirroring({
  owner,
  dormant = false,
}: {
  owner: MirroringLifetime;
  dormant?: boolean;
}) {
  const { view, pairing } = useNotificationView(owner);
  const dismissals = useMirroringView(owner, (view) => view.dismissals);
  const card = useMirroringView(owner, (view) =>
    pairingCardShown(view.pairing, view.notifications),
  );
  return (
    <>
      <TextsToPhone owner={owner} />
      <NotificationSnapshot
        view={view}
        pairing={pairing}
        dormant={dormant}
        dismissals={dismissals}
        onDismiss={owner.dismiss}
      />
      {card && <MirroringPairing owner={owner} />}
    </>
  );
}
