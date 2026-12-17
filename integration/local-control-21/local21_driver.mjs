// Test-only Node driver for local-control 2.1 + transfer overlap integration.
// Imports the actual remote/assets/{api,domain,media,pairing,ui}.js snapshot
// and talks only to the ephemeral loopback hub over HTTPS. No external network,
// browser automation, production keys or persistent secrets are used.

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
const domain = await import(pathToFileURL(path.join(remoteDir, 'assets/domain.js')).href);
const media = await import(pathToFileURL(path.join(remoteDir, 'assets/media.js')).href);
const pairingMod = await import(pathToFileURL(path.join(remoteDir, 'assets/pairing.js')).href);
const ui = await import(pathToFileURL(path.join(remoteDir, 'assets/ui.js')).href);

const { createApi, ApiError, newRequestId } = apiMod;
const { beginBrowserPairing } = pairingMod;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

const PNG_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9RYVFHYAAAAASUVORK5CYII=';
const PNG_SHA = '142713a69bfc68969e9a205fceb95605d696cbf18ecc083c13a6b5e95ee53c8c';
const PNG_BYTES = Buffer.from(PNG_B64, 'base64').length;

function screenshotUploadBody(tvConfig, requestId) {
  return {
    protocolVersion: '1.0',
    requestId,
    deviceId: tvConfig.deviceId,
    instanceId: tvConfig.instanceId,
    capturedAt: new Date().toISOString(),
    format: 'png',
    width: 1,
    height: 1,
    bytes: PNG_BYTES,
    sha256: PNG_SHA,
    imageBase64: PNG_B64,
    physicalRemoteConfirmed: true,
    approvalChannel: 'physical_remote_local_modal',
    foreground: 'home',
    captureScope: 'masach_home_window',
    protectedContentExcluded: true,
    externalAppExcluded: true,
  };
}

function apiErrorSummary(error) {
  if (error instanceof ApiError || (error && typeof error.code === 'string')) {
    return {
      name: error.name || 'Error',
      code: error.code || 'unknown',
      status: Number(error.status || 0),
      supportCode: error.supportCode || null,
      retryable: Boolean(error.retryable),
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
      if (body instanceof Uint8Array || Buffer.isBuffer(body)) {
        payload = Buffer.from(body);
      } else if (typeof body === 'string') {
        payload = body;
      } else {
        payload = JSON.stringify(body);
        if (!Object.keys(finalHeaders).some((k) => k.toLowerCase() === 'content-type')) {
          finalHeaders['Content-Type'] = 'application/json';
        }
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
      this.events.push({ ...context, raw });
    }
  }
}

function makeFetch(jar, config, calls) {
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
    jar.store(response.setCookies, {
      method,
      path: target.pathname,
      status: response.status,
    });
    const headerGet = (name) => {
      const values = response.headers[String(name).toLowerCase()];
      return values ? values[0] : null;
    };
    calls.push({
      path: target.pathname,
      method,
      status: response.status,
      cache: init.cache ?? null,
      cacheControl: headerGet('Cache-Control'),
      contentType: headerGet('Content-Type'),
      headers: Object.fromEntries(
        Object.entries(response.headers).map(([name, values]) => [name, values[0] ?? null]),
      ),
    });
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
  const calls = [];
  const unauthorized = [];
  const api = createApi({
    baseUrl: config.publicOrigin,
    fetchImpl: makeFetch(jar, config, calls),
    onUnauthorized: () => { unauthorized.push(1); },
  });
  return { jar, api, calls, unauthorized };
}

function activeGrant(session, deviceId) {
  const active = domain.activeGrants(session?.grants);
  return active.find((g) => g.deviceId === deviceId) || null;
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

async function pairRole(browser, config, tv, requestedRole) {
  const createRes = await tvRequest(config, tv, 'POST', '/v1/tv/pairing-sessions', {
    protocolVersion: '1.0',
    requestedRole,
  });
  if (createRes.status !== 201) {
    throw new Error(`TV pairing session creation failed: ${createRes.status} ${createRes.text}`);
  }
  const pairingSession = createRes.json;
  const pending = await beginBrowserPairing(browser.api, { code: pairingSession.code });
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
    throw new Error(`TV pairing decision failed: ${decision.status} ${decision.text}`);
  }
  const polled = await browser.api.pollPairingClaim(pending.claimId, pending.pollSecret);
  if (polled.status !== 'approved') {
    throw new Error(`browser pairing claim not approved: ${polled.status}`);
  }
  const session = await browser.api.getSession();
  const devices = await browser.api.listDevices();
  return {
    pairingSession,
    pending,
    decision,
    polled,
    session,
    devices,
    device: devices.devices.find((d) => d.id === tv.deviceId) || null,
  };
}

function signal(config, name) {
  if (!config.workDir) return;
  fs.mkdirSync(config.workDir, { recursive: true });
  fs.writeFileSync(path.join(config.workDir, name), '1');
}

async function waitFor(config, name, timeoutMs = 8000) {
  if (!config.workDir) return false;
  const target = path.join(config.workDir, name);
  const started = Date.now();
  while (Date.now() - started < timeoutMs) {
    if (fs.existsSync(target)) return true;
    // eslint-disable-next-line no-await-in-loop
    await sleep(15);
  }
  return false;
}

async function waitStatus(api, deviceId, requestId, timeoutMs = 6000) {
  const started = Date.now();
  let last = null;
  while (Date.now() - started < timeoutMs) {
    try {
      last = await api.getCommandStatus(deviceId, requestId);
      if (last && typeof last.status === 'string' && last.status !== 'pending') {
        return { ok: true, value: last };
      }
    } catch (error) {
      return { ok: false, error: apiErrorSummary(error) };
    }
    // eslint-disable-next-line no-await-in-loop
    await sleep(30);
  }
  return { ok: false, error: { code: 'poll_timeout', status: 0, lastStatus: last?.status ?? null } };
}

async function waitDevice(api, deviceId, predicate, timeoutMs = 6000) {
  const started = Date.now();
  let last = null;
  while (Date.now() - started < timeoutMs) {
    try {
      last = (await api.getDevice(deviceId)).device;
      if (last && predicate(last)) return last;
    } catch {
      // retry briefly
    }
    // eslint-disable-next-line no-await-in-loop
    await sleep(25);
  }
  return last;
}

function localToolsFixture(device) {
  return {
    lang: 'he',
    localTools: {
      field: {
        draft: '<img src=x onerror=alert(1)>',
        busy: false,
        feedback: null,
        focusId: device?.state?.localField?.focusId || null,
      },
      screenshot: {
        busy: false,
        requestId: null,
        status: null,
        feedback: null,
        image: {
          dataUrl: `data:image/png;base64,${PNG_B64}`,
          width: 1,
          height: 1,
          bytes: 68,
          sha256: PNG_SHA,
          capturedAt: '2026-12-16T10:00:05Z',
        },
      },
    },
  };
}

function makeFakeFile(bytes) {
  return {
    size: bytes.length,
    slice(start, end) {
      const part = bytes.slice(start, end);
      return {
        async arrayBuffer() {
          return part.buffer.slice(part.byteOffset, part.byteOffset + part.byteLength);
        },
      };
    },
  };
}

async function pollScreenshot(api, deviceId, requestId, predicate, timeoutMs = 6000) {
  const started = Date.now();
  let lastRaw = null;
  while (Date.now() - started < timeoutMs) {
    try {
      // eslint-disable-next-line no-await-in-loop
      lastRaw = await api.getScreenshotStatus(deviceId, requestId);
      const derived = domain.deriveScreenshotStatus(lastRaw, { deviceId, requestId });
      if (predicate(derived, lastRaw)) {
        return { raw: lastRaw, derived, timedOut: false };
      }
    } catch (error) {
      return { raw: lastRaw, derived: null, error: apiErrorSummary(error), timedOut: false };
    }
    // eslint-disable-next-line no-await-in-loop
    await sleep(20);
  }
  const derived = lastRaw ? domain.deriveScreenshotStatus(lastRaw, { deviceId, requestId }) : null;
  return { raw: lastRaw, derived, timedOut: true };
}

function relevantCalls(calls, fragments) {
  return calls
    .filter((call) => fragments.some((fragment) => call.path.includes(fragment)))
    .map((call) => ({
      path: call.path,
      method: call.method,
      status: call.status,
      cache: call.cache,
      cacheControl: call.cacheControl,
      contentType: call.contentType,
    }));
}

const scenarios = {
  async local_controls(config) {
    const devId = config.tvs[0].deviceId;
    const owner = makeBrowser(config);
    const family = makeBrowser(config);
    const guest = makeBrowser(config);
    const ownerPair = await pairRole(owner, config, config.tvs[0], 'room_owner');
    const familyPair = await pairRole(family, config, config.tvs[0], 'family_remote');
    const guestPair = await pairRole(guest, config, config.tvs[0], 'guest_share');
    const device = ownerPair.device;
    const ownerGrant = activeGrant(ownerPair.session, devId);
    const familyGrant = activeGrant(familyPair.session, devId);
    const guestGrant = activeGrant(guestPair.session, devId);
    const fixture = localToolsFixture(device);
    const ownerHtml = ui.renderLocalToolsCardsOnly(fixture, device, ownerGrant);
    const familyHtml = ui.renderLocalToolsCardsOnly(fixture, device, familyGrant);
    const guestHtml = ui.renderLocalToolsCardsOnly(fixture, device, guestGrant);
    const oldCaps = {
      ...(device.capabilities || {}),
      supportedActions: (device.capabilities?.supportedActions || []).filter((a) => a !== 'field.type'),
      localFieldTyping: { supported: false, fieldTokens: [], maxTextLength: 0 },
      homeScreenshot: {
        supported: false, format: 'png', maxBytes: 1, maxWidth: 1, maxHeight: 1,
        requiresPhysicalApprovalPerCapture: true, homeWindowOnly: true,
      },
    };
    const oldDevice = {
      ...device,
      capabilities: oldCaps,
      state: { ...device.state, capabilities: oldCaps, localField: null },
    };
    const oldHtml = ui.renderLocalToolsCardsOnly(
      { lang: 'en', localTools: { field: { draft: '', busy: false, feedback: null }, screenshot: {} } },
      oldDevice,
      ownerGrant,
    );
    const deviceState = device.state;
    const focus = deviceState.localField;
    const checks = {
      owner: {
        localField: domain.localFieldCapability(device),
        screenshot: domain.homeScreenshotCapability(device),
        canType: domain.canTypeInLocalField(ownerGrant, device, domain.deriveRoomStatus(device)),
        canShot: domain.canRequestScreenshot(ownerGrant, device, domain.deriveRoomStatus(device)),
        transferImage: domain.imageTransferCapability(device),
      },
      family: {
        canType: domain.canTypeInLocalField(familyGrant, device, domain.deriveRoomStatus(device)),
        canShot: domain.canRequestScreenshot(familyGrant, device, domain.deriveRoomStatus(device)),
      },
      guest: {
        canType: domain.canTypeInLocalField(guestGrant, device, domain.deriveRoomStatus(device)),
        canShot: domain.canRequestScreenshot(guestGrant, device, domain.deriveRoomStatus(device)),
      },
      oldLocalFieldSupported: domain.localFieldCapability(oldDevice).supported,
      oldScreenshotSupported: domain.homeScreenshotCapability(oldDevice).supported,
    };
    const html = {
      ownerHasField: ownerHtml.includes('data-form="field-type"'),
      ownerHasScreenshot: ownerHtml.includes('data-action="request-screenshot"'),
      ownerEscapedDraft: ownerHtml.includes('&lt;img src=x') && !ownerHtml.includes('<img src=x'),
      ownerHasImage: ownerHtml.includes('data-slot="screenshot-image"'),
      familyEmpty: familyHtml === '',
      guestEmpty: guestHtml === '',
      oldDisabled: /id="field-send-btn"[^>]*disabled/.test(oldHtml)
        && /id="screenshot-request-btn"[^>]*disabled/.test(oldHtml),
    };
    const text = {
      valid: domain.validateLocalFieldText('שלום world', 32),
      empty: domain.validateLocalFieldText('', 32),
      tooLong: domain.validateLocalFieldText('a'.repeat(33), 32),
      control: domain.validateLocalFieldText('a\nb', 32),
    };
    let applied = null;
    if (focus && focus.token === 'nickname') {
      const submit = await capture(() => owner.api.typeLocalField(devId, {
        requestId: 'fld_req_apply_0001',
        fieldToken: focus.token,
        focusId: focus.focusId,
        text: 'דנה',
      }));
      applied = { submit };
      if (submit.ok) {
        const status = await waitStatus(owner.api, devId, 'fld_req_apply_0001');
        applied.status = status;
        if (status.ok) {
          applied.outcome = domain.commandOutcome(status.value);
          applied.statusJson = JSON.stringify(status.value);
        }
      }
      applied.afterDevice = (await owner.api.getDevice(devId)).device.state;
    }
    const familyType = await capture(() => family.api.typeLocalField(devId, {
      requestId: 'fld_req_family_0001',
      fieldToken: 'nickname',
      focusId: focus?.focusId || 'fld_stale_0001',
      text: 'x',
    }));
    const guestType = await capture(() => guest.api.typeLocalField(devId, {
      requestId: 'fld_req_guest_0001',
      fieldToken: 'nickname',
      focusId: focus?.focusId || 'fld_stale_0001',
      text: 'x',
    }));
    const staleFocus = await capture(() => owner.api.typeLocalField(devId, {
      requestId: 'fld_req_stale_0001',
      fieldToken: 'nickname',
      focusId: 'fld_stale_0009',
      text: 'x',
    }));
    return {
      checks,
      html,
      text,
      focus,
      applied,
      familyType,
      guestType,
      staleFocus,
      calls: relevantCalls(owner.calls, ['/commands', '/devices']),
    };
  },

  async field_blur(config) {
    const devId = config.tvs[0].deviceId;
    const owner = makeBrowser(config);
    const ownerPair = await pairRole(owner, config, config.tvs[0], 'room_owner');
    const device = ownerPair.device;
    const oldFocus = device.state.localField;
    const firstSubmit = await capture(() => owner.api.typeLocalField(devId, {
      requestId: 'fld_blur_first_0001',
      fieldToken: 'nickname',
      focusId: oldFocus.focusId,
      text: 'טיוטה',
    }));
    const firstStatus = firstSubmit.ok
      ? await waitStatus(owner.api, devId, 'fld_blur_first_0001', 6000)
      : null;
    const firstOutcome = firstStatus?.ok ? domain.commandOutcome(firstStatus.value) : null;
    const stale = await capture(() => owner.api.typeLocalField(devId, {
      requestId: 'fld_blur_stale_0001',
      fieldToken: 'nickname',
      focusId: oldFocus.focusId,
      text: 'אחר',
    }));
    const newDevice = await waitDevice(
      owner.api,
      devId,
      (d) => d.state?.localField?.focusId === 'fld_focus_new_0002',
      6000,
    );
    let second = null;
    if (newDevice?.state?.localField?.focusId === 'fld_focus_new_0002') {
      const secondSubmit = await capture(() => owner.api.typeLocalField(devId, {
        requestId: 'fld_blur_second_0001',
        fieldToken: 'nickname',
        focusId: 'fld_focus_new_0002',
        text: 'אחר',
      }));
      second = { submit: secondSubmit };
      if (secondSubmit.ok) {
        const status = await waitStatus(owner.api, devId, 'fld_blur_second_0001', 6000);
        second.status = status;
        second.outcome = status.ok ? domain.commandOutcome(status.value) : null;
      }
    }
    return {
      oldFocus,
      firstSubmit,
      firstStatus,
      firstOutcome,
      stale,
      newDeviceFocus: newDevice?.state?.localField ?? null,
      second,
      calls: relevantCalls(owner.calls, ['/commands', '/devices']),
    };
  },

  async screenshot_owner_flow(config) {
    const tv0 = config.tvs[0];
    const tv1 = config.tvs[1];
    const devId = tv0.deviceId;
    const owner = makeBrowser(config);
    const family = makeBrowser(config);
    const guest = makeBrowser(config);
    const otherOwner = makeBrowser(config);
    const foreignOwner = makeBrowser(config);
    const mixed = makeBrowser(config);
    const ownerPair = await pairRole(owner, config, tv0, 'room_owner');
    const familyPair = await pairRole(family, config, tv0, 'family_remote');
    const guestPair = await pairRole(guest, config, tv0, 'guest_share');
    await pairRole(otherOwner, config, tv0, 'room_owner');
    await pairRole(foreignOwner, config, tv1, 'room_owner');
    await pairRole(mixed, config, tv0, 'room_owner');
    await pairRole(mixed, config, tv1, 'family_remote');
    const device = ownerPair.device;
    const ownerGrant = activeGrant(ownerPair.session, devId);
    const familyGrant = activeGrant(familyPair.session, devId);
    const guestGrant = activeGrant(guestPair.session, devId);
    const domainChecks = {
      ownerCanShot: domain.canRequestScreenshot(ownerGrant, device, domain.deriveRoomStatus(device)),
      familyCanShot: domain.canRequestScreenshot(familyGrant, device, domain.deriveRoomStatus(device)),
      guestCanShot: domain.canRequestScreenshot(guestGrant, device, domain.deriveRoomStatus(device)),
      familyHtmlEmpty: ui.renderLocalToolsCardsOnly(localToolsFixture(device), device, familyGrant) === '',
      guestHtmlEmpty: ui.renderLocalToolsCardsOnly(localToolsFixture(device), device, guestGrant) === '',
    };
    const request = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_flow_0001',
    }));
    const duplicate = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_flow_0001',
    }));
    signal(config, 'shot_requests_done');
    const familyRequest = await capture(() => family.api.requestScreenshot(devId, {
      requestId: 'shot_flow_family_0001',
    }));
    const guestRequest = await capture(() => guest.api.requestScreenshot(devId, {
      requestId: 'shot_flow_guest_0001',
    }));
    const foreignRequest = await capture(() => foreignOwner.api.requestScreenshot(devId, {
      requestId: 'shot_flow_foreign_0001',
    }));
    const mixedRequest = await capture(() => mixed.api.requestScreenshot(tv1.deviceId, {
      requestId: 'shot_flow_mixed_0001',
    }));
    const modalDevice = await waitDevice(
      owner.api,
      devId,
      (d) => d.state?.foreground === 'approval_modal'
        && d.state?.localApproval?.active === true
        && d.state?.localApproval?.kind === 'screenshot',
      6000,
    );
    const duringModal = {
      secondRequest: await capture(() => owner.api.requestScreenshot(devId, {
        requestId: 'shot_flow_second_0001',
      })),
      nav: await capture(() => owner.api.submitCommand(devId, {
        requestId: 'cmd_shot_modal_0001',
        action: 'nav.left',
        params: {},
      })),
      field: await capture(() => owner.api.typeLocalField(devId, {
        requestId: 'fld_shot_modal_0001',
        fieldToken: 'nickname',
        focusId: 'fld_shot_modal_0001',
        text: 'x',
      })),
    };
    signal(config, 'modal_checked');
    const readyPoll = await pollScreenshot(
      owner.api,
      devId,
      'shot_flow_0001',
      (derived) => derived?.valid && derived.status === 'ready',
      8000,
    );
    const otherReads = {
      otherOwnerStatus: await capture(() => otherOwner.api.getScreenshotStatus(devId, 'shot_flow_0001')),
      otherOwnerContent: await capture(() => otherOwner.api.getScreenshotContent(devId, 'shot_flow_0001')),
      familyStatus: await capture(() => family.api.getScreenshotStatus(devId, 'shot_flow_0001')),
      guestStatus: await capture(() => guest.api.getScreenshotStatus(devId, 'shot_flow_0001')),
    };
    const content = await capture(() => owner.api.getScreenshotContent(devId, 'shot_flow_0001'));
    let parsedContent = null;
    if (content.ok) {
      parsedContent = domain.deriveScreenshotContent(content.value, {
        deviceId: devId,
        requestId: 'shot_flow_0001',
      });
    }
    const secondContent = await capture(() => owner.api.getScreenshotContent(devId, 'shot_flow_0001'));
    const deliveredStatus = await capture(() => owner.api.getScreenshotStatus(devId, 'shot_flow_0001'));
    return {
      domainChecks,
      request,
      duplicate,
      familyRequest,
      guestRequest,
      foreignRequest,
      mixedRequest,
      modalDeviceState: modalDevice?.state ?? null,
      duringModal,
      readyPoll,
      otherReads,
      content: {
        ok: content.ok,
        error: content.error ?? null,
        valid: parsedContent?.valid ?? false,
        image: parsedContent?.image
          ? {
              mimeType: parsedContent.image.mimeType,
              bytes: parsedContent.image.bytes,
              width: parsedContent.image.width,
              height: parsedContent.image.height,
              sha256: parsedContent.image.sha256,
              dataUrlLength: parsedContent.image.dataUrl.length,
            }
          : null,
      },
      secondContent,
      deliveredStatus,
      calls: relevantCalls(owner.calls, ['/screenshots']),
      allCallsHaveNoStore: owner.calls.every((c) => c.cache === 'no-store'),
    };
  },

  async screenshot_ttl_flow(config) {
    const devId = config.tvs[0].deviceId;
    const owner = makeBrowser(config);
    await pairRole(owner, config, config.tvs[0], 'room_owner');
    const results = {};
    results.timeoutRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_timeout_0001',
    }));
    results.timeout = await pollScreenshot(
      owner.api,
      devId,
      'shot_timeout_0001',
      (derived) => derived?.valid && derived.status !== 'pending_approval',
      6000,
    );
    results.ttlRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_ttl_0001',
    }));
    results.ttlReady = await pollScreenshot(
      owner.api,
      devId,
      'shot_ttl_0001',
      (derived) => derived?.valid && derived.status === 'ready',
      6000,
    );
    results.ttlExpired = await pollScreenshot(
      owner.api,
      devId,
      'shot_ttl_0001',
      (derived) => derived?.valid && derived.status !== 'ready',
      6000,
    );
    results.ttlContent = await capture(() => owner.api.getScreenshotContent(devId, 'shot_ttl_0001'));
    results.externalRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_external_0001',
    }));
    results.external = await pollScreenshot(
      owner.api,
      devId,
      'shot_external_0001',
      (derived) => derived?.valid && derived.status !== 'pending_approval',
      6000,
    );
    await waitDevice(
      owner.api,
      devId,
      (d) => d.state?.foreground === 'home' && d.state?.remote?.status === 'active',
      6000,
    );
    results.backRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_back_0001',
    }));
    results.back = await pollScreenshot(
      owner.api,
      devId,
      'shot_back_0001',
      (derived) => derived?.valid && derived.status !== 'pending_approval',
      6000,
    );
    results.disconnectRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_disc_0001',
    }));
    results.disconnect = await pollScreenshot(
      owner.api,
      devId,
      'shot_disc_0001',
      (derived) => derived?.valid && ['cancelled', 'expired', 'rejected', 'failed'].includes(derived.status),
      6000,
    );
    results.disconnectContent = await capture(() => owner.api.getScreenshotContent(devId, 'shot_disc_0001'));
    results.calls = relevantCalls(owner.calls, ['/screenshots']);
    results.allCallsHaveNoStore = owner.calls.every((c) => c.cache === 'no-store');
    return results;
  },

  async transfer_overlap(config) {
    const devId = config.tvs[0].deviceId;
    const owner = makeBrowser(config);
    await pairRole(owner, config, config.tvs[0], 'room_owner');
    const fixture = fs.readFileSync(config.fixturePath);
    const file = makeFakeFile(fixture);
    const sha = await media.hashFileIncremental(file);
    const shotRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_overlap_0001',
    }));
    const modalDevice = await waitDevice(
      owner.api,
      devId,
      (d) => d.state?.foreground === 'approval_modal'
        && d.state?.localApproval?.kind === 'screenshot',
      6000,
    );
    signal(config, 'overlap_modal_ready');
    const createRaw = await owner.api.createTransfer(devId, {
      kind: 'image',
      mediaType: 'image/png',
      sizeBytes: fixture.length,
      sha256: sha,
    });
    const created = domain.deriveTransferCreateResponse(createRaw, {
      deviceId: devId,
      kind: 'image',
      mediaType: 'image/png',
      sizeBytes: fixture.length,
      sha256: sha,
    });
    const stages = [];
    const upload = await media.runTransferUpload({
      api: owner.api,
      file,
      transfer: created.valid ? created : createRaw,
      onStage: (stage) => stages.push(stage.stage),
      maxVerifyMs: 20000,
      pollIntervalMs: 50,
    });
    await waitFor(config, 'overlap_tv_updated', 8000);
    await sleep(80);
    const deviceAfter = (await owner.api.getDevice(devId)).device;
    const shotAfterTransfer = await capture(() => owner.api.getScreenshotStatus(devId, 'shot_overlap_0001'));
    const derivedShot = shotAfterTransfer.ok
      ? domain.deriveScreenshotStatus(shotAfterTransfer.value, {
          deviceId: devId,
          requestId: 'shot_overlap_0001',
        })
      : null;
    const staleContent = await capture(() => owner.api.getScreenshotContent(devId, 'shot_overlap_0001'));
    const staleUploadRaw = await capture(() => tvRequest(
      config,
      config.tvs[0],
      'POST',
      '/v1/tv/screenshots/shot_overlap_0001',
      screenshotUploadBody(config.tvs[0], 'shot_overlap_0001'),
    ));
    const staleUpload = staleUploadRaw.ok
      ? {
          status: staleUploadRaw.value.status,
          body: staleUploadRaw.value.json,
        }
      : staleUploadRaw;
    return {
      fixtureBytes: fixture.length,
      sha,
      shotRequest,
      modalDeviceState: modalDevice?.state ?? null,
      createdValid: created.valid,
      created: created.valid
        ? {
            transferId: created.transferId,
            maxChunkBytes: created.maxChunkBytes,
            state: created.state,
          }
        : createRaw,
      stages,
      upload: {
        outcome: upload.outcome,
        state: upload.state ?? null,
        receipt: upload.receipt ?? null,
        error: upload.error ? apiErrorSummary(upload.error) : null,
      },
      deviceAfterState: deviceAfter.state,
      shotAfterTransfer,
      derivedShot,
      staleContent,
      staleUpload,
      calls: relevantCalls(owner.calls, ['/screenshots', '/transfers']),
    };
  },

  async transfer_focus_overlap(config) {
    const devId = config.tvs[0].deviceId;
    const owner = makeBrowser(config);
    await pairRole(owner, config, config.tvs[0], 'room_owner');
    const fixture = fs.readFileSync(config.fixturePath);
    const file = makeFakeFile(fixture);
    const sha = await media.hashFileIncremental(file);
    const shotRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_focus_overlap_0001',
    }));
    const fieldSubmit = await capture(() => owner.api.typeLocalField(devId, {
      requestId: 'fld_overlap_0001',
      fieldToken: 'nickname',
      focusId: 'fld_overlap_old_0001',
      text: 'טיוטה',
    }));
    const createRaw = await owner.api.createTransfer(devId, {
      kind: 'image',
      mediaType: 'image/png',
      sizeBytes: fixture.length,
      sha256: sha,
    });
    const created = domain.deriveTransferCreateResponse(createRaw, {
      deviceId: devId,
      kind: 'image',
      mediaType: 'image/png',
      sizeBytes: fixture.length,
      sha256: sha,
    });
    const upload = await media.runTransferUpload({
      api: owner.api,
      file,
      transfer: created.valid ? created : createRaw,
      maxVerifyMs: 20000,
      pollIntervalMs: 50,
    });
    await waitFor(config, 'focus_transfer_tv_done', 8000);
    await sleep(80);
    const fieldStatus = await waitStatus(owner.api, devId, 'fld_overlap_0001', 6000);
    const staleFocus = await capture(() => owner.api.typeLocalField(devId, {
      requestId: 'fld_overlap_0002',
      fieldToken: 'nickname',
      focusId: 'fld_overlap_old_0001',
      text: 'אחר',
    }));
    const shotAfter = await capture(() => owner.api.getScreenshotStatus(devId, 'shot_focus_overlap_0001'));
    const derivedShot = shotAfter.ok
      ? domain.deriveScreenshotStatus(shotAfter.value, {
          deviceId: devId,
          requestId: 'shot_focus_overlap_0001',
        })
      : null;
    const staleContent = await capture(() => owner.api.getScreenshotContent(devId, 'shot_focus_overlap_0001'));
    const deviceAfter = (await owner.api.getDevice(devId)).device;
    return {
      fixtureBytes: fixture.length,
      sha,
      shotRequest,
      fieldSubmit,
      createdValid: created.valid,
      created: created.valid
        ? {
            transferId: created.transferId,
            maxChunkBytes: created.maxChunkBytes,
            state: created.state,
          }
        : createRaw,
      upload: {
        outcome: upload.outcome,
        state: upload.state ?? null,
        receipt: upload.receipt ?? null,
        error: upload.error ? apiErrorSummary(upload.error) : null,
      },
      fieldStatus,
      staleFocus,
      shotAfter,
      derivedShot,
      staleContent,
      deviceAfterState: deviceAfter.state,
      calls: relevantCalls(owner.calls, ['/screenshots', '/transfers', '/commands']),
    };
  },

  async transfer_guest_overlap(config) {
    const devId = config.tvs[0].deviceId;
    const owner = makeBrowser(config);
    const guest = makeBrowser(config);
    await pairRole(owner, config, config.tvs[0], 'room_owner');
    await pairRole(guest, config, config.tvs[0], 'guest_share');
    const fixture = fs.readFileSync(config.fixturePath);
    const sha = await media.hashFileIncremental(makeFakeFile(fixture));
    const shotRequest = await capture(() => owner.api.requestScreenshot(devId, {
      requestId: 'shot_guest_overlap_0001',
    }));
    await waitDevice(
      owner.api,
      devId,
      (d) => d.state?.foreground === 'approval_modal'
        && d.state?.localApproval?.kind === 'screenshot',
      6000,
    );
    const body = {
      kind: 'image',
      mediaType: 'image/png',
      sizeBytes: fixture.length,
      sha256: sha,
    };
    const guestCreate = await capture(() => guest.api.createTransfer(devId, body));
    const approval = guestCreate.ok
      ? null
      : domain.guestApprovalFromError(new ApiError({
          code: guestCreate.error.code,
          status: guestCreate.error.status,
          retryable: guestCreate.error.retryable,
          details: guestCreate.error.details,
        }));
    signal(config, 'guest_create_attempted');
    const stateAttempted = await waitFor(config, 'guest_state_attempted', 8000);
    const stateAfterAttempt = (await owner.api.getDevice(devId)).device.state;
    const shotAfterAttempt = await capture(() => owner.api.getScreenshotStatus(devId, 'shot_guest_overlap_0001'));
    const derivedShot = shotAfterAttempt.ok
      ? domain.deriveScreenshotStatus(shotAfterAttempt.value, {
          deviceId: devId,
          requestId: 'shot_guest_overlap_0001',
        })
      : null;
    const staleContent = await capture(() => owner.api.getScreenshotContent(devId, 'shot_guest_overlap_0001'));
    signal(config, 'guest_state_checked');
    const approved = await waitFor(config, 'guest_approved', 8000);
    const retry = await capture(() => guest.api.createTransfer(devId, body));
    let cancelled = null;
    if (retry.ok && retry.value?.transferId) {
      cancelled = await capture(() => guest.api.cancelTransfer(retry.value.transferId));
    }
    signal(config, 'guest_retry_done');
    return {
      shotRequest,
      guestCreate,
      approval,
      stateAttempted,
      stateAfterAttempt,
      shotAfterAttempt,
      derivedShot,
      staleContent,
      approved,
      retry,
      cancelled,
      calls: relevantCalls(owner.calls, ['/screenshots', '/transfers']),
    };
  },
};

const scenario = process.argv[2];
const configPath = process.argv[3];
if (!scenario || !configPath) {
  throw new Error('usage: local21_driver.mjs <scenario> <config.json>');
}
const config = JSON.parse(fs.readFileSync(configPath, 'utf8'));
const handler = scenarios[scenario];
if (!handler) throw new Error(`unknown scenario ${scenario}`);
const result = await handler(config);
process.stdout.write(JSON.stringify(result));
