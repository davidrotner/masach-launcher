// Integration driver for Masach hub + actual remote JS modules.
// This file is test-only, uses only ephemeral loopback HTTPS, and imports the
// real remote/assets/api.js, domain.js and pairing.js from the supplied
// snapshot directory (MASACH_REMOTE_DIR) so parallel edits cannot race it.

import https from 'node:https';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { webcrypto } from 'node:crypto';

if (!globalThis.crypto) globalThis.crypto = webcrypto;
if (!globalThis.btoa) {
  globalThis.btoa = (value) => Buffer.from(String(value), 'binary').toString('base64');
}

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const remoteDir = process.env.MASACH_REMOTE_DIR || path.resolve(__dirname, '../../remote');
const apiMod = await import(pathToFileURL(path.join(remoteDir, 'assets/api.js')).href);
const domainMod = await import(pathToFileURL(path.join(remoteDir, 'assets/domain.js')).href);
const pairingMod = await import(pathToFileURL(path.join(remoteDir, 'assets/pairing.js')).href);

const { createApi, ApiError, newRequestId } = apiMod;
const domain = domainMod;
const { beginBrowserPairing } = pairingMod;

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function apiErrorSummary(error) {
  if (error instanceof ApiError || (error && typeof error.code === 'string')) {
    return {
      name: error.name || 'Error',
      code: error.code || 'unknown',
      status: Number(error.status || 0),
      supportCode: error.supportCode || null,
      retryable: Boolean(error.retryable),
      retryAfter: error.retryAfter ?? null,
    };
  }
  return { name: 'Error', code: 'unexpected_error', message: String(error?.message || error) };
}

async function capture(fn) {
  try {
    return { ok: true, value: await fn() };
  } catch (error) {
    return { ok: false, error: apiErrorSummary(error) };
  }
}

function httpsRequest({
  publicOrigin,
  connectHost = '127.0.0.1',
  caPath,
  method,
  reqPath,
  headers = {},
  body,
  tls = null,
}) {
  return new Promise((resolve, reject) => {
    const origin = new URL(publicOrigin);
    const ca = fs.readFileSync(caPath);
    const finalHeaders = { ...headers };
    if (!Object.keys(finalHeaders).some((k) => k.toLowerCase() === 'host')) {
      finalHeaders.Host = origin.host;
    }
    let payload = null;
    if (body !== undefined) {
      payload = typeof body === 'string' ? body : JSON.stringify(body);
      if (!Object.keys(finalHeaders).some((k) => k.toLowerCase() === 'content-type')) {
        finalHeaders['Content-Type'] = 'application/json';
      }
      finalHeaders['Content-Length'] = Buffer.byteLength(payload);
    }
    const options = {
      host: connectHost,
      port: Number(origin.port || 443),
      path: reqPath,
      method,
      headers: finalHeaders,
      ca,
      rejectUnauthorized: true,
      servername: origin.hostname,
      agent: false,
    };
    if (tls) {
      options.cert = fs.readFileSync(tls.certPath);
      options.key = fs.readFileSync(tls.keyPath);
    }
    const req = https.request(options, (res) => {
      const chunks = [];
      res.on('data', (chunk) => chunks.push(chunk));
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString('utf8');
        let json = null;
        try {
          json = text ? JSON.parse(text) : null;
        } catch {
          json = null;
        }
        const headerMap = {};
        for (let i = 0; i < res.rawHeaders.length; i += 2) {
          const name = res.rawHeaders[i].toLowerCase();
          (headerMap[name] ||= []).push(res.rawHeaders[i + 1]);
        }
        resolve({
          status: res.statusCode || 0,
          text,
          json,
          headers: headerMap,
          setCookies: Array.isArray(res.headers['set-cookie']) ? res.headers['set-cookie'] : [],
        });
      });
    });
    req.on('error', reject);
    req.setTimeout(15000, () => req.destroy(new Error('loopback request timeout')));
    if (payload !== null) req.write(payload);
    req.end();
  });
}

class BrowserJar {
  constructor() {
    this.values = new Map();
    this.events = [];
    this.cookieHistory = [];
  }

  header() {
    return [...this.values.entries()].map(([name, value]) => `${name}=${value}`).join('; ');
  }

  store(setCookies, context) {
    for (const raw of setCookies || []) {
      const first = raw.split(';', 1)[0];
      const eq = first.indexOf('=');
      if (eq <= 0) continue;
      const name = first.slice(0, eq).trim();
      const value = first.slice(eq + 1);
      const attributes = raw.split(';').slice(1).map((part) => part.trim().toLowerCase());
      if (value === '' || attributes.some((part) => part === 'max-age=0')) {
        this.values.delete(name);
      } else {
        this.values.set(name, value);
      }
      this.cookieHistory.push({ ...context, raw });
    }
  }
}

function makeFetch(jar, config) {
  const { publicOrigin, caPath, connectHost } = config;
  const publicUrl = new URL(publicOrigin);
  return async (url, init = {}) => {
    const target = new URL(url);
    if (target.origin !== publicUrl.origin) {
      throw new Error('test fetch refused cross-origin request');
    }
    const method = String(init.method || 'GET').toUpperCase();
    const headers = { ...(init.headers || {}) };
    // Browsers attach Origin to same-origin non-GET/HEAD requests. api.js
    // deliberately does not set it itself.
    if (!['GET', 'HEAD'].includes(method) && !headers.Origin) headers.Origin = publicOrigin;
    const cookie = jar.header();
    if (cookie) headers.Cookie = cookie;
    const reqPath = `${target.pathname}${target.search}`;
    let response;
    try {
      response = await httpsRequest({
        publicOrigin,
        connectHost,
        caPath,
        method,
        reqPath,
        headers,
        body: init.body,
      });
    } catch {
      throw new TypeError('loopback fetch network failure');
    }
    const context = {
      method,
      path: target.pathname,
      status: response.status,
      originHeader: headers.Origin || null,
      sentCookie: Boolean(cookie),
    };
    jar.store(response.setCookies, context);
    jar.events.push({ ...context, setCookies: response.setCookies });
    const headerGet = (name) => {
      const values = response.headers[String(name).toLowerCase()];
      return values ? values[0] : null;
    };
    return {
      ok: response.status >= 200 && response.status < 300,
      status: response.status,
      headers: { get: headerGet },
      text: async () => response.text,
    };
  };
}

function sessionSummary(session) {
  return {
    protocolVersion: session.protocolVersion,
    session: session.session,
    csrfLength: typeof session.csrfToken === 'string' ? session.csrfToken.length : 0,
    grants: session.grants,
  };
}

function deviceSummary(device) {
  if (!device) return null;
  return {
    id: device.id,
    roomId: device.roomId,
    name: device.name,
    versions: device.versions,
    lastSeen: device.lastSeen,
    availability: device.availability,
    revision: device.revision,
    access: device.access,
    state: device.state
      ? {
          stateRevision: device.state.stateRevision,
          foreground: device.state.foreground,
          remote: device.state.remote,
          localApproval: device.state.localApproval,
          profileRevision: device.state.profileRevision,
          playback: device.state.playback,
        }
      : null,
  };
}

function devicesSummary(payload) {
  return { protocolVersion: payload.protocolVersion, devices: (payload.devices || []).map(deviceSummary) };
}

function activeGrant(session, deviceId = null) {
  const active = domain.activeGrants(session?.grants);
  if (deviceId) return active.find((g) => g.deviceId === deviceId) || null;
  return active[0] || null;
}

function tvRequest(config, tv, method, reqPath, body) {
  return httpsRequest({
    publicOrigin: config.publicOrigin,
    connectHost: config.connectHost,
    caPath: config.caPath,
    method,
    reqPath,
    body,
    tls: tv,
  });
}

async function pairRole(api, jar, config, tv, requestedRole) {
  const createRes = await tvRequest(config, tv, 'POST', '/v1/tv/pairing-sessions', {
    protocolVersion: '1.0',
    requestedRole,
  });
  if (createRes.status !== 201) {
    throw new Error(`TV pairing session creation failed: ${createRes.status} ${createRes.text}`);
  }
  const pairingSession = createRes.json;
  const pending = await beginBrowserPairing(api, { code: pairingSession.code });

  const pendingEventsStart = jar.events.length;
  const beforeApprovalPoll = await api.pollPairingClaim(pending.claimId, pending.pollSecret);
  const beforeApprovalCookies = jar.events
    .slice(pendingEventsStart)
    .flatMap((event) => event.setCookies);

  const tvSessionRes = await tvRequest(
    config,
    tv,
    'GET',
    `/v1/tv/pairing-sessions/${encodeURIComponent(pairingSession.pairingSessionId)}`,
  );
  const wrongNumber = String(
    (Number(pending.verificationNumber) + 1) % 1000000,
  ).padStart(6, '0');
  const wrongDecision = await tvRequest(
    config,
    tv,
    'POST',
    `/v1/tv/pairing-claims/${encodeURIComponent(pending.claimId)}/decision`,
    {
      protocolVersion: '1.0',
      decision: 'approve',
      verificationNumber: wrongNumber,
      physicalRemoteConfirmed: true,
      approvalChannel: 'physical_remote_local_modal',
    },
  );
  const decision = await tvRequest(
    config,
    tv,
    'POST',
    `/v1/tv/pairing-claims/${encodeURIComponent(pending.claimId)}/decision`,
    {
      protocolVersion: '1.0',
      decision: 'approve',
      verificationNumber: pending.verificationNumber,
      physicalRemoteConfirmed: true,
      approvalChannel: 'physical_remote_local_modal',
    },
  );

  const approvedEventsStart = jar.events.length;
  const polled = await api.pollPairingClaim(pending.claimId, pending.pollSecret);
  const approvedEvents = jar.events.slice(approvedEventsStart);
  const approvedSetCookies = approvedEvents.flatMap((event) => event.setCookies);

  const replayEventsStart = jar.events.length;
  const replay = await api.pollPairingClaim(pending.claimId, pending.pollSecret);
  const replaySetCookies = jar.events
    .slice(replayEventsStart)
    .flatMap((event) => event.setCookies);

  const session = await api.getSession();
  const devices = await api.listDevices();

  return {
    pairingSession: {
      status: createRes.status,
      pairingSessionId: pairingSession.pairingSessionId,
      requestedRole: pairingSession.requestedRole,
      roomName: pairingSession.room?.name ?? null,
      fixedUrl: pairingSession.fixedUrl,
      codeLength: typeof pairingSession.code === 'string' ? pairingSession.code.length : 0,
      codeIsEightDigits: /^[0-9]{8}$/.test(pairingSession.code || ''),
      verificationNumber: pairingSession.verificationNumber,
      maxAttempts: pairingSession.maxAttempts,
    },
    pending: {
      claimId: pending.claimId,
      kind: pending.kind,
      status: pending.status,
      verificationNumber: pending.verificationNumber,
      verificationMatchesTv: pending.verificationNumber === pairingSession.verificationNumber,
      hasPollSecret: typeof pending.pollSecret === 'string' && pending.pollSecret.length >= 16,
      hasPublicKeyInResponse: Object.keys(pending).some((k) => /key/i.test(k)),
      webcryptoAvailable: Boolean(globalThis.crypto?.subtle),
    },
    beforeApprovalPoll: {
      status: beforeApprovalPoll.status,
      setCookiesCount: beforeApprovalCookies.length,
    },
    tvSession: {
      status: tvSessionRes.status,
      sessionStatus: tvSessionRes.json?.status ?? null,
      claims: (tvSessionRes.json?.claims || []).map((claim) => ({
        claimId: claim.claimId,
        requestedRole: claim.requestedRole,
        verificationNumber: claim.verificationNumber,
        status: claim.status,
      })),
    },
    wrongDecision: {
      status: wrongDecision.status,
      code: wrongDecision.json?.error?.code ?? null,
    },
    decision: {
      status: decision.status,
      statusField: decision.json?.status ?? null,
      grantId: decision.json?.grantId ?? null,
    },
    poll: {
      protocolVersion: polled.protocolVersion,
      status: polled.status,
      kind: polled.kind,
      hasGrant: Boolean(polled.grant),
      setCookies: approvedSetCookies,
    },
    replay: {
      status: replay.status,
      hasGrant: Boolean(replay.grant),
      setCookiesCount: replaySetCookies.length,
    },
    cookieAfterPairing: jar.header(),
    session: sessionSummary(session),
    devices: devicesSummary(devices),
    rawSession: session,
    rawDevices: devices,
  };
}

async function rawBrowserRequest(jar, session, config, method, reqPath, body, extraHeaders = {}) {
  const headers = {
    Accept: 'application/json',
    Origin: config.publicOrigin,
    'X-Masach-CSRF': session.csrfToken,
    ...extraHeaders,
  };
  const cookie = jar.header();
  if (cookie) headers.Cookie = cookie;
  const res = await httpsRequest({
    publicOrigin: config.publicOrigin,
    connectHost: config.connectHost,
    caPath: config.caPath,
    method,
    reqPath,
    headers,
    body,
  });
  jar.store(res.setCookies, { method, path: reqPath, status: res.status });
  return res;
}

async function rawGetWithCookie(config, cookieHeader, reqPath) {
  const res = await httpsRequest({
    publicOrigin: config.publicOrigin,
    connectHost: config.connectHost,
    caPath: config.caPath,
    method: 'GET',
    reqPath,
    headers: cookieHeader ? { Cookie: cookieHeader } : {},
  });
  return {
    status: res.status,
    code: res.json?.error?.code ?? null,
    grants: Array.isArray(res.json?.grants)
      ? res.json.grants.map((g) => ({
          grantId: g.grantId,
          deviceId: g.deviceId,
          role: g.role,
          status: g.status,
        }))
      : null,
  };
}

function makeBrowser(config) {
  const jar = new BrowserJar();
  const unauthorized = [];
  const api = createApi({
    baseUrl: config.publicOrigin,
    fetchImpl: makeFetch(jar, config),
    onUnauthorized: () => { unauthorized.push(1); },
  });
  return { jar, api, unauthorized };
}

async function waitCommandStatus(api, deviceId, requestId, timeoutMs = 5000) {
  const started = Date.now();
  let last = null;
  while (Date.now() - started < timeoutMs) {
    try {
      last = await api.getCommandStatus(deviceId, requestId);
      if (!['pending', 'accepted'].includes(last.status)) return { ok: true, value: last };
    } catch (error) {
      return { ok: false, error: apiErrorSummary(error) };
    }
    await sleep(35);
  }
  return { ok: false, error: { code: 'poll_timeout', status: 0, lastStatus: last?.status ?? null } };
}

async function waitUpdateStatus(api, deviceId, requestId, timeoutMs = 5000) {
  const started = Date.now();
  let last = null;
  while (Date.now() - started < timeoutMs) {
    try {
      last = await api.getUpdateCommandStatus(deviceId, requestId);
      if (last.status !== 'pending') return { ok: true, value: last };
    } catch (error) {
      return { ok: false, error: apiErrorSummary(error) };
    }
    await sleep(35);
  }
  return { ok: false, error: { code: 'poll_timeout', status: 0, lastStatus: last?.status ?? null } };
}

async function waitHomeActive(api, deviceId, timeoutMs = 3000) {
  const started = Date.now();
  while (Date.now() - started < timeoutMs) {
    try {
      const payload = await api.getDevice(deviceId);
      const state = payload.device?.state;
      if (payload.device?.availability === 'online' && state?.foreground === 'home'
        && state?.remote?.status === 'active' && state?.remote?.acceptingCommands === true) {
        return true;
      }
    } catch {
      // retry briefly
    }
    await sleep(35);
  }
  return false;
}

async function waitUpdateState(api, deviceId, timeoutMs = 5000) {
  const started = Date.now();
  let last = null;
  let lastError = null;
  while (Date.now() - started < timeoutMs) {
    try {
      last = await api.getUpdateState(deviceId);
      if (last.availability === 'online' && last.stale === false && last.state) {
        return { ok: true, value: last };
      }
    } catch (error) {
      lastError = apiErrorSummary(error);
    }
    await sleep(40);
  }
  return {
    ok: false,
    error: lastError || { code: 'state_timeout', status: 0, lastAvailability: last?.availability ?? null },
  };
}

function domainChecks(grant, device) {
  const list = domain.buildRoomList({ grants: grant ? [grant] : [] }, device ? [device] : []);
  const status = device
    ? domain.deriveRoomStatus(device)
    : domain.deriveRoomStatus(domain.buildRoomList({ grants: grant ? [grant] : [] }, [])[0]);
  return {
    canUseRemoteControl: domain.canUseRemoteControl(grant, device, status),
    canOpenApps: domain.canOpenApps(grant, device, status),
    canSendLink: domain.canSendLink(grant, device, status),
    canViewUpdates: domain.canViewUpdates(grant, device),
    canManageGrants: domain.canManageGrants(grant),
    canRevokeGrant: domain.canRevokeGrant(grant),
    canLoadApps: domain.canLoadApps(grant),
    roomStatusKind: status.kind,
    roomIds: list.map((room) => room.id),
  };
}

const scenarios = {
  async bootstrap(config) {
    const browser = makeBrowser(config);
    const { api, jar, unauthorized } = browser;
    const unauth = await capture(() => api.getSession());
    const csrfBeforePairing = api.hasCsrfToken;
    const cookieBeforePairing = jar.header();
    const missingCookie = await rawGetWithCookie(config, '', '/v1/session');
    const pairing = await pairRole(api, jar, config, config.tvs[0], 'room_owner');
    const session = pairing.rawSession;
    const device = pairing.rawDevices.devices[0];
    const grant = activeGrant(session, device.id);
    const tampered = await rawGetWithCookie(config, '__Host-masach_session=not-the-token', '/v1/session');
    const claimEvent = jar.cookieHistory.find((event) => event.path.startsWith('/v1/pairings/claims/'));
    return {
      unauthSession: unauth,
      csrfBeforePairing,
      cookieBeforePairing,
      missingCookieStatus: missingCookie.status,
      missingCookieCode: missingCookie.code,
      pairing: {
        pairingSession: pairing.pairingSession,
        pending: pairing.pending,
        beforeApprovalPoll: pairing.beforeApprovalPoll,
        tvSession: pairing.tvSession,
        wrongDecision: pairing.wrongDecision,
        decision: pairing.decision,
        poll: pairing.poll,
        replay: pairing.replay,
      },
      session: pairing.session,
      devices: pairing.devices,
      roomList: domain.buildRoomList(session, pairing.rawDevices.devices).map((room) => ({
        id: room.id,
        roomId: room.roomId,
        name: room.name,
        availability: room.availability ?? null,
      })),
      domain: domainChecks(grant, device),
      grantPermissions: grant?.permissions || [],
      hasCsrfToken: api.hasCsrfToken,
      csrfTokenLength: session.csrfToken.length,
      cookieRaw: claimEvent?.raw ?? null,
      tamperedCookie: tampered,
      missingCookie: { status: missingCookie.status, code: missingCookie.code },
      unauthorizedCalls: unauthorized.length,
    };
  },

  async two_rooms_add_grant(config) {
    const browser = makeBrowser(config);
    const { api, jar } = browser;
    const first = await pairRole(api, jar, config, config.tvs[0], 'room_owner');
    const cookie1 = jar.header();
    const oldCsrf = first.rawSession.csrfToken;
    const second = await pairRole(api, jar, config, config.tvs[1], 'room_owner');
    const cookie2 = jar.header();
    const oldCookieCheck = await rawGetWithCookie(config, cookie1, '/v1/session');
    const session2 = second.rawSession;
    const devices2 = second.rawDevices;
    const roomList2 = domain.buildRoomList(session2, devices2.devices);
    const activeGrants = domain.activeGrants(session2.grants);
    const oldCsrfMutation = await rawBrowserRequest(
      jar,
      first.rawSession,
      config,
      'POST',
      `/v1/devices/${encodeURIComponent(config.tvs[0].deviceId)}/commands`,
      { protocolVersion: '1.0', requestId: newRequestId('cmd'), action: 'nav.left', params: {} },
    );
    const newCsrfMutation = await rawBrowserRequest(
      jar,
      session2,
      config,
      'POST',
      `/v1/devices/${encodeURIComponent(config.tvs[0].deviceId)}/commands`,
      { protocolVersion: '1.0', requestId: newRequestId('cmd'), action: 'nav.left', params: {} },
    );
    return {
      room1: {
        session: first.session,
        devices: first.devices,
        roomList: domain.buildRoomList(first.rawSession, first.rawDevices.devices).map((r) => ({
          id: r.id, name: r.name, availability: r.availability ?? null,
        })),
        cookie: cookie1,
        csrfToken: oldCsrf,
        grantIds: first.rawSession.grants.map((g) => g.grantId),
      },
      room2: {
        session: second.session,
        devices: second.devices,
        roomList: roomList2.map((r) => ({ id: r.id, name: r.name, availability: r.availability ?? null })),
        cookie: cookie2,
        csrfToken: session2.csrfToken,
      },
      cookieChanged: cookie1 !== cookie2,
      csrfChanged: oldCsrf !== session2.csrfToken,
      oldCookieCheck,
      oldCsrfMutation: {
        status: oldCsrfMutation.status,
        code: oldCsrfMutation.json?.error?.code ?? null,
        setCookiesCount: oldCsrfMutation.setCookies.length,
      },
      newCsrfMutation: {
        status: newCsrfMutation.status,
        code: newCsrfMutation.json?.error?.code ?? null,
      },
      activeGrantCount: activeGrants.length,
      activeGrantDeviceIds: activeGrants.map((g) => g.deviceId),
      activeGrantIds: activeGrants.map((g) => g.grantId),
      deviceIds: (devices2.devices || []).map((d) => d.id),
      roomListIds: roomList2.map((r) => r.id),
      roomListNames: roomList2.map((r) => r.name),
      domainSelection: (devices2.devices || []).map((device) => {
        const grant = domain.grantForDevice(session2, device);
        return { deviceId: device.id, grantId: grant?.grantId ?? null, role: grant?.role ?? null };
      }),
    };
  },

  async multiroom_continuity(config) {
    const browserA = makeBrowser(config);
    const browserB = makeBrowser(config);
    const clean = makeBrowser(config);
    const tv1 = config.tvs[0];
    const tv2 = config.tvs[1];
    const tv3 = config.tvs[2];
    const a1 = await pairRole(browserA.api, browserA.jar, config, tv1, 'room_owner');
    const cookieA1 = browserA.jar.header();
    const a2 = await pairRole(browserA.api, browserA.jar, config, tv2, 'family_remote');
    const cookieA2 = browserA.jar.header();
    const sessionA2 = a2.rawSession;
    const b1 = await pairRole(browserB.api, browserB.jar, config, tv1, 'guest_share');
    const sessionB = b1.rawSession;
    const grantsA = Object.fromEntries(sessionA2.grants.map((g) => [g.deviceId, g]));
    const profileRoom1 = await browserA.api.getProfile(tv1.deviceId);
    const profileRoom2 = await browserA.api.getProfile(tv2.deviceId);
    const familyGrants = await capture(() => browserA.api.getGrants(tv2.deviceId));
    const ownerGrants = await capture(() => browserA.api.getGrants(tv1.deviceId));
    const crossRoomRevoke = await capture(() => browserA.api.revokeGrant(tv2.deviceId, grantsA[tv2.deviceId].grantId));

    // Bound third-room claim polled by a different authenticated browser must
    // fail closed; the owner browser can still complete it and rotate.
    const boundSessionRes = await tvRequest(config, tv3, 'POST', '/v1/tv/pairing-sessions', {
      protocolVersion: '1.0', requestedRole: 'guest_share',
    });
    const boundPending = await beginBrowserPairing(browserA.api, { code: boundSessionRes.json.code });
    await tvRequest(
      config, tv3, 'POST',
      `/v1/tv/pairing-claims/${encodeURIComponent(boundPending.claimId)}/decision`,
      {
        protocolVersion: '1.0', decision: 'approve',
        verificationNumber: boundPending.verificationNumber,
        physicalRemoteConfirmed: true,
        approvalChannel: 'physical_remote_local_modal',
      },
    );
    const wrongBrowserPoll = await capture(
      () => browserB.api.pollPairingClaim(boundPending.claimId, boundPending.pollSecret),
    );
    const sessionAAfterWrong = await browserA.api.getSession();
    const sessionBAfterWrong = await browserB.api.getSession();
    const correctPoll = await browserA.api.pollPairingClaim(boundPending.claimId, boundPending.pollSecret);
    const cookieA3 = browserA.jar.header();
    const oldCookieAfterRotate = await rawGetWithCookie(config, cookieA2, '/v1/session');
    const sessionA3 = await browserA.api.getSession();
    const replayPoll = await browserA.api.pollPairingClaim(boundPending.claimId, boundPending.pollSecret);

    // Unauthenticated claim cannot be merged into an existing session.
    const unboundSessionRes = await tvRequest(config, tv3, 'POST', '/v1/tv/pairing-sessions', {
      protocolVersion: '1.0', requestedRole: 'family_remote',
    });
    const unboundPending = await beginBrowserPairing(clean.api, { code: unboundSessionRes.json.code });
    await tvRequest(
      config, tv3, 'POST',
      `/v1/tv/pairing-claims/${encodeURIComponent(unboundPending.claimId)}/decision`,
      {
        protocolVersion: '1.0', decision: 'approve',
        verificationNumber: unboundPending.verificationNumber,
        physicalRemoteConfirmed: true,
        approvalChannel: 'physical_remote_local_modal',
      },
    );
    const mergeAttempt = await capture(
      () => browserA.api.pollPairingClaim(unboundPending.claimId, unboundPending.pollSecret),
    );
    const sessionAAfterMergeAttempt = await browserA.api.getSession();
    const independentPoll = await clean.api.pollPairingClaim(
      unboundPending.claimId, unboundPending.pollSecret,
    );
    const independentSession = await clean.api.getSession();

    // Revoke room 2 family grant for browser A via TV2 mTLS: room 1 owner stays.
    const tv2Revoke = await tvRequest(
      config, tv2, 'DELETE',
      `/v1/devices/${encodeURIComponent(tv2.deviceId)}/grants/${encodeURIComponent(grantsA[tv2.deviceId].grantId)}`,
    );
    const sessionAfterRoom2Revoke = await browserA.api.getSession();
    const devicesAfterRoom2Revoke = await browserA.api.listDevices();
    const logout = await capture(() => browserA.api.logout());
    const logoutSetCookies = browserA.jar.events
      .filter((e) => e.method === 'DELETE' && e.path === '/v1/session')
      .flatMap((e) => e.setCookies);
    const cookieAfterLogout = await rawGetWithCookie(config, cookieA3, '/v1/session');
    const tv1GrantsAfterLogout = await tvRequest(
      config, tv1, 'GET', `/v1/devices/${encodeURIComponent(tv1.deviceId)}/grants`,
    );
    const room1GrantAfterLogout = (tv1GrantsAfterLogout.json?.grants || []).find(
      (g) => g.grantId === a1.rawSession.grants[0].grantId,
    ) || null;
    return {
      a1Cookie: cookieA1,
      a2Cookie: cookieA2,
      a3Cookie: cookieA3,
      cookieChanged: cookieA1 !== cookieA2 && cookieA2 !== cookieA3,
      csrfChanged: a1.rawSession.csrfToken !== sessionA2.csrfToken
        && sessionA2.csrfToken !== sessionA3.csrfToken,
      room2Grants: sessionA2.grants.map((g) => ({
        deviceId: g.deviceId, role: g.role, grantId: g.grantId, status: g.status,
      })),
      profileViews: { room1: profileRoom1.view, room2: profileRoom2.view },
      familyGrants,
      ownerGrantsStatus: ownerGrants.ok ? ownerGrants.value.grants.length : null,
      crossRoomRevoke,
      wrongBrowserPoll,
      sessionAAfterWrongGrantCount: sessionAAfterWrong.grants.length,
      sessionBAfterWrongGrantCount: sessionBAfterWrong.grants.length,
      correctPoll: {
        claimStatus: correctPoll.status,
        grantRole: correctPoll.grant?.role ?? null,
        grantDeviceId: correctPoll.grant?.deviceId ?? null,
      },
      oldCookieAfterRotate,
      sessionA3: { grantCount: sessionA3.grants.length, csrfLength: sessionA3.csrfToken.length },
      replayStatus: replayPoll.status,
      mergeAttempt,
      sessionAAfterMergeAttemptGrantCount: sessionAAfterMergeAttempt.grants.length,
      independentPoll: {
        claimStatus: independentPoll.status,
        grantDeviceId: independentPoll.grant?.deviceId ?? null,
      },
      independentSessionGrantCount: independentSession.grants.length,
      tv2Revoke: { status: tv2Revoke.status, valueStatus: tv2Revoke.json?.status ?? null },
      sessionAfterRoom2Revoke: {
        grantDeviceIds: sessionAfterRoom2Revoke.grants.map((g) => g.deviceId),
        grantIds: sessionAfterRoom2Revoke.grants.map((g) => g.grantId),
      },
      devicesAfterRoom2Revoke: (devicesAfterRoom2Revoke.devices || []).map((d) => d.id),
      logout: {
        ok: logout.ok,
        status: logout.ok ? logout.value?.status : logout.error?.status,
        code: logout.ok ? null : logout.error?.code,
        setCookies: logoutSetCookies,
        hasCsrfAfter: browserA.api.hasCsrfToken,
        cookieHeaderAfter: browserA.jar.header(),
      },
      cookieAfterLogout,
      room1GrantAfterLogout: room1GrantAfterLogout
        ? { status: room1GrantAfterLogout.status, grantId: room1GrantAfterLogout.grantId }
        : null,
      tv1GrantsAfterLogout: (tv1GrantsAfterLogout.json?.grants || []).map((g) => ({
        grantId: g.grantId, status: g.status, deviceId: g.deviceId,
      })),
      sessionBStillValid: (await browserB.api.getSession()).grants.length === 1,
    };
  },

  async roles(config) {
    const owner = makeBrowser(config);
    const family = makeBrowser(config);
    const guest = makeBrowser(config);
    const tv = config.tvs[0];
    const deviceId = tv.deviceId;
    const ownerPair = await pairRole(owner.api, owner.jar, config, tv, 'room_owner');
    const familyPair = await pairRole(family.api, family.jar, config, tv, 'family_remote');
    const guestPair = await pairRole(guest.api, guest.jar, config, tv, 'guest_share');

    const ownerSession = ownerPair.rawSession;
    const ownerDevice = ownerPair.rawDevices.devices[0];
    const ownerGrant = activeGrant(ownerSession, deviceId);
    const profileOrder = [
      'com.example.synthetic.player',
      'com.example.synthetic.settings',
      'com.example.synthetic.gallery',
    ];
    const profileHidden = ['com.example.synthetic.gallery'];
    const putBody = {
      schemaVersion: 1,
      selectionMode: 'selected',
      order: profileOrder,
      hidden: profileHidden,
      wallpaperId: 'default',
      motionEnabled: false,
      nickname: '',
      roomName: tv.roomName,
    };
    const profilePutRes = await rawBrowserRequest(
      owner.jar,
      ownerSession,
      config,
      'PUT',
      `/v1/devices/${encodeURIComponent(deviceId)}/profile`,
      putBody,
      { 'If-Match': '"masach-profile-v1:0:owner"' },
    );

    const familySession = familyPair.rawSession;
    const familyDevice = familyPair.rawDevices.devices[0];
    const familyGrant = activeGrant(familySession, deviceId);
    const familyProfile = await capture(() => family.api.getProfile(deviceId));
    const familyProfileApps = familyProfile.ok ? domain.appsFromProfile(familyProfile.value) : null;
    const familyChecks = domainChecks(familyGrant, familyDevice);

    const familyNavId = newRequestId('cmd');
    const familyNavSubmit = await capture(() => family.api.submitCommand(deviceId, {
      requestId: familyNavId, action: 'nav.left', params: {},
    }));
    const familyNavStatus = await waitCommandStatus(family.api, deviceId, familyNavId);

    const familyAppId = newRequestId('cmd');
    const familyAppSubmit = await capture(() => family.api.submitCommand(deviceId, {
      requestId: familyAppId, action: 'openApp', params: { packageId: 'com.example.synthetic.player' },
    }));
    const familyAppStatus = await waitCommandStatus(family.api, deviceId, familyAppId);

    const familyHiddenAppSubmit = await capture(() => family.api.submitCommand(deviceId, {
      requestId: newRequestId('cmd'), action: 'openApp', params: { packageId: 'com.example.synthetic.gallery' },
    }));
    const familyLinkSubmit = await capture(() => family.api.submitCommand(deviceId, {
      requestId: newRequestId('cmd'), action: 'openLink',
      params: { url: 'https://media.example.com/videos/family-denied.mp4', openMode: 'auto' },
    }));
    const familyUpdates = await capture(() => family.api.getUpdateState(deviceId));
    const familyUpdateCommand = await capture(() => family.api.submitUpdateCommand(deviceId, {
      requestId: newRequestId('upd'), action: 'check',
    }));
    const familyGrants = await capture(() => family.api.getGrants(deviceId));
    const familyProfilePut = await rawBrowserRequest(
      family.jar,
      familySession,
      config,
      'PUT',
      `/v1/devices/${encodeURIComponent(deviceId)}/profile`,
      putBody,
      { 'If-Match': '"masach-profile-v1:1:owner"' },
    );

    const ownerLinkId = newRequestId('cmd');
    const ownerLinkSubmit = await capture(() => owner.api.submitCommand(deviceId, {
      requestId: ownerLinkId, action: 'openLink',
      params: { url: 'https://media.example.com/videos/synthetic-owner.mp4', openMode: 'auto' },
    }));
    const ownerLinkStatus = await waitCommandStatus(owner.api, deviceId, ownerLinkId);
    const ownerLinkOutcome = ownerLinkStatus.ok ? domain.commandOutcome(ownerLinkStatus.value) : null;

    const guestSession = guestPair.rawSession;
    const guestGrant = activeGrant(guestSession, deviceId);
    const guestDevices = guestPair.rawDevices;
    const guestRoomList = domain.buildRoomList(guestSession, guestDevices.devices);
    const guestDeviceView = guestRoomList.find((r) => r.id === deviceId) || guestRoomList[0] || null;
    const guestChecks = domainChecks(guestGrant, guestDeviceView);
    const guestNavSubmit = await capture(() => guest.api.submitCommand(deviceId, {
      requestId: newRequestId('cmd'), action: 'nav.left', params: {},
    }));
    const guestAppSubmit = await capture(() => guest.api.submitCommand(deviceId, {
      requestId: newRequestId('cmd'), action: 'openApp', params: { packageId: 'com.example.synthetic.player' },
    }));
    const guestProfileGet = await capture(() => guest.api.getProfile(deviceId));
    const guestGrants = await capture(() => guest.api.getGrants(deviceId));
    const guestUpdates = await capture(() => guest.api.getUpdateState(deviceId));
    const guestDeviceGet = await capture(() => guest.api.getDevice(deviceId));

    const guestLinkId = newRequestId('cmd');
    const guestLinkSubmit = await capture(() => guest.api.submitCommand(deviceId, {
      requestId: guestLinkId, action: 'openLink',
      params: { url: 'https://media.example.com/videos/synthetic-guest.mp4', openMode: 'auto' },
    }));
    // Remote UI polls command status for every submitted command, including guest links.
    const guestLinkStatusPoll = await waitCommandStatus(guest.api, deviceId, guestLinkId, 1500);
    await sleep(250);
    const guestSessionAfterConsume = await capture(() => guest.api.getSession());
    const guestSecondLink = await capture(() => guest.api.submitCommand(deviceId, {
      requestId: newRequestId('cmd'), action: 'openLink',
      params: { url: 'https://media.example.com/videos/synthetic-guest2.mp4', openMode: 'auto' },
    }));
    const guestReceiptAfterConsume = await capture(
      () => guest.api.getCommandStatus(deviceId, guestLinkId),
    );

    return {
      pairings: { owner: ownerPair.session, family: familyPair.session, guest: guestPair.session },
      owner: {
        checks: domainChecks(ownerGrant, ownerDevice),
        permissions: ownerGrant?.permissions || [],
        profilePut: {
          status: profilePutRes.status,
          code: profilePutRes.json?.error?.code ?? null,
          revision: profilePutRes.json?.revision ?? null,
          etag: profilePutRes.headers?.etag?.[0] ?? null,
        },
        link: {
          requestId: ownerLinkId,
          submit: ownerLinkSubmit,
          status: ownerLinkStatus,
          outcome: ownerLinkOutcome,
        },
      },
      family: {
        checks: familyChecks,
        permissions: familyGrant?.permissions || [],
        devices: familyPair.devices,
        profile: {
          ok: familyProfile.ok,
          code: familyProfile.ok ? familyProfile.value.view : familyProfile.error?.code,
          visibleApps: familyProfileApps,
        },
        nav: { requestId: familyNavId, submit: familyNavSubmit, status: familyNavStatus },
        visibleApp: { requestId: familyAppId, submit: familyAppSubmit, status: familyAppStatus },
        hiddenAppSubmit: familyHiddenAppSubmit,
        linkSubmit: familyLinkSubmit,
        updatesGet: familyUpdates,
        updatesCommand: familyUpdateCommand,
        grantsGet: familyGrants,
        profilePut: { status: familyProfilePut.status, code: familyProfilePut.json?.error?.code ?? null },
      },
      guest: {
        checks: guestChecks,
        permissions: guestGrant?.permissions || [],
        devices: guestPair.devices,
        roomList: guestRoomList.map((r) => ({
          id: r.id, roomId: r.roomId, name: r.name, availability: r.availability ?? null,
          access: r.access ?? null,
        })),
        navSubmit: guestNavSubmit,
        appSubmit: guestAppSubmit,
        profileGet: guestProfileGet,
        grantsGet: guestGrants,
        updatesGet: guestUpdates,
        deviceGet: guestDeviceGet,
        link: {
          requestId: guestLinkId,
          submit: guestLinkSubmit,
          statusPoll: guestLinkStatusPoll,
        },
        sessionAfterConsume: guestSessionAfterConsume,
        secondLink: guestSecondLink,
        receiptAfterConsume: guestReceiptAfterConsume,
      },
    };
  },

  async commands_updates(config) {
    const browser = makeBrowser(config);
    const { api, jar } = browser;
    const tv = config.tvs[0];
    const deviceId = tv.deviceId;
    const pair = await pairRole(api, jar, config, tv, 'room_owner');

    const navId = newRequestId('cmd');
    const navBody = { requestId: navId, action: 'nav.right', params: {} };
    const navSubmit = await api.submitCommand(deviceId, navBody);
    const navStatus = await waitCommandStatus(api, deviceId, navId);
    const navDuplicateReceipt = await api.submitCommand(deviceId, navBody);
    const navMismatch = await capture(() => api.submitCommand(deviceId, {
      requestId: navId, action: 'nav.left', params: {},
    }));

    const rejectId = newRequestId('cmd');
    const rejectSubmit = await api.submitCommand(deviceId, {
      requestId: rejectId, action: 'back', params: {},
    });
    const rejectStatus = await waitCommandStatus(api, deviceId, rejectId);
    const rejectOutcome = rejectStatus.ok ? domain.commandOutcome(rejectStatus.value) : null;

    const holdId = `req_hold_${newRequestId('cmd')}`.slice(0, 120);
    const holdSubmit = await api.submitCommand(deviceId, {
      requestId: holdId, action: 'select', params: {},
    });
    const holdStatus = await waitCommandStatus(api, deviceId, holdId, 4000);
    const holdHomeRestored = await waitHomeActive(api, deviceId);

    const updateStateWait = await waitUpdateState(api, deviceId, 5000);
    const updateView = updateStateWait.ok ? domain.deriveUpdateView(updateStateWait.value) : null;

    const updateCheckId = newRequestId('upd');
    const updateCheckSubmit = await api.submitUpdateCommand(deviceId, {
      requestId: updateCheckId, action: 'check',
    });
    const updateCheckStatus = await waitUpdateStatus(api, deviceId, updateCheckId);
    const updateCheckOutcome = updateCheckStatus.ok
      ? domain.updateCommandOutcome(updateCheckStatus.value)
      : null;

    const updateSetModeId = newRequestId('upd');
    const updateSetModeSubmit = await api.submitUpdateCommand(deviceId, {
      requestId: updateSetModeId, action: 'setMode', mode: 'check_notify',
    });
    const updateSetModeStatus = await waitUpdateStatus(api, deviceId, updateSetModeId);
    const updateSetModeOutcome = updateSetModeStatus.ok
      ? domain.updateCommandOutcome(updateSetModeStatus.value)
      : null;

    const installRequestId = newRequestId('upd');
    const installRes = await rawBrowserRequest(
      jar,
      pair.rawSession,
      config,
      'POST',
      `/v1/devices/${encodeURIComponent(deviceId)}/updates/commands`,
      { protocolVersion: '1.0', requestId: installRequestId, action: 'install' },
    );
    const installStatus = await capture(() => api.getUpdateCommandStatus(deviceId, installRequestId));

    return {
      session: pair.session,
      devices: pair.devices,
      nav: {
        requestId: navId,
        submit: navSubmit,
        status: navStatus,
        outcome: navStatus.ok ? domain.commandOutcome(navStatus.value) : null,
        duplicate: navDuplicateReceipt,
        mismatch: navMismatch,
      },
      rejected: {
        requestId: rejectId,
        submit: rejectSubmit,
        status: rejectStatus,
        outcome: rejectOutcome,
      },
      holdCancel: {
        requestId: holdId,
        submit: holdSubmit,
        status: holdStatus,
        homeRestored: holdHomeRestored,
        outcome: holdStatus.ok ? domain.commandOutcome(holdStatus.value) : null,
      },
      updates: {
        stateWait: updateStateWait,
        view: updateView
          ? {
              live: updateView.live,
              stale: updateView.stale,
              availability: updateView.availability,
              verificationVerified: updateView.verificationVerified,
              verificationKey: updateView.verificationKey,
              installVerified: updateView.installVerified,
              installStatusKey: updateView.installStatusKey,
              downloadReady: updateView.downloadReady,
            }
          : null,
        check: {
          requestId: updateCheckId,
          submit: updateCheckSubmit,
          status: updateCheckStatus,
          outcome: updateCheckOutcome,
        },
        setMode: {
          requestId: updateSetModeId,
          submit: updateSetModeSubmit,
          status: updateSetModeStatus,
          outcome: updateSetModeOutcome,
        },
        install: {
          status: installRes.status,
          code: installRes.json?.error?.code ?? null,
          statusLookup: installStatus,
        },
      },
    };
  },

  async logout_revoke(config) {
    const owner1 = makeBrowser(config);
    const owner2 = makeBrowser(config);
    const family1 = makeBrowser(config);
    const family2 = makeBrowser(config);
    const family3 = makeBrowser(config);
    const guest1 = makeBrowser(config);
    const tv1 = config.tvs[0];
    const tv2 = config.tvs[1];
    const p1 = await pairRole(owner1.api, owner1.jar, config, tv1, 'room_owner');
    const p2 = await pairRole(owner2.api, owner2.jar, config, tv2, 'room_owner');
    const pf1 = await pairRole(family1.api, family1.jar, config, tv1, 'family_remote');
    const pf2 = await pairRole(family2.api, family2.jar, config, tv2, 'family_remote');
    const pf3 = await pairRole(family3.api, family3.jar, config, tv2, 'family_remote');
    const pg1 = await pairRole(guest1.api, guest1.jar, config, tv1, 'guest_share');

    const s1 = p1.rawSession;
    const s2 = p2.rawSession;
    const sf1 = pf1.rawSession;
    const sg1 = pg1.rawSession;
    const cookie1 = owner1.jar.header();
    const cookie2 = owner2.jar.header();
    const cookieF1 = family1.jar.header();
    const cookieF2 = family2.jar.header();
    const cookieF3 = family3.jar.header();
    const cookieG1 = guest1.jar.header();

    const o1NavId = newRequestId('cmd');
    const o1Nav = await capture(() => owner1.api.submitCommand(tv1.deviceId, {
      requestId: o1NavId, action: 'nav.left', params: {},
    }));
    const o1NavStatus = await waitCommandStatus(owner1.api, tv1.deviceId, o1NavId);
    const o2NavId = newRequestId('cmd');
    const o2Nav = await capture(() => owner2.api.submitCommand(tv2.deviceId, {
      requestId: o2NavId, action: 'nav.right', params: {},
    }));
    const o2NavStatus = await waitCommandStatus(owner2.api, tv2.deviceId, o2NavId);

    const owner1Devices = await owner1.api.listDevices();
    const owner2Devices = await owner2.api.listDevices();
    const owner1RoomList = domain.buildRoomList(s1, owner1Devices.devices);
    const owner2RoomList = domain.buildRoomList(s2, owner2Devices.devices);
    const owner1Selection = owner1Devices.devices.map((device) => {
      const grant = domain.grantForDevice(s1, device);
      return { deviceId: device.id, grantId: grant?.grantId ?? null, role: grant?.role ?? null };
    });
    const owner2Selection = owner2Devices.devices.map((device) => {
      const grant = domain.grantForDevice(s2, device);
      return { deviceId: device.id, grantId: grant?.grantId ?? null, role: grant?.role ?? null };
    });

    const doLogout = async (browser) => {
      const start = browser.jar.events.length;
      const result = await capture(() => browser.api.logout());
      const events = browser.jar.events.slice(start);
      const logoutEvents = events.filter((e) => e.method === 'DELETE' && e.path === '/v1/session');
      const setCookies = logoutEvents.flatMap((e) => e.setCookies);
      return {
        result,
        setCookies,
        status: logoutEvents[0]?.status ?? null,
        sentCookie: Boolean(logoutEvents[0]?.sentCookie),
        originHeader: logoutEvents[0]?.originHeader ?? null,
        hasCsrfAfter: browser.api.hasCsrfToken,
        cookieHeaderAfter: browser.jar.header(),
      };
    };

    const owner2Grant = activeGrant(s2, tv2.deviceId);
    const owner2Logout = await doLogout(owner2);
    const owner2CookieAfterLogout = await rawGetWithCookie(config, cookie2, '/v1/session');
    const owner2TvGrants = await tvRequest(
      config, tv2, 'GET', `/v1/devices/${encodeURIComponent(tv2.deviceId)}/grants`,
    );
    const owner2GrantAfterLogout = (owner2TvGrants.json?.grants || []).find(
      (grant) => grant.grantId === owner2Grant.grantId,
    ) || null;

    const owner1Grants = await owner1.api.getGrants(tv1.deviceId);
    const family1Grant = activeGrant(sf1, tv1.deviceId);
    const family1Revoke = await capture(() => owner1.api.revokeGrant(tv1.deviceId, family1Grant.grantId));
    const family1RevokeRepeat = await capture(() => owner1.api.revokeGrant(tv1.deviceId, family1Grant.grantId));
    const family1AfterRevoke = await capture(() => family1.api.getSession());
    const family1CommandAfterRevoke = await capture(() => family1.api.submitCommand(tv1.deviceId, {
      requestId: newRequestId('cmd'), action: 'nav.left', params: {},
    }));
    const family1CookieAfterRevoke = await rawGetWithCookie(config, cookieF1, '/v1/session');
    const owner1StillValid = await capture(() => owner1.api.getSession());

    const family2Grant = activeGrant(
      (await family2.api.getSession()), tv2.deviceId,
    );
    const family2Logout = await doLogout(family2);
    const family2CookieAfterLogout = await rawGetWithCookie(config, cookieF2, '/v1/session');
    const guest1Grant = activeGrant(sg1, tv1.deviceId);
    const guest1Logout = await doLogout(guest1);
    const guest1CookieAfterLogout = await rawGetWithCookie(config, cookieG1, '/v1/session');

    return {
      pairings: {
        owner1: p1.session,
        owner2: p2.session,
        family1: pf1.session,
        family2: pf2.session,
        family3: pf3.session,
        guest1: pg1.session,
      },
      switching: {
        owner1: {
          devices: p1.devices,
          roomList: owner1RoomList.map((r) => ({ id: r.id, name: r.name })),
          selection: owner1Selection,
          nav: { requestId: o1NavId, submit: o1Nav, status: o1NavStatus },
        },
        owner2: {
          devices: p2.devices,
          roomList: owner2RoomList.map((r) => ({ id: r.id, name: r.name })),
          selection: owner2Selection,
          nav: { requestId: o2NavId, submit: o2Nav, status: o2NavStatus },
        },
      },
      owner2Logout: {
        grantId: owner2Grant.grantId,
        logout: owner2Logout,
        cookieAfter: owner2CookieAfterLogout,
        grantAfterLogout: owner2GrantAfterLogout
          ? { status: owner2GrantAfterLogout.status, grantId: owner2GrantAfterLogout.grantId }
          : null,
      },
      owner1RevokesFamily: {
        listBefore: owner1Grants.grants.map((g) => ({
          grantId: g.grantId, deviceId: g.deviceId, role: g.role, status: g.status,
        })),
        grantId: family1Grant.grantId,
        idempotent: family1Revoke.ok && family1RevokeRepeat.ok
          && family1Revoke.value.revokedAt === family1RevokeRepeat.value.revokedAt,
        revoke: family1Revoke,
        repeat: family1RevokeRepeat,
        familySessionAfter: family1AfterRevoke,
        familyCommandAfter: family1CommandAfterRevoke,
        familyCookieAfter: family1CookieAfterRevoke,
        ownerStillValid: owner1StillValid.ok,
      },
      explicitLogout: {
        owner: owner2Logout,
        family: family2Logout,
        familyCookieAfter: family2CookieAfterLogout,
        guest: guest1Logout,
        guestCookieAfter: guest1CookieAfterLogout,
        guestGrantId: guest1Grant.grantId,
        family2CanRevoke: domain.canRevokeGrant(family2Grant),
        guest1CanRevoke: domain.canRevokeGrant(guest1Grant),
      },
      cookies: {
        owner1: cookie1,
        owner2: cookie2,
        family1: cookieF1,
        family2: cookieF2,
        family3: cookieF3,
        guest1: cookieG1,
      },
    };
  },

  async wss_parser_mixed(config) {
    const owner = makeBrowser(config);
    const family = makeBrowser(config);
    const guest = makeBrowser(config);
    const tv = config.tvs[0];
    const deviceId = tv.deviceId;
    const ownerPair = await pairRole(owner.api, owner.jar, config, tv, 'room_owner');
    const familyPair = await pairRole(family.api, family.jar, config, tv, 'family_remote');
    const guestPair = await pairRole(guest.api, guest.jar, config, tv, 'guest_share');
    const ownerSession = ownerPair.rawSession;
    const putRes = await rawBrowserRequest(
      owner.jar,
      ownerSession,
      config,
      'PUT',
      `/v1/devices/${encodeURIComponent(deviceId)}/profile`,
      {
        schemaVersion: 1,
        selectionMode: 'selected',
        order: ['com.example.synthetic.player', 'com.example.synthetic.settings'],
        hidden: [],
        wallpaperId: 'default',
        motionEnabled: false,
        nickname: '',
        roomName: tv.roomName,
      },
      { 'If-Match': '"masach-profile-v1:0:owner"' },
    );
    const submitted = [];

    const submitAndWait = async (browser, originRole, body) => {
      const submit = await capture(() => browser.api.submitCommand(deviceId, body));
      submitted.push({ requestId: body.requestId, originRole, action: body.action, kind: 'command' });
      let status = null;
      if (submit.ok) status = await waitCommandStatus(browser.api, deviceId, body.requestId);
      return { requestId: body.requestId, originRole, action: body.action, submit, status };
    };

    const ownerNavId = newRequestId('cmd');
    const ownerNav = await submitAndWait(owner, 'room_owner', {
      requestId: ownerNavId, action: 'nav.left', params: {},
    });
    const familyNavId = newRequestId('cmd');
    const familyNav = await submitAndWait(family, 'family_remote', {
      requestId: familyNavId, action: 'nav.right', params: {},
    });
    const ownerAppId = newRequestId('cmd');
    const ownerApp = await submitAndWait(owner, 'room_owner', {
      requestId: ownerAppId, action: 'openApp', params: { packageId: 'com.example.synthetic.player' },
    });
    const familyAppId = newRequestId('cmd');
    const familyApp = await submitAndWait(family, 'family_remote', {
      requestId: familyAppId, action: 'openApp', params: { packageId: 'com.example.synthetic.settings' },
    });
    const ownerLinkId = newRequestId('cmd');
    const ownerLink = await submitAndWait(owner, 'room_owner', {
      requestId: ownerLinkId, action: 'openLink',
      params: { url: 'https://media.example.com/videos/mixed-owner.mp4', openMode: 'auto' },
    });

    const updateCheckId = newRequestId('upd');
    const updateCheckSubmit = await capture(() => owner.api.submitUpdateCommand(deviceId, {
      requestId: updateCheckId, action: 'check',
    }));
    submitted.push({ requestId: updateCheckId, originRole: 'room_owner', action: 'check', kind: 'update' });
    const updateCheckStatus = updateCheckSubmit.ok
      ? await waitUpdateStatus(owner.api, deviceId, updateCheckId)
      : { ok: false, error: apiErrorSummary(updateCheckSubmit.error) };

    const guestLinkId = newRequestId('cmd');
    const guestLinkSubmit = await capture(() => guest.api.submitCommand(deviceId, {
      requestId: guestLinkId, action: 'openLink',
      params: { url: 'https://media.example.com/videos/mixed-guest.mp4', openMode: 'auto' },
    }));
    submitted.push({ requestId: guestLinkId, originRole: 'guest_share', action: 'openLink', kind: 'command' });
    await sleep(300);
    const guestLinkStatus = await capture(() => guest.api.getCommandStatus(deviceId, guestLinkId));

    return {
      profilePutStatus: putRes.status,
      submitted,
      results: {
        ownerNav,
        familyNav,
        ownerApp,
        familyApp,
        ownerLink,
        updateCheck: { requestId: updateCheckId, submit: updateCheckSubmit, status: updateCheckStatus },
        guestLink: { requestId: guestLinkId, submit: guestLinkSubmit, status: guestLinkStatus },
      },
      sessions: {
        owner: ownerPair.session,
        family: familyPair.session,
        guest: guestPair.session,
      },
    };
  },
};

async function main() {
  const [scenarioName, configPath] = process.argv.slice(2);
  if (!scenarioName || !scenarios[scenarioName] || !configPath) {
    throw new Error(`usage: remote_driver.mjs <scenario> <config.json>`);
  }
  const config = JSON.parse(fs.readFileSync(configPath, 'utf8'));
  const result = await scenarios[scenarioName](config);
  process.stdout.write(JSON.stringify(result));
}

main().catch((error) => {
  process.stderr.write(`${error?.stack || String(error)}\n`);
  process.stdout.write(JSON.stringify({
    driverError: {
      message: String(error?.message || error),
      code: error?.code || null,
      status: error?.status || 0,
    },
  }));
  process.exitCode = 1;
});
