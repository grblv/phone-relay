import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import './style.css';
import createCache from '@emotion/cache';
import { CacheProvider } from '@emotion/react';
import { setNonce } from 'get-nonce';

// The private receiver authorizes generated styles without unsafe-inline.
// The Vite dev server has no style CSP and needs no nonce.
const nonce = document.querySelector<HTMLMetaElement>(
  'meta[name="style-nonce"]',
)?.content;
// Radix's scroll-lock dependency injects its own stylesheet via get-nonce.
if (nonce) setNonce(nonce);
const cache = createCache({ key: 'phone-relay', nonce });

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <CacheProvider value={cache}>
      <App />
    </CacheProvider>
  </StrictMode>,
);
