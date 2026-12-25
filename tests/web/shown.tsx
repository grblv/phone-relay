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
const noMutes: readonly string[] = [];

/** The dashboard as it shows one view, without a receiver. */
export function Shown({
  view,
  pairing = paired,
  texts = noTexts,
  dismissals = noDismissals,
  mutes = noMutes,
  onDismiss = async () => {},
  onMute = async () => {},
  pushText = async () => {},
  removeText = async () => {},
  onUnsent,
  dormant,
}: {
  view: NotificationView;
  pairing?: PairingView;
  texts?: TextsView;
  dismissals?: readonly WaitingDismissal[];
  mutes?: readonly string[];
  onDismiss?: MirroringLifetime['dismiss'];
  onMute?: MirroringLifetime['mute'];
  pushText?: MirroringLifetime['pushText'];
  removeText?: MirroringLifetime['removeText'];
  onUnsent?: (unsent: boolean) => void;
  dormant?: boolean;
}) {
  const shown: MirroringView = {
    pairing,
    notifications: view,
    texts,
    dismissals,
    mutes,
  };
  const owner = {
    subscribe: () => () => {},
    getSnapshot: () => shown,
    dismiss: onDismiss,
    mute: onMute,
    pushText,
    removeText,
  } as unknown as MirroringLifetime;
  return <Dashboard owner={owner} dormant={dormant} onUnsent={onUnsent} />;
}
