import { useCallback, useEffect, useState } from 'react';
import {
  MirroringAuthorizationError,
  mirroringRequest,
} from './mirroringRequest';

/** `user.uid` is the owner ID that keys this browser's pairing; `current` ends with the check. */
export type Authorization = {
  user: { uid: string } | null;
  current: () => boolean;
};
export type OwnerAccess = 'checking' | 'owner' | 'refused' | 'unavailable';

const none = (access: OwnerAccess) => ({
  access,
  authorization: { user: null, current: () => false } as Authorization,
});

/**
 * Tailscale Serve identifies the owner by login, so there is no sign-in: the
 * receiver's session answers with the owner ID, or refuses any other login.
 */
export function useOwnerSession(active: boolean) {
  const [state, setState] = useState(none('checking'));
  const [attempt, setAttempt] = useState(0);
  // biome-ignore lint/correctness/useExhaustiveDependencies: retry() bumps attempt to ask again.
  useEffect(() => {
    if (!active) return;
    let live = true;
    setState(none('checking'));
    mirroringRequest(() => live)<{ owner?: unknown }>('/session').then(
      ({ owner }) => {
        if (!live) return;
        if (typeof owner !== 'string' || !/^[\w-]{1,128}$/.test(owner))
          return setState(none('unavailable'));
        setState({
          access: 'owner',
          authorization: { user: { uid: owner }, current: () => live },
        });
      },
      (error: unknown) => {
        if (live)
          setState(
            none(
              error instanceof MirroringAuthorizationError
                ? 'refused'
                : 'unavailable',
            ),
          );
      },
    );
    return () => {
      live = false;
    };
  }, [active, attempt]);
  const retry = useCallback(() => setAttempt((count) => count + 1), []);
  return { ...state, retry };
}
