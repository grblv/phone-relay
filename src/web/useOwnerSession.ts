import { useCallback, useEffect, useState } from 'react';
import {
  MirroringAuthorizationError,
  mirroringRequest,
  ReceiverError,
} from './mirroringRequest.js';

/** `user.uid` is the owner ID that keys this browser's pairing; `current` ends with the check. */
export type Authorization = {
  user: { uid: string } | null;
  current: () => boolean;
};
export type OwnerAccess = 'checking' | 'owner' | 'refused' | 'unavailable';

/** `problem` is why the receiver's answer was no use, when it gave one. */
const none = (access: OwnerAccess, problem?: string) => ({
  access,
  problem,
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
          return setState(none('unavailable', 'It names no valid owner.'));
        setState({
          access: 'owner',
          problem: undefined,
          authorization: { user: { uid: owner }, current: () => live },
        });
      },
      (error: unknown) => {
        if (!live) return;
        if (error instanceof MirroringAuthorizationError)
          return setState(none('refused'));
        const reached = !(error instanceof ReceiverError) || error.reached;
        setState(
          none(
            'unavailable',
            reached && error instanceof Error ? error.message : undefined,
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
