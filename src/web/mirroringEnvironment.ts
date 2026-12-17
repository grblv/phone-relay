import { BrowserPairingVault } from './mirroringPairingVault';

let vault: BrowserPairingVault | undefined;
export function pairingVault() {
  vault ??= new BrowserPairingVault();
  return vault;
}

export function pairingOnPrivateOrigin() {
  return (
    (location.protocol === 'https:' && location.hostname.endsWith('.ts.net')) ||
    location.origin.startsWith('http://127.0.0.1:')
  );
}
