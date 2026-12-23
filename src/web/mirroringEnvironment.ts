import { BrowserPairingVault } from './mirroringPairingVault.js';
import { BrowserSentTexts } from './sentTexts.js';

let vault: BrowserPairingVault | undefined;
export function pairingVault() {
  vault ??= new BrowserPairingVault();
  return vault;
}

export const sentTextStore = new BrowserSentTexts();

export function pairingOnPrivateOrigin() {
  return (
    (location.protocol === 'https:' && location.hostname.endsWith('.ts.net')) ||
    location.origin.startsWith('http://127.0.0.1:')
  );
}
