import type { WaitingDismissal } from '../../src/tailnet/contracts';
import { Dashboard } from '../../src/web/Dashboard';
import type {
  MirroringLifetime,
  MirroringView,
} from '../../src/web/mirroringLifetime';
import type {
  NotificationView,
  PairingView,
} from '../../src/web/mirroringViews';
import type { TextsView } from '../../src/web/textToPhone';

const paired: PairingView = { status: 'paired', phoneEnrolled: true };
const noTexts: TextsView = { canPush: false, items: [] };
const noDismissals: readonly WaitingDismissal[] = [];

/** The dashboard as it shows one view, without a receiver. */
export function Shown({
  view,
  pairing = paired,
  texts = noTexts,
  dismissals = noDismissals,
  onDismiss = async () => {},
  pushText = async () => {},
  removeText = async () => {},
  onUnsent,
}: {
  view: NotificationView;
  pairing?: PairingView;
  texts?: TextsView;
  dismissals?: readonly WaitingDismissal[];
  onDismiss?: MirroringLifetime['dismiss'];
  pushText?: MirroringLifetime['pushText'];
  removeText?: MirroringLifetime['removeText'];
  onUnsent?: (unsent: boolean) => void;
}) {
  const shown: MirroringView = {
    pairing,
    notifications: view,
    texts,
    dismissals,
  };
  const owner = {
    subscribe: () => () => {},
    getSnapshot: () => shown,
    dismiss: onDismiss,
    pushText,
    removeText,
  } as unknown as MirroringLifetime;
  return <Dashboard owner={owner} onUnsent={onUnsent} />;
}
