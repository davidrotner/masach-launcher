import test from 'node:test';
import assert from 'node:assert/strict';
import { createApi, ApiError, newRequestId } from '../assets/api.js';

function makeResponse(status, payload, headers = {}) {
  const text = payload === undefined ? '' : typeof payload === 'string' ? payload : JSON.stringify(payload);
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(headers),
    text: async () => text,
  };
}

function sessionPayload(extra = {}) {
  return {
    protocolVersion: '1.0',
    session: {
      createdAt: '2026-12-16T10:00:00Z',
      lastActivityAt: '2026-12-16T10:00:00Z',
      idleExpiresAt: '2026-12-16T10:30:00Z',
      absoluteExpiresAt: '2026-12-16T22:00:00Z',
      renewalRequiresLocalApproval: true,
    },
    csrfToken: 'synthetic-csrf-token-value-0001',
    grants: [],
    ...extra,
  };
}

test('GET /v1/session stores CSRF only in memory and sends strict fetch options', async () => {
  const calls = [];
  const api = createApi({
    baseUrl: 'https://hub.example.com',
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      return makeResponse(200, sessionPayload());
    },
  });
  const session = await api.getSession();
  assert.equal(session.csrfToken, 'synthetic-csrf-token-value-0001');
  assert.equal(api.hasCsrfToken, true);
  assert.equal(calls.length, 1);
  const { url, init } = calls[0];
  assert.equal(url, 'https://hub.example.com/v1/session');
  assert.equal(init.credentials, 'same-origin');
  assert.equal(init.cache, 'no-store');
  assert.equal(init.mode, 'same-origin');
  assert.equal(init.referrer, undefined);
  assert.equal(init.redirect, 'error');
  assert.equal(init.referrerPolicy, 'strict-origin');
  assert.equal(init.headers.Accept, 'application/json');
  assert.equal(init.headers['X-Masach-CSRF'], undefined);
  assert.equal(init.headers.Authorization, undefined);
});

test('writes require CSRF header and JSON body; DELETE has no body', async () => {
  const calls = [];
  const api = createApi({
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (url === '/v1/session') return makeResponse(200, sessionPayload());
      return makeResponse(202, { protocolVersion: '1.0', status: 'accepted' });
    },
  });
  await assert.rejects(
    () => api.revokeGrant('dev_1', 'grant_1'),
    (err) => err instanceof ApiError && err.code === 'csrf_missing',
  );
  await api.getSession();
  await api.submitCommand('dev_1', { requestId: 'cmd_synthetic_0001', action: 'nav.left', params: {} });
  const submit = calls[1];
  assert.equal(submit.url, '/v1/devices/dev_1/commands');
  assert.equal(submit.init.method, 'POST');
  assert.equal(submit.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.equal(submit.init.headers['Content-Type'], 'application/json');
  const body = JSON.parse(submit.init.body);
  assert.deepEqual(body, {
    protocolVersion: '1.0',
    requestId: 'cmd_synthetic_0001',
    action: 'nav.left',
    params: {},
  });

  await api.submitUpdateCommand('dev_1', { requestId: 'upd_synthetic_0001', action: 'setMode', mode: 'check_notify' });
  const updateCall = calls[2];
  assert.deepEqual(JSON.parse(updateCall.init.body), {
    protocolVersion: '1.0',
    requestId: 'upd_synthetic_0001',
    action: 'setMode',
    mode: 'check_notify',
  });

  await api.revokeGrant('dev_1', 'grant_synthetic_0001');
  const del = calls[3];
  assert.equal(del.init.method, 'DELETE');
  assert.equal(del.init.body, undefined);
  assert.equal(del.init.headers['Content-Type'], undefined);
  assert.equal(del.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');

  await api.getAppCatalog('dev/1');
  const catalogCall = calls[4];
  assert.equal(catalogCall.url, '/v1/devices/dev%2F1/apps');
  assert.equal(catalogCall.init.method, 'GET');
  assert.equal(catalogCall.init.cache, 'no-store');
  assert.equal(catalogCall.init.credentials, 'same-origin');
  assert.equal(catalogCall.init.headers['X-Masach-CSRF'], undefined);
});

test('unauthenticated pairing calls never trigger onUnauthorized and use protocol 1.0', async () => {
  const calls = [];
  let unauthorizedCalls = 0;
  const api = createApi({
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      return makeResponse(400, {
        error: {
          code: 'pairing_failed',
          message: 'שגיאה סינתטית',
          supportCode: 'SUP-TEST01',
          retryable: false,
        },
      });
    },
    onUnauthorized: () => { unauthorizedCalls += 1; },
  });
  await assert.rejects(() => api.createChallenge('browser_claim'), (err) => {
    assert.equal(err.code, 'pairing_failed');
    assert.equal(err.status, 400);
    assert.equal(err.supportCode, 'SUP-TEST01');
    assert.equal(JSON.stringify(err).includes('synthetic'), false);
    return true;
  });
  assert.equal(JSON.parse(calls[0].init.body).purpose, 'browser_claim');
  assert.equal(JSON.parse(calls[0].init.body).protocolVersion, '1.0');
  await assert.rejects(() => api.pollPairingClaim('claim_1', 'poll-secret-synthetic-0001'));
  assert.equal(unauthorizedCalls, 0);
});

test('authenticated 401 clears memory CSRF and calls onUnauthorized', async () => {
  let unauthorized = 0;
  const api = createApi({
    fetchImpl: async (url) => {
      if (url === '/v1/session') return makeResponse(200, sessionPayload());
      return makeResponse(401, {
        error: { code: 'session_expired', message: 'פג תוקף', supportCode: 'SUP-EXP001', retryable: false },
      });
    },
    onUnauthorized: () => { unauthorized += 1; },
  });
  await api.getSession();
  await assert.rejects(() => api.listDevices(), (err) => err.code === 'session_expired');
  assert.equal(unauthorized, 1);
  assert.equal(api.hasCsrfToken, false);
});

test('network errors and invalid responses are typed without leaking server body', async () => {
  const api = createApi({
    fetchImpl: async () => { throw new Error('socket contains sensitive value'); },
  });
  await assert.rejects(() => api.listDevices(), (err) => {
    assert.equal(err.code, 'network');
    assert.equal(JSON.stringify(err).includes('sensitive'), false);
    return true;
  });
  const badJsonApi = createApi({
    fetchImpl: async () => makeResponse(200, 'not json'),
  });
  await assert.rejects(() => badJsonApi.getSession(), (err) => err.code === 'invalid_response');
  const invalidShapeApi = createApi({
    fetchImpl: async () => makeResponse(200, { csrfToken: 'short', grants: [] }),
  });
  await assert.rejects(() => invalidShapeApi.getSession(), (err) => err.code === 'invalid_response');
});

test('multi-room session keeps CSRF in memory and rotates to the latest session token', async () => {
  const calls = [];
  const grantOne = { grantId: 'grant_room1', deviceId: 'dev_room1', role: 'room_owner' };
  const grantTwo = { grantId: 'grant_room2', deviceId: 'dev_room2', role: 'family_remote' };
  const api = createApi({
    baseUrl: 'https://hub.example.com',
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (url.endsWith('/v1/session')) {
        return makeResponse(200, sessionPayload({
          csrfToken: calls.length === 1
            ? 'synthetic-csrf-token-first-0001'
            : 'synthetic-csrf-token-rotated-0002',
          grants: [grantOne, grantTwo],
        }));
      }
      return makeResponse(202, { protocolVersion: '1.0', status: 'accepted' });
    },
  });
  const first = await api.getSession();
  assert.equal(first.grants.length, 2);
  assert.equal(first.csrfToken, 'synthetic-csrf-token-first-0001');
  const rotated = await api.getSession();
  assert.equal(rotated.grants.length, 2);
  assert.equal(rotated.csrfToken, 'synthetic-csrf-token-rotated-0002');
  await api.submitCommand('dev_room2', { requestId: 'cmd_rotated_0001', action: 'nav.left', params: {} });
  const submit = calls[2];
  assert.equal(submit.url, 'https://hub.example.com/v1/devices/dev_room2/commands');
  assert.equal(submit.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-rotated-0002');
  assert.equal(JSON.stringify(calls).includes('localStorage'), false);
});

test('rate limit retry-after header is parsed and capped safely', async () => {
  const api = createApi({
    fetchImpl: async () => makeResponse(429, {
      error: { code: 'rate_limited', message: 'יותר מדי', supportCode: 'SUP-RATE01', retryable: true },
    }, { 'Retry-After': '45' }),
  });
  await assert.rejects(() => api.createChallenge('browser_claim'), (err) => {
    assert.equal(err.code, 'rate_limited');
    assert.equal(err.retryAfter, 45);
    return true;
  });
});

test('DELETE /v1/session logout sends CSRF, clears memory token, aborts pending requests and discards stale responses', async () => {
  const calls = [];
  let releasePending = null;
  const api = createApi({
    baseUrl: 'https://hub.example.com',
    fetchImpl: (url, init) => {
      calls.push({ url, init });
      if (url === 'https://hub.example.com/v1/session' && init.method === 'GET') {
        return Promise.resolve(makeResponse(200, sessionPayload()));
      }
      if (url === 'https://hub.example.com/v1/session' && init.method === 'DELETE') {
        return Promise.resolve(makeResponse(200, { protocolVersion: '1.0', status: 'logged_out' }));
      }
      if (url === 'https://hub.example.com/v1/devices') {
        return new Promise((resolve) => {
          releasePending = () => resolve(makeResponse(200, { protocolVersion: '1.0', devices: [] }));
        });
      }
      throw new Error('unexpected request');
    },
  });
  await api.getSession();
  const pending = api.listDevices();
  const pendingCall = calls[1];
  assert.equal(pendingCall.url, 'https://hub.example.com/v1/devices');
  assert.equal(pendingCall.init.signal.aborted, false);
  const logoutResult = await api.logout();
  assert.deepEqual(logoutResult, { protocolVersion: '1.0', status: 'logged_out' });
  const logoutCall = calls[2];
  assert.equal(logoutCall.url, 'https://hub.example.com/v1/session');
  assert.equal(logoutCall.init.method, 'DELETE');
  assert.equal(logoutCall.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.equal(logoutCall.init.headers['Content-Type'], undefined);
  assert.equal(logoutCall.init.body, undefined);
  assert.equal(logoutCall.init.credentials, 'same-origin');
  assert.equal(logoutCall.init.cache, 'no-store');
  assert.equal(calls.filter((c) => c.init.method === 'DELETE' && c.url.includes('/grants/')).length, 0);
  assert.equal(api.hasCsrfToken, false);
  assert.equal(pendingCall.init.signal.aborted, true);
  releasePending();
  await assert.rejects(() => pending, (err) => err instanceof ApiError && err.code === 'stale_request');
});

test('stale session responses after clearSession are rejected and never restore CSRF', async () => {
  let resolveSession = null;
  const api = createApi({
    fetchImpl: () => new Promise((resolve) => { resolveSession = resolve; }),
  });
  const late = api.getSession();
  api.clearSession();
  resolveSession(makeResponse(200, sessionPayload()));
  await assert.rejects(() => late, (err) => err instanceof ApiError && err.code === 'stale_request');
  assert.equal(api.hasCsrfToken, false);
});

test('logout network failure is truthful and keeps the in-memory session for retry', async () => {
  let calls = 0;
  const api = createApi({
    fetchImpl: async (url, init) => {
      calls += 1;
      if (init.method === 'GET' && url === '/v1/session') return makeResponse(200, sessionPayload());
      throw new TypeError('socket contains sensitive value');
    },
  });
  await api.getSession();
  await assert.rejects(() => api.logout(), (err) => {
    assert.equal(err.code, 'network');
    assert.equal(err.status, 0);
    assert.equal(err.retryable, true);
    assert.equal(JSON.stringify(err).includes('sensitive'), false);
    return true;
  });
  assert.equal(api.hasCsrfToken, true);
  assert.equal(calls, 2);
});

test('logout error responses are surfaced; 403 keeps CSRF and 401 clears it via onUnauthorized', async () => {
  const calls = [];
  let unauthorized = 0;
  let responseStatus = 403;
  let responseBody = {
    error: { code: 'csrf_invalid', message: 'אסימון שגוי', supportCode: 'SUP-CSRF01', retryable: false },
  };
  const api = createApi({
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (init.method === 'GET') return makeResponse(200, sessionPayload());
      return makeResponse(responseStatus, responseBody);
    },
    onUnauthorized: () => { unauthorized += 1; },
  });
  await api.getSession();
  await assert.rejects(() => api.logout(), (err) => err.code === 'csrf_invalid' && err.status === 403);
  assert.equal(api.hasCsrfToken, true);
  assert.equal(unauthorized, 0);
  responseStatus = 401;
  responseBody = {
    error: { code: 'session_expired', message: 'פג תוקף', supportCode: 'SUP-EXP002', retryable: false },
  };
  await assert.rejects(() => api.logout(), (err) => err.code === 'session_expired' && err.status === 401);
  assert.equal(api.hasCsrfToken, false);
  assert.equal(unauthorized, 1);
});

test('logout rejects an invalid success body instead of pretending it signed out', async () => {
  const api = createApi({
    fetchImpl: async (url, init) => {
      if (init.method === 'GET') return makeResponse(200, sessionPayload());
      return makeResponse(200, { protocolVersion: '1.0', status: 'active' });
    },
  });
  await api.getSession();
  await assert.rejects(() => api.logout(), (err) => err.code === 'invalid_response');
  assert.equal(api.hasCsrfToken, true);
});

test('request IDs fit the contract pattern and are unique', () => {
  const a = newRequestId('cmd');
  const b = newRequestId('upd');
  assert.match(a, /^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$/);
  assert.match(b, /^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$/);
  assert.notEqual(a, b);
  assert.ok(a.startsWith('cmd_'));
  assert.ok(newRequestId('bad prefix!').startsWith('req_'));
});

test('profile PUT carries If-Match and CSRF; copy preview/commit send explicit confirmation bodies', async () => {
  const calls = [];
  const api = createApi({
    baseUrl: 'https://hub.example.com',
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (url === 'https://hub.example.com/v1/session') return makeResponse(200, sessionPayload());
      return makeResponse(200, {
        protocolVersion: '1.0',
        deviceId: 'dev_1',
        applied: true,
        revision: 18,
        etag: '"masach-profile-v1:18:owner"',
      });
    },
  });
  await api.getSession();
  const body = {
    schemaVersion: 1,
    selectionMode: 'selected',
    order: ['com.example.synthetic.player'],
    hidden: [],
    wallpaperId: 'wallpaper_synthetic_01',
    motionEnabled: false,
    nickname: 'כינוי',
    roomName: 'סלון',
  };
  await api.putProfile('dev/1', '"masach-profile-v1:17:owner"', body);
  const put = calls[1];
  assert.equal(put.url, 'https://hub.example.com/v1/devices/dev%2F1/profile');
  assert.equal(put.init.method, 'PUT');
  assert.equal(put.init.headers['If-Match'], '"masach-profile-v1:17:owner"');
  assert.equal(put.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.equal(put.init.headers['Content-Type'], 'application/json');
  assert.deepEqual(JSON.parse(put.init.body), body);
  assert.equal(put.init.cache, 'no-store');
  assert.equal(put.init.credentials, 'same-origin');

  await api.previewProfileCopy('dev/2', {
    sourceDeviceId: 'dev_1',
    fields: ['order', 'hidden'],
  });
  const preview = calls[2];
  assert.equal(preview.url, 'https://hub.example.com/v1/devices/dev%2F2/profile/copy-preview');
  assert.equal(preview.init.method, 'POST');
  assert.equal(preview.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.equal(preview.init.headers['If-Match'], undefined);
  assert.deepEqual(JSON.parse(preview.init.body), {
    protocolVersion: '1.0',
    sourceDeviceId: 'dev_1',
    fields: ['order', 'hidden'],
  });

  await api.copyProfile('dev/2', {
    sourceDeviceId: 'dev_1',
    sourceEtag: '"masach-profile-v1:17:owner"',
    fields: ['order', 'hidden'],
    acknowledgedMissingPackageIds: ['com.example.synthetic.gallery'],
    ifMatch: '"masach-profile-v1:18:owner"',
  });
  const copy = calls[3];
  assert.equal(copy.url, 'https://hub.example.com/v1/devices/dev%2F2/profile/copy');
  assert.equal(copy.init.method, 'POST');
  assert.equal(copy.init.headers['If-Match'], '"masach-profile-v1:18:owner"');
  assert.equal(copy.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.deepEqual(JSON.parse(copy.init.body), {
    protocolVersion: '1.0',
    sourceDeviceId: 'dev_1',
    sourceEtag: '"masach-profile-v1:17:owner"',
    fields: ['order', 'hidden'],
    confirmed: true,
    acknowledgedMissingPackageIds: ['com.example.synthetic.gallery'],
  });
});

test('profile conflict errors keep only safe whitelisted details and drop arbitrary content', async () => {
  const api = createApi({
    fetchImpl: async (url, init) => {
      if (url === '/v1/session' && init.method === 'GET') return makeResponse(200, sessionPayload());
      return makeResponse(412, {
        error: {
          code: 'profile_conflict',
          message: 'הרשימה השתנתה',
          supportCode: 'SUP-CNFL01',
          retryable: true,
          details: {
            expectedEtag: '"masach-profile-v1:17:owner"',
            currentEtag: '"masach-profile-v1:18:owner"',
            currentRevision: 18,
            conflictSide: 'source',
            conflictPaths: ['order', 'hidden', 'evil<script>'],
            secret: 'must-not-leak',
          },
        },
      });
    },
  });
  await api.getSession();
  await assert.rejects(() => api.putProfile('dev_1', '"masach-profile-v1:17:owner"', {}), (err) => {
    assert.equal(err.code, 'profile_conflict');
    assert.equal(err.status, 412);
    assert.equal(err.supportCode, 'SUP-CNFL01');
    assert.deepEqual(err.details, {
      expectedEtag: '"masach-profile-v1:17:owner"',
      currentEtag: '"masach-profile-v1:18:owner"',
      currentRevision: 18,
      conflictSide: 'source',
      conflictPaths: ['order', 'hidden'],
    });
    assert.equal(JSON.stringify(err).includes('must-not-leak'), false);
    return true;
  });
});


test("pairing sends origin-bearing mutations and blocks foreign destinations before fetch", async (t) => {
  const location = new URL("https://hub.example.com:8454/pair.html");
  const previous = Object.getOwnPropertyDescriptor(globalThis, "location");
  Object.defineProperty(globalThis, "location", { value: location, configurable: true });
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, "location", previous);
    else delete globalThis.location;
  });
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url, init });
    return makeResponse(201, {});
  };
  await createApi({ fetchImpl }).createChallenge();
  assert.equal(calls[0].init.mode, "cors");
  assert.equal(calls[0].init.referrerPolicy, "strict-origin");
  assert.equal(calls[0].init.referrer, undefined);
  assert.equal(calls[0].init.redirect, "error");
  await assert.rejects(createApi({ fetchImpl, baseUrl: "https://hub.example.com" }).createChallenge(),
    { code: "origin_not_allowed" });
  assert.equal(calls.length, 1);
});
