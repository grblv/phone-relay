import { createElement, Fragment } from 'react';
import { createRoot } from 'react-dom/client';
import { compactDecrypt } from 'jose';
import {
  acceptPhoneApproval,
  bindingCommitment,
  type PendingPairing,
} from '../../src/web/mirroringPairing.js';
import { BrowserPairingVault } from '../../src/web/mirroringPairingVault.js';
import {
  MirroringLifetime,
  type NotificationView,
} from '../../src/web/mirroringLifetime.js';
import { mirroringRequest } from '../../src/web/mirroringRequest.js';
import { notificationStatus } from '../../src/web/dashboardStatus.js';
import { StatusLine } from '../../src/web/StatusLine.js';
import { NotificationSnapshot } from '../../src/web/NotificationSnapshot.js';
import type { PairingResult } from '../../src/tailnet/contracts.js';
import '../../src/web/theme.css';
import '../../src/web/style.css';

export async function open(input: {
  profile: Omit<PendingPairing, 'privateKey'>;
  key: JsonWebKey;
  approved: PairingResult;
}) {
  const privateKey = await crypto.subtle.importKey(
    'jwk',
    input.key,
    { name: 'ECDH', namedCurve: 'P-256' },
    false,
    ['deriveBits'],
  );
  const paired = await acceptPhoneApproval(
    { ...input.profile, privateKey },
    input.approved,
  );
  const request = mirroringRequest(() => true);
  await request('/confirmations', {
    requestId: input.profile.request.requestId,
    token: input.profile.confirmationToken,
  });
  const vault = new BrowserPairingVault();
  await vault.save(paired.owner, 0, paired);
  await vault.close();
  return resume();
}

export async function resume() {
  const vault = new BrowserPairingVault();
  const stored = await vault.load('configured-owner');
  if (!stored.profile || !('phoneKey' in stored.profile))
    throw new Error('Paired fixture required');
  const paired = stored.profile;
  const request = mirroringRequest(() => true);
  const state = { view: null as NotificationView | null };
  const root = createRoot(document.getElementById('root')!);
  const client = new MirroringLifetime(
    paired.owner,
    paired.origin,
    () => vault,
    request,
    () => true,
  );
  client.subscribe(() => {
    const view = client.getSnapshot().notifications;
    state.view = view;
    root.render(
      createElement(
        Fragment,
        null,
        createElement(StatusLine, {
          status: notificationStatus(view, client.getSnapshot().pairing),
        }),
        createElement(NotificationSnapshot, { view }),
      ),
    );
  });
  return {
    client,
    async cannotDecrypt(jwe: string) {
      try {
        await compactDecrypt(jwe, paired.privateKey);
        return false;
      } catch {
        return true;
      }
    },
    async verify(phase: number) {
      const view = state.view;
      if (
        view?.status !== 'synced' ||
        view.records.length !== 200 ||
        view.omitted !== 1
      )
        return false;
      const records = new Map(
        view.records.map((record) => [record.id, record]),
      );
      for (let index = 0; index < 200; index++) {
        const source = 199 - index;
        const record = records.get(
          await bindingCommitment(`synthetic-${source}`),
        );
        if (
          record?.appName !== '🛰' ||
          record.title !== '📬' ||
          record.body !==
            (phase >= 3 && source === 199
              ? '🚀' + '😀'.repeat(15_997)
              : '😀'.repeat(15_998)) ||
          record.notificationTime !== 1000 + source ||
          record.truncated !== false ||
          record.expandedText !== '' ||
          record.sender !== '' ||
          record.conversation !== '' ||
          record.lines?.length !== 0 ||
          record.epoch !== (phase === 4 ? 3 : 2) ||
          record.revision !==
            (phase === 4 ? 4 : phase === 3 && source === 199 ? 3 : 1)
        )
          return false;
      }
      return true;
    },
    async close() {
      client.close();
      root.unmount();
      await vault.close();
    },
  };
}
