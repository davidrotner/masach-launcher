// Test-only JSON-lines driver that executes the actual Safari sender JS API
// and sender-core validators against a real isolated loopback hub.
//
// The wrapper only translates the browser fetch options used by sender-api.mjs
// into Node's fetch (absolute URL, Cookie header, same-origin Origin header).
// It does not modify, reimplement, or bypass the sender API module.

import readline from 'node:readline';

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

function makeFetch() {
  return async (path, init = {}) => {
    if (typeof base !== 'string' || typeof cookie !== 'string') {
      throw new Error('driver_not_initialized');
    }
    const url = new URL(path, base);
    if (url.origin !== new URL(base).origin) {
      throw new Error('cross_origin_blocked');
    }
    const headers = {};
    for (const [key, value] of Object.entries(init.headers || {})) {
      headers[key] = value;
    }
    headers.Cookie = `__Host-masach_session=${cookie}`;
    const method = String(init.method || 'GET').toUpperCase();
    if (method !== 'GET' && method !== 'HEAD') {
      headers.Origin = new URL(base).origin;
    }
    const fetchInit = {
      method,
      headers,
      redirect: init.redirect,
    };
    if (init.body !== undefined) {
      fetchInit.body = init.body;
    }
    return globalThis.fetch(url, fetchInit);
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
    if (typeof msg.base !== 'string' || typeof msg.cookie !== 'string') {
      throw new Error('invalid_init');
    }
    base = msg.base;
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
