// Test-only Node driver for profile 2.1 integration tests.
// Imports the actual remote/assets/api.js, domain.js and pairing.js from the
// snapshot directory supplied in MASACH_REMOTE_DIR, and talks only to the
// ephemeral loopback hub over HTTPS with the ephemeral test CA.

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

const { createApi, ApiError } = apiMod;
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
      details: error.details ?? null,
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
    etag: res.headers?.etag?.[0] ?? null,
    json: res.json,
  };
}

async function pairRole(api, jar, config, tv, requestedRole) {
  const createRes = await tvRequest(config, tv, 'POST', '/v1/tv/pairing-sessions', {
    protocolVersion: '1.0',
    requestedRole,
  });
  if (createRes.status !== 201) {
    throw new Error(`TV pairing session creation failed: ${createRes.status}`);
  }
  const pairingSession = createRes.json;
  const pending = await beginBrowserPairing(api, { code: pairingSession.code });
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
  if (decision.status !== 200) {
    throw new Error(`TV pairing decision failed: ${decision.status}`);
  }
  const polled = await api.pollPairingClaim(pending.claimId, pending.pollSecret);
  if (polled.status !== 'approved') throw new Error('browser pairing poll not approved');
  const session = await api.getSession();
  const devices = await api.listDevices();
  return {
    session: {
      protocolVersion: session.protocolVersion,
      grantCount: (session.grants || []).length,
      grants: (session.grants || []).map((g) => ({
        grantId: g.grantId,
        deviceId: g.deviceId,
        role: g.role,
        status: g.status,
      })),
      csrfLength: typeof session.csrfToken === 'string' ? session.csrfToken.length : 0,
    },
    rawSession: session,
    rawDevices: devices,
  };
}

function profileBody({
  order = [],
  hidden = [],
  roomName,
  selectionMode = 'selected',
  wallpaperId = 'default',
  motionEnabled = false,
  nickname = '',
}) {
  return {
    schemaVersion: 1,
    selectionMode,
    order,
    hidden,
    wallpaperId,
    motionEnabled,
    nickname,
    roomName,
  };
}

async function saveProfile(api, deviceId, body) {
  const currentRaw = await api.getProfile(deviceId);
  const current = domain.deriveProfileDocument(currentRaw);
  if (current.status !== 'valid') throw new Error('current profile invalid');
  const putRaw = await api.putProfile(deviceId, current.etag, body);
  return {
    currentRaw,
    currentDerived: current,
    putRaw,
    putDerived: domain.deriveProfileWriteResult(putRaw),
  };
}

function deriveProfile(api, deviceId) {
  return api.getProfile(deviceId).then((raw) => ({ raw, derived: domain.deriveProfileDocument(raw) }));
}

async function waitForDeviceProfileRevision(api, deviceId, expected, timeoutMs = 5000) {
  const started = Date.now();
  let last = null;
  while (Date.now() - started < timeoutMs) {
    try {
      const payload = await api.getDevice(deviceId);
      last = payload?.device?.state?.profileRevision ?? null;
      if (last === expected) return { ok: true, profileRevision: last };
    } catch {
      // retry while TV reconnects
    }
    await sleep(40);
  }
  return { ok: false, profileRevision: last };
}

async function waitForHubProfileRevision(api, deviceId, expected, timeoutMs = 1500) {
  const started = Date.now();
  let lastRevision = null;
  let lastRaw = null;
  let lastDerived = null;
  while (Date.now() - started < timeoutMs) {
    try {
      const raw = await api.getProfile(deviceId);
      const derived = domain.deriveProfileDocument(raw);
      lastRevision = derived.revision;
      lastRaw = raw;
      lastDerived = derived;
      if (derived.status === 'valid' && derived.revision === expected) {
        return { ok: true, revision: derived.revision, raw, derived };
      }
    } catch {
      // retry while hub reconciles the durable pending commit
    }
    await sleep(40);
  }
  return { ok: false, revision: lastRevision, raw: lastRaw, derived: lastDerived };
}

const scenarios = {
  async profile_continuity_edit(config) {
    const [tv1, tv2] = config.tvs;
    const owner = makeBrowser(config);
    const first = await pairRole(owner.api, owner.jar, config, tv1, 'room_owner');
    const cookie1 = owner.jar.header();
    const csrf1 = first.rawSession.csrfToken;
    const initial = await capture(() => deriveProfile(owner.api, tv1.deviceId));
    const body1 = profileBody({
      order: ['com.example.synthetic.settings', 'com.example.synthetic.player', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.player'],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: false,
      nickname: '',
    });
    const initialSave = await capture(() => saveProfile(owner.api, tv1.deviceId, body1));

    const second = await pairRole(owner.api, owner.jar, config, tv2, 'room_owner');
    const cookie2 = owner.jar.header();
    const csrf2 = second.rawSession.csrfToken;
    const oldCookieCheck = await rawGetWithCookie(config, cookie1, `/v1/devices/${tv1.deviceId}/profile`);
    const oldCsrfMutation = await rawBrowserRequest(
      owner.jar,
      first.rawSession,
      config,
      'PUT',
      `/v1/devices/${encodeURIComponent(tv1.deviceId)}/profile`,
      body1,
      { 'If-Match': '"masach-profile-v1:1:owner"' },
    );
    const body2 = profileBody({
      order: ['com.example.synthetic.maps', 'com.example.synthetic.music', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.gallery'],
      roomName: tv2.roomName,
      selectionMode: 'selected',
      motionEnabled: true,
      nickname: '',
    });
    const save2 = await capture(() => saveProfile(owner.api, tv2.deviceId, body2));
    const profilesAfterContinuity = await capture(async () => ({
      room1: await deriveProfile(owner.api, tv1.deviceId),
      room2: await deriveProfile(owner.api, tv2.deviceId),
    }));

    // A second independent owner session on room 1 for stale/concurrent saves.
    const other = makeBrowser(config);
    await pairRole(other.api, other.jar, config, tv1, 'room_owner');
    const aBefore = await owner.api.getProfile(tv1.deviceId);
    const bBefore = await other.api.getProfile(tv1.deviceId);
    const bodyA = profileBody({
      order: ['com.example.synthetic.gallery', 'com.example.synthetic.settings', 'com.example.synthetic.player'],
      hidden: [],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: false,
      nickname: 'owner A first',
    });
    const aSave = await capture(() => owner.api.putProfile(tv1.deviceId, aBefore.etag, bodyA));
    const bodyBStale = profileBody({
      order: ['com.example.synthetic.player'],
      hidden: [],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: false,
      nickname: 'stale B must not win',
    });
    const bStale = await capture(() => other.api.putProfile(tv1.deviceId, bBefore.etag, bodyBStale));
    const afterStale = await deriveProfile(owner.api, tv1.deviceId);
    const bFreshRaw = await other.api.getProfile(tv1.deviceId);
    const bodyBFresh = profileBody({
      order: ['com.example.synthetic.player', 'com.example.synthetic.settings', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.settings'],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: true,
      nickname: 'owner B fresh',
    });
    const bFresh = await capture(() => other.api.putProfile(tv1.deviceId, bFreshRaw.etag, bodyBFresh));

    const aNow = await owner.api.getProfile(tv1.deviceId);
    const bNow = await other.api.getProfile(tv1.deviceId);
    const bodyAConcurrent = profileBody({
      order: ['com.example.synthetic.settings', 'com.example.synthetic.gallery', 'com.example.synthetic.player'],
      hidden: ['com.example.synthetic.gallery'],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: false,
      nickname: 'concurrent A',
    });
    const bodyBConcurrent = profileBody({
      order: ['com.example.synthetic.gallery', 'com.example.synthetic.player', 'com.example.synthetic.settings'],
      hidden: ['com.example.synthetic.settings'],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: true,
      nickname: 'concurrent B',
    });
    const [concurrentA, concurrentB] = await Promise.all([
      capture(() => owner.api.putProfile(tv1.deviceId, aNow.etag, bodyAConcurrent)),
      capture(() => other.api.putProfile(tv1.deviceId, bNow.etag, bodyBConcurrent)),
    ]);
    const finalProfile = await deriveProfile(owner.api, tv1.deviceId);

    return {
      firstGrants: first.session.grants,
      cookieChanged: cookie1 !== cookie2,
      csrfChanged: csrf1 !== csrf2,
      csrfLengths: [first.session.csrfLength, second.session.csrfLength],
      sessionAfterSecond: second.session,
      initial,
      initialSave,
      oldCookieCheck,
      oldCsrfMutation: {
        status: oldCsrfMutation.status,
        code: oldCsrfMutation.json?.error?.code ?? null,
      },
      save2,
      profilesAfterContinuity,
      aBefore,
      bBefore,
      aSave,
      bStale,
      afterStale,
      bFreshRaw,
      bFresh,
      aNow,
      bNow,
      concurrentBodies: { a: bodyAConcurrent, b: bodyBConcurrent },
      concurrentA,
      concurrentB,
      finalProfile,
    };
  },

  async profile_copy_confirm_stale(config) {
    const [source, target] = config.tvs;
    const owner = makeBrowser(config);
    await pairRole(owner.api, owner.jar, config, source, 'room_owner');
    await pairRole(owner.api, owner.jar, config, target, 'room_owner');
    const session = await owner.api.getSession();

    const sourceBody = profileBody({
      order: ['com.example.synthetic.settings', 'com.example.synthetic.player', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.player'],
      roomName: source.roomName,
      selectionMode: 'all',
      wallpaperId: 'wallpaper_synthetic_01',
      motionEnabled: false,
      nickname: 'כינוי סודי',
    });
    const targetBody = profileBody({
      order: ['com.example.synthetic.maps', 'com.example.synthetic.music', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.gallery'],
      roomName: target.roomName,
      selectionMode: 'selected',
      wallpaperId: 'wallpaper_synthetic_02',
      motionEnabled: true,
      nickname: '',
    });
    const sourceSave = await capture(() => saveProfile(owner.api, source.deviceId, sourceBody));
    const targetSave = await capture(() => saveProfile(owner.api, target.deviceId, targetBody));

    const preview = await capture(async () => {
      const raw = await owner.api.previewProfileCopy(target.deviceId, {
        sourceDeviceId: source.deviceId,
        fields: ['order', 'hidden'],
      });
      return { raw, derived: domain.deriveProfileCopyPreview(raw) };
    });

    const invalidAttempts = {};
    if (preview.ok) {
      const baseCommit = {
        sourceDeviceId: source.deviceId,
        sourceEtag: preview.value.raw.sourceEtag,
        fields: ['order', 'hidden'],
        ifMatch: preview.value.raw.targetEtag,
      };
      invalidAttempts.emptyAck = await capture(() => owner.api.copyProfile(target.deviceId, {
        ...baseCommit, acknowledgedMissingPackageIds: [],
      }));
      invalidAttempts.extraAck = await capture(() => owner.api.copyProfile(target.deviceId, {
        ...baseCommit,
        acknowledgedMissingPackageIds: [
          ...preview.value.raw.missingFromTargetPackageIds,
          'com.example.synthetic.extra',
        ],
      }));
      const unconfirmedRaw = await rawBrowserRequest(
        owner.jar,
        session,
        config,
        'POST',
        `/v1/devices/${encodeURIComponent(target.deviceId)}/profile/copy`,
        {
          protocolVersion: '1.0',
          sourceDeviceId: source.deviceId,
          sourceEtag: preview.value.raw.sourceEtag,
          fields: ['order', 'hidden'],
          confirmed: false,
          acknowledgedMissingPackageIds: preview.value.raw.missingFromTargetPackageIds,
        },
        { 'If-Match': preview.value.raw.targetEtag },
      );
      invalidAttempts.unconfirmed = {
        status: unconfirmedRaw.status,
        code: unconfirmedRaw.json?.error?.code ?? null,
      };
    }

    const targetAfterInvalid = await deriveProfile(owner.api, target.deviceId);
    const targetStaleBody = profileBody({
      order: ['com.example.synthetic.music', 'com.example.synthetic.maps', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.gallery'],
      roomName: target.roomName,
      selectionMode: 'selected',
      wallpaperId: 'wallpaper_synthetic_02',
      motionEnabled: true,
      nickname: '',
    });
    const targetStaleSave = await capture(() => saveProfile(owner.api, target.deviceId, targetStaleBody));

    let targetConflict = null;
    let preview2 = null;
    if (preview.ok) {
      targetConflict = await capture(() => owner.api.copyProfile(target.deviceId, {
        sourceDeviceId: source.deviceId,
        sourceEtag: preview.value.raw.sourceEtag,
        fields: ['order', 'hidden'],
        acknowledgedMissingPackageIds: preview.value.raw.missingFromTargetPackageIds,
        ifMatch: preview.value.raw.targetEtag,
      }));
      preview2 = await capture(async () => {
        const raw = await owner.api.previewProfileCopy(target.deviceId, {
          sourceDeviceId: source.deviceId,
          fields: ['order', 'hidden'],
        });
        return { raw, derived: domain.deriveProfileCopyPreview(raw) };
      });
    }

    const sourceStaleBody = profileBody({
      order: ['com.example.synthetic.settings', 'com.example.synthetic.gallery', 'com.example.synthetic.player'],
      hidden: ['com.example.synthetic.player'],
      roomName: source.roomName,
      selectionMode: 'selected',
      wallpaperId: 'wallpaper_synthetic_01',
      motionEnabled: false,
      nickname: 'כינוי סודי',
    });
    const sourceStaleSave = await capture(() => saveProfile(owner.api, source.deviceId, sourceStaleBody));
    let sourceConflict = null;
    let preview3 = null;
    if (preview2?.ok) {
      sourceConflict = await capture(() => owner.api.copyProfile(target.deviceId, {
        sourceDeviceId: source.deviceId,
        sourceEtag: preview2.value.raw.sourceEtag,
        fields: ['order', 'hidden'],
        acknowledgedMissingPackageIds: preview2.value.raw.missingFromTargetPackageIds,
        ifMatch: preview2.value.raw.targetEtag,
      }));
      preview3 = await capture(async () => {
        const raw = await owner.api.previewProfileCopy(target.deviceId, {
          sourceDeviceId: source.deviceId,
          fields: ['order', 'hidden'],
        });
        return { raw, derived: domain.deriveProfileCopyPreview(raw) };
      });
    }

    const targetBeforeValid = await deriveProfile(owner.api, target.deviceId);
    let validCopy = null;
    if (preview3?.ok) {
      const reversedAck = [...preview3.value.raw.missingFromTargetPackageIds].reverse();
      validCopy = await capture(async () => {
        const raw = await owner.api.copyProfile(target.deviceId, {
          sourceDeviceId: source.deviceId,
          sourceEtag: preview3.value.raw.sourceEtag,
          fields: ['order', 'hidden'],
          acknowledgedMissingPackageIds: reversedAck,
          ifMatch: preview3.value.raw.targetEtag,
        });
        return { raw, derived: domain.deriveProfileCopyResult(raw), reversedAck };
      });
    }
    const targetAfterValid = await deriveProfile(owner.api, target.deviceId);
    const sourceAfterValid = await deriveProfile(owner.api, source.deviceId);

    return {
      sourceSave,
      targetSave,
      preview,
      invalidAttempts,
      targetAfterInvalid,
      targetStaleSave,
      targetConflict,
      preview2,
      sourceStaleSave,
      sourceConflict,
      preview3,
      targetBeforeValid,
      validCopy,
      targetAfterValid,
      sourceAfterValid,
    };
  },

  async profile_copy_p4_boundaries(config) {
    const [source, target] = config.tvs;
    const owner = makeBrowser(config);
    await pairRole(owner.api, owner.jar, config, source, 'room_owner');
    await pairRole(owner.api, owner.jar, config, target, 'room_owner');
    const session = await owner.api.getSession();

    const sourceBody = profileBody({
      order: ['com.example.synthetic.settings', 'com.example.synthetic.player', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.player', 'com.example.synthetic.gallery'],
      roomName: 'חדר מקור סודי',
      selectionMode: 'all',
      wallpaperId: 'wallpaper_synthetic_01',
      motionEnabled: false,
      nickname: 'כינוי סודי',
    });
    const targetBody = profileBody({
      order: ['com.example.synthetic.maps', 'com.example.synthetic.music', 'com.example.synthetic.gallery'],
      hidden: [],
      roomName: 'חדר יעד',
      selectionMode: 'selected',
      wallpaperId: 'wallpaper_synthetic_02',
      motionEnabled: true,
      nickname: 'כינוי יעד',
    });
    const sourceSave = await capture(() => saveProfile(owner.api, source.deviceId, sourceBody));
    const targetSave = await capture(() => saveProfile(owner.api, target.deviceId, targetBody));

    const defaultPreview = await capture(async () => {
      const raw = await owner.api.previewProfileCopy(target.deviceId, {
        sourceDeviceId: source.deviceId,
        fields: ['order', 'hidden'],
      });
      return { raw, derived: domain.deriveProfileCopyPreview(raw) };
    });

    const forbiddenFields = [
      ['order', 'keys'],
      ['roomName', 'history'],
      ['nickname', 'password'],
      ['wallpaperId', 'privateImages'],
      ['selectionMode', 'sessionToken'],
      ['order', 'order'],
    ];
    const forbiddenPreviewAttempts = [];
    for (const fields of forbiddenFields) {
      const res = await capture(() => owner.api.previewProfileCopy(target.deviceId, {
        sourceDeviceId: source.deviceId,
        fields,
      }));
      forbiddenPreviewAttempts.push({ fields, res });
    }
    const extraPreviewRaw = await rawBrowserRequest(
      owner.jar,
      session,
      config,
      'POST',
      `/v1/devices/${encodeURIComponent(target.deviceId)}/profile/copy-preview`,
      {
        protocolVersion: '1.0',
        sourceDeviceId: source.deviceId,
        fields: ['order'],
        includeHistory: true,
      },
    );
    const forbiddenCopyFieldsRaw = await rawBrowserRequest(
      owner.jar,
      session,
      config,
      'POST',
      `/v1/devices/${encodeURIComponent(target.deviceId)}/profile/copy`,
      {
        protocolVersion: '1.0',
        sourceDeviceId: source.deviceId,
        sourceEtag: '"masach-profile-v1:1:owner"',
        fields: ['order', 'history'],
        confirmed: true,
        acknowledgedMissingPackageIds: [],
      },
      { 'If-Match': '"masach-profile-v1:1:owner"' },
    );
    const extraCopyRaw = await rawBrowserRequest(
      owner.jar,
      session,
      config,
      'POST',
      `/v1/devices/${encodeURIComponent(target.deviceId)}/profile/copy`,
      {
        protocolVersion: '1.0',
        sourceDeviceId: source.deviceId,
        sourceEtag: '"masach-profile-v1:1:owner"',
        fields: ['order'],
        confirmed: true,
        acknowledgedMissingPackageIds: [],
        includePersonal: true,
      },
      { 'If-Match': '"masach-profile-v1:1:owner"' },
    );
    const sourceAfterRejected = await deriveProfile(owner.api, source.deviceId);
    const targetAfterRejected = await deriveProfile(owner.api, target.deviceId);

    const explicitPreview = await capture(async () => {
      const raw = await owner.api.previewProfileCopy(target.deviceId, {
        sourceDeviceId: source.deviceId,
        fields: ['roomName', 'nickname', 'wallpaperId'],
      });
      return { raw, derived: domain.deriveProfileCopyPreview(raw) };
    });
    let explicitCommit = null;
    if (explicitPreview.ok) {
      explicitCommit = await capture(async () => {
        const raw = await owner.api.copyProfile(target.deviceId, {
          sourceDeviceId: source.deviceId,
          sourceEtag: explicitPreview.value.raw.sourceEtag,
          fields: ['roomName', 'nickname', 'wallpaperId'],
          acknowledgedMissingPackageIds: explicitPreview.value.raw.missingFromTargetPackageIds,
          ifMatch: explicitPreview.value.raw.targetEtag,
        });
        return { raw, derived: domain.deriveProfileCopyResult(raw) };
      });
    }
    const sourceAfterExplicit = await deriveProfile(owner.api, source.deviceId);
    const targetAfterExplicit = await deriveProfile(owner.api, target.deviceId);

    return {
      sourceSave,
      targetSave,
      defaultPreview,
      forbiddenPreviewAttempts,
      extraPreview: {
        status: extraPreviewRaw.status,
        code: extraPreviewRaw.json?.error?.code ?? null,
      },
      forbiddenCopyFields: {
        status: forbiddenCopyFieldsRaw.status,
        code: forbiddenCopyFieldsRaw.json?.error?.code ?? null,
      },
      extraCopy: {
        status: extraCopyRaw.status,
        code: extraCopyRaw.json?.error?.code ?? null,
      },
      sourceAfterRejected,
      targetAfterRejected,
      explicitPreview,
      explicitCommit,
      sourceAfterExplicit,
      targetAfterExplicit,
      sourceBody,
      targetBody,
    };
  },

  async profile_roles_isolation(config) {
    const [tv1, tv2] = config.tvs;
    const owner = makeBrowser(config);
    await pairRole(owner.api, owner.jar, config, tv1, 'room_owner');
    await pairRole(owner.api, owner.jar, config, tv2, 'room_owner');

    const tv1Body = profileBody({
      order: ['com.example.synthetic.player', 'com.example.synthetic.settings', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.gallery'],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      wallpaperId: 'default',
      motionEnabled: false,
      nickname: 'כינוי סודי',
    });
    const tv2Body = profileBody({
      order: ['com.example.synthetic.maps', 'com.example.synthetic.music', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.maps'],
      roomName: tv2.roomName,
      selectionMode: 'selected',
      wallpaperId: 'default',
      motionEnabled: false,
      nickname: '',
    });
    const save1 = await capture(() => saveProfile(owner.api, tv1.deviceId, tv1Body));
    const save2 = await capture(() => saveProfile(owner.api, tv2.deviceId, tv2Body));

    const family = makeBrowser(config);
    const familyPair = await pairRole(family.api, family.jar, config, tv1, 'family_remote');
    const familyCookie = family.jar.header();
    const familySession = familyPair.rawSession;
    const guest = makeBrowser(config);
    const guestPair = await pairRole(guest.api, guest.jar, config, tv2, 'guest_share');
    const guestCookie = guest.jar.header();
    const guestSession = guestPair.rawSession;

    const familyRawProfile = await rawGetWithCookie(
      config, familyCookie, `/v1/devices/${encodeURIComponent(tv1.deviceId)}/profile`,
    );
    const familyProfile = await capture(() => family.api.getProfile(tv1.deviceId));
    const familyVisibleApps = familyProfile.ok ? domain.appsFromProfile(familyProfile.value) : [];
    const familyWriteBody = profileBody({
      order: ['com.example.synthetic.player'],
      hidden: [],
      roomName: tv1.roomName,
      nickname: '',
    });
    const familyPut = await capture(() => family.api.putProfile(
      tv1.deviceId, familyRawProfile.etag || '"masach-profile-v1:1:owner"', familyWriteBody,
    ));
    const familyPreviewOwnTarget = await capture(() => family.api.previewProfileCopy(tv1.deviceId, {
      sourceDeviceId: tv2.deviceId,
      fields: ['order'],
    }));
    const familyPreviewForeignTarget = await capture(() => family.api.previewProfileCopy(tv2.deviceId, {
      sourceDeviceId: tv1.deviceId,
      fields: ['order'],
    }));
    const familyCopyOwnTarget = await capture(() => family.api.copyProfile(tv1.deviceId, {
      sourceDeviceId: tv2.deviceId,
      sourceEtag: '"masach-profile-v1:1:owner"',
      fields: ['order'],
      acknowledgedMissingPackageIds: [],
      ifMatch: '"masach-profile-v1:1:owner"',
    }));
    const familyForeignGet = await rawGetWithCookie(
      config, familyCookie, `/v1/devices/${encodeURIComponent(tv2.deviceId)}/profile`,
    );
    const familyUnknownGet = await rawGetWithCookie(
      config, familyCookie, '/v1/devices/dev_0000000000000000/profile',
    );

    const guestOwnGet = await capture(() => guest.api.getProfile(tv2.deviceId));
    const guestOwnPut = await capture(() => guest.api.putProfile(
      tv2.deviceId, '"masach-profile-v1:1:owner"', tv2Body,
    ));
    const guestPreviewOwnTarget = await capture(() => guest.api.previewProfileCopy(tv2.deviceId, {
      sourceDeviceId: tv1.deviceId,
      fields: ['order'],
    }));
    const guestCopyOwnTarget = await capture(() => guest.api.copyProfile(tv2.deviceId, {
      sourceDeviceId: tv1.deviceId,
      sourceEtag: '"masach-profile-v1:1:owner"',
      fields: ['order'],
      acknowledgedMissingPackageIds: [],
      ifMatch: '"masach-profile-v1:1:owner"',
    }));
    const guestForeignGet = await rawGetWithCookie(
      config, guestCookie, `/v1/devices/${encodeURIComponent(tv1.deviceId)}/profile`,
    );
    const guestUnknownGet = await rawGetWithCookie(
      config, guestCookie, '/v1/devices/dev_0000000000000000/profile',
    );

    // Same browser session holds a family grant on room 1 and owner on room 2.
    // Copy still must require owner on both source and target.
    const mixed = makeBrowser(config);
    const mixedFamily = await pairRole(mixed.api, mixed.jar, config, tv1, 'family_remote');
    const mixedOwner = await pairRole(mixed.api, mixed.jar, config, tv2, 'room_owner');
    const mixedSession = mixedOwner.rawSession;
    const mixedPreviewFamilySource = await capture(() => mixed.api.previewProfileCopy(tv2.deviceId, {
      sourceDeviceId: tv1.deviceId,
      fields: ['order'],
    }));
    const mixedPreviewFamilyTarget = await capture(() => mixed.api.previewProfileCopy(tv1.deviceId, {
      sourceDeviceId: tv2.deviceId,
      fields: ['order'],
    }));

    // Owner edit after family read: family sees new revision and filtered hidden.
    const ownerBeforeEdit = await owner.api.getProfile(tv1.deviceId);
    const ownerEditBody = profileBody({
      order: ['com.example.synthetic.player', 'com.example.synthetic.settings', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.player'],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      wallpaperId: 'default',
      motionEnabled: false,
      nickname: 'כינוי סודי',
    });
    const ownerEdit = await capture(() => owner.api.putProfile(tv1.deviceId, ownerBeforeEdit.etag, ownerEditBody));
    const familyAfterEdit = await rawGetWithCookie(
      config, familyCookie, `/v1/devices/${encodeURIComponent(tv1.deviceId)}/profile`,
    );
    const familyAfterEditPut = await capture(() => family.api.putProfile(
      tv1.deviceId, familyAfterEdit.etag || '"masach-profile-v1:2:family"', ownerEditBody,
    ));

    return {
      save1,
      save2,
      familySession: familySession.grants,
      guestSession: guestSession.grants,
      mixedSession: mixedSession.grants,
      familyRawProfile,
      familyProfile,
      familyVisibleApps,
      familyPut,
      familyPreviewOwnTarget,
      familyPreviewForeignTarget,
      familyCopyOwnTarget,
      familyForeignGet,
      familyUnknownGet,
      guestOwnGet,
      guestOwnPut,
      guestPreviewOwnTarget,
      guestCopyOwnTarget,
      guestForeignGet,
      guestUnknownGet,
      mixedPairGrants: [mixedFamily.session.grants, mixedOwner.session.grants],
      mixedPreviewFamilySource,
      mixedPreviewFamilyTarget,
      ownerEdit,
      familyAfterEdit,
      familyAfterEditPut,
    };
  },

  async profile_drop_put(config) {
    const [tv1, tv2] = config.tvs;
    const owner = makeBrowser(config);
    await pairRole(owner.api, owner.jar, config, tv1, 'room_owner');
    await pairRole(owner.api, owner.jar, config, tv2, 'room_owner');
    const before = await deriveProfile(owner.api, tv1.deviceId);
    const before2 = await deriveProfile(owner.api, tv2.deviceId);
    const firstBody = profileBody({
      order: ['com.example.synthetic.player', 'com.example.synthetic.settings'],
      hidden: ['com.example.synthetic.player'],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: false,
      nickname: 'applied on TV before drop',
    });
    const firstPut = await capture(() => owner.api.putProfile(tv1.deviceId, before.raw.etag, firstBody));
    const waitReconnect = await waitForDeviceProfileRevision(owner.api, tv1.deviceId, 1);
    const hubRecovery = await waitForHubProfileRevision(owner.api, tv1.deviceId, 1);
    const hubProfileAfter = await deriveProfile(owner.api, tv1.deviceId);
    const retryBody = profileBody({
      order: ['com.example.synthetic.gallery'],
      hidden: [],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: false,
      nickname: 'retry must not overwrite',
    });
    const retryPut = await capture(() => owner.api.putProfile(tv1.deviceId, before.raw.etag, retryBody));
    const afterRecoveryBody = profileBody({
      order: ['com.example.synthetic.gallery', 'com.example.synthetic.settings'],
      hidden: [],
      roomName: tv1.roomName,
      selectionMode: 'selected',
      motionEnabled: false,
      nickname: 'fresh after recovery',
    });
    const postRecoverySave = await capture(() => saveProfile(owner.api, tv1.deviceId, afterRecoveryBody));
    const hubFinal = await deriveProfile(owner.api, tv1.deviceId);
    const tv2Body = profileBody({
      order: ['com.example.synthetic.gallery', 'com.example.synthetic.music'],
      hidden: [],
      roomName: tv2.roomName,
      selectionMode: 'selected',
      motionEnabled: true,
      nickname: 'other room unaffected',
    });
    const tv2Save = await capture(() => saveProfile(owner.api, tv2.deviceId, tv2Body));
    return {
      before,
      before2,
      firstPut,
      waitReconnect,
      hubRecovery,
      hubProfileAfter,
      retryPut,
      postRecoverySave,
      hubFinal,
      tv2Save,
      firstBody,
      retryBody,
      afterRecoveryBody,
    };
  },

  async profile_drop_copy(config) {
    const [source, target] = config.tvs;
    const owner = makeBrowser(config);
    await pairRole(owner.api, owner.jar, config, source, 'room_owner');
    await pairRole(owner.api, owner.jar, config, target, 'room_owner');
    const sourceBody = profileBody({
      order: ['com.example.synthetic.settings', 'com.example.synthetic.player', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.player'],
      roomName: source.roomName,
      selectionMode: 'selected',
      wallpaperId: 'wallpaper_synthetic_01',
      motionEnabled: false,
      nickname: 'source secret',
    });
    const targetBody = profileBody({
      order: ['com.example.synthetic.maps', 'com.example.synthetic.music', 'com.example.synthetic.gallery'],
      hidden: ['com.example.synthetic.gallery'],
      roomName: target.roomName,
      selectionMode: 'selected',
      wallpaperId: 'wallpaper_synthetic_02',
      motionEnabled: true,
      nickname: '',
    });
    const sourceSave = await capture(() => saveProfile(owner.api, source.deviceId, sourceBody));
    const targetSave = await capture(() => saveProfile(owner.api, target.deviceId, targetBody));
    const preview = await capture(async () => {
      const raw = await owner.api.previewProfileCopy(target.deviceId, {
        sourceDeviceId: source.deviceId,
        fields: ['order'],
      });
      return { raw, derived: domain.deriveProfileCopyPreview(raw) };
    });
    let firstCopy = null;
    if (preview.ok) {
      firstCopy = await capture(() => owner.api.copyProfile(target.deviceId, {
        sourceDeviceId: source.deviceId,
        sourceEtag: preview.value.raw.sourceEtag,
        fields: ['order'],
        acknowledgedMissingPackageIds: preview.value.raw.missingFromTargetPackageIds,
        ifMatch: preview.value.raw.targetEtag,
      }));
    }
    const waitReconnect = await waitForDeviceProfileRevision(owner.api, target.deviceId, 2);
    const hubRecovery = await waitForHubProfileRevision(owner.api, target.deviceId, 2);
    const targetHubAfter = await deriveProfile(owner.api, target.deviceId);
    const sourceHubAfter = await deriveProfile(owner.api, source.deviceId);
    let retryCopy = null;
    let secondPreview = null;
    if (preview.ok) {
      secondPreview = await capture(async () => {
        const raw = await owner.api.previewProfileCopy(target.deviceId, {
          sourceDeviceId: source.deviceId,
          fields: ['order'],
        });
        return { raw, derived: domain.deriveProfileCopyPreview(raw) };
      });
      retryCopy = await capture(() => owner.api.copyProfile(target.deviceId, {
        sourceDeviceId: source.deviceId,
        sourceEtag: preview.value.raw.sourceEtag,
        fields: ['order'],
        acknowledgedMissingPackageIds: preview.value.raw.missingFromTargetPackageIds,
        ifMatch: preview.value.raw.targetEtag,
      }));
    }
    const postRecoverySave = await capture(() => saveProfile(owner.api, target.deviceId, profileBody({
      order: targetBody.order,
      hidden: targetBody.hidden,
      roomName: target.roomName,
      selectionMode: targetBody.selectionMode,
      wallpaperId: targetBody.wallpaperId,
      motionEnabled: targetBody.motionEnabled,
      nickname: 'fresh after copy recovery',
    })));
    const targetFinal = await deriveProfile(owner.api, target.deviceId);
    return {
      sourceSave,
      targetSave,
      preview,
      firstCopy,
      waitReconnect,
      hubRecovery,
      targetHubAfter,
      sourceHubAfter,
      secondPreview,
      retryCopy,
      postRecoverySave,
      targetFinal,
    };
  },
};

async function main() {
  const [scenarioName, configPath] = process.argv.slice(2);
  if (!scenarioName || !scenarios[scenarioName] || !configPath) {
    throw new Error(`usage: profile_driver.mjs <scenario> <config.json>`);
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
