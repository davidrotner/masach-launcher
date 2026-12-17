// Test-only JSON-lines driver executing the actual unmodified Safari sender JS
// API (scripts/mirroring-trial/safari/sender-api.mjs) and sender-core
// validators against the isolated tailnet trial server.
//
// The only adaptation is a test-only transport mapping supplied at init:
// requests for the synthetic https://<nuc>.<tailnet>.ts.net:8454 origin are
// connected over loopback to the ephemeral test port with a fixed loopback
// source address, while preserving the exact original URL host, Host header,
// Origin header, TLS SNI and synthetic-certificate hostname verification.
// No network DNS, Tailscale, or external networking is used.

import fs from 'node:fs';
import https from 'node:https';
import readline from 'node:readline';
import { checkServerIdentity as tlsCheckServerIdentity } from 'node:tls';

import { createSenderApi, SenderApiError } from '../../scripts/mirroring-trial/safari/sender-api.mjs';
import {
  SenderAuthorizationGuard,
  buildProbeFrame,
  extractOwnerRooms,
  validateLocalCandidate,
  validateLocalSdp,
  validateSessionPayload,
  validateSignalingSnapshot,
} from '../../scripts/mirroring-trial/safari/sender-core.mjs';

let base = null;
let baseUrl = null;
let cookie = null;
let connectHost = null;
let connectPort = null;
let connectFamily = 4;
let localAddress = null;
let caPem = null;
let api = null;

function httpsRequest(method, path, headers, body) {
  return new Promise((resolve, reject) => {
    const req = https.request(
      {
        hostname: connectHost,
        family: connectFamily,
        port: connectPort,
        path,
        method,
        headers,
        localAddress,
        ca: caPem,
        rejectUnauthorized: true,
        servername: baseUrl.hostname,
        checkServerIdentity: (_host, cert) =>
          tlsCheckServerIdentity(baseUrl.hostname, cert),
      },
      (res) => {
        const chunks = [];
        res.on('data', (chunk) => chunks.push(chunk));
        res.on('end', () => {
          resolve({
            status: res.statusCode || 0,
            headers: res.headers,
            body: Buffer.concat(chunks),
          });
        });
        res.on('error', reject);
      },
    );
    req.on('error', reject);
    req.setTimeout(10000, () => {
      req.destroy(new Error('loopback_request_timeout'));
    });
    if (body !== null) {
      req.write(body);
    }
    req.end();
  });
}

function makeFetch() {
  return async (path, init = {}) => {
    if (!api || !baseUrl || typeof cookie !== 'string') {
      throw new Error('driver_not_initialized');
    }
    const url = new URL(path, base);
    if (url.origin !== baseUrl.origin) {
      throw new Error('cross_origin_blocked');
    }
    const headers = {};
    for (const [key, value] of Object.entries(init.headers || {})) {
      headers[key] = value;
    }
    headers.Cookie = `__Host-masach_session=${cookie}`;
    headers.Host = baseUrl.host;
    const method = String(init.method || 'GET').toUpperCase();
    if (method !== 'GET' && method !== 'HEAD') {
      headers.Origin = baseUrl.origin;
    }
    let body = null;
    if (init.body !== undefined) {
      body = Buffer.from(String(init.body), 'utf8');
      headers['Content-Length'] = String(body.length);
    }
    const res = await httpsRequest(method, url.pathname + url.search, headers, body);
    return {
      ok: res.status >= 200 && res.status < 300,
      status: res.status,
      headers: res.headers,
      async text() {
        return res.body.toString('utf8');
      },
    };
  };
}

function requireChecked(checked, fallbackCode) {
  if (!checked || !checked.ok) {
    throw new Error(checked && checked.reason ? checked.reason : fallbackCode);
  }
  return checked.value;
}

const handlers = {
  init(msg) {
    if (
      typeof msg.base !== 'string'
      || typeof msg.cookie !== 'string'
      || typeof msg.connectHost !== 'string'
      || !Number.isInteger(msg.connectPort)
      || typeof msg.localAddress !== 'string'
      || typeof msg.caCertPath !== 'string'
    ) {
      throw new Error('invalid_init');
    }
    base = msg.base;
    baseUrl = new URL(base);
    if (baseUrl.protocol !== 'https:') {
      throw new Error('https_required');
    }
    cookie = msg.cookie;
    connectHost = msg.connectHost;
    connectPort = msg.connectPort;
    connectFamily = msg.connectFamily === 6 ? 6 : 4;
    localAddress = msg.localAddress;
    caPem = fs.readFileSync(msg.caCertPath, 'utf8');
    api = createSenderApi({ fetchImpl: makeFetch() });
    return { ready: true };
  },
  async auth() {
    const session = await api.getSession();
    return { session, rooms: extractOwnerRooms(session) };
  },
  create(msg) {
    return api.createSession(msg.deviceId);
  },
  status(msg) {
    return api.getStatus(msg.deviceId, msg.sessionId);
  },
  consent(msg) {
    return api.consent(msg.deviceId, msg.sessionId);
  },
  start(msg) {
    return api.start(msg.deviceId, msg.sessionId);
  },
  stop(msg) {
    return api.stop(msg.deviceId, msg.sessionId);
  },
  disconnect(msg) {
    return api.disconnect(msg.deviceId, msg.sessionId);
  },
  mediaDisconnect(msg) {
    return api.mediaDisconnect(msg.deviceId, msg.sessionId);
  },
  permissionRevoked(msg) {
    return api.permissionRevoked(msg.deviceId, msg.sessionId);
  },
  signaling(msg) {
    return api.getSignaling(msg.deviceId, msg.sessionId);
  },
  offer(msg) {
    const sdp = requireChecked(validateLocalSdp(msg.sdp, 'offer'), 'invalid_offer');
    return api.postOffer(msg.deviceId, msg.sessionId, sdp);
  },
  candidate(msg) {
    const candidate = requireChecked(
      validateLocalCandidate(msg.candidate),
      'invalid_candidate',
    );
    return api.postCandidate(msg.deviceId, msg.sessionId, candidate);
  },
  probe(msg) {
    const frame = buildProbeFrame(msg.identity, msg.sequence, msg.probeId);
    return api.probe(msg.deviceId, msg.sessionId, frame);
  },
  async guardProbe(msg) {
    const guard = new SenderAuthorizationGuard({ identity: msg.identity });
    guard.start(0);
    const info = guard.beginProbe(msg.probeId, 0);
    const frame = buildProbeFrame(msg.identity, info.sequence, msg.probeId);
    const response = await api.probe(msg.deviceId, msg.sessionId, frame);
    const accepted = guard.acceptDecision(response, { probeId: msg.probeId, now: 0 });
    return {
      response,
      accepted,
      state: guard.state,
      stopReason: guard.stopReason,
      sequence: info.sequence,
    };
  },
  validateSession(msg) {
    return validateSessionPayload(msg.payload, msg.options || {});
  },
  validateSignaling(msg) {
    return validateSignalingSnapshot(msg.snapshot);
  },
  validateSdp(msg) {
    return validateLocalSdp(msg.sdp, msg.kind);
  },
  validateCandidate(msg) {
    return validateLocalCandidate(msg.candidate);
  },
  async invalidPath() {
    try {
      await api.createSession('../evil');
      return { rejected: false };
    } catch (error) {
      if (error instanceof SenderApiError) {
        return { rejected: true, status: error.status, code: error.code };
      }
      throw error;
    }
  },
};

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });

async function main() {
  for await (const line of rl) {
    if (!line.trim()) continue;
    let reply;
    try {
      const msg = JSON.parse(line);
      const handler = handlers[msg && msg.cmd];
      if (!handler) {
        throw new Error('unknown_cmd');
      }
      if (msg.cmd === 'init') {
        reply = { ok: true, result: await handler(msg) };
      } else if (!api) {
        throw new Error('not_initialized');
      } else {
        reply = { ok: true, result: await handler(msg) };
      }
    } catch (error) {
      reply = {
        ok: false,
        error: {
          name: error && typeof error.name === 'string' ? error.name : 'Error',
          status: error && typeof error.status === 'number' ? error.status : null,
          code: error && typeof error.code === 'string' ? error.code : null,
          message: error && typeof error.message === 'string' ? error.message : 'error',
        },
      };
    }
    process.stdout.write(`${JSON.stringify(reply)}\n`);
  }
}

main().catch((error) => {
  process.stderr.write(`${error && error.message ? error.message : 'driver_failure'}\n`);
  process.exitCode = 1;
});
