import test from 'node:test';
import assert from 'node:assert/strict';
import { createApi, ApiError } from '../assets/api.js';
import {
  canRequestScreenshot,
  canTypeInLocalField,
  deriveScreenshotContent,
  deriveScreenshotStatus,
  homeScreenshotCapability,
  localFieldCapability,
  screenshotRejectionKey,
  validateLocalFieldText,
} from '../assets/domain.js';
import { renderLocalToolsCardsOnly } from '../assets/ui.js';

const PNG_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2nGQAAAAASUVORK5CYII=';
const PNG_SHA = '1f163b441b8543d3d4c6386b76dde285497ed42a474e80f9d6e3f933041e00d9';

function grant(role, extra = {}) {
  const permissions = role === 'room_owner'
    ? ['device.read', 'remote.control', 'remote.open_app', 'link.share', 'profile.read', 'profile.write', 'grant.read', 'grant.revoke', 'update.read', 'update.request']
    : role === 'family_remote'
      ? ['device.read', 'remote.control', 'remote.open_app', 'apps.list_visible']
      : ['link.share'];
  return {
    grantId: `grant_${role}_0001`,
    deviceId: 'dev_synthetic_a',
    role,
    permissions,
    scope: role === 'guest_share' ? { kind: 'single_link_item', remainingItems: 1, requiresTvApprovalPerItem: true } : { kind: 'room' },
    status: 'active',
    createdAt: '2026-12-16T10:00:00Z',
    expiresAt: null,
    revokedAt: null,
    ...extra,
  };
}

function localCaps(extra = {}) {
  return {
    supportedActions: ['nav.left', 'nav.right', 'nav.up', 'nav.down', 'select', 'back', 'openApp', 'openLink', 'stopPlayback', 'field.type'],
    link: { serviceAppRouting: true, builtInPlayer: true, externalBrowser: true, headPreflight: true, rangePreflight: true },
    updates: { supported: true, modes: ['manual', 'check_notify', 'check_auto_download'], tvOnlyInstallApproval: true },
    profile: { etag: true, revision: true },
    localFieldTyping: { supported: true, fieldTokens: ['nickname'], maxTextLength: 32 },
    homeScreenshot: {
      supported: true, format: 'png', maxBytes: 4194304, maxWidth: 4096, maxHeight: 4096,
      requiresPhysicalApprovalPerCapture: true, homeWindowOnly: true,
    },
    ...extra,
  };
}

function device({ stateOverrides = {}, capOverrides = {}, deviceOverrides = {} } = {}) {
  const caps = localCaps(capOverrides);
  return {
    id: 'dev_synthetic_a',
    roomId: 'room_a',
    name: 'סלון',
    versions: { versionName: '2.1.0', versionCode: 4, channel: 'stable' },
    lastSeen: '2026-12-16T10:00:00Z',
    availability: 'online',
    state: {
      stateRevision: 1,
      reportedAt: '2026-12-16T10:00:00Z',
      foreground: 'home',
      remote: { status: 'active', acceptingCommands: true, reason: null },
      playback: { status: 'idle', route: null, requestId: null, errorCode: null, firstFrameAt: null, updatedAt: '2026-12-16T10:00:00Z' },
      localApproval: { active: false, kind: null },
      profileRevision: 1,
      capabilities: caps,
      localField: { token: 'nickname', focusId: 'fld_synthetic_0001' },
      ...stateOverrides,
    },
    capabilities: caps,
    revision: 1,
    access: { grantId: 'grant_room_owner_0001', role: 'room_owner' },
    ...deviceOverrides,
  };
}

test('local field typing gates owner, permission, capability, home state and focus token', () => {
  const owner = grant('room_owner');
  const dev = device();
  assert.equal(localFieldCapability(dev).supported, true);
  assert.equal(localFieldCapability(dev).maxTextLength, 32);
  assert.equal(canTypeInLocalField(owner, dev), true);
  assert.equal(canTypeInLocalField(grant('family_remote'), dev), false);
  assert.equal(canTypeInLocalField(grant('guest_share'), dev), false);
  assert.equal(canTypeInLocalField({ ...owner, permissions: ['device.read'] }, dev), false);
  assert.equal(canTypeInLocalField(owner, device({ stateOverrides: { foreground: 'external_app', remote: { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' }, localField: null } })), false);
  assert.equal(canTypeInLocalField(owner, device({ stateOverrides: { foreground: 'approval_modal', remote: { status: 'approval_modal', acceptingCommands: false, reason: 'approval_modal_active' }, localApproval: { active: true, kind: 'screenshot' }, localField: null } })), false);
  assert.equal(canTypeInLocalField(owner, device({ stateOverrides: { localField: null } })), false);
  assert.equal(canTypeInLocalField(owner, device({ stateOverrides: { localField: { token: 'nickname', focusId: 'bad' } } })), false);
  assert.equal(canTypeInLocalField(owner, device({ capOverrides: { localFieldTyping: { supported: false, fieldTokens: ['nickname'], maxTextLength: 32 } } })), false);
  const noAction = localCaps();
  delete noAction.localFieldTyping;
  assert.equal(canTypeInLocalField(owner, device({ stateOverrides: { capabilities: noAction }, deviceOverrides: { capabilities: noAction } })), false);

  assert.equal(validateLocalFieldText('שלום world', 32).ok, true);
  assert.equal(validateLocalFieldText('', 32).ok, true);
  assert.equal(validateLocalFieldText('a'.repeat(33), 32).ok, false);
  assert.equal(validateLocalFieldText('a\nb', 32).ok, false);
  assert.equal(validateLocalFieldText('a'.repeat(9), 8).ok, false);
});

test('screenshot request gates owner permission, capability, active Home and no modal', () => {
  const owner = grant('room_owner');
  const dev = device();
  assert.equal(homeScreenshotCapability(dev).supported, true);
  assert.equal(canRequestScreenshot(owner, dev), true);
  assert.equal(canRequestScreenshot(grant('family_remote'), dev), false);
  assert.equal(canRequestScreenshot(grant('guest_share'), dev), false);
  assert.equal(canRequestScreenshot({ ...owner, permissions: ['device.read'] }, dev), false);
  assert.equal(canRequestScreenshot(owner, device({ stateOverrides: { localApproval: { active: true, kind: 'screenshot' }, foreground: 'approval_modal', remote: { status: 'approval_modal', acceptingCommands: false, reason: 'approval_modal_active' } } })), false);
  assert.equal(canRequestScreenshot(owner, device({ capOverrides: { homeScreenshot: { supported: false, format: 'png', maxBytes: 1, maxWidth: 1, maxHeight: 1, requiresPhysicalApprovalPerCapture: true, homeWindowOnly: true } } })), false);
  assert.equal(canRequestScreenshot(owner, device({ capOverrides: { homeScreenshot: { supported: true, format: 'png', maxBytes: 99999999, maxWidth: 4096, maxHeight: 4096, requiresPhysicalApprovalPerCapture: true, homeWindowOnly: true } } })), false);
  assert.equal(canRequestScreenshot(owner, device({ deviceOverrides: { availability: 'unavailable', state: null } })), false);
  // Mixed-permission multi-room session verifies the room grant, not another room's owner grant.
  const ownerA = grant('room_owner', { deviceId: 'dev_synthetic_a' });
  const familyB = grant('family_remote', { deviceId: 'dev_synthetic_b' });
  const deviceB = device({ deviceOverrides: { id: 'dev_synthetic_b', access: { grantId: familyB.grantId, role: 'family_remote' } } });
  assert.equal(canTypeInLocalField(familyB, deviceB), false);
  assert.equal(canRequestScreenshot(familyB, deviceB), false);
  assert.equal(canRequestScreenshot(ownerA, dev), true);
});

test('screenshot status/content validation fails closed and stays typed', () => {
  const base = {
    protocolVersion: '1.0',
    deviceId: 'dev_synthetic_a',
    requestId: 'shot_synthetic_0001',
    status: 'pending_approval',
    acceptedAt: '2026-12-16T10:00:00Z',
    expiresAt: '2026-12-16T10:00:30Z',
    completedAt: null,
    image: null,
    rejection: null,
  };
  assert.equal(deriveScreenshotStatus(base).valid, true);
  const ready = {
    ...base,
    status: 'ready',
    expiresAt: '2026-12-16T10:00:15Z',
    completedAt: '2026-12-16T10:00:05Z',
    image: { mimeType: 'image/png', bytes: 68, width: 1, height: 1, sha256: PNG_SHA, capturedAt: '2026-12-16T10:00:05Z' },
  };
  assert.equal(deriveScreenshotStatus(ready, { deviceId: 'dev_synthetic_a', requestId: 'shot_synthetic_0001' }).valid, true);
  assert.equal(deriveScreenshotStatus(ready, { requestId: 'shot_other_0001' }).valid, false);
  assert.equal(deriveScreenshotStatus({ ...ready, image: null }).valid, false);
  assert.equal(deriveScreenshotStatus({ ...ready, imageBase64: 'not-rendered-by-domain' }).valid, true);
  assert.equal(deriveScreenshotStatus({ ...base, status: 'expired', completedAt: '2026-12-16T10:00:05Z', rejection: { code: 'approval_expired', retryable: true } }).valid, true);
  assert.equal(screenshotRejectionKey('approval_expired'), 'screenshot.rejection.approval_expired');
  const rejected = {
    ...base,
    status: 'rejected',
    completedAt: '2026-12-16T10:00:05Z',
    rejection: { code: 'approval_rejected', retryable: true },
  };
  assert.equal(deriveScreenshotStatus(rejected).valid, true);
  assert.equal(screenshotRejectionKey('approval_rejected'), 'screenshot.rejection.approval_rejected');
  assert.equal(screenshotRejectionKey('evil'), 'screenshot.rejection.unknown');
  assert.equal(deriveScreenshotStatus({ ...rejected, rejection: null }).valid, false);
  assert.equal(deriveScreenshotStatus({ ...rejected, rejection: { code: 'x', retryable: true } }).valid, false);
  assert.equal(deriveScreenshotStatus({ ...base, status: 'expired', completedAt: '2026-12-16T10:00:05Z', rejection: { code: 'approval_expired', retryable: true } }).valid, true);
  assert.equal(deriveScreenshotStatus({ ...base, status: 'delivered', completedAt: '2026-12-16T10:00:06Z' }).valid, true);

  const content = {
    protocolVersion: '1.0',
    deviceId: 'dev_synthetic_a',
    requestId: 'shot_synthetic_0001',
    mimeType: 'image/png',
    bytes: 68,
    width: 1,
    height: 1,
    sha256: PNG_SHA,
    capturedAt: '2026-12-16T10:00:05Z',
    imageBase64: PNG_B64,
  };
  const parsedContent = deriveScreenshotContent(content, { deviceId: 'dev_synthetic_a', requestId: 'shot_synthetic_0001' });
  assert.equal(parsedContent.valid, true);
  assert.equal(parsedContent.image.dataUrl, `data:image/png;base64,${PNG_B64}`);
  assert.equal(deriveScreenshotContent({ ...content, bytes: 67 }).valid, false);
  assert.equal(deriveScreenshotContent({ ...content, imageBase64: '<script>' }).valid, false);
  assert.equal(deriveScreenshotContent({ ...content, requestId: 'shot_other_0001' }, { requestId: 'shot_synthetic_0001' }).valid, false);
});

test('remote UI renders owner-only local tools gated and escaped', () => {
  const owner = grant('room_owner');
  const dev = device();
  const state = {
    lang: 'he',
    localTools: {
      field: { draft: '<img src=x onerror=alert(1)>', busy: false, feedback: null, focusId: 'fld_synthetic_0001' },
      screenshot: {
        busy: false, requestId: null, status: null, feedback: null,
        image: { dataUrl: 'data:image/png;base64,AAAA', width: 1, height: 1, bytes: 3, sha256: PNG_SHA, capturedAt: '2026-12-16T10:00:05Z' },
      },
    },
  };
  const html = renderLocalToolsCardsOnly(state, dev, owner);
  assert.match(html, /data-form="field-type"/);
  assert.match(html, /id="local-field-input"/);
  assert.equal(html.includes('<img src=x'), false);
  assert.equal(html.includes('&lt;img src=x'), true);
  assert.match(html, /data-action="request-screenshot"/);
  assert.match(html, /data-slot="screenshot-image"/);
  assert.match(html, /data-action="clear-screenshot"/);
  assert.equal(html.includes('id="field-send-btn" class="btn btn--primary btn--wide" data-focus-key="field-send" disabled'), false);
  assert.equal(renderLocalToolsCardsOnly(state, dev, grant('family_remote')), '');
  assert.equal(renderLocalToolsCardsOnly(state, dev, grant('guest_share')), '');

  const oldDev = device({
    stateOverrides: { capabilities: { ...localCaps(), localFieldTyping: { supported: false, fieldTokens: [], maxTextLength: 0 }, homeScreenshot: { supported: false, format: 'png', maxBytes: 1, maxWidth: 1, maxHeight: 1, requiresPhysicalApprovalPerCapture: true, homeWindowOnly: true } }, localField: null },
    deviceOverrides: { capabilities: { ...localCaps(), localFieldTyping: { supported: false, fieldTokens: [], maxTextLength: 0 }, homeScreenshot: { supported: false, format: 'png', maxBytes: 1, maxWidth: 1, maxHeight: 1, requiresPhysicalApprovalPerCapture: true, homeWindowOnly: true } } },
  });
  const unsupportedHtml = renderLocalToolsCardsOnly({ lang: 'en', localTools: { field: { draft: '', busy: false, feedback: null }, screenshot: {} } }, oldDev, owner);
  assert.match(unsupportedHtml, /does not support local field typing/);
  assert.match(unsupportedHtml, /does not support Home screenshots/);
  assert.match(unsupportedHtml, /id="field-send-btn"[^>]*disabled/);
  assert.match(unsupportedHtml, /id="screenshot-request-btn"[^>]*disabled/);

  const blurred = device({ stateOverrides: { localField: null } });
  const blurredHtml = renderLocalToolsCardsOnly({ lang: 'he', localTools: { field: { draft: 'leftover', busy: false, feedback: { tone: 'warn', key: 'field.lostFocus' } }, screenshot: {} } }, blurred, owner);
  assert.match(blurredHtml, /השדה איבד מיקוד/);
  assert.match(blurredHtml, /id="field-send-btn"[^>]*disabled/);
});

test('remote API field.type and screenshot calls use closed bodies, CSRF and same-origin no-store', async () => {
  const calls = [];
  const api = createApi({
    baseUrl: 'https://hub.example.com',
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (url === 'https://hub.example.com/v1/session') {
        return {
          ok: true, status: 200, headers: new Headers(),
          text: async () => JSON.stringify({
            protocolVersion: '1.0',
            csrfToken: 'synthetic-csrf-token-value-0001',
            grants: [],
            session: {
              createdAt: '2026-12-16T10:00:00Z', lastActivityAt: '2026-12-16T10:00:00Z',
              idleExpiresAt: '2026-12-16T10:30:00Z', absoluteExpiresAt: '2026-12-16T22:00:00Z',
              renewalRequiresLocalApproval: true,
            },
          }),
        };
      }
      if (url.includes('/screenshots')) {
        return {
          ok: true, status: url.endsWith('/screenshots') ? 202 : 200, headers: new Headers(),
          text: async () => JSON.stringify({ protocolVersion: '1.0', status: 'pending_approval' }),
        };
      }
      return {
        ok: true, status: 202, headers: new Headers(),
        text: async () => JSON.stringify({ protocolVersion: '1.0', status: 'accepted' }),
      };
    },
  });
  await api.getSession();
  await api.typeLocalField('dev/1', {
    requestId: 'fld_synthetic_0001', fieldToken: 'nickname', focusId: 'fld_focus_0001', text: 'שלום',
  });
  const fieldCall = calls[1];
  assert.equal(fieldCall.url, 'https://hub.example.com/v1/devices/dev%2F1/commands');
  assert.equal(fieldCall.init.method, 'POST');
  assert.equal(fieldCall.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.equal(fieldCall.init.cache, 'no-store');
  assert.deepEqual(JSON.parse(fieldCall.init.body), {
    protocolVersion: '1.0', requestId: 'fld_synthetic_0001', action: 'field.type',
    params: { fieldToken: 'nickname', focusId: 'fld_focus_0001', text: 'שלום' },
  });
  await api.requestScreenshot('dev/1', { requestId: 'shot_synthetic_0001' });
  const shotCall = calls[2];
  assert.equal(shotCall.url, 'https://hub.example.com/v1/devices/dev%2F1/screenshots');
  assert.equal(shotCall.init.method, 'POST');
  assert.equal(shotCall.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.deepEqual(JSON.parse(shotCall.init.body), { protocolVersion: '1.0', requestId: 'shot_synthetic_0001' });
  await api.getScreenshotStatus('dev/1', 'shot/1');
  const statusCall = calls[3];
  assert.equal(statusCall.url, 'https://hub.example.com/v1/devices/dev%2F1/screenshots/shot%2F1');
  assert.equal(statusCall.init.method, 'GET');
  assert.equal(statusCall.init.headers['X-Masach-CSRF'], undefined);
  await api.getScreenshotContent('dev/1', 'shot/1');
  const contentCall = calls[4];
  assert.equal(contentCall.url, 'https://hub.example.com/v1/devices/dev%2F1/screenshots/shot%2F1/content');
  assert.equal(contentCall.init.headers['X-Masach-CSRF'], undefined);

  const errorApi = createApi({
    fetchImpl: async (url, init) => {
      if (url === '/v1/session') {
        return {
          ok: true, status: 200, headers: new Headers(),
          text: async () => JSON.stringify({
            protocolVersion: '1.0', csrfToken: 'synthetic-csrf-token-value-0001', grants: [],
            session: { createdAt: '2026-12-16T10:00:00Z', lastActivityAt: '2026-12-16T10:00:00Z', idleExpiresAt: '2026-12-16T10:30:00Z', absoluteExpiresAt: '2026-12-16T22:00:00Z', renewalRequiresLocalApproval: true },
          }),
        };
      }
      return {
        ok: false, status: 409, headers: new Headers(),
        text: async () => JSON.stringify({ error: { code: 'not_supported', message: 'לא נתמך', supportCode: 'SUP-TEST01', retryable: false } }),
      };
    },
  });
  await errorApi.getSession();
  await assert.rejects(() => errorApi.requestScreenshot('dev_1', { requestId: 'shot_synthetic_0001' }), (err) => {
    assert.equal(err instanceof ApiError, true);
    assert.equal(err.code, 'not_supported');
    assert.equal(err.status, 409);
    return true;
  });
});
