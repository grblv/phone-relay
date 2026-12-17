// Validation-only loopback proxy. Never bundle with or expose as a receiver API.
// Bodies, authorization and response contents are forwarded, never logged/stored.
import {
  createServer,
  request as forward,
  type ServerResponse,
} from 'node:http';
import { createHash } from 'node:crypto';
import { pathToFileURL } from 'node:url';

type Event = {
  type: string;
  path?: string;
  status?: number;
  sameRequest?: boolean;
};
type Gate = { held: boolean; released: boolean; digest?: string };

export function createAcknowledgementProxy(options: {
  upstreamPort: number;
  host: string;
  event?: (event: Event) => void;
}) {
  if (
    !Number.isInteger(options.upstreamPort) ||
    options.upstreamPort < 1 ||
    options.upstreamPort > 65535 ||
    !/^[\w.-]+$/.test(options.host)
  )
    throw new Error('Loopback port and exact receiver host required');
  const event = options.event ?? (() => {});
  const gates = new Map<string, Gate>([
    ['/api/mirroring/approvals', { held: false, released: false }],
    ['/api/mirroring/confirmations', { held: false, released: false }],
  ]);
  const heldResponses = new Set<ServerResponse>();
  const server = createServer((incoming, outgoing) => {
    if (incoming.headers.host !== options.host) {
      outgoing.writeHead(403).end();
      incoming.resume();
      return;
    }
    const path = new URL(incoming.url!, `https://${options.host}`).pathname;
    const gate = incoming.method === 'POST' ? gates.get(path) : undefined;
    const hash = createHash('sha256');
    let digest: string | undefined;
    incoming.on('data', (chunk: Buffer) => hash.update(chunk));
    incoming.on('end', () => {
      digest = hash.digest('hex');
    });
    if (gate?.held && !gate.released) {
      incoming.on('end', () => {
        event({
          type: 'retry-blocked',
          path,
          sameRequest: digest === gate.digest,
        });
        outgoing.writeHead(503, { 'Cache-Control': 'no-store' }).end();
      });
      incoming.resume();
      return;
    }
    const upstream = forward(
      {
        hostname: '127.0.0.1',
        port: options.upstreamPort,
        path: incoming.url,
        method: incoming.method,
        headers: incoming.headers,
        timeout: 20_000,
      },
      (response) => {
        if (
          gate &&
          !gate.held &&
          !gate.released &&
          response.statusCode === 200
        ) {
          gate.held = true;
          gate.digest = digest;
          heldResponses.add(outgoing);
          outgoing.on('close', () => heldResponses.delete(outgoing));
          response.on('end', () => {
            event({ type: 'acknowledgement-suppressed', path, status: 200 });
          });
          response.resume();
          // Exceed both clients' 15-second read timeout. An immediate socket
          // close can cause invisible automatic HTTP retries on Android.
          outgoing.setTimeout(30_000, () => outgoing.destroy());
        } else {
          if (gate?.digest)
            event({
              type: 'retry-forwarded',
              path,
              sameRequest: digest === gate.digest,
            });
          outgoing.writeHead(response.statusCode ?? 502, response.headers);
          response.pipe(outgoing);
        }
        response.on('error', () => outgoing.destroy());
      },
    );
    upstream.on('timeout', () => upstream.destroy());
    upstream.on('error', () => {
      if (!outgoing.headersSent) outgoing.writeHead(502).end();
      else outgoing.destroy();
    });
    incoming.on('error', () => upstream.destroy());
    outgoing.on('close', () => {
      if (!heldResponses.has(outgoing)) upstream.destroy();
    });
    incoming.pipe(upstream);
  });
  return {
    server,
    release() {
      for (const gate of gates.values()) gate.released = true;
      for (const response of heldResponses) response.destroy();
      heldResponses.clear();
      event({ type: 'gates-released' });
    },
  };
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  process.umask(0o077);
  const proxy = createAcknowledgementProxy({
    upstreamPort: 3000,
    host: process.argv[2] ?? '',
    event: (event) => console.log(JSON.stringify(event)),
  });
  proxy.server.listen(3001, '127.0.0.1', () =>
    console.log(JSON.stringify({ type: 'listening', port: 3001 })),
  );
  process.on('SIGUSR1', () => proxy.release());
  process.on('SIGTERM', () => {
    proxy.server.close();
    proxy.server.closeAllConnections();
  });
}
