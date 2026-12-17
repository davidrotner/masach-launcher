// Test-only JSON-lines driver that executes the actual unmodified Safari sender
// JS API (`createSenderApi`) and sender-core validators against the real
// loopback ephemeral-TLS hub. The wrapper only adapts the browser fetch calls
// to node:https with a loopback DNS lookup for the synthetic public hostname
// and the ephemeral test CA; sender-api.mjs is not modified or reimplemented.

import fs from 'node:fs';
import readline from 'node:readline';
import https from 'node:https';
import tls from 'node:tls';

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
let cookie = null;
let api = null;
let caPem = null;
let expectedOrigin = null;
let expectedHostname = null;
let expectedHostHeader = null;

function makeFetch() {
  return async (path, init = {}) => {
    if (typeof base !== 'string' || typeof cookie !== 'string' || typeof caPem !== 'string') {
      throw new Error('driver_not_initialized');
    }
    const url = new URL(path, base);
    if (url.origin !== expectedOrigin) {
      throw new Error('cross_origin_blocked');
    }
    const headers = {};
    for (const [key, value] of Object.entries(init.headers || {})) {
      headers[key] = value;
    }
    headers.Cookie = `__Host-masach_session=${cookie}`;
    const method = String(init.method || 'GET').toUpperCase();
    if (method !== 'GET' && method !== 'HEAD') {
      headers.Origin = expectedOrigin;
    }
    headers.Connection = 'close';
    headers.Host = expectedHostHeader;

    return await new Promise((resolve, reject) => {
      const req = https.request(
        {
          protocol: 'https:',
          hostname: url.hostname,
          port: url.port || 443,
          path: `${url.pathname}${url.search}`,
          method,
          headers,
          ca: caPem,
          rejectUnauthorized: true,
          servername: expectedHostname,
          agent: false,
          checkServerIdentity: (servername, cert) => tls.checkServerIdentity(expectedHostname, cert),
          lookup: (hostname, options, callback) => {
            if (hostname !== expectedHostname) {
              callback(new Error('blocked_host'));
              return;
            }
            if (options && options.all) {
              callback(null, [{ address: '127.0.0.1', family: 4 }]);
            } else {
              callback(null, '127.0.0.1', 4);
            }
          },
        },
        (res) => {
          const chunks = [];
          res.on('data', (chunk) => chunks.push(chunk));
          res.on('end', () => {
            const text = Buffer.concat(chunks).toString('utf8');
            resolve({
              ok: res.statusCode >= 200 && res.statusCode < 300,
              status: res.statusCode || 0,
              headers: res.headers,
              async text() {
                return text;
              },
            });
          });
          res.on('error', reject);
        },
      );
      req.setTimeout(15000, () => {
        req.destroy(new Error('request_timeout'));
      });
      req.on('error', reject);
      if (init.body !== undefined) {
        req.write(init.body);
      }
      req.end();
    });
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
    if (typeof msg.base !== 'string' || typeof msg.cookie !== 'string' || typeof msg.caFile !== 'string') {
      throw new Error('invalid_init');
    }
    caPem = fs.readFileSync(msg.caFile, 'utf8');
    base = msg.base;
    expectedOrigin = new URL(base).origin;
    expectedHostname = new URL(base).hostname;
    expectedHostHeader = new URL(base).host;
    cookie = msg.cookie;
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
    let msg;
    try {
      msg = JSON.parse(line);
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
