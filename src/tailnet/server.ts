import {
  createServer,
  type IncomingMessage,
  type ServerResponse,
} from 'node:http';
import { readdirSync, readFileSync } from 'node:fs';
import { readFile, realpath, stat } from 'node:fs/promises';
import { join, relative, resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createHash, randomBytes } from 'node:crypto';
import {
  notificationLimits,
  protocol,
  phoneWait,
  sessionWait,
  type PairingSession,
  type ReceiverBuild,
} from './contracts.js';
import { ownerAuthentication } from './auth.js';
import { PairingStore } from './pairingStore.js';
import { largeBodySlots } from './largeBodySlots.js';
import {
  validateEnrollment,
  validateApproval,
  validateNotification,
  validateRevocation,
  validateCollection,
  validateReset,
  validateDismissal,
  validateMute,
  validateText,
} from './phoneCommands.js';
import {
  identifier,
  object,
  PairingError,
  privateOrigin,
  publicKey,
  requireValue,
} from './validation.js';

export type ReceiverConfig = {
  origin: string;
  /** The owner ID bound into enrollment, pairing and phone commands. */
  ownerId: string;
  /** The owner's Tailscale login, as Serve attaches it. */
  ownerLogin: string;
  databaseFile: string;
  webDirectory?: string;
  port?: number;
};

async function body(request: IncomingMessage, limit = 32_768) {
  let size = 0;
  const chunks: Buffer[] = [];
  for await (const chunk of request) {
    size += chunk.length;
    requireValue(size <= limit, 413, 'Mirroring request too large');
    chunks.push(chunk);
  }
  try {
    return object(JSON.parse(Buffer.concat(chunks).toString('utf8')));
  } catch (error) {
    if (error instanceof PairingError) throw error;
    throw new PairingError(400, 'JSON object required');
  }
}

/** Names the dashboard by its files' paths and contents; undefined if they cannot be read. */
function dashboardVersion(directory: string) {
  const hash = createHash('sha256');
  try {
    const files = readdirSync(directory, {
      recursive: true,
      withFileTypes: true,
    })
      .filter((entry) => entry.isFile())
      .map((entry) => join(entry.parentPath, entry.name))
      .sort();
    for (const file of files) {
      const content = readFileSync(file);
      hash.update(
        JSON.stringify([relative(directory, file), content.byteLength]),
      );
      hash.update(content);
    }
    return hash.digest('base64url');
  } catch {
    return undefined;
  }
}

export function createPairingReceiver(
  config: ReceiverConfig,
  options: {
    now?: () => number;
    wait?: { holdMs?: number; heldLimit?: number };
    build?: ReceiverBuild;
  } = {},
) {
  const origin = privateOrigin(config.origin);
  const now = options.now ?? Date.now;
  const authenticate = ownerAuthentication(config.ownerLogin);
  const store = new PairingStore(
    config.databaseFile,
    origin,
    config.ownerId,
    now,
  );
  const commandContext = { origin, owner: config.ownerId };
  const dashboard =
    config.webDirectory && dashboardVersion(config.webDirectory);
  const holdMs = options.wait?.holdMs ?? sessionWait.holdMs;
  const heldLimit = options.wait?.heldLimit ?? sessionWait.heldLimit;
  // Each held session re-evaluates its own view when woken; unchanged views keep waiting.
  const heldSessions = new Set<() => void>();
  const heldListings = new Set<() => void>();
  const wake = () => {
    for (const check of [...heldSessions, ...heldListings]) check();
  };
  const hash = (view: unknown) =>
    createHash('sha256').update(JSON.stringify(view)).digest('base64url');
  /** Holds a long-poll until `version()` moves past `after`, the hold ends or the client leaves. */
  const hold = (
    response: ServerResponse,
    after: string | null,
    version: () => string,
    held = heldSessions,
    ms = holdMs,
  ) => {
    if (after === null || after !== version() || held.size >= heldLimit)
      return Promise.resolve();
    return new Promise<void>((settle) => {
      const finish = () => {
        clearTimeout(timer);
        held.delete(check);
        response.off('close', finish);
        settle();
      };
      const check = () => {
        try {
          if (version() !== after) finish();
        } catch {
          finish();
        }
      };
      const timer = setTimeout(finish, ms);
      held.add(check);
      response.once('close', finish);
    });
  };
  const waitVersion = (after: string | null) =>
    requireValue(
      after === null || /^[\w-]{1,100}$/.test(after),
      400,
      'Invalid session version',
    );
  /** The browser-scoped session; `version` hashes everything except server time. */
  const browserSession = (browserId: string | null): PairingSession => {
    const view = {
      protocol,
      origin,
      owner: config.ownerId,
      phone: store.phone(),
      ...store.browserView(browserId),
      snapshotRevision: store.snapshotRevision(),
      ...(dashboard ? { dashboard } : {}),
      ...(options.build ? { build: options.build } : {}),
    };
    return { ...view, version: hash(view) };
  };
  const acquireLargeBodySlot = largeBodySlots(8);
  // Node enforces request/header timeouts only on each connection check; the default
  // 30-second interval would let idle sockets outlive the timeouts by up to 30 seconds.
  const limits = {
    requestTimeout: 15_000,
    headersTimeout: 10_000,
    connectionsCheckingInterval: 1_000,
  };
  const server = createServer(limits, async (request, response) => {
    const styleNonce = randomBytes(24).toString('base64');
    response.setHeader('Cache-Control', 'no-store');
    response.setHeader('X-Content-Type-Options', 'nosniff');
    response.setHeader('Referrer-Policy', 'no-referrer');
    response.setHeader('Cross-Origin-Opener-Policy', 'same-origin');
    response.setHeader('Cross-Origin-Resource-Policy', 'same-origin');
    response.setHeader(
      'Content-Security-Policy',
      `default-src 'self'; script-src 'self'; style-src 'self' 'nonce-${styleNonce}'; connect-src 'self'; img-src 'self' data:; base-uri 'none'; frame-ancestors 'none'; form-action 'self'`,
    );
    const json = (value: unknown, status = 200) => {
      response.writeHead(status, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify(value));
    };
    let finishLargeBodyWork: (() => void) | undefined;
    try {
      requireValue(
        request.headers.host === new URL(origin).host &&
          (!request.headers.origin || request.headers.origin === origin),
        403,
        'Wrong host or origin',
      );
      const url = new URL(request.url!, origin);
      const path = url.pathname;
      if (path.startsWith('/api/mirroring/')) {
        const route = path.slice('/api/mirroring'.length);
        // Another site's plain GET names no origin, yet carries the owner's login. The phone sends no such header.
        const site = request.headers['sec-fetch-site'];
        requireValue(
          site === undefined || site === 'same-origin',
          403,
          'Wrong host or origin',
        );
        // This exact POST accepts only a pinned, installation-bound destruction
        // signature. All reads and every other operation still require owner JWT.
        const reset = request.method === 'POST' && route === '/reset';
        if (!reset) authenticate(request.headers['tailscale-user-login']);
        // The phone's held `GET /texts` must not occupy a slot while it waits.
        if (
          /^\/(records|snapshots)(\/|$)/.test(route) ||
          /^\/texts\/[\w-]+$/.test(route) ||
          (route === '/texts' && request.method === 'POST')
        ) {
          finishLargeBodyWork = await acquireLargeBodySlot(response);
          if (!finishLargeBodyWork || response.destroyed) return;
        }
        if (
          request.method === 'GET' &&
          route === '/session' &&
          url.searchParams.has('browserId')
        ) {
          const raw = url.searchParams.get('browserId')!;
          const browserId = raw === '' ? null : identifier(raw);
          const after = url.searchParams.get('after');
          waitVersion(after);
          if (browserId) store.seen(browserId);
          store.expireWaiting();
          await hold(response, after, () => browserSession(browserId).version);
          if (response.destroyed || response.writableEnded) return;
          return json({ ...browserSession(browserId), serverNow: now() });
        }
        if (request.method === 'GET' && route === '/session') {
          requireValue(
            !url.searchParams.has('after'),
            400,
            'Waiting requires a browser scope',
          );
          return json({
            protocol,
            origin,
            owner: config.ownerId,
            phone: store.phone(),
            recipients: store.recipients(),
            recipientTimes: store.recipientTimes(),
            notificationRevision: store.publicationRevision(),
            snapshotRevision: store.snapshotRevision(),
            serverNow: now(),
          });
        }
        if (request.method === 'GET' && route === '/texts') {
          const after = url.searchParams.get('after');
          waitVersion(after);
          store.expireWaiting();
          await hold(
            response,
            after,
            () => hash(store.waitingForPhone()),
            heldListings,
            phoneWait.holdMs,
          );
          if (response.destroyed || response.writableEnded) return;
          const waiting = store.waitingForPhone();
          return json({ ...waiting, version: hash(waiting) });
        }
        if (request.method === 'GET' && /^\/texts\/[\w-]{1,100}$/.test(route))
          return json(store.readText(route.split('/')[2]!));
        if (request.method === 'GET' && route === '/snapshots')
          return json(
            store.readSnapshot(identifier(url.searchParams.get('browserId'))),
          );
        if (request.method === 'GET' && /^\/records\/[\w-]{1,100}$/.test(route))
          return json(
            store.readRecord(
              identifier(url.searchParams.get('browserId')),
              route.split('/')[2]!,
            ),
          );
        if (
          request.method === 'GET' &&
          /^\/pairings\/[\w-]{1,100}$/.test(route)
        )
          return json(store.read(route.split('/')[2]!));
        requireValue(request.method === 'POST', 405, 'GET or POST required');
        requireValue(
          request.headers['content-type']?.split(';')[0] === 'application/json',
          415,
          'JSON required',
        );
        const data = await body(
          request,
          ['/records', '/snapshots', '/texts', '/texts/collected'].includes(
            route,
          )
            ? 524_288
            : 32_768,
        );
        if (reset)
          return json(store.reset(await validateReset(data, commandContext)));
        if (route === '/records' || route === '/snapshots') {
          const { command, jws } = await validateNotification(
            data,
            commandContext,
            store.phone(),
            route === '/records'
              ? 'notification-record'
              : 'notification-snapshot',
          );
          return json(
            command.type === 'notification-record'
              ? store.stageRecord(command, jws)
              : store.commitSnapshot(command, jws),
          );
        }
        if (route === '/texts')
          return json(store.leave('texts', validateText(data)));
        if (route === '/dismissals')
          return json(store.leave('dismissals', validateDismissal(data)));
        if (route === '/mutes')
          return json(store.leave('mutes', validateMute(data)));
        if (/^\/texts\/[\w-]{1,100}\/remove$/.test(route))
          return json(
            store.removeText(identifier(data.browserId), route.split('/')[2]!),
          );
        if (route === '/texts/collected')
          return json(
            store.collectTexts(
              await validateCollection(data, commandContext, store.phone()),
            ),
          );
        if (route === '/enroll') {
          const { command, token, jws } = await validateEnrollment(
            data,
            commandContext,
          );
          return json({
            phone: store.enroll(command, token, jws),
            serverNow: now(),
          });
        }
        if (route === '/pairings') {
          const browserId = identifier(data.browserId);
          const key = await publicKey(data.publicKey);
          requireValue(
            key.kid === browserId &&
              typeof data.commitment === 'string' &&
              /^[a-f0-9]{64}$/.test(data.commitment) &&
              typeof data.confirmationCommitment === 'string' &&
              /^[a-f0-9]{64}$/.test(data.confirmationCommitment),
            400,
            'Browser identity and binding commitments required',
          );
          return json(
            store.request(
              browserId,
              key,
              data.commitment,
              data.confirmationCommitment,
            ),
          );
        }
        if (route === '/confirmations') {
          const id = identifier(data.requestId);
          requireValue(
            typeof data.token === 'string' && /^[\w-]{43}$/.test(data.token),
            400,
            'Browser confirmation token required',
          );
          return json(store.confirm(id, data.token));
        }
        if (/^\/pairings\/[\w-]{1,100}\/cancel$/.test(route))
          return json(store.cancel(route.split('/')[2]!));
        if (route === '/revocations') {
          const { command, jws } = await validateRevocation(
            data,
            commandContext,
            store.phone(),
          );
          return json(store.revoke(command, jws));
        }
        if (route === '/approvals') {
          const { command, jws } = await validateApproval(
            data,
            commandContext,
            store.phone(),
          );
          return json(store.approve(command, jws));
        }
        throw new PairingError(404, 'Not found');
      }
      requireValue(
        request.method === 'GET' && config.webDirectory,
        404,
        'Not found',
      );
      const root = resolve(config.webDirectory);
      const file = resolve(root, path === '/' ? 'index.html' : `.${path}`);
      requireValue(file.startsWith(`${root}${sep}`), 404, 'Not found');
      const metadata = await stat(file).catch(() => null);
      requireValue(
        metadata?.isFile() && metadata.size <= 5_000_000,
        404,
        'Not found',
      );
      const type = file.endsWith('.js')
        ? 'text/javascript'
        : file.endsWith('.css')
          ? 'text/css'
          : file.endsWith('.svg')
            ? 'image/svg+xml'
            : file.endsWith('.html')
              ? 'text/html'
              : null;
      requireValue(type, 404, 'Not found');
      // Read before writing headers, so a failed read can still send its error status.
      const content = await readFile(file);
      response.writeHead(200, { 'Content-Type': type });
      response.end(
        type === 'text/html'
          ? content
              .toString('utf8')
              .replace(
                '</head>',
                `<meta name="style-nonce" content="${styleNonce}">${
                  dashboard
                    ? `<meta name="dashboard-version" content="${dashboard}">`
                    : ''
                }</head>`,
              )
          : content,
      );
    } catch (error) {
      // Unexpected, so the answer hides it. No query, headers or body: they may hold private data.
      // A client that hung up has no answer to wait for, and caused the error itself.
      if (!(error instanceof PairingError) && !response.destroyed)
        console.error(
          `${request.method} ${request.url!.split('?')[0]} failed: ${error instanceof Error ? error.message : error}`,
        );
      json(
        {
          error:
            error instanceof PairingError
              ? error.message
              : 'Mirroring operation failed',
          ...(error instanceof PairingError && error.code
            ? { code: error.code }
            : {}),
        },
        error instanceof PairingError ? error.status : 500,
      );
    } finally {
      finishLargeBodyWork?.();
      // Any POST may change what a browser sees, including rejected ones that expire
      // state. Wake after the handler, not on response finish: a client that
      // disconnects after its write committed never finishes its response.
      if (request.method === 'POST') wake();
    }
  });
  // Unauthenticated requests buffer at most the 32 KiB reset body; owner requests with large bodies or
  // responses are bounded by acquireLargeBodySlot, except the phone's listing. Idle sockets close on timeout.
  server.maxConnections = 128;
  // Startup catches missed maintenance after downtime; the timer runs without browser traffic.
  const maintain = () => {
    try {
      store.maintainNotifications();
      wake();
    } catch {
      // No payload/error details in diagnostics. The transaction rolls back for the next daily retry.
      console.error(
        'Notification maintenance failed; retrying on the next daily check.',
      );
    }
  };
  maintain();
  const maintenance = setInterval(
    maintain,
    notificationLimits.snapshotLifetimeMs,
  );
  maintenance.unref();
  server.on('close', () => {
    clearInterval(maintenance);
    store.close();
  });
  return { server, store };
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(await realpath(process.argv[1])).href
) {
  process.umask(0o077);
  requireValue(
    process.env.MIRROR_CONFIG,
    400,
    'MIRROR_CONFIG private JSON file required',
  );
  const config = JSON.parse(
    await readFile(process.env.MIRROR_CONFIG, 'utf8'),
  ) as ReceiverConfig;
  // The image sets both; a receiver run from source has neither.
  const { MIRROR_COMMIT: commit, MIRROR_BUILT_AT: builtAt } = process.env;
  const { server } = createPairingReceiver(
    config,
    commit && builtAt ? { build: { commit, builtAt } } : {},
  );
  // Loopback unless a container image sets its own bind host; empty means unset.
  server.listen(
    config.port ?? 3000,
    process.env.MIRROR_BIND_HOST || '127.0.0.1',
  );
  process.on('SIGTERM', () => {
    server.close();
    server.closeAllConnections();
  });
}
