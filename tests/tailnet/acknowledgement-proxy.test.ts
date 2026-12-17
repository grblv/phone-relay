import { afterEach, expect, test } from 'vitest';
import { createServer, request as httpRequest, type Server } from 'node:http';
import { once } from 'node:events';
import { createAcknowledgementProxy } from './acknowledgementProxy.js';

const servers: Server[] = [];
afterEach(async () => {
  for (const server of servers.splice(0).reverse()) {
    const closed = once(server, 'close');
    server.close();
    server.closeAllConnections();
    await closed;
  }
});

async function listen(server: Server) {
  servers.push(server);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const address = server.address();
  if (!address || typeof address === 'string') throw new Error('No port');
  return address.port;
}

// Native Node fetch normalizes Host; use real HTTP with the receiver's exact host.
function call(
  url: string,
  options: {
    headers?: Record<string, string>;
    method?: string;
    body?: string;
    signal?: AbortSignal;
  } = {},
) {
  return new Promise<Response>((resolve, reject) => {
    const request = httpRequest(url, options, (response) => {
      const chunks: Buffer[] = [];
      response.on('data', (chunk: Buffer) => chunks.push(chunk));
      response.on('error', reject);
      response.on('end', () => {
        const headers = new Headers();
        for (let index = 0; index < response.rawHeaders.length; index += 2)
          headers.append(
            response.rawHeaders[index]!,
            response.rawHeaders[index + 1]!,
          );
        resolve(
          new Response(Buffer.concat(chunks), {
            status: response.statusCode,
            headers,
          }),
        );
      });
    });
    request.on('error', reject);
    request.end(options.body);
  });
}

test('validation proxy preserves the receiver host and authentication and rejects other hosts', async () => {
  const received: { host?: string; authorization?: string; body: string }[] =
    [];
  const upstreamPort = await listen(
    createServer(async (request, response) => {
      const chunks = [];
      for await (const chunk of request) chunks.push(chunk);
      received.push({
        host: request.headers.host,
        authorization: request.headers.authorization,
        body: Buffer.concat(chunks).toString(),
      });
      response.setHeader('Cache-Control', 'no-store');
      response.end('receiver response');
    }),
  );
  const proxy = createAcknowledgementProxy({
    upstreamPort,
    host: 'receiver.example.ts.net',
  });
  const port = await listen(proxy.server);
  const response = await call(
    `http://127.0.0.1:${port}/api/mirroring/session`,
    {
      headers: {
        Host: 'receiver.example.ts.net',
        Authorization: 'Bearer synthetic-test-token',
      },
    },
  );
  expect(await response.text()).toBe('receiver response');
  expect(response.headers.get('Cache-Control')).toBe('no-store');
  expect(received).toEqual([
    {
      host: 'receiver.example.ts.net',
      authorization: 'Bearer synthetic-test-token',
      body: '',
    },
  ]);
  const denied = await call(`http://127.0.0.1:${port}/`);
  expect(denied.status).toBe(403);
  expect(received).toHaveLength(1);
});

test('validation proxy suppresses successful acknowledgements, gates retries, and verifies exact recovery without logging payloads', async () => {
  const events: unknown[] = [];
  let accepted = 0;
  const upstreamPort = await listen(
    createServer(async (request, response) => {
      for await (const chunk of request) void chunk;
      if (request.headers['x-test-reject']) {
        response.writeHead(409).end('rejected');
      } else {
        accepted++;
        response.end('synthetic private response');
      }
    }),
  );
  const proxy = createAcknowledgementProxy({
    upstreamPort,
    host: 'receiver.example.ts.net',
    event: (event) => events.push(event),
  });
  const port = await listen(proxy.server);
  const headers = {
    Host: 'receiver.example.ts.net',
    Authorization: 'Bearer synthetic-test-token',
    'Content-Type': 'application/json',
  };
  const body = '{"jws":"synthetic-private-command"}';
  const approval = `http://127.0.0.1:${port}/api/mirroring/approvals`;
  const rejected = await call(approval, {
    method: 'POST',
    headers: { ...headers, 'x-test-reject': 'true' },
    body,
  });
  expect(rejected.status).toBe(409);
  expect(await rejected.text()).toBe('rejected');
  await expect(
    call(approval, {
      method: 'POST',
      headers,
      body,
      signal: AbortSignal.timeout(150),
    }),
  ).rejects.toThrow();
  expect(accepted).toBe(1);
  const blocked = await call(approval, { method: 'POST', headers, body });
  expect(blocked.status).toBe(503);
  expect(accepted).toBe(1);
  proxy.release();
  const recovered = await call(approval, { method: 'POST', headers, body });
  expect(await recovered.text()).toBe('synthetic private response');
  expect(accepted).toBe(2);
  expect(events).toContainEqual({
    type: 'acknowledgement-suppressed',
    path: '/api/mirroring/approvals',
    status: 200,
  });
  expect(events).toContainEqual({
    type: 'retry-forwarded',
    path: '/api/mirroring/approvals',
    sameRequest: true,
  });
  expect(JSON.stringify(events)).not.toMatch(/synthetic|Bearer|jws/);
});

test('approval and confirmation response-loss gates operate independently and changed retries are reported without their contents', async () => {
  const events: unknown[] = [];
  const upstreamPort = await listen(
    createServer(async (request, response) => {
      for await (const chunk of request) void chunk;
      response.end('accepted');
    }),
  );
  const proxy = createAcknowledgementProxy({
    upstreamPort,
    host: 'receiver.example.ts.net',
    event: (event) => events.push(event),
  });
  const port = await listen(proxy.server);
  const headers = { Host: 'receiver.example.ts.net' };
  for (const route of ['approvals', 'confirmations']) {
    await expect(
      call(`http://127.0.0.1:${port}/api/mirroring/${route}`, {
        method: 'POST',
        headers,
        body: 'first synthetic command',
        signal: AbortSignal.timeout(150),
      }),
    ).rejects.toThrow();
    expect(events).toContainEqual({
      type: 'acknowledgement-suppressed',
      path: `/api/mirroring/${route}`,
      status: 200,
    });
  }
  const response = await call(
    `http://127.0.0.1:${port}/api/mirroring/approvals`,
    {
      method: 'POST',
      headers,
      body: 'changed synthetic command',
    },
  );
  expect(response.status).toBe(503);
  expect(events).toContainEqual({
    type: 'retry-blocked',
    path: '/api/mirroring/approvals',
    sameRequest: false,
  });
  expect(JSON.stringify(events)).not.toContain('synthetic');
});
