import { useEffect, useState, useSyncExternalStore } from 'react';
import type { Authorization } from './useOwnerSession.js';
import { MirroringLifetime, type MirroringView } from './mirroringLifetime.js';
import {
  pairingOnPrivateOrigin,
  pairingVault,
  sentTextStore,
} from './mirroringEnvironment.js';
import { mirroringRequest } from './mirroringRequest.js';

/** Dashboard composition owns this independently of either rendering subtree or feature flag. */
export function useMirroringLifetime(
  authorization: Authorization,
  enabled: boolean,
  dormant: boolean,
) {
  const [holder, setHolder] = useState<{
    authorization: Authorization;
    owner: MirroringLifetime;
  } | null>(null);
  useEffect(() => {
    const user = authorization.user;
    if (!user || !pairingOnPrivateOrigin()) return;
    const owner = new MirroringLifetime(
      user.uid,
      location.origin,
      pairingVault,
      mirroringRequest(authorization.current),
      authorization.current,
      new URLSearchParams(location.search).get('debugConnection') === '1',
      sentTextStore,
    );
    setHolder({ authorization, owner });
    return () => owner.close();
  }, [authorization]);
  const owner =
    holder?.authorization === authorization && authorization.current()
      ? holder.owner
      : null;
  // Before the schedule starts, so a dormant tab never asks the receiver.
  useEffect(() => {
    owner?.setDormant(dormant);
  }, [owner, dormant]);
  useEffect(() => {
    owner?.setActive(enabled);
  }, [owner, enabled]);
  return owner;
}

/**
 * Subscribes to one slice of the view. Unchanged slices keep their identity, so a
 * component re-renders only when its own slice changes, not on every debug event.
 */
export function useMirroringView<T>(
  owner: MirroringLifetime,
  select: (view: MirroringView) => T,
) {
  return useSyncExternalStore(owner.subscribe, () =>
    select(owner.getSnapshot()),
  );
}
