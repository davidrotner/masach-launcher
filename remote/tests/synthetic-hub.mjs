// Offline synthetic hub for browser/DOM tests only. It implements a small,
// contract-shaped subset of the v1 API in memory and is never shipped to
// production. It binds 127.0.0.1 on an ephemeral port and does not touch
// external networks, devices or real secrets. All identifiers are synthetic.

import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REMOTE_ROOT = path.resolve(__dirname, '..');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.png': 'image/png',
  '.ttf': 'font/ttf',
  '.txt': 'text/plain; charset=utf-8',
};

const CODES = {
  '48291357': 'owner',
  '11112222': 'family',
  '33334444': 'guest',
};

const SUPPORT = 'SUP-TEST01';

function nowIso(offsetMs = 0) {
  return new Date(Date.now() + offsetMs).toISOString();
}

function errorBody(code, retryable = false) {
  return {
    error: {
      code,
      message: 'שגיאת בדיקה סינתטית',
      supportCode: SUPPORT,
      retryable,
    },
  };
}

function permissionSet(role) {
  if (role === 'room_owner') {
    return [
      'device.read', 'remote.control', 'remote.open_app', 'link.share',
      'profile.read', 'profile.write', 'grant.read', 'grant.revoke',
      'update.read', 'update.request', 'transfer.create',
    ];
  }
  if (role === 'family_remote') {
    return ['device.read', 'remote.control', 'remote.open_app', 'apps.list_visible'];
  }
  return ['link.share'];
}

function makeGrant({ grantId, deviceId, room, role, now = nowIso(), expiresAt = null }) {
  return {
    grantId,
    deviceId,
    room,
    role,
    permissions: permissionSet(role),
    scope: role === 'guest_share'
      ? { kind: 'single_link_item', remainingItems: 1, requiresTvApprovalPerItem: true }
      : { kind: 'room' },
    status: 'active',
    createdAt: now,
    expiresAt,
    revokedAt: null,
  };
}

const ROOMS = {
  living: { id: 'room_synthetic_living', name: 'סלון' },
  bedroom: { id: 'room_synthetic_bedroom', name: 'חדר שינה' },
};

function capabilities() {
  return {
    homeScreenshot: { supported: true, format: 'png', requiresPhysicalApprovalPerCapture: true,
      homeWindowOnly: true, maxWidth: 1920, maxHeight: 1080, maxBytes: 4194304 },
    supportedActions: [
      'nav.left', 'nav.right', 'nav.up', 'nav.down', 'select',
      'back', 'openApp', 'openLink', 'stopPlayback',
    ],
    link: {
      serviceAppRouting: true,
      builtInPlayer: true,
      externalBrowser: true,
      headPreflight: true,
      rangePreflight: true,
    },
    updates: {
      supported: true,
      modes: ['manual', 'check_notify', 'check_auto_download'],
      tvOnlyInstallApproval: true,
    },
    profile: { etag: true, revision: true },
  };
}

function makeDevice(id, room, name, state, revision) {
  return {
    id,
    roomId: room.id,
    name,
    versions: { versionName: '2.0.0', versionCode: 3, channel: 'stable', gitRevision: 'abcdef0' },
    lastSeen: nowIso(),
    availability: 'online',
    state: {
      stateRevision: revision,
      reportedAt: nowIso(),
      foreground: 'home',
      remote: { status: 'active', acceptingCommands: true, reason: null },
      playback: {
        status: 'idle', route: null, requestId: null, errorCode: null, firstFrameAt: null, updatedAt: nowIso(),
      },
      localApproval: { active: false, kind: null },
      profileRevision: revision,
      capabilities: capabilities(),
    },
    capabilities: capabilities(),
    revision,
    access: null,
  };
}

function makeProfiles() {
  return {
    dev_synthetic_living: {
      schemaVersion: 1,
      view: 'owner',
      revision: 17,
      etag: '"masach-profile-v1:17:owner"',
      selectionMode: 'all',
      order: [
        'com.example.synthetic.settings',
        'com.example.synthetic.player',
        'com.example.synthetic.gallery',
        'com.example.synthetic.hidden',
      ],
      hidden: ['com.example.synthetic.hidden'],
      wallpaperId: 'wallpaper_synthetic_01',
      motionEnabled: false,
      nickname: 'כינוי בדיקה',
      roomName: 'סלון',
    },
    dev_synthetic_bedroom: {
      schemaVersion: 1,
      view: 'owner',
      revision: 18,
      etag: '"masach-profile-v1:18:owner"',
      selectionMode: 'selected',
      order: ['com.example.synthetic.maps', 'com.example.synthetic.music'],
      hidden: [],
      wallpaperId: 'wallpaper_synthetic_02',
      motionEnabled: false,
      nickname: '',
      roomName: 'חדר שינה',
    },
  };
}

const PROFILE_COPY_FIELDS = [
  'selectionMode', 'order', 'hidden', 'wallpaperId', 'motionEnabled', 'roomName', 'nickname',
];

function editableProfile(profile) {
  return {
    schemaVersion: 1,
    selectionMode: profile.selectionMode,
    order: [...(profile.order || [])],
    hidden: [...(profile.hidden || [])],
    wallpaperId: profile.wallpaperId,
    motionEnabled: Boolean(profile.motionEnabled),
    nickname: profile.nickname || '',
    roomName: profile.roomName || '',
  };
}

function profileOwnerEtag(revision) {
  return `"masach-profile-v1:${revision}:owner"`;
}

function copyProposal(source, target, fields) {
  const selected = new Set(fields);
  const sourceOrder = [...(source.order || [])];
  const targetOrder = [...(target.order || [])];
  const targetSet = new Set(targetOrder);
  const sharedSet = new Set(sourceOrder.filter((pkg) => targetSet.has(pkg)));
  const shared = sourceOrder.filter((pkg) => sharedSet.has(pkg));
  const targetOnlySet = new Set(targetOrder.filter((pkg) => !sharedSet.has(pkg)));
  const preserved = targetOrder.filter((pkg) => targetOnlySet.has(pkg));
  const order = selected.has('order') ? [...shared, ...preserved] : targetOrder;
  let hiddenSet;
  if (selected.has('hidden')) {
    hiddenSet = new Set([
      ...((source.hidden || []).filter((pkg) => sharedSet.has(pkg))),
      ...((target.hidden || []).filter((pkg) => targetOnlySet.has(pkg))),
    ]);
  } else {
    hiddenSet = new Set(target.hidden || []);
  }
  const proposed = editableProfile(target);
  proposed.order = order;
  proposed.hidden = order.filter((pkg) => hiddenSet.has(pkg));
  if (selected.has('selectionMode')) proposed.selectionMode = source.selectionMode;
  if (selected.has('wallpaperId')) proposed.wallpaperId = source.wallpaperId;
  if (selected.has('motionEnabled')) proposed.motionEnabled = Boolean(source.motionEnabled);
  if (selected.has('roomName')) proposed.roomName = source.roomName;
  if (selected.has('nickname')) proposed.nickname = source.nickname;
  return {
    current: editableProfile(target),
    proposed,
    sharedPackageIds: shared,
    missingFromTargetPackageIds: sourceOrder.filter((pkg) => !targetSet.has(pkg)),
    preservedTargetOnlyPackageIds: preserved,
    copiedPackageIds: selected.has('order') ? shared : [],
  };
}

function makeUpdateState(deviceId) {
  return {
    schemaVersion: 1,
    revision: 5,
    updatedAt: nowIso(),
    installPolicy: 'tv_physical_remote_only',
    installed: { versionName: '1.1.0', versionCode: 2, channel: 'stable', gitRevision: 'abcdef0' },
    autoUpdate: { mode: 'manual', updatedAt: nowIso() },
    lastCheck: { status: 'succeeded', checkedAt: nowIso(), errorCode: null },
    availableUpdate: {
      versionName: '1.2.0',
      versionCode: 3,
      channel: 'stable',
      sizeBytes: 12582912,
      releaseTag: 'tv-v1.2.0',
    },
    download: {
      status: 'none',
      bytesDownloaded: 0,
      totalBytes: null,
      verifiedSha256: null,
      startedAt: null,
      completedAt: null,
      errorCode: null,
    },
    install: {
      status: 'idle',
      approvalPolicy: 'tv_physical_remote_only',
      requestedVersionCode: null,
      approvedAt: null,
      installerOpenedAt: null,
      verifiedVersionCode: null,
      verifiedAt: null,
      errorCode: null,
    },
    verification: {
      status: 'unverified',
      expectedVersionCode: 3,
      reportedVersionCode: 2,
      verifiedAt: null,
    },
  };
}

function decodeBase64Url(value) {
  return Buffer.from(value, 'base64url');
}

function rawToDerEcdsa(signature) {
  if (signature.length !== 64) return null;
  let r = signature.subarray(0, 32);
  let s = signature.subarray(32, 64);
  while (r.length > 1 && r[0] === 0) r = r.subarray(1);
  while (s.length > 1 && s[0] === 0) s = s.subarray(1);
  if (r[0] & 0x80) r = Buffer.concat([Buffer.from([0]), r]);
  if (s[0] & 0x80) s = Buffer.concat([Buffer.from([0]), s]);
  const body = Buffer.concat([
    Buffer.from([0x02, r.length]), r,
    Buffer.from([0x02, s.length]), s,
  ]);
  return Buffer.concat([Buffer.from([0x30, body.length]), body]);
}

function verifyPairingProof(jwk, proof, transcript) {
  try {
    if (!jwk || jwk.kty !== 'EC' || jwk.crv !== 'P-256' || jwk.d) return false;
    if (!proof || proof.alg !== 'ES256' || typeof proof.signature !== 'string') return false;
    if (!/^[A-Za-z0-9_-]{86}$/.test(proof.signature)) return false;
    const der = rawToDerEcdsa(decodeBase64Url(proof.signature));
    if (!der) return false;
    const key = crypto.createPublicKey({
      key: { kty: 'EC', crv: 'P-256', x: jwk.x, y: jwk.y },
      format: 'jwk',
    });
    return crypto.verify('sha256', Buffer.from(transcript, 'utf8'), key, der);
  } catch {
    return false;
  }
}

export async function startSyntheticHub() {
  const requests = [];
  const state = createState();

  function createState() {
    const grantsCatalog = {
      dev_synthetic_living: [
        makeGrant({ grantId: 'grant_syn_owner_a', deviceId: 'dev_synthetic_living', room: ROOMS.living, role: 'room_owner' }),
        makeGrant({ grantId: 'grant_syn_family_a', deviceId: 'dev_synthetic_living', room: ROOMS.living, role: 'family_remote' }),
        makeGrant({ grantId: 'grant_syn_guest_a', deviceId: 'dev_synthetic_living', room: ROOMS.living, role: 'guest_share', expiresAt: nowIso(3600000) }),
      ],
      dev_synthetic_bedroom: [
        makeGrant({ grantId: 'grant_syn_owner_b', deviceId: 'dev_synthetic_bedroom', room: ROOMS.bedroom, role: 'room_owner' }),
        makeGrant({ grantId: 'grant_syn_family_b', deviceId: 'dev_synthetic_bedroom', room: ROOMS.bedroom, role: 'family_remote' }),
      ],
    };
    return {
      grantsCatalog,
      devices: {
        dev_synthetic_living: makeDevice('dev_synthetic_living', ROOMS.living, 'סלון', null, 17),
        dev_synthetic_bedroom: makeDevice('dev_synthetic_bedroom', ROOMS.bedroom, 'חדר שינה', null, 18),
      },
      profiles: makeProfiles(),
      appCatalogs: {
        dev_synthetic_living: {
          revision: 17,
          reportedAt: nowIso(),
          visibleApps: [
            { packageId: 'com.example.synthetic.settings', label: 'הגדרות' },
            { packageId: 'com.example.synthetic.player', label: 'נגן', icon: 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M/wHwAEBgIApD5fRAAAAABJRU5ErkJggg==' },
            { packageId: 'com.example.synthetic.gallery', label: 'גלריה' },
          ],
        },
        dev_synthetic_bedroom: {
          revision: 18,
          reportedAt: nowIso(),
          visibleApps: [
            { packageId: 'com.example.synthetic.maps', label: 'מפות <סינתטי>' },
            { packageId: 'com.example.synthetic.music', label: 'מוזיקה' },
          ],
        },
      },
      updates: {
        dev_synthetic_living: { availability: 'online', stale: false, state: makeUpdateState('dev_synthetic_living') },
        dev_synthetic_bedroom: { availability: 'online', stale: false, state: makeUpdateState('dev_synthetic_bedroom') },
      },
      sessions: new Map(),
      challenges: new Map(),
      claims: new Map(),
      commands: new Map(),
      updateCommands: new Map(),
      requests,
      holdNextCommand: null,
      rejectNextCommandWith: null,
      unknownNextCommand: false,
      requestsById: new Map(),
    };
  }

  function reset() {
    const fresh = createState();
    Object.assign(state, fresh);
    requests.length = 0;
  }

  function parseCookies(header) {
    const out = {};
    if (!header) return out;
    for (const part of header.split(';')) {
      const idx = part.indexOf('=');
      if (idx === -1) continue;
      out[part.slice(0, idx).trim()] = part.slice(idx + 1).trim();
    }
    return out;
  }

  let origin = '';

  function getSession(req) {
    const cookies = parseCookies(req.headers.cookie);
    const token = cookies['__Host-masach_session'];
    if (!token) return null;
    const session = state.sessions.get(token);
    if (!session) return null;
    const active = session.grants.filter((g) => g.status === 'active' && !g.revokedAt);
    if (!active.length) return { ...session, grants: active, expired: true };
    return { ...session, grants: active };
  }

  function sendJson(res, status, payload, extraHeaders = {}) {
    const body = JSON.stringify(payload);
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(body),
      'Cache-Control': 'no-store',
      ...extraHeaders,
    });
    res.end(body);
  }

  function sendError(res, status, code, retryable = false, extraHeaders = {}) {
    sendJson(res, status, errorBody(code, retryable), extraHeaders);
  }

  async function readBody(req) {
    const chunks = [];
    let size = 0;
    for await (const chunk of req) {
      size += chunk.length;
      if (size > 1024 * 1024) throw new Error('too_large');
      chunks.push(chunk);
    }
    if (!chunks.length) return {};
    try {
      return JSON.parse(Buffer.concat(chunks).toString('utf8'));
    } catch {
      return null;
    }
  }

  function checkBrowserWrite(req, res, session) {
    if (req.headers.origin !== origin) {
      sendError(res, 403, 'origin_not_allowed');
      return false;
    }
    if (!session || req.headers['x-masach-csrf'] !== session.csrfToken) {
      sendError(res, 403, 'csrf_invalid');
      return false;
    }
    return true;
  }

  function deviceAccessible(session, deviceId) {
    return session.grants.some((g) => g.deviceId === deviceId);
  }

  function activeGrantFor(session, deviceId) {
    return session.grants.find((g) => g.deviceId === deviceId && g.status === 'active' && !g.revokedAt) || null;
  }

  function deviceSummary(device, grant) {
    return {
      ...device,
      access: { grantId: grant.grantId, role: grant.role },
    };
  }

  function deviceListFor(session) {
    const list = [];
    for (const device of Object.values(state.devices)) {
      const grant = activeGrantFor(session, device.id);
      if (!grant) continue;
      list.push(deviceSummary(device, grant));
    }
    return list;
  }

  function updateViewFor(deviceId) {
    const view = state.updates[deviceId];
    const device = state.devices[deviceId];
    return {
      protocolVersion: '1.0',
      deviceId,
      availability: view.availability,
      lastSeen: device.lastSeen,
      stale: view.stale,
      state: view.state,
    };
  }

  function grantForFlow(flow) {
    if (flow === 'owner') {
      const copy = structuredClone(state.grantsCatalog.dev_synthetic_living[0]);
      return copy;
    }
    if (flow === 'family') {
      const copy = structuredClone(state.grantsCatalog.dev_synthetic_bedroom.find((g) => g.role === 'family_remote'));
      return copy;
    }
    const copy = structuredClone(state.grantsCatalog.dev_synthetic_living.find((g) => g.role === 'guest_share'));
    return copy;
  }

  function grantsForFlow(flow) {
    if (flow === 'owner') {
      return [
        structuredClone(state.grantsCatalog.dev_synthetic_living[0]),
        structuredClone(state.grantsCatalog.dev_synthetic_bedroom[0]),
      ];
    }
    return [grantForFlow(flow)];
  }

  async function handleApi(req, res, url) {
    const pathname = url.pathname;
    const method = req.method;

    // Pairing endpoints (unauthenticated)
    if (method === 'POST' && pathname === '/v1/pairings/challenges') {
      const body = await readBody(req);
      if (!body || body.protocolVersion !== '1.0' || body.purpose !== 'browser_claim') {
        sendError(res, 400, 'invalid_request');
        return;
      }
      const challengeId = `challenge_syn_${crypto.randomBytes(8).toString('hex')}`;
      const nonce = crypto.randomBytes(32).toString('base64url');
      const expiresAt = nowIso(120000);
      state.challenges.set(challengeId, { challengeId, nonce, purpose: body.purpose, expiresAt, used: false });
      sendJson(res, 201, {
        protocolVersion: '1.0',
        challengeId,
        nonce,
        purpose: body.purpose,
        expiresAt,
      });
      return;
    }

    if (method === 'POST' && pathname === '/v1/pairings/claim') {
      const body = await readBody(req);
      if (!body || body.protocolVersion !== '1.0' || body.kind !== 'browser'
        || typeof body.code !== 'string' || !/^[0-9]{8}$/.test(body.code)) {
        sendError(res, 400, 'pairing_failed');
        return;
      }
      const flow = CODES[body.code];
      if (!flow) {
        sendError(res, 400, 'pairing_failed');
        return;
      }
      const challenge = state.challenges.get(body.challengeId);
      if (!challenge || challenge.used || challenge.purpose !== 'browser_claim') {
        sendError(res, 400, 'pairing_failed');
        return;
      }
      const transcript = [
        'masach-pairing-claim-v1',
        challenge.challengeId,
        challenge.nonce,
        challenge.purpose,
        body.code,
      ].join('\n');
      if (!verifyPairingProof(body.clientPublicKey, body.proof, transcript)) {
        sendError(res, 400, 'pairing_failed');
        return;
      }
      challenge.used = true;
      const claimId = `claim_syn_${crypto.randomBytes(8).toString('hex')}`;
      const pollSecret = crypto.randomBytes(32).toString('base64url');
      const verificationNumber = `3079${String(10 + state.claims.size).slice(-2)}`;
      const claim = {
        claimId,
        pollSecret,
        verificationNumber,
        flow,
        status: 'pending_physical_approval',
        expiresAt: nowIso(120000),
        createdAt: Date.now(),
        approvedDelivered: false,
        sessionToken: null,
      };
      state.claims.set(claimId, claim);
      sendJson(res, 202, {
        protocolVersion: '1.0',
        claimId,
        pollSecret,
        kind: 'browser',
        status: 'pending_physical_approval',
        verificationNumber,
        expiresAt: claim.expiresAt,
      });
      return;
    }

    const claimStatusMatch = pathname.match(/^\/v1\/pairings\/claims\/([^/]+)\/status$/);
    if (method === 'POST' && claimStatusMatch) {
      const claimId = decodeURIComponent(claimStatusMatch[1]);
      const claim = state.claims.get(claimId);
      const body = await readBody(req);
      if (!claim || !body || body.protocolVersion !== '1.0' || body.pollSecret !== claim.pollSecret) {
        sendError(res, 401, 'pairing_failed');
        return;
      }
      if (claim.status === 'pending_physical_approval') {
        sendJson(res, 200, {
          protocolVersion: '1.0',
          claimId,
          kind: 'browser',
          status: 'pending_physical_approval',
          verificationNumber: claim.verificationNumber,
          expiresAt: claim.expiresAt,
        });
        return;
      }
      if (claim.status === 'rejected') {
        sendJson(res, 200, { protocolVersion: '1.0', claimId, kind: 'browser', status: 'rejected', reason: 'tv_rejected' });
        return;
      }
      if (claim.status === 'approved' && !claim.approvedDelivered) {
        claim.approvedDelivered = true;
        const token = crypto.randomBytes(32).toString('base64url');
        const grants = grantsForFlow(claim.flow);
        const csrfToken = crypto.randomBytes(24).toString('base64url');
        state.sessions.set(token, {
          token,
          csrfToken,
          grants,
          flow: claim.flow,
          createdAt: nowIso(),
          lastActivityAt: nowIso(),
        });
        claim.sessionToken = token;
        const grant = grants[0];
        sendJson(res, 200, {
          protocolVersion: '1.0',
          claimId,
          kind: 'browser',
          status: 'approved',
          grant,
        }, {
          'Set-Cookie': `__Host-masach_session=${token}; Secure; HttpOnly; SameSite=Strict; Path=/`,
        });
        return;
      }
      sendJson(res, 200, { protocolVersion: '1.0', claimId, kind: 'browser', status: 'consumed' });
      return;
    }

    // Authenticated browser API
    let session = getSession(req);
    if (pathname === '/v1/session' && method === 'DELETE') {
      if (!session || session.expired) {
        sendError(res, 401, 'session_expired');
        return;
      }
      if (req.headers.origin !== origin) {
        sendError(res, 403, 'origin_not_allowed');
        return;
      }
      if (req.headers['x-masach-csrf'] !== session.csrfToken) {
        sendError(res, 403, 'csrf_invalid');
        return;
      }
      state.sessions.delete(session.token);
      sendJson(res, 200, { protocolVersion: '1.0', status: 'logged_out' }, {
        'Set-Cookie': '__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0',
      });
      return;
    }
    if (pathname === '/v1/session' && method === 'GET') {
      if (!session || session.expired) {
        sendError(res, 401, 'session_expired');
        return;
      }
      sendJson(res, 200, {
        protocolVersion: '1.0',
        session: {
          createdAt: session.createdAt,
          lastActivityAt: nowIso(),
          idleExpiresAt: nowIso(1800000),
          absoluteExpiresAt: nowIso(43200000),
          renewalRequiresLocalApproval: true,
        },
        csrfToken: session.csrfToken,
        grants: session.grants,
      });
      return;
    }

    if (!session || session.expired) {
      sendError(res, 401, 'session_expired');
      return;
    }

    if (method === 'GET' && pathname === '/v1/devices') {
      const canRead = session.grants.some((g) => g.permissions.includes('device.read'));
      if (!canRead) {
        sendError(res, 403, 'forbidden');
        return;
      }
      sendJson(res, 200, { protocolVersion: '1.0', devices: deviceListFor(session) });
      return;
    }

    const deviceMatch = pathname.match(/^\/v1\/devices\/([^/]+)$/);
    if (method === 'GET' && deviceMatch) {
      const deviceId = decodeURIComponent(deviceMatch[1]);
      const grant = activeGrantFor(session, deviceId);
      if (!grant || !grant.permissions.includes('device.read')) {
        sendError(res, 404, 'not_found');
        return;
      }
      sendJson(res, 200, { protocolVersion: '1.0', device: deviceSummary(state.devices[deviceId], grant) });
      return;
    }

    if (method === 'POST' && pathname === '/v1/devices/dev_synthetic_living/home') {
      if (req.headers['x-masach-csrf'] !== session.csrfToken) return sendError(res, 403, 'csrf_invalid');
      control.restoreHome('dev_synthetic_living');
      return sendJson(res, 202, { status: 'sent' });
    }

    if (method === 'POST' && pathname === '/v1/devices/dev_synthetic_living/volume') {
      if (req.headers['x-masach-csrf'] !== session.csrfToken) return sendError(res, 403, 'csrf_invalid');
      const body = await readBody(req);
      (control.state.volumeKeys ||= []).push(body.key);
      return sendJson(res, 202, { status: 'sent' });
    }

    const appsMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/apps$/);
    if (method === 'GET' && appsMatch) {
      const deviceId = decodeURIComponent(appsMatch[1]);
      const grant = activeGrantFor(session, deviceId);
      if (!grant) {
        sendError(res, 404, 'not_found');
        return;
      }
      if (!grant.permissions.includes('device.read')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      const allowed = grant.role === 'room_owner'
        || (grant.role === 'family_remote' && grant.permissions.includes('apps.list_visible'));
      if (!allowed) {
        sendError(res, 403, 'forbidden');
        return;
      }
      const catalog = state.appCatalogs[deviceId] || null;
      const hidden = new Set(state.profiles[deviceId]?.hidden || []);
      const visibleApps = catalog
        ? catalog.visibleApps.filter((app) => !hidden.has(app.packageId))
        : [];
      sendJson(res, 200, {
        protocolVersion: '1.0',
        deviceId,
        availability: catalog ? 'available' : 'unknown',
        catalog: catalog ? {
          revision: catalog.revision,
          reportedAt: catalog.reportedAt,
          visibleApps,
        } : null,
      });
      return;
    }

    const profileMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/profile$/);
    if (method === 'GET' && profileMatch) {
      const deviceId = decodeURIComponent(profileMatch[1]);
      const grant = activeGrantFor(session, deviceId);
      if (!grant) {
        sendError(res, 404, 'not_found');
        return;
      }
      if (grant.role === 'family_remote') {
        const base = state.profiles[deviceId];
        const visibleApps = [
          { packageId: 'com.example.synthetic.settings', label: 'הגדרות' },
          { packageId: 'com.example.synthetic.music', label: 'מוזיקה' },
        ];
        sendJson(res, 200, {
          schemaVersion: 1,
          view: 'family_remote',
          revision: base.revision,
          etag: `"masach-profile-v1:${base.revision}:family"`,
          visibleApps,
        }, { ETag: `"masach-profile-v1:${base.revision}:family"` });
        return;
      }
      if (grant.role !== 'room_owner') {
        sendError(res, 403, 'forbidden');
        return;
      }
      const profile = state.profiles[deviceId];
      sendJson(res, 200, profile, { ETag: profile.etag });
      return;
    }

    if (method === 'PUT' && profileMatch) {
      const deviceId = decodeURIComponent(profileMatch[1]);
      if (!checkBrowserWrite(req, res, session)) return;
      const grant = activeGrantFor(session, deviceId);
      if (!grant || grant.role !== 'room_owner' || !grant.permissions.includes('profile.write')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      const ifMatch = req.headers['if-match'];
      if (!ifMatch) {
        sendError(res, 428, 'precondition_required');
        return;
      }
      if (!/^"masach-profile-v1:[0-9]+:owner"$/.test(ifMatch)) {
        sendError(res, 400, 'invalid_request');
        return;
      }
      const body = await readBody(req);
      if (!body || body.schemaVersion !== 1 || !Array.isArray(body.order) || !Array.isArray(body.hidden)
        || !body.hidden.every((pkg) => body.order.includes(pkg))) {
        sendError(res, 400, 'invalid_request');
        return;
      }
      const profile = state.profiles[deviceId];
      if (ifMatch !== profile.etag) {
        const changedFields = PROFILE_COPY_FIELDS.filter((field) => {
          if (field === 'order' || field === 'hidden') {
            return JSON.stringify(profile[field] || []) !== JSON.stringify(body[field] || []);
          }
          return profile[field] !== body[field];
        });
        sendJson(res, 412, {
          error: {
            code: 'profile_conflict',
            message: 'הפרופיל השתנה במקום אחר.',
            supportCode: SUPPORT,
            retryable: true,
            details: {
              expectedEtag: ifMatch,
              currentEtag: profile.etag,
              currentRevision: profile.revision,
              conflictSide: 'target',
              conflictPaths: changedFields.length ? changedFields : ['roomName'],
            },
          },
        });
        return;
      }
      const next = editableProfile(body);
      profile.revision += 1;
      profile.etag = profileOwnerEtag(profile.revision);
      Object.assign(profile, next);
      if (state.devices[deviceId]) state.devices[deviceId].name = next.roomName;
      sendJson(res, 200, {
        protocolVersion: '1.0',
        deviceId,
        applied: true,
        revision: profile.revision,
        etag: profile.etag,
      }, { ETag: profile.etag });
      return;
    }

    const copyPreviewMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/profile\/copy-preview$/);
    if (method === 'POST' && copyPreviewMatch) {
      const targetId = decodeURIComponent(copyPreviewMatch[1]);
      if (!checkBrowserWrite(req, res, session)) return;
      const targetGrant = activeGrantFor(session, targetId);
      if (!targetGrant || targetGrant.role !== 'room_owner'
        || !targetGrant.permissions.includes('profile.read')
        || !targetGrant.permissions.includes('profile.write')) {
        sendError(res, targetGrant ? 403 : 404, targetGrant ? 'forbidden' : 'not_found');
        return;
      }
      const body = await readBody(req);
      const sourceId = body && body.sourceDeviceId;
      const sourceGrant = sourceId ? activeGrantFor(session, sourceId) : null;
      if (!sourceGrant) {
        sendError(res, 404, 'not_found');
        return;
      }
      if (sourceGrant.role !== 'room_owner' || !sourceGrant.permissions.includes('profile.read')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      if (!Array.isArray(body.fields) || !body.fields.length
        || !body.fields.every((field) => PROFILE_COPY_FIELDS.includes(field))
        || sourceId === targetId) {
        sendError(res, 400, 'invalid_request');
        return;
      }
      const source = state.profiles[sourceId];
      const target = state.profiles[targetId];
      const proposal = copyProposal(source, target, body.fields);
      const changedFields = PROFILE_COPY_FIELDS.filter((field) => body.fields.includes(field)
        && JSON.stringify(proposal.current[field]) !== JSON.stringify(proposal.proposed[field]));
      sendJson(res, 200, {
        protocolVersion: '1.0',
        sourceDeviceId: sourceId,
        targetDeviceId: targetId,
        sourceRevision: source.revision,
        targetRevision: target.revision,
        sourceEtag: source.etag,
        targetEtag: target.etag,
        fields: body.fields,
        current: proposal.current,
        proposed: proposal.proposed,
        changedFields,
        sharedPackageIds: proposal.sharedPackageIds,
        missingFromTargetPackageIds: proposal.missingFromTargetPackageIds,
        preservedTargetOnlyPackageIds: proposal.preservedTargetOnlyPackageIds,
        requiresExplicitConfirmation: true,
      });
      return;
    }

    const copyCommitMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/profile\/copy$/);
    if (method === 'POST' && copyCommitMatch) {
      const targetId = decodeURIComponent(copyCommitMatch[1]);
      if (!checkBrowserWrite(req, res, session)) return;
      const targetGrant = activeGrantFor(session, targetId);
      if (!targetGrant || targetGrant.role !== 'room_owner'
        || !targetGrant.permissions.includes('profile.read')
        || !targetGrant.permissions.includes('profile.write')) {
        sendError(res, targetGrant ? 403 : 404, targetGrant ? 'forbidden' : 'not_found');
        return;
      }
      const body = await readBody(req);
      const sourceId = body && body.sourceDeviceId;
      const sourceGrant = sourceId ? activeGrantFor(session, sourceId) : null;
      if (!sourceGrant) {
        sendError(res, 404, 'not_found');
        return;
      }
      if (sourceGrant.role !== 'room_owner' || !sourceGrant.permissions.includes('profile.read')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      const ifMatch = req.headers['if-match'];
      if (!ifMatch) {
        sendError(res, 428, 'precondition_required');
        return;
      }
      const source = state.profiles[sourceId];
      const target = state.profiles[targetId];
      if (body.confirmed !== true || !Array.isArray(body.fields)
        || !Array.isArray(body.acknowledgedMissingPackageIds)
        || sourceId === targetId
        || JSON.stringify([...body.acknowledgedMissingPackageIds].sort()) !== JSON.stringify(
          [...copyProposal(source, target, body.fields).missingFromTargetPackageIds].sort(),
        )) {
        sendError(res, 400, 'invalid_request');
        return;
      }
      if (ifMatch !== target.etag) {
        sendJson(res, 412, {
          error: {
            code: 'profile_conflict',
            message: 'הפרופיל השתנה במקום אחר.',
            supportCode: SUPPORT,
            retryable: true,
            details: {
              expectedEtag: ifMatch,
              currentEtag: target.etag,
              currentRevision: target.revision,
              conflictSide: 'target',
              conflictPaths: body.fields,
            },
          },
        });
        return;
      }
      if (body.sourceEtag !== source.etag) {
        sendJson(res, 412, {
          error: {
            code: 'profile_conflict',
            message: 'הפרופיל השתנה במקום אחר.',
            supportCode: SUPPORT,
            retryable: true,
            details: {
              expectedEtag: body.sourceEtag,
              currentEtag: source.etag,
              currentRevision: source.revision,
              conflictSide: 'source',
              conflictPaths: body.fields,
            },
          },
        });
        return;
      }
      const proposal = copyProposal(source, target, body.fields);
      target.revision += 1;
      target.etag = profileOwnerEtag(target.revision);
      Object.assign(target, proposal.proposed);
      if (state.devices[targetId]) state.devices[targetId].name = proposal.proposed.roomName;
      sendJson(res, 200, {
        protocolVersion: '1.0',
        sourceDeviceId: sourceId,
        targetDeviceId: targetId,
        applied: true,
        revision: target.revision,
        etag: target.etag,
        fields: body.fields,
        copiedPackageIds: proposal.copiedPackageIds,
        missingFromTargetPackageIds: proposal.missingFromTargetPackageIds,
        preservedTargetOnlyPackageIds: proposal.preservedTargetOnlyPackageIds,
      }, { ETag: target.etag });
      return;
    }

    const grantsMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/grants$/);
    if (method === 'GET' && grantsMatch) {
      const deviceId = decodeURIComponent(grantsMatch[1]);
      const grant = activeGrantFor(session, deviceId);
      if (!grant || grant.role !== 'room_owner' || !grant.permissions.includes('grant.read')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      sendJson(res, 200, {
        protocolVersion: '1.0',
        deviceId,
        grants: state.grantsCatalog[deviceId] || [],
      });
      return;
    }

    const revokeMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/grants\/([^/]+)$/);
    if (method === 'DELETE' && revokeMatch) {
      const deviceId = decodeURIComponent(revokeMatch[1]);
      const grantId = decodeURIComponent(revokeMatch[2]);
      if (!checkBrowserWrite(req, res, session)) return;
      const viewerGrant = activeGrantFor(session, deviceId);
      if (!viewerGrant || viewerGrant.role !== 'room_owner' || !viewerGrant.permissions.includes('grant.revoke')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      const catalog = state.grantsCatalog[deviceId] || [];
      const target = catalog.find((g) => g.grantId === grantId);
      if (!target) {
        sendError(res, 404, 'not_found');
        return;
      }
      if (!target.revokedAt) {
        target.revokedAt = nowIso();
        target.status = 'revoked';
      }
      for (const s of state.sessions.values()) {
        for (const g of s.grants) {
          if (g.grantId === grantId) {
            g.revokedAt = target.revokedAt;
            g.status = 'revoked';
          }
        }
      }
      sendJson(res, 200, {
        protocolVersion: '1.0',
        grantId,
        deviceId,
        status: 'revoked',
        revokedAt: target.revokedAt,
      });
      return;
    }

    const commandsMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/commands$/);
    if (method === 'POST' && commandsMatch) {
      const deviceId = decodeURIComponent(commandsMatch[1]);
      if (!checkBrowserWrite(req, res, session)) return;
      const grant = activeGrantFor(session, deviceId);
      const device = state.devices[deviceId];
      if (!grant || !device) {
        sendError(res, 404, 'not_found');
        return;
      }
      const body = await readBody(req);
      if (!body || body.protocolVersion !== '1.0' || typeof body.requestId !== 'string'
        || typeof body.action !== 'string' || !body.params || typeof body.params !== 'object') {
        sendError(res, 400, 'invalid_request');
        return;
      }
      const action = body.action;
      const requiresControl = ['nav.left', 'nav.right', 'nav.up', 'nav.down', 'select', 'back', 'openApp', 'stopPlayback'];
      if (requiresControl.includes(action) && !grant.permissions.includes('remote.control')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      if (action === 'openApp' && !grant.permissions.includes('remote.open_app')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      if (action === 'openLink' && !grant.permissions.includes('link.share')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      if (device.availability !== 'online' || !device.state) {
        sendError(res, 503, 'no_live_connection');
        return;
      }
      if (action === 'openApp') {
        const catalog = state.appCatalogs[deviceId];
        const hidden = new Set(state.profiles[deviceId]?.hidden || []);
        const visible = catalog
          ? catalog.visibleApps.filter((app) => !hidden.has(app.packageId))
          : [];
        if (!catalog || !visible.some((app) => app.packageId === body.params.packageId)) {
          sendError(res, 409, 'conflict');
          return;
        }
      }
      if (device.state.localApproval?.active) {
        if (action === 'stopPlayback') {
          // allowed during modal
        } else {
          sendError(res, 409, 'approval_modal_active');
          return;
        }
      }
      const existing = state.requestsById.get(body.requestId);
      if (existing) {
        sendJson(res, 202, existing.receipt);
        return;
      }
      const acceptedAt = nowIso();
      const expiresAt = nowIso(action === 'openLink' ? 10000 : 2000);
      const receipt = {
        protocolVersion: '1.0',
        deviceId,
        requestId: body.requestId,
        action,
        status: 'accepted',
        duplicate: false,
        acceptedAt,
        expiresAt,
      };
      const cmd = {
        deviceId,
        requestId: body.requestId,
        action,
        params: body.params,
        grantId: grant.grantId,
        role: grant.role,
        status: 'pending',
        acceptedAt,
        expiresAt,
        completedAt: null,
        result: null,
        rejection: null,
        hold: Boolean(state.holdNextCommand),
        receipt,
      };
      if (state.holdNextCommand) state.holdNextCommand = null;
      state.commands.set(body.requestId, cmd);
      state.requestsById.set(body.requestId, { receipt, cmd });
      if (grant.role === 'guest_share') {
        if (grant.scope.kind === 'single_link_item' && grant.scope.remainingItems <= 0) {
          cmd.status = 'rejected';
          cmd.rejection = { code: 'approval_expired', retryable: false };
          cmd.completedAt = nowIso();
        } else {
          device.state.foreground = 'approval_modal';
          device.state.remote = { status: 'approval_modal', acceptingCommands: false, reason: 'approval_modal_active' };
          device.state.localApproval = { active: true, kind: 'guest_link' };
        }
      }
      sendJson(res, 202, receipt);
      return;
    }

    const commandStatusMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/commands\/([^/]+)$/);
    if (method === 'GET' && commandStatusMatch) {
      const deviceId = decodeURIComponent(commandStatusMatch[1]);
      const requestId = decodeURIComponent(commandStatusMatch[2]);
      const grant = activeGrantFor(session, deviceId);
      const cmd = state.commands.get(requestId);
      if (!grant || !cmd || cmd.deviceId !== deviceId) {
        sendError(res, 404, 'not_found');
        return;
      }
      if (cmd.status === 'pending' && !cmd.hold) {
        completeCommand(cmd);
      }
      sendJson(res, 200, {
        protocolVersion: '1.0',
        deviceId,
        requestId,
        action: cmd.action,
        status: cmd.status,
        acceptedAt: cmd.acceptedAt,
        expiresAt: cmd.expiresAt,
        completedAt: cmd.completedAt,
        result: cmd.result,
        rejection: cmd.rejection,
      });
      return;
    }

    const updatesMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/updates$/);
    if (method === 'GET' && updatesMatch) {
      const deviceId = decodeURIComponent(updatesMatch[1]);
      const grant = activeGrantFor(session, deviceId);
      if (!grant || grant.role !== 'room_owner' || !grant.permissions.includes('update.read')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      sendJson(res, 200, updateViewFor(deviceId));
      return;
    }

    const updateCommandsMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/updates\/commands$/);
    if (method === 'POST' && updateCommandsMatch) {
      const deviceId = decodeURIComponent(updateCommandsMatch[1]);
      if (!checkBrowserWrite(req, res, session)) return;
      const grant = activeGrantFor(session, deviceId);
      if (!grant || grant.role !== 'room_owner' || !grant.permissions.includes('update.request')) {
        sendError(res, 403, 'forbidden');
        return;
      }
      const body = await readBody(req);
      if (!body || body.protocolVersion !== '1.0' || typeof body.requestId !== 'string'
        || !['check', 'setMode', 'requestDownload'].includes(body.action)) {
        sendError(res, 400, 'invalid_request');
        return;
      }
      if (body.action === 'setMode' && !['manual', 'check_notify', 'check_auto_download'].includes(body.mode)) {
        sendError(res, 400, 'invalid_request');
        return;
      }
      const device = state.devices[deviceId];
      if (device.availability !== 'online' || !device.state) {
        sendError(res, 503, 'no_live_connection');
        return;
      }
      const acceptedAt = nowIso();
      const expiresAt = nowIso(5000);
      const receipt = {
        protocolVersion: '1.0',
        deviceId,
        requestId: body.requestId,
        action: body.action,
        status: 'accepted',
        duplicate: false,
        acceptedAt,
        expiresAt,
      };
      const record = {
        deviceId,
        requestId: body.requestId,
        action: body.action,
        mode: body.mode,
        status: 'pending',
        acceptedAt,
        completedAt: null,
        rejectionCode: null,
        expiresAt,
      };
      state.updateCommands.set(body.requestId, record);
      state.requestsById.set(body.requestId, { receipt, cmd: record });
      sendJson(res, 202, receipt);
      return;
    }

    const updateCommandStatusMatch = pathname.match(/^\/v1\/devices\/([^/]+)\/updates\/commands\/([^/]+)$/);
    if (method === 'GET' && updateCommandStatusMatch) {
      const deviceId = decodeURIComponent(updateCommandStatusMatch[1]);
      const requestId = decodeURIComponent(updateCommandStatusMatch[2]);
      const grant = activeGrantFor(session, deviceId);
      const record = state.updateCommands.get(requestId);
      if (!grant || !record || record.deviceId !== deviceId) {
        sendError(res, 404, 'not_found');
        return;
      }
      if (record.status === 'pending') completeUpdateCommand(record);
      sendJson(res, 200, {
        protocolVersion: '1.0',
        deviceId,
        requestId,
        action: record.action,
        status: record.status,
        acceptedAt: record.acceptedAt,
        completedAt: record.completedAt,
        rejectionCode: record.rejectionCode,
      });
      return;
    }

    sendError(res, 404, 'not_found');
  }

  function completeCommand(cmd) {
    const device = state.devices[cmd.deviceId];
    const deviceId = cmd.deviceId;
    if (state.rejectNextCommandWith) {
      cmd.status = 'rejected';
      cmd.rejection = { code: state.rejectNextCommandWith, retryable: false };
      cmd.completedAt = nowIso();
      state.rejectNextCommandWith = null;
      return;
    }
    if (state.unknownNextCommand) {
      cmd.status = 'unknown';
      cmd.result = null;
      cmd.rejection = null;
      cmd.completedAt = null;
      state.unknownNextCommand = false;
      return;
    }
    cmd.completedAt = nowIso();
    if (cmd.action === 'openLink') {
      if (cmd.role === 'guest_share') {
        const catalogGrant = state.grantsCatalog[deviceId].find((g) => g.grantId === cmd.grantId);
        if (catalogGrant?.scope?.kind === 'single_link_item') {
          catalogGrant.scope.remainingItems = 0;
        }
        for (const s of state.sessions.values()) {
          for (const g of s.grants) {
            if (g.grantId === cmd.grantId && g.scope?.kind === 'single_link_item') {
              g.scope.remainingItems = 0;
            }
          }
        }
        device.state.foreground = 'home';
        device.state.remote = { status: 'active', acceptingCommands: true, reason: null };
        device.state.localApproval = { active: false, kind: null };
      }
      const mode = cmd.params.openMode;
      cmd.status = 'applied';
      if (mode === 'browser') {
        cmd.result = { outcome: 'link_opened', disposition: 'external_browser_handoff', handedOff: true };
        device.state.foreground = 'external_app';
        device.state.remote = { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' };
      } else if (mode === 'player') {
        cmd.result = { outcome: 'link_opened', disposition: 'built_in_player_opening', handedOff: false };
      } else {
        cmd.result = { outcome: 'link_opened', disposition: 'built_in_player_opening', handedOff: false };
      }
      return;
    }
    if (cmd.action === 'openApp') {
      cmd.status = 'applied';
      cmd.result = { outcome: 'app_launched', disposition: null, handedOff: false };
      device.state.foreground = 'external_app';
      device.state.remote = { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' };
      return;
    }
    if (cmd.action === 'stopPlayback') {
      if (device.state.playback?.status === 'playing' && device.state.playback.route === 'built_in_player') {
        cmd.status = 'applied';
        cmd.result = { outcome: 'playback_stopped', disposition: null, handedOff: false };
        device.state.playback = {
          ...device.state.playback,
          status: 'ended',
          updatedAt: nowIso(),
        };
      } else {
        cmd.status = 'rejected';
        cmd.rejection = { code: 'handoff_not_controllable', retryable: false };
      }
      return;
    }
    const outcomes = {
      'nav.left': 'navigated',
      'nav.right': 'navigated',
      'nav.up': 'navigated',
      'nav.down': 'navigated',
      select: 'selected',
      back: 'back_pressed',
    };
    cmd.status = 'applied';
    cmd.result = { outcome: outcomes[cmd.action] || 'selected', disposition: null, handedOff: false };
  }

  function completeUpdateCommand(record) {
    record.completedAt = nowIso();
    const view = state.updates[record.deviceId];
    if (record.action === 'check') {
      if (view.state) {
        view.state.lastCheck = { status: 'succeeded', checkedAt: nowIso(), errorCode: null };
        view.state.updatedAt = nowIso();
      }
      record.status = 'acknowledged';
      return;
    }
    if (record.action === 'setMode') {
      if (view.state) {
        view.state.autoUpdate = { mode: record.mode, updatedAt: nowIso() };
        view.state.updatedAt = nowIso();
      }
      record.status = 'acknowledged';
      return;
    }
    if (record.action === 'requestDownload') {
      if (view.state?.download?.status === 'ready') {
        record.status = 'rejected';
        record.rejectionCode = 'download_not_needed';
        return;
      }
      if (view.state?.download) {
        view.state.download = {
          ...view.state.download,
          status: 'downloading',
          bytesDownloaded: 1024,
          totalBytes: 12582912,
          startedAt: nowIso(),
          errorCode: null,
        };
        view.state.updatedAt = nowIso();
      }
      record.status = 'acknowledged';
    }
  }

  function setScenarioOfflineUpdateUnavailable() {
    const view = state.updates.dev_synthetic_bedroom;
    view.availability = 'unavailable';
    view.stale = true;
    view.state = {
      ...view.state,
      install: {
        ...view.state.install,
        status: 'verified',
        requestedVersionCode: 3,
        approvedAt: nowIso(-300000),
        installerOpenedAt: nowIso(-300000),
        verifiedVersionCode: 3,
        verifiedAt: nowIso(-200000),
        errorCode: null,
      },
      verification: {
        status: 'verified',
        expectedVersionCode: 3,
        reportedVersionCode: 3,
        verifiedAt: nowIso(-200000),
      },
    };
    state.devices.dev_synthetic_bedroom.availability = 'unavailable';
    state.devices.dev_synthetic_bedroom.state = null;
    state.devices.dev_synthetic_bedroom.lastSeen = nowIso(-300000);
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const pathname = url.pathname;
    let bodyForLog = null;
    if (pathname.startsWith('/v1/')) {
      const origReq = req;
      // Request bodies are parsed inside handlers; record metadata here and
      // body snapshots through the request log when handlers consume them.
      const logEntry = {
        method: req.method,
        path: pathname,
        origin: req.headers.origin || null,
        csrfPresent: Boolean(req.headers['x-masach-csrf']),
        cookiePresent: Boolean(req.headers.cookie),
        status: null,
        body: null,
      };
      requests.push(logEntry);
      const originalWriteHead = res.writeHead.bind(res);
      res.writeHead = (status, headers) => {
        logEntry.status = status;
        return originalWriteHead(status, headers);
      };
      try {
        await handleApi(req, res, url);
      } catch (err) {
        if (!res.headersSent) sendError(res, 500, 'internal_error');
        else res.end();
      }
      // Body snapshot for test assertions: handlers don't attach it, so tests
      // inspect state commands and recently submitted state explicitly.
      void origReq;
      void bodyForLog;
      return;
    }

    // Static files
    let filePath;
    if (pathname === '/' || pathname === '/index.html') filePath = path.join(REMOTE_ROOT, 'index.html');
    else if (pathname === '/pair' || pathname === '/pair/' || pathname === '/pair.html') filePath = path.join(REMOTE_ROOT, 'pair.html');
    else if (pathname === '/manifest.webmanifest') filePath = path.join(REMOTE_ROOT, 'manifest.webmanifest');
    else if (pathname.startsWith('/assets/')) {
      const rel = path.normalize(pathname.slice('/assets/'.length));
      if (rel.startsWith('..') || path.isAbsolute(rel)) {
        res.writeHead(403).end('forbidden');
        return;
      }
      filePath = path.join(REMOTE_ROOT, 'assets', rel);
    } else {
      res.writeHead(404, { 'Content-Type': 'text/plain' }).end('not found');
      return;
    }
    if (!filePath.startsWith(REMOTE_ROOT)) {
      res.writeHead(403).end('forbidden');
      return;
    }
    fs.readFile(filePath, (err, data) => {
      if (err) {
        res.writeHead(404, { 'Content-Type': 'text/plain' }).end('not found');
        return;
      }
      const ext = path.extname(filePath).toLowerCase();
      const headers = {
        'Content-Type': MIME[ext] || 'application/octet-stream',
        'Content-Length': data.length,
        'X-Content-Type-Options': 'nosniff',
        'X-Frame-Options': 'DENY',
        'Referrer-Policy': 'no-referrer',
      };
      if (ext === '.html') {
        headers['Cache-Control'] = 'no-store';
        headers['Content-Security-Policy'] = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
      } else {
        headers['Cache-Control'] = 'public, max-age=3600';
      }
      res.writeHead(200, headers);
      res.end(data);
    });
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const address = server.address();
  const port = address.port;
  origin = `http://127.0.0.1:${port}`;

  const control = {
    get origin() { return origin; },
    get requests() { return requests; },
    get state() { return state; },
    get lastClaim() {
      const claims = [...state.claims.values()];
      return claims[claims.length - 1] || null;
    },
    approveLatestClaim() {
      const claim = control.lastClaim;
      if (!claim) return null;
      claim.status = 'approved';
      return { claimId: claim.claimId, verificationNumber: claim.verificationNumber };
    },
    rejectLatestClaim() {
      const claim = control.lastClaim;
      if (!claim) return null;
      claim.status = 'rejected';
      return { claimId: claim.claimId, verificationNumber: claim.verificationNumber };
    },
    holdNextCommand() { state.holdNextCommand = true; },
    rejectNextCommand(code) { state.rejectNextCommandWith = code; },
    unknownNextCommand() { state.unknownNextCommand = true; },
    completeCommand(requestId) {
      const cmd = state.commands.get(requestId);
      if (cmd) {
        cmd.hold = false;
        if (cmd.status === 'pending') completeCommand(cmd);
      }
    },
    commands() { return [...state.commands.values()]; },
    updateCommands() { return [...state.updateCommands.values()]; },
    lastUpdateCommand() {
      const cmds = [...state.updateCommands.values()];
      return cmds[cmds.length - 1] || null;
    },
    lastCommand() {
      const cmds = [...state.commands.values()];
      return cmds[cmds.length - 1] || null;
    },
    setScenarioOfflineUpdateUnavailable,
    restoreHome(deviceId) {
      const device = state.devices[deviceId];
      if (!device) return;
      const fresh = makeDevice(device.id, { id: device.roomId, name: device.name }, device.name, null, device.revision);
      device.state = fresh.state;
      device.availability = 'online';
      device.lastSeen = nowIso();
    },
    setPlaying(deviceId) {
      const device = state.devices[deviceId];
      if (!device || !device.state) return;
      device.state.foreground = 'builtin_player';
      device.state.remote = { status: 'paused', acceptingCommands: false, reason: 'home_not_foreground' };
      device.state.playback = {
        status: 'playing',
        route: 'built_in_player',
        requestId: 'req_syn_play_0001',
        errorCode: null,
        firstFrameAt: nowIso(),
        updatedAt: nowIso(),
      };
      device.state.localApproval = { active: false, kind: null };
    },
    clearAppCatalog(deviceId) {
      delete state.appCatalogs[deviceId];
    },
    setAppCatalog(deviceId, visibleApps) {
      const previous = state.appCatalogs[deviceId];
      state.appCatalogs[deviceId] = {
        revision: (previous?.revision ?? 0) + 1,
        reportedAt: nowIso(),
        visibleApps: structuredClone(visibleApps),
      };
    },
    reset,
    hasDecisionPathBeenCalled() {
      return requests.some((r) => /\/v1\/tv\/pairing-claims\//.test(r.path));
    },
  };

  return {
    url: origin,
    port,
    control,
    close: () => new Promise((resolve) => server.close(resolve)),
  };
}
