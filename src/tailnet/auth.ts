import { loginRefusedCode } from './contracts.js';
import { PairingError, requireValue } from './validation.js';

/**
 * The owner is the Tailscale login that Serve attaches as `Tailscale-User-Login`.
 * Serve replaces any client-sent copy and sends none for tagged devices. Trusting it
 * relies on the receiver being reachable only through Serve on its host's loopback.
 */
export function ownerAuthentication(login: string) {
  requireValue(
    typeof login === 'string' && login.length > 0 && login.length <= 256,
    400,
    'Owner Tailscale login required',
  );
  return (header: string | string[] | undefined) => {
    if (typeof header !== 'string' || header.length === 0)
      throw new PairingError(401, 'Tailscale login required', loginRefusedCode);
    if (header !== login)
      throw new PairingError(403, 'Not your Tailscale login', loginRefusedCode);
  };
}
