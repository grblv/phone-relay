import type { PairedBrowser } from './mirroringPairing.js';

/** A text the receiver accepted, sealed as it was sent. Only the phone's key, which is never stored, opens it. */
export type SentText = Readonly<{
  id: string;
  owner: string;
  installation: string;
  browserId: string;
  /** The receiver's time. */
  sentAt: number;
  jwe: string;
}>;

export type SentTextStore = {
  load(owner: string): Promise<SentText[]>;
  /** Saves nothing once `current` is false. */
  save(text: SentText, current: () => boolean): Promise<void>;
  remove(ids: readonly string[]): Promise<void>;
  clear(owner: string): Promise<void>;
};

/** Its own database, so the pairing's needs no upgrade, which a tab left open could block. */
export class BrowserSentTexts implements SentTextStore {
  private database?: Promise<IDBDatabase>;

  private open() {
    this.database ??= new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open('phone-relay-sent-texts', 1);
      request.onupgradeneeded = () =>
        request.result.createObjectStore('texts', { keyPath: 'id' });
      request.onsuccess = () => {
        const database = request.result;
        const reopen = () => {
          database.close();
          this.database = undefined;
        };
        database.onversionchange = reopen;
        database.onclose = reopen;
        resolve(database);
      };
      request.onerror = () => reject(request.error);
    }).catch((error: unknown) => {
      this.database = undefined;
      throw error;
    });
    return this.database;
  }
  private async run<T>(
    mode: IDBTransactionMode,
    act: (store: IDBObjectStore) => IDBRequest<T> | undefined,
  ) {
    const database = await this.open();
    return new Promise<T | undefined>((resolve, reject) => {
      const transaction = database.transaction('texts', mode);
      const request = act(transaction.objectStore('texts'));
      transaction.oncomplete = () => resolve(request?.result);
      transaction.onabort = () => reject(transaction.error);
    });
  }

  async load(owner: string) {
    const texts = await this.run<SentText[]>('readonly', (store) =>
      store.getAll(),
    );
    return (texts ?? []).filter((text) => text.owner === owner);
  }
  async save(text: SentText, current: () => boolean) {
    await this.run('readwrite', (store) =>
      current() ? store.put(text) : undefined,
    );
  }
  async remove(ids: readonly string[]) {
    await this.run('readwrite', (store) => {
      for (const id of ids) store.delete(id);
      return undefined;
    });
  }
  async clear(owner: string) {
    await this.remove((await this.load(owner)).map(({ id }) => id));
  }
}

/** The texts this browser sent, for one owner. What storage refuses is kept until the tab closes. */
export class SentTexts {
  private readonly unsaved = new Map<string, SentText>();
  private turn: Promise<unknown> = Promise.resolve();

  constructor(
    private readonly owner: string,
    private readonly store?: SentTextStore,
  ) {}

  /** Runs `act` after what already changes or lists these texts, so that a listing never undoes a change. */
  inTurn<T>(act: () => Promise<T>): Promise<T> {
    const result = this.turn.then(act);
    this.turn = result.catch(() => {});
    return result;
  }

  private async saved() {
    try {
      return (await this.store?.load(this.owner)) ?? [];
    } catch {
      // Unreadable storage lists nothing; pushing and withdrawing don't need it.
      return [];
    }
  }
  /** Every text the receiver has accepted so far. */
  async accepted(): Promise<ReadonlySet<string>> {
    const saved = await this.saved();
    return new Set([...saved.map(({ id }) => id), ...this.unsaved.keys()]);
  }
  /** This pairing's texts. Those of an earlier pairing are erased. */
  async list({ installation, browserId }: PairedBrowser) {
    const saved = await this.saved();
    const own = (text: SentText) =>
      text.installation === installation && text.browserId === browserId;
    const others = saved.filter((text) => !own(text));
    if (others.length > 0) await this.erase(others.map(({ id }) => id));
    return [...saved.filter(own), ...this.unsaved.values()];
  }
  async add(text: SentText, current: () => boolean) {
    try {
      if (!this.store) throw new Error('No storage for sent texts.');
      await this.store.save(text, current);
    } catch {
      if (current()) this.unsaved.set(text.id, text);
    }
  }
  /** Fails while a stored copy stays, as it would later read as delivered. */
  async remove(id: string) {
    if (!this.unsaved.delete(id)) await this.store?.remove([id]);
  }
  /** Deletes what is no longer to be listed. */
  async erase(ids: readonly string[]) {
    for (const id of ids) this.unsaved.delete(id);
    try {
      await this.store?.remove(ids);
    } catch {
      // The next listing leaves these out again and retries.
    }
  }
  clear() {
    return this.inTurn(async () => {
      this.unsaved.clear();
      try {
        await this.store?.clear(this.owner);
      } catch {
        // What stays is unreadable without the phone's key, and the next pairing erases it.
      }
    });
  }
}
