import {
  bindingCommitment,
  newBrowserIdentity,
  type PairedBrowser,
} from '../../src/web/mirroringPairing';
import { protocol, type SnapshotResponse } from '../../src/tailnet/contracts';
import { softwarePhone } from '../tailnet/softwarePhone';

export const day = 86_400_000;

/**
 * A paired browser and a receiver holding one signed phone snapshot, accepted at
 * `acceptedAt` and answered `age` ms later. `answer` serves `/snapshots` and
 * `/records/…` like the receiver.
 */
export async function snapshotReceiver(
  age = day - 1000,
  state = 'synced',
  empty = false,
) {
  const identity = await newBrowserIdentity(
    'owner',
    'https://receiver.example.ts.net',
  );
  const phone = await softwarePhone(identity);
  /** The browser's stored profile; saving a replay record replaces it. */
  const browser: { profile: PairedBrowser } = {
    profile: {
      ...identity,
      installation: phone.installation,
      phoneKey: phone.key,
    },
  };
  const context = {
    protocol,
    owner: identity.owner,
    origin: identity.origin,
    installation: phone.installation,
    epoch: 1,
    revision: 1,
  };
  async function encryptedRecord(revision: number) {
    const { records } = await phone.publish(
      [
        {
          id: 'record',
          appName: 'Synthetic',
          title: 'Private sample',
          body: 'Release this content',
          notificationTime: 1,
          truncated: false,
        },
      ],
      [browser.profile],
      { epoch: context.epoch, revision },
    );
    return records[0]!.jws;
  }
  let record = await encryptedRecord(1);
  const references =
    empty || state !== 'synced'
      ? []
      : [{ id: 'record', hash: await bindingCommitment(record) }];
  const manifest = async (fields: Record<string, unknown>) =>
    (
      await phone.publish(
        [],
        [browser.profile],
        { ...context, ...fields },
        // Only a synchronizing phone names the key for text to it.
        state === 'synced'
          ? {
              [browser.profile.browserId]: Buffer.alloc(32, 7).toString(
                'base64url',
              ),
            }
          : undefined,
      )
    ).snapshot.jws;
  const snapshot = await manifest({ state, records: references });
  const acceptedAt = 1_000_000;
  let response: SnapshotResponse = {
    snapshot: { jws: snapshot, acceptedAt },
    revision: 1,
    serverNow: acceptedAt + age,
  };
  /** While set, snapshot reads wait for it and then answer with what was current when asked. */
  let snapshotHold: Promise<void> | undefined;
  const reads = { snapshots: 0, records: 0 };
  return {
    browser,
    phone,
    context,
    acceptedAt,
    snapshot,
    /** Receiver reads so far. */
    reads,
    response: () => response,
    setResponse: (value: SnapshotResponse) => {
      response = value;
    },
    answer: async <T>(path: string): Promise<T> => {
      if (path.startsWith('/snapshots')) {
        reads.snapshots++;
        const answer = response;
        if (snapshotHold) await snapshotHold;
        return answer as T;
      }
      reads.records++;
      return { jws: record } as T;
    },
    holdSnapshots: () => {
      let release!: () => void;
      snapshotHold = new Promise<void>((resolve) => {
        release = resolve;
      });
      return () => {
        snapshotHold = undefined;
        release();
      };
    },
    /** The phone commits revision 2 with changed record content. */
    changeRecord: async () => {
      record = await encryptedRecord(2);
      response = {
        revision: 2,
        serverNow: acceptedAt + age,
        snapshot: {
          acceptedAt,
          jws: await manifest({
            revision: 2,
            records: [{ id: 'record', hash: await bindingCommitment(record) }],
          }),
        },
      };
    },
    /** A newer signed empty snapshot, accepted at `time` (default: one second later). */
    renewEmpty: async (time?: number) => {
      const jws = await manifest({ revision: 2 });
      const nextSync = time ?? response.serverNow + 1000;
      response = {
        snapshot: { jws, acceptedAt: nextSync },
        revision: 2,
        serverNow: nextSync,
      };
      return nextSync;
    },
  };
}
