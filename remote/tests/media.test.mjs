import test from 'node:test';
import assert from 'node:assert/strict';
import { createApi, ApiError } from '../assets/api.js';
import {
  IMAGE_TRANSFER_MAX_BYTES,
  canOpenMediaPanel,
  canStartImageTransfer,
  classifyImageSelection,
  deriveTransferCancelResponse,
  deriveTransferChunkResponse,
  deriveTransferCompleteResponse,
  deriveTransferCreateResponse,
  deriveTransferStatusResponse,
  guestApprovalFromError,
  guestImageTransferEligible,
  imageTransferCapability,
  isGuestApprovalRejected,
  parseImageDimensions,
  planChunkRange,
  sha256Hex,
  transferErrorPresentation,
  transferRejectionKey,
  validateImageSelection,
} from '../assets/domain.js';
import {
  IMAGE_VERIFY_POLL_TIMEOUT_MS,
  VIDEO_VERIFY_POLL_TIMEOUT_MS,
  VIDEO_VERIFY_WORKER_WALL_TIMEOUT_MS,
  pollTransferVerification,
  runTransferUpload,
  verifyPollTimeoutMs,
} from '../assets/media.js';
import { renderMediaPanelOnly, renderMediaScreenOnly } from '../assets/ui.js';
import { MESSAGES, translate } from '../assets/i18n.js';

const PNG_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2nGQAAAAASUVORK5CYII=';
const PNG_BYTES = new Uint8Array(Buffer.from(PNG_B64, 'base64'));
const PNG_SHA = '1f163b441b8543d3d4c6386b76dde285497ed42a474e80f9d6e3f933041e00d9';
const SHA_A = 'a'.repeat(64);
const DEVICE_ID = 'dev_synthetic_living';
const TRANSFER_ID = 'transfer_synthetic_0001';

function jpegHeader(width = 3, height = 2) {
  return new Uint8Array([
    0xFF, 0xD8,
    0xFF, 0xC0, 0x00, 0x11, 0x08,
    (height >> 8) & 0xFF, height & 0xFF,
    (width >> 8) & 0xFF, width & 0xFF,
    0x03, 0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01,
    0xFF, 0xD9,
  ]);
}

function pngHeader(width, height) {
  const bytes = new Uint8Array(33);
  bytes.set([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]);
  bytes.set([0, 0, 0, 13], 8);
  bytes.set([0x49, 0x48, 0x44, 0x52], 12);
  bytes[16] = (width >>> 24) & 0xFF;
  bytes[17] = (width >>> 16) & 0xFF;
  bytes[18] = (width >>> 8) & 0xFF;
  bytes[19] = width & 0xFF;
  bytes[20] = (height >>> 24) & 0xFF;
  bytes[21] = (height >>> 16) & 0xFF;
  bytes[22] = (height >>> 8) & 0xFF;
  bytes[23] = height & 0xFF;
  bytes[24] = 8;
  bytes[25] = 2;
  return bytes;
}

function heicHeader(brand = 'heic') {
  const bytes = new Uint8Array(24);
  bytes.set([0, 0, 0, 24], 0);
  bytes.set(Buffer.from('ftyp' + brand + '0000mif1'), 4);
  return bytes;
}

function mp4Header() {
  const bytes = new Uint8Array(24);
  bytes.set([0, 0, 0, 24], 0);
  bytes.set(Buffer.from('ftypisom0000isom'), 4);
  return bytes;
}

function grant(role, extra = {}) {
  const permissions = role === 'room_owner'
    ? ['device.read', 'remote.control', 'remote.open_app', 'link.share', 'profile.read', 'profile.write', 'grant.read', 'grant.revoke', 'update.read', 'update.request', 'transfer.create']
    : role === 'family_remote'
      ? ['device.read', 'remote.control', 'remote.open_app', 'apps.list_visible']
      : ['link.share'];
  return {
    grantId: `grant_${role}_0001`,
    deviceId: DEVICE_ID,
    role,
    permissions,
    scope: role === 'guest_share'
      ? { kind: 'single_link_item', remainingItems: 1, requiresTvApprovalPerItem: true }
      : { kind: 'room' },
    status: 'active',
    createdAt: '2026-12-16T10:00:00Z',
    expiresAt: null,
    revokedAt: null,
    ...extra,
  };
}

function device({ transfers = { supported: true, images: true, video: false }, availability = 'online', name = 'סלון', id = DEVICE_ID } = {}) {
  const capabilities = {
    supportedActions: ['nav.left', 'nav.right', 'nav.up', 'nav.down', 'select', 'back', 'openApp', 'openLink', 'stopPlayback'],
    link: { serviceAppRouting: true, builtInPlayer: true, externalBrowser: true, headPreflight: true, rangePreflight: true },
    updates: { supported: true, modes: ['manual', 'check_notify', 'check_auto_download'], tvOnlyInstallApproval: true },
    profile: { etag: true, revision: true },
  };
  if (transfers !== null) capabilities.transfers = transfers;
  return {
    id,
    roomId: 'room_synthetic_living',
    name,
    versions: { versionName: '2.2.0', versionCode: 5, channel: 'stable' },
    lastSeen: '2026-12-16T10:00:00Z',
    availability,
    state: {
      stateRevision: 1,
      reportedAt: '2026-12-16T10:00:00Z',
      foreground: 'home',
      remote: { status: 'active', acceptingCommands: true, reason: null },
      playback: { status: 'idle', route: null, requestId: null, errorCode: null, firstFrameAt: null, updatedAt: '2026-12-16T10:00:00Z' },
      localApproval: { active: false, kind: null },
      profileRevision: 1,
      capabilities,
    },
    capabilities,
    revision: 1,
    access: { grantId: `grant_${id}`, role: 'room_owner' },
  };
}

function quota(extra = {}) {
  return {
    temporaryQuotaBytes: 2147483648,
    reservedFreeDiskBytes: 1073741824,
    maxChunkBytes: 4194304,
    maxConcurrentPerRoom: 1,
    maxConcurrentPerHome: 2,
    absoluteExpirySeconds: 7200,
    abandonedDeleteSeconds: 600,
    unusedTempDeleteSeconds: 900,
    ...extra,
  };
}

function receipt(extra = {}) {
  return {
    receiptId: 'receipt_synthetic_0001',
    transferId: TRANSFER_ID,
    targetDeviceId: DEVICE_ID,
    mediaType: 'image/jpeg',
    sizeBytes: 1048576,
    sha256: SHA_A,
    readyAt: '2026-12-16T10:00:02Z',
    expiresAt: '2026-12-16T12:00:00Z',
    ...extra,
  };
}

function createFixture(extra = {}) {
  return {
    protocolVersion: '1.0',
    transferId: TRANSFER_ID,
    deviceId: DEVICE_ID,
    kind: 'image',
    mediaType: 'image/jpeg',
    sizeBytes: 1048576,
    sha256: SHA_A,
    state: 'created',
    createdAt: '2026-12-16T10:00:00Z',
    expiresAt: '2026-12-16T12:00:00Z',
    quota: quota(),
    ...extra,
  };
}

function chunkFixture(extra = {}) {
  return {
    protocolVersion: '1.0',
    transferId: TRANSFER_ID,
    state: 'uploading',
    receivedBytes: 4194304,
    nextOffset: 4194304,
    maxChunkBytes: 4194304,
    updatedAt: '2026-12-16T10:00:02Z',
    expiresAt: '2026-12-16T12:00:00Z',
    ...extra,
  };
}

function completeFixture(extra = {}) {
  return {
    protocolVersion: '1.0',
    transferId: TRANSFER_ID,
    deviceId: DEVICE_ID,
    state: 'ready_for_target',
    receipt: receipt(),
    ...extra,
  };
}

function statusFixture(extra = {}) {
  return {
    protocolVersion: '1.0',
    transferId: TRANSFER_ID,
    deviceId: DEVICE_ID,
    kind: 'image',
    mediaType: 'image/jpeg',
    sizeBytes: 1048576,
    state: 'verifying',
    receivedBytes: 1048576,
    nextOffset: 1048576,
    createdAt: '2026-12-16T10:00:00Z',
    expiresAt: '2026-12-16T12:00:00Z',
    receipt: null,
    ...extra,
  };
}

function makeResponse(status, payload, headers = {}) {
  const text = payload === undefined ? '' : typeof payload === 'string' ? payload : JSON.stringify(payload);
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(headers),
    text: async () => text,
  };
}

function sessionPayload() {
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
  };
}

function fakeFile(bytes) {
  return {
    size: bytes.length,
    slice(start, end) {
      const part = bytes.slice(start, end);
      return { async arrayBuffer() { return part.buffer.slice(part.byteOffset, part.byteOffset + part.byteLength); } };
    },
  };
}

test('image transfer capability and guest gating follow contract and hub API', () => {
  const owner = grant('room_owner');
  const dev = device();
  assert.deepEqual({ ...imageTransferCapability(dev) }, { supported: true, images: true, video: false });
  assert.equal(canStartImageTransfer(owner, dev), true);
  assert.equal(canStartImageTransfer(grant('family_remote'), dev), false);
  assert.equal(canStartImageTransfer({ ...owner, permissions: ['device.read'] }, dev), false);
  assert.equal(canStartImageTransfer(owner, device({ transfers: null })), false);
  assert.equal(canStartImageTransfer(owner, device({ transfers: { supported: false, images: true } })), false);
  assert.equal(canStartImageTransfer(owner, device({ transfers: { supported: true, images: false, video: true } })), false);
  // Guest eligibility is scope-based because a guest session cannot list devices/capabilities; the hub enforces the TV capability.
  const guest = grant('guest_share');
  assert.equal(guestImageTransferEligible(guest), true);
  assert.equal(canStartImageTransfer(guest, null), true);
  assert.equal(canStartImageTransfer(grant('guest_share', { scope: { kind: 'single_link_item', remainingItems: 0, requiresTvApprovalPerItem: true } }), null), false);
  assert.equal(canStartImageTransfer(grant('guest_share', { scope: { kind: 'single_link_item', remainingItems: 1, requiresTvApprovalPerItem: false } }), null), false);
  assert.equal(canOpenMediaPanel(grant('guest_share', { scope: { kind: 'single_link_item', remainingItems: 0, requiresTvApprovalPerItem: true } }), device({ transfers: null })), true);
  assert.equal(canOpenMediaPanel(grant('family_remote'), dev), false);
  assert.equal(canOpenMediaPanel(owner, device({ transfers: null })), false);
  assert.equal(canOpenMediaPanel(owner, device({ transfers: null }), { status: 'paused', transferId: TRANSFER_ID }), true);
});

test('image validation accepts one JPEG/PNG and rejects HEIC, video, oversized, mismatched and fake files', () => {
  const png = validateImageSelection({
    fileName: 'photo.png', declaredType: 'image/png', sizeBytes: PNG_BYTES.length, headerBytes: PNG_BYTES,
  });
  assert.equal(png.ok, true);
  assert.equal(png.mediaType, 'image/png');
  assert.equal(png.width, 1);
  assert.equal(png.height, 1);
  const jpeg = validateImageSelection({
    fileName: 'photo.jpg', declaredType: 'image/jpeg', sizeBytes: jpegHeader().length, headerBytes: jpegHeader(),
  });
  assert.equal(jpeg.ok, true);
  assert.equal(jpeg.mediaType, 'image/jpeg');
  assert.equal(jpeg.width, 3);
  assert.equal(jpeg.height, 2);
  assert.equal(parseImageDimensions('image/png', pngHeader(10, 20)).width, 10);

  const expectReason = (input, reason) => {
    const result = validateImageSelection(input);
    assert.equal(result.ok, false);
    assert.equal(result.reason, reason);
    assert.match(result.key, /^media\.error\./);
  };
  expectReason({ fileName: 'empty.png', declaredType: 'image/png', sizeBytes: 0, headerBytes: PNG_BYTES }, 'empty');
  expectReason({ fileName: 'big.png', declaredType: 'image/png', sizeBytes: IMAGE_TRANSFER_MAX_BYTES + 1, headerBytes: PNG_BYTES }, 'too_large');
  expectReason({ fileName: 'huge.png', declaredType: 'image/png', sizeBytes: 1000, headerBytes: pngHeader(10000, 5001) }, 'too_many_pixels');
  expectReason({ fileName: 'photo.heic', declaredType: 'image/heic', sizeBytes: 1000, headerBytes: heicHeader() }, 'heic');
  expectReason({ fileName: 'IMG_0001.HEIF', declaredType: '', sizeBytes: 1000, headerBytes: heicHeader() }, 'heic');
  expectReason({ fileName: 'photo.bin', declaredType: 'image/heif', sizeBytes: 1000, headerBytes: PNG_BYTES }, 'heic');
  expectReason({ fileName: 'unknown.bin', declaredType: '', sizeBytes: 1000, headerBytes: heicHeader() }, 'heic');
  expectReason({ fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: 1000, headerBytes: mp4Header() }, 'video');
  expectReason({ fileName: 'clip.mov', declaredType: '', sizeBytes: 1000, headerBytes: mp4Header() }, 'video');
  expectReason({ fileName: 'page.html', declaredType: 'text/html', sizeBytes: 1000, headerBytes: new Uint8Array(Buffer.from('<html>')) }, 'format');
  expectReason({ fileName: 'fake.png', declaredType: 'image/png', sizeBytes: 1000, headerBytes: new Uint8Array(Buffer.from('<html>')) }, 'format');
  expectReason({ fileName: 'mismatch.png', declaredType: 'image/jpeg', sizeBytes: PNG_BYTES.length, headerBytes: PNG_BYTES }, 'mime_mismatch');
  expectReason({ fileName: 'short.jpg', declaredType: 'image/jpeg', sizeBytes: 4, headerBytes: new Uint8Array([0xFF, 0xD8, 0xFF, 0xDA]) }, 'format');
  assert.equal(classifyImageSelection({ fileName: 'blob', declaredType: '', headerBytes: PNG_BYTES }).mediaType, 'image/png');
  assert.equal(parseImageDimensions('image/jpeg', new Uint8Array([0xFF, 0xD8, 0x00])).ok, false);
});

test('SHA-256 digest and bounded chunk planning stay in memory and bounded', async () => {
  const digest = await sha256Hex(new TextEncoder().encode('abc'));
  assert.equal(digest, 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
  assert.equal(await sha256Hex(PNG_BYTES), PNG_SHA);
  const first = planChunkRange(0, 10, 4);
  assert.deepEqual({ ...first }, { ok: true, start: 0, end: 3, total: 10, length: 4 });
  const last = planChunkRange(8, 10, 4);
  assert.deepEqual({ ...last }, { ok: true, start: 8, end: 9, total: 10, length: 2 });
  assert.equal(planChunkRange(10, 10, 4).ok, false);
  assert.equal(planChunkRange(-1, 10, 4).ok, false);
  assert.equal(planChunkRange(0, 10, 0).ok, false);
  // Even a hostile client value cannot exceed the 4 MiB contract chunk.
  const clamped = planChunkRange(0, 10_000_000, 99_000_000);
  assert.equal(clamped.ok, true);
  assert.equal(clamped.length, 4194304);
});

test('transfer response validation fails closed on mismatch, impossible offsets and false receipts', () => {
  const expectedCreate = { deviceId: DEVICE_ID, mediaType: 'image/jpeg', sizeBytes: 1048576, sha256: SHA_A };
  assert.equal(deriveTransferCreateResponse(createFixture(), expectedCreate).valid, true);
  assert.equal(deriveTransferCreateResponse(createFixture({ deviceId: 'dev_other_0001' }), expectedCreate).valid, false);
  assert.equal(deriveTransferCreateResponse(createFixture({ sha256: 'b'.repeat(64) }), expectedCreate).valid, false);
  assert.equal(deriveTransferCreateResponse(createFixture({ state: 'uploading' }), expectedCreate).valid, false);
  assert.equal(deriveTransferCreateResponse(createFixture({ quota: quota({ maxChunkBytes: 4194305 }) }), expectedCreate).valid, false);
  assert.equal(deriveTransferCreateResponse(createFixture({ quota: quota({ maxChunkBytes: 0 }) }), expectedCreate).valid, false);
  assert.equal(deriveTransferCreateResponse(createFixture({ extra: 'ignored' }), expectedCreate).valid, true);

  const expectedChunk = { transferId: TRANSFER_ID, expectedOffset: 0, chunkLength: 4194304, sizeBytes: 1048576 };
  const chunkBadSize = chunkFixture({ receivedBytes: 4194305, nextOffset: 4194305 });
  assert.equal(deriveTransferChunkResponse(chunkBadSize, { ...expectedChunk, sizeBytes: 10485760 }).valid, false);
  const smallChunk = {
    ...chunkFixture(),
    receivedBytes: 100,
    nextOffset: 100,
  };
  const expectedSmall = { transferId: TRANSFER_ID, expectedOffset: 0, chunkLength: 100, sizeBytes: 100 };
  assert.equal(deriveTransferChunkResponse(smallChunk, expectedSmall).valid, true);
  assert.equal(deriveTransferChunkResponse({ ...smallChunk, nextOffset: 99 }, expectedSmall).valid, false);
  assert.equal(deriveTransferChunkResponse({ ...smallChunk, transferId: 'transfer_other_0001' }, expectedSmall).valid, false);
  assert.equal(deriveTransferChunkResponse({ ...smallChunk, maxChunkBytes: 5000000 }, expectedSmall).valid, false);

  assert.equal(deriveTransferStatusResponse(statusFixture()).valid, true);
  assert.equal(deriveTransferStatusResponse(statusFixture({ state: 'created', receivedBytes: 0, nextOffset: 0 })).valid, true);
  assert.equal(deriveTransferStatusResponse(statusFixture({ state: 'ready_for_target', receipt: receipt() })).valid, true);
  assert.equal(deriveTransferStatusResponse(statusFixture({ state: 'ready_for_target', receipt: null })).valid, false);
  assert.equal(deriveTransferStatusResponse(statusFixture({ state: 'verifying', receipt: receipt() })).valid, false);
  assert.equal(deriveTransferStatusResponse(statusFixture({ receipt: receipt({ targetDeviceId: 'dev_other_0001' }) })).valid, false);
  assert.equal(deriveTransferStatusResponse(statusFixture({ nextOffset: 10 })).valid, false);

  const expectedComplete = { transferId: TRANSFER_ID, deviceId: DEVICE_ID, mediaType: 'image/jpeg', sizeBytes: 1048576, sha256: SHA_A };
  assert.equal(deriveTransferCompleteResponse(completeFixture(), expectedComplete).valid, true);
  assert.equal(deriveTransferCompleteResponse(completeFixture({ state: 'verifying', receipt: null }), expectedComplete).valid, true);
  assert.equal(deriveTransferCompleteResponse(completeFixture({ receipt: null }), expectedComplete).valid, false);
  assert.equal(deriveTransferCompleteResponse(completeFixture({ deviceId: 'dev_other_0001' }), expectedComplete).valid, false);
  assert.equal(deriveTransferCompleteResponse(completeFixture({ receipt: receipt({ sha256: 'b'.repeat(64) }) }), expectedComplete).valid, false);
  const rejected = deriveTransferCompleteResponse(
    completeFixture({ state: 'rejected', receipt: null, rejectionReason: 'image_pixels_exceeded' }), expectedComplete,
  );
  assert.equal(rejected.valid, true);
  assert.equal(rejected.rejectionReason, 'image_pixels_exceeded');
  assert.equal(deriveTransferCompleteResponse(
    completeFixture({ state: 'rejected', receipt: null, rejectionReason: 'bad reason with spaces' }), expectedComplete,
  ).valid, false);

  assert.equal(deriveTransferCancelResponse({
    protocolVersion: '1.0', transferId: TRANSFER_ID, state: 'cancelled', cancelledAt: '2026-12-16T10:00:02Z',
  }, { transferId: TRANSFER_ID }).valid, true);
  assert.equal(deriveTransferCancelResponse({
    protocolVersion: '1.0', transferId: TRANSFER_ID, state: 'cancelled', cancelledAt: 'not-a-date',
  }, { transferId: TRANSFER_ID }).valid, false);
});

test('transfer errors and guest approval details stay safe and honest', () => {
  const approvalError = new ApiError({
    code: 'forbidden',
    status: 403,
    supportCode: 'SUP-TEST01',
    details: { reason: 'guest_approval_required', approvalId: 'trappr_synthetic_0001', expiresAt: '2026-12-16T10:00:30Z' },
  });
  assert.deepEqual({ ...guestApprovalFromError(approvalError) }, {
    approvalId: 'trappr_synthetic_0001', expiresAt: '2026-12-16T10:00:30Z',
  });
  assert.equal(guestApprovalFromError(new ApiError({ code: 'forbidden' })), null);
  assert.equal(isGuestApprovalRejected(new ApiError({
    code: 'forbidden', status: 403, details: { reason: 'guest_approval_rejected' },
  })), true);
  assert.equal(transferErrorPresentation(new ApiError({
    code: 'conflict', status: 409, details: { reason: 'room_concurrency_limit' },
  })).key, 'media.error.roomBusy');
  assert.equal(transferErrorPresentation(new ApiError({ code: 'not_supported', status: 409 })).key, 'media.error.unsupported');
  assert.equal(transferErrorPresentation(new ApiError({ code: 'network', retryable: true })).key, 'media.error.network');
  assert.equal(transferErrorPresentation(new ApiError({ code: 'forbidden', status: 403 })).key, 'media.error.forbidden');
  assert.equal(transferRejectionKey('image_pixels_exceeded'), 'media.rejected.pixels');
  assert.equal(transferRejectionKey('sha256_mismatch'), 'media.rejected.hash');
  assert.equal(transferRejectionKey('weird_reason'), 'media.rejected.generic');
  assert.match(translate('he', 'media.status.ready'), /לא הוצגה או נוגנה/);
  assert.match(translate('en', 'media.status.ready'), /not been displayed or played/);
  assert.equal(MESSAGES.he['media.error.heic'].includes('HEIC'), true);
  assert.equal(MESSAGES.en['media.error.video'].includes('Video'), true);
});

test('transfer API methods send exact endpoints, strict bodies, CSRF, raw chunks and abort on session clear', async () => {
  const calls = [];
  const api = createApi({
    baseUrl: 'https://hub.example.com',
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (url === 'https://hub.example.com/v1/session') return makeResponse(200, sessionPayload());
      if (init.method === 'POST' && url.endsWith('/transfers')) return makeResponse(201, createFixture());
      if (init.method === 'PUT') return makeResponse(200, chunkFixture({ receivedBytes: 100, nextOffset: 100 }));
      if (init.method === 'POST' && url.endsWith('/complete')) return makeResponse(202, completeFixture());
      if (init.method === 'DELETE') return makeResponse(200, {
        protocolVersion: '1.0', transferId: TRANSFER_ID, state: 'cancelled', cancelledAt: '2026-12-16T10:00:02Z',
      });
      return makeResponse(200, statusFixture());
    },
  });
  await assert.rejects(() => api.createTransfer(DEVICE_ID, {
    mediaType: 'image/jpeg', sizeBytes: 1048576, sha256: SHA_A,
  }), (err) => err.code === 'csrf_missing');
  await api.getSession();

  await api.createTransfer(DEVICE_ID, { mediaType: 'image/jpeg', sizeBytes: 1048576, sha256: SHA_A });
  const createCall = calls[1];
  assert.equal(createCall.url, 'https://hub.example.com/v1/devices/dev_synthetic_living/transfers');
  assert.equal(createCall.init.method, 'POST');
  assert.equal(createCall.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.equal(createCall.init.headers['Content-Type'], 'application/json');
  assert.deepEqual(JSON.parse(createCall.init.body), {
    protocolVersion: '1.0', kind: 'image', mediaType: 'image/jpeg', sizeBytes: 1048576, sha256: SHA_A,
  });
  assert.equal(createCall.init.credentials, 'same-origin');
  assert.equal(createCall.init.cache, 'no-store');
  assert.equal(createCall.init.redirect, 'error');
  assert.equal(createCall.init.referrerPolicy, 'strict-origin');

  const chunkBytes = new Uint8Array([1, 2, 3, 4]);
  const chunkDigest = await sha256Hex(chunkBytes);
  await api.putTransferChunk(TRANSFER_ID, {
    start: 0, end: 3, total: 4, bytes: chunkBytes, sha256: chunkDigest,
  });
  const putCall = calls[2];
  assert.equal(putCall.url, 'https://hub.example.com/v1/transfers/transfer_synthetic_0001');
  assert.equal(putCall.init.method, 'PUT');
  assert.equal(putCall.init.headers['Content-Type'], 'application/octet-stream');
  assert.equal(putCall.init.headers['Content-Range'], 'bytes 0-3/4');
  assert.equal(putCall.init.headers['X-Masach-Chunk-SHA256'], chunkDigest);
  assert.equal(putCall.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');
  assert.equal(putCall.init.body, chunkBytes);
  assert.equal(typeof putCall.init.body, 'object');

  await api.getTransferStatus(TRANSFER_ID);
  const statusCall = calls[3];
  assert.equal(statusCall.init.method, 'GET');
  assert.equal(statusCall.init.headers['X-Masach-CSRF'], undefined);
  assert.equal(statusCall.init.headers['Content-Type'], undefined);

  await api.completeTransfer(TRANSFER_ID, { sha256: SHA_A, sizeBytes: 1048576 });
  const completeCall = calls[4];
  assert.equal(completeCall.url, 'https://hub.example.com/v1/transfers/transfer_synthetic_0001/complete');
  assert.equal(completeCall.init.method, 'POST');
  assert.deepEqual(JSON.parse(completeCall.init.body), {
    protocolVersion: '1.0', sha256: SHA_A, sizeBytes: 1048576,
  });

  await api.cancelTransfer(TRANSFER_ID);
  const cancelCall = calls[5];
  assert.equal(cancelCall.init.method, 'DELETE');
  assert.equal(cancelCall.init.body, undefined);
  assert.equal(cancelCall.init.headers['Content-Type'], undefined);
  assert.equal(cancelCall.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');

  // A pending chunk is aborted and discarded as stale when the session is cleared.
  let rejectPending;
  const api2 = createApi({
    fetchImpl: (url, init) => {
      if (url === '/v1/session') return Promise.resolve(makeResponse(200, sessionPayload()));
      if (init.method === 'PUT') {
        return new Promise((resolve, reject) => {
          rejectPending = () => reject(new DOMException('Aborted', 'AbortError'));
          init.signal.addEventListener('abort', rejectPending);
        });
      }
      return Promise.resolve(makeResponse(200, {}));
    },
  });
  await api2.getSession();
  const pending = api2.putTransferChunk(TRANSFER_ID, {
    start: 0, end: 3, total: 4, bytes: chunkBytes, sha256: chunkDigest,
  });
  api2.clearSession();
  await assert.rejects(() => pending, (err) => err instanceof ApiError && err.code === 'stale_request');
  assert.equal(JSON.stringify(calls).includes('localStorage'), false);
});

test('transfer API preserves only safe guest approval and conflict details', async () => {
  let body = {
    error: {
      code: 'forbidden',
      message: 'שגיאה',
      supportCode: 'SUP-GUEST1',
      retryable: false,
      details: {
        reason: 'guest_approval_required',
        approvalId: 'trappr_synthetic_0001',
        expiresAt: '2026-12-16T10:00:30Z',
        fileName: 'secret-family.jpg',
        sha256: SHA_A,
        approvalChannel: 'forged',
      },
    },
  };
  const api = createApi({
    fetchImpl: async (url, init) => {
      if (url === '/v1/session') return makeResponse(200, sessionPayload());
      return makeResponse(403, body);
    },
  });
  await api.getSession();
  await assert.rejects(() => api.createTransfer(DEVICE_ID, {
    mediaType: 'image/jpeg', sizeBytes: 1048576, sha256: SHA_A,
  }), (err) => {
    assert.equal(err.code, 'forbidden');
    assert.deepEqual(err.details, {
      reason: 'guest_approval_required',
      approvalId: 'trappr_synthetic_0001',
      expiresAt: '2026-12-16T10:00:30Z',
    });
    const serialized = JSON.stringify(err) + String(err.message);
    assert.equal(serialized.includes('secret-family'), false);
    assert.equal(serialized.includes(SHA_A), false);
    assert.equal(serialized.includes('forged'), false);
    return true;
  });
  body = {
    error: {
      code: 'conflict', message: 'קונפליקט', supportCode: 'SUP-CONF01', retryable: false,
      details: { reason: 'offset_mismatch', expectedNextOffset: 4, path: '/secret' },
    },
  };
  await assert.rejects(() => api.putTransferChunk(TRANSFER_ID, {
    start: 0, end: 3, total: 8, bytes: new Uint8Array(4), sha256: SHA_A,
  }), (err) => {
    assert.deepEqual(err.details, { reason: 'offset_mismatch', expectedNextOffset: 4 });
    assert.equal(JSON.stringify(err).includes('/secret'), false);
    return true;
  });
});

test('bounded upload runner sends chunks in order, verifies, polls verifying and only reports ready with a valid receipt', async () => {
  const bytes = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9]);
  const wholeSha = await sha256Hex(bytes);
  const ranges = [];
  const stages = [];
  const progress = [];
  let statusPolls = 0;
  const api = {
    async putTransferChunk(transferId, chunk) {
      assert.equal(transferId, TRANSFER_ID);
      assert.ok(chunk.end - chunk.start + 1 <= 4);
      assert.equal(chunk.bytes.length, chunk.end - chunk.start + 1);
      assert.equal(chunk.sha256, await sha256Hex(chunk.bytes));
      assert.equal(chunk.signal, fakeSignal);
      ranges.push(`${chunk.start}-${chunk.end}`);
      const next = chunk.end + 1;
      return chunkFixture({
        receivedBytes: next, nextOffset: next, maxChunkBytes: 4,
      });
    },
    async completeTransfer(transferId, body) {
      assert.equal(transferId, TRANSFER_ID);
      assert.deepEqual(body, { sha256: wholeSha, sizeBytes: 10, signal: fakeSignal });
      return completeFixture({
        state: 'verifying', receipt: null,
        deviceId: DEVICE_ID,
      });
    },
    async getTransferStatus(transferId, options) {
      assert.equal(transferId, TRANSFER_ID);
      assert.equal(options.signal, fakeSignal);
      statusPolls += 1;
      if (statusPolls === 1) {
        return statusFixture({
          state: 'verifying', sizeBytes: 10, receivedBytes: 10, nextOffset: 10, receipt: null,
          mediaType: 'image/jpeg',
        });
      }
      return statusFixture({
        state: 'ready_for_target', sizeBytes: 10, receivedBytes: 10, nextOffset: 10,
        receipt: receipt({
          sizeBytes: 10, sha256: wholeSha,
        }),
      });
    },
  };
  const fakeSignal = { aborted: false };
  let clock = 0;
  const result = await runTransferUpload({
    api,
    file: fakeFile(bytes),
    transfer: {
      transferId: TRANSFER_ID, deviceId: DEVICE_ID, mediaType: 'image/jpeg',
      sizeBytes: 10, sha256: wholeSha, maxChunkBytes: 4,
    },
    signal: fakeSignal,
    digestBytes: sha256Hex,
    sleep: async () => { clock += 400; },
    now: () => clock,
    onStage: (stage) => stages.push(stage.stage),
    onProgress: (item) => progress.push(item.receivedBytes),
  });
  assert.equal(result.outcome, 'ready');
  assert.equal(result.receipt.targetDeviceId, DEVICE_ID);
  assert.equal(result.receipt.sha256, wholeSha);
  assert.deepEqual(ranges, ['0-3', '4-7', '8-9']);
  assert.equal(stages.includes('uploading'), true);
  assert.equal(stages.includes('completing'), true);
  assert.equal(stages.includes('verifying'), true);
  assert.equal(progress.includes(10), true);
  assert.equal(statusPolls, 2);
});

test('upload runner resumes from the server-reported offset after failure without resending prior chunks', async () => {
  const bytes = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7]);
  const wholeSha = await sha256Hex(bytes);
  const ranges = [];
  let failOnce = true;
  const api = {
    async putTransferChunk(transferId, chunk) {
      ranges.push(`${chunk.start}-${chunk.end}`);
      if (failOnce && chunk.start === 4) {
        failOnce = false;
        throw new ApiError({ code: 'network', status: 0, retryable: true });
      }
      const next = chunk.end + 1;
      return chunkFixture({ receivedBytes: next, nextOffset: next, maxChunkBytes: 4, sizeBytes: 8 });
    },
    async completeTransfer() {
      return completeFixture({
        state: 'ready_for_target',
        receipt: receipt({ sizeBytes: 8, sha256: wholeSha }),
      });
    },
    async getTransferStatus() { throw new Error('not used'); },
  };
  const transfer = {
    transferId: TRANSFER_ID, deviceId: DEVICE_ID, mediaType: 'image/jpeg',
    sizeBytes: 8, sha256: wholeSha, maxChunkBytes: 4,
  };
  const first = await runTransferUpload({
    api, file: fakeFile(bytes), transfer, digestBytes: sha256Hex, sleep: async () => {},
  });
  assert.equal(first.outcome, 'paused');
  assert.equal(first.receivedBytes, 4);
  assert.equal(first.error.code, 'network');
  assert.deepEqual(ranges, ['0-3', '4-7']);

  const resumed = await runTransferUpload({
    api, file: fakeFile(bytes), transfer, startOffset: 4, digestBytes: sha256Hex, sleep: async () => {},
  });
  assert.equal(resumed.outcome, 'ready');
  assert.deepEqual(ranges, ['0-3', '4-7', '4-7']);
});

test('direct runner and poll callers derive image/video verification timeout from transfer kind', async () => {
  const imageTransfer = {
    transferId: TRANSFER_ID, deviceId: DEVICE_ID, kind: 'image',
    mediaType: 'image/jpeg', sizeBytes: 4, sha256: SHA_A, maxChunkBytes: 4,
  };
  const videoTransfer = {
    transferId: TRANSFER_ID, deviceId: DEVICE_ID, kind: 'video',
    mediaType: 'video/mp4', sizeBytes: 4, sha256: SHA_A, maxChunkBytes: 4,
  };
  assert.equal(verifyPollTimeoutMs(imageTransfer), IMAGE_VERIFY_POLL_TIMEOUT_MS);
  assert.equal(verifyPollTimeoutMs(videoTransfer), VIDEO_VERIFY_POLL_TIMEOUT_MS);
  assert.equal(verifyPollTimeoutMs({ ...videoTransfer, kind: null }), VIDEO_VERIFY_POLL_TIMEOUT_MS);
  // Worst case queued video: one 45 s wall worker ahead plus own 45 s wall.
  assert.ok(VIDEO_VERIFY_POLL_TIMEOUT_MS >= 2 * VIDEO_VERIFY_WORKER_WALL_TIMEOUT_MS);
  assert.ok(VIDEO_VERIFY_POLL_TIMEOUT_MS > 90000);

  for (const [transfer, expectedMs, expectedPollsMin] of (
    [[imageTransfer, IMAGE_VERIFY_POLL_TIMEOUT_MS, 2], [videoTransfer, VIDEO_VERIFY_POLL_TIMEOUT_MS, 10]]
  )) {
    const bytes = new Uint8Array([1, 2, 3, 4]);
    let clock = 0;
    let polls = 0;
    const result = await runTransferUpload({
      api: {
        async putTransferChunk(_id, chunk) {
          return chunkFixture({
            receivedBytes: 4, nextOffset: 4, maxChunkBytes: 4,
            sizeBytes: 4, state: 'uploading',
          });
        },
        async completeTransfer() {
          return completeFixture({
            state: 'verifying', receipt: null,
            deviceId: DEVICE_ID,
          });
        },
        async getTransferStatus() {
          polls += 1;
          return statusFixture({
            kind: transfer.kind, mediaType: transfer.mediaType,
            sizeBytes: 4, receivedBytes: 4, nextOffset: 4,
            receipt: null, state: 'verifying',
          });
        },
      },
      file: fakeFile(bytes),
      transfer,
      digestBytes: sha256Hex,
      sleep: async () => { clock += 10000; },
      now: () => clock,
    });
    assert.equal(result.outcome, 'paused');
    assert.equal(result.error.code, 'verify_timeout');
    assert.ok(clock >= expectedMs, `${transfer.kind}: ${clock} < ${expectedMs}`);
    assert.ok(polls >= expectedPollsMin, `${transfer.kind}: ${polls}`);
  }
});

test('upload runner reconciles a lost complete response through status without resending complete', async () => {
  const bytes = new Uint8Array([5, 6, 7, 8]);
  const wholeSha = await sha256Hex(bytes);
  const transfer = {
    transferId: TRANSFER_ID, deviceId: DEVICE_ID, kind: 'video',
    mediaType: 'video/mp4', sizeBytes: 4, sha256: wholeSha, maxChunkBytes: 4,
  };
  let completeCalls = 0;
  let statusCalls = 0;
  const result = await runTransferUpload({
    api: {
      async putTransferChunk() {
        return chunkFixture({
          receivedBytes: 4, nextOffset: 4, maxChunkBytes: 4,
          sizeBytes: 4, state: 'uploading',
        });
      },
      async completeTransfer() {
        completeCalls += 1;
        // Hub accepted and started one background verification, but the
        // response never reached the browser.
        throw new ApiError({ code: 'network', status: 0, retryable: true });
      },
      async getTransferStatus() {
        statusCalls += 1;
        if (statusCalls === 1) {
          return statusFixture({
            kind: 'video', mediaType: 'video/mp4', sizeBytes: 4,
            receivedBytes: 4, nextOffset: 4, receipt: null, state: 'verifying',
          });
        }
        return statusFixture({
          kind: 'video', mediaType: 'video/mp4', sizeBytes: 4,
          receivedBytes: 4, nextOffset: 4, state: 'ready_for_target',
          receipt: receipt({
            mediaType: 'video/mp4', sizeBytes: 4, sha256: wholeSha,
            expiresAt: '2026-12-16T12:00:00Z', readyAt: '2026-12-16T10:00:02Z',
          }),
        });
      },
    },
    file: fakeFile(bytes),
    transfer,
    digestBytes: sha256Hex,
    sleep: async () => {},
  });
  assert.equal(result.outcome, 'ready');
  assert.equal(result.receipt.targetDeviceId, DEVICE_ID);
  assert.equal(result.receipt.mediaType, 'video/mp4');
  assert.equal(result.receipt.sha256, wholeSha);
  assert.equal(completeCalls, 1);
  assert.equal(statusCalls, 2);

  // If status still reports uploading, completion never took effect; pause
  // with the original network error so resume can retry complete.
  let secondCompleteCalls = 0;
  const notAccepted = await runTransferUpload({
    api: {
      async putTransferChunk() {
        return chunkFixture({
          receivedBytes: 4, nextOffset: 4, maxChunkBytes: 4,
          sizeBytes: 4, state: 'uploading',
        });
      },
      async completeTransfer() {
        secondCompleteCalls += 1;
        throw new ApiError({ code: 'network', status: 0, retryable: true });
      },
      async getTransferStatus() {
        return statusFixture({
          kind: 'video', mediaType: 'video/mp4', sizeBytes: 4,
          receivedBytes: 4, nextOffset: 4, receipt: null, state: 'uploading',
        });
      },
    },
    file: fakeFile(bytes),
    transfer,
    digestBytes: sha256Hex,
    sleep: async () => {},
  });
  assert.equal(notAccepted.outcome, 'paused');
  assert.equal(notAccepted.phase, 'complete');
  assert.equal(notAccepted.error.code, 'network');
  assert.equal(secondCompleteCalls, 1);

  // While verifying, the reconciled poll must only accept the exact target
  // receipt; a mismatched target is rejected as invalid_response.
  let mismatchCalls = 0;
  const mismatched = await runTransferUpload({
    api: {
      async putTransferChunk() {
        return chunkFixture({
          receivedBytes: 4, nextOffset: 4, maxChunkBytes: 4,
          sizeBytes: 4, state: 'uploading',
        });
      },
      async completeTransfer() {
        mismatchCalls += 1;
        throw new ApiError({ code: 'network', status: 0, retryable: true });
      },
      async getTransferStatus() {
        return statusFixture({
          kind: 'video', mediaType: 'video/mp4', sizeBytes: 4,
          receivedBytes: 4, nextOffset: 4, state: 'ready_for_target',
          receipt: receipt({
            mediaType: 'video/mp4', sizeBytes: 4, sha256: wholeSha,
            targetDeviceId: 'dev_other_0001',
          }),
        });
      },
    },
    file: fakeFile(bytes),
    transfer,
    digestBytes: sha256Hex,
    sleep: async () => {},
  });
  assert.equal(mismatched.outcome, 'paused');
  assert.equal(mismatched.error.code, 'invalid_response');
  assert.equal(mismatchCalls, 1);
});

test('upload runner stops as stale after room/session change and never advances progress or completes', async () => {
  const bytes = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7]);
  const wholeSha = await sha256Hex(bytes);
  let current = true;
  let completeCalls = 0;
  const progress = [];
  const api = {
    async putTransferChunk(transferId, chunk) {
      const next = chunk.end + 1;
      current = false; // simulate session/room change while the chunk request is in flight
      return chunkFixture({ receivedBytes: next, nextOffset: next, maxChunkBytes: 4, sizeBytes: 8 });
    },
    async completeTransfer() { completeCalls += 1; return completeFixture(); },
    async getTransferStatus() { return statusFixture(); },
  };
  const result = await runTransferUpload({
    api,
    file: fakeFile(bytes),
    transfer: {
      transferId: TRANSFER_ID, deviceId: DEVICE_ID, mediaType: 'image/jpeg',
      sizeBytes: 8, sha256: wholeSha, maxChunkBytes: 4,
    },
    isCurrent: () => current,
    digestBytes: sha256Hex,
    onProgress: (item) => progress.push(item.receivedBytes),
  });
  assert.equal(result.outcome, 'stale');
  assert.equal(completeCalls, 0);
  assert.equal(progress.some((value) => value > 0), false);
});

test('upload runner fails closed on invalid chunk response and verification rejection/timeout', async () => {
  const bytes = new Uint8Array([1, 2, 3, 4]);
  const sha = await sha256Hex(bytes);
  const transfer = {
    transferId: TRANSFER_ID, deviceId: DEVICE_ID, mediaType: 'image/png',
    sizeBytes: 4, sha256: sha, maxChunkBytes: 4,
  };
  const badChunk = await runTransferUpload({
    api: {
      async putTransferChunk() {
        return chunkFixture({ receivedBytes: 3, nextOffset: 3, maxChunkBytes: 4, sizeBytes: 4 });
      },
    },
    file: fakeFile(bytes), transfer, digestBytes: sha256Hex, sleep: async () => {},
  });
  assert.equal(badChunk.outcome, 'paused');
  assert.equal(badChunk.error.code, 'invalid_response');
  assert.equal(badChunk.receivedBytes, 0);

  const rejected = await runTransferUpload({
    api: {
      async putTransferChunk(_id, chunk) {
        return chunkFixture({ receivedBytes: chunk.end + 1, nextOffset: chunk.end + 1, maxChunkBytes: 4, sizeBytes: 4 });
      },
      async completeTransfer() {
        return completeFixture({
          state: 'rejected', receipt: null, rejectionReason: 'image_pixels_exceeded',
        });
      },
    },
    file: fakeFile(bytes), transfer, digestBytes: sha256Hex, sleep: async () => {},
  });
  assert.equal(rejected.outcome, 'terminal');
  assert.equal(rejected.state, 'rejected');
  assert.equal(rejected.rejectionReason, 'image_pixels_exceeded');
  assert.equal(rejected.receipt, null);

  let now = 0;
  const timeout = await pollTransferVerification({
    api: { async getTransferStatus() { return statusFixture({ state: 'verifying', mediaType: 'image/png', sizeBytes: 4, receivedBytes: 4, nextOffset: 4 }); } },
    transfer,
    sleep: async () => { now += 1000; },
    now: () => now,
    pollIntervalMs: 350,
    maxVerifyMs: 2000,
  });
  assert.equal(timeout.outcome, 'paused');
  assert.equal(timeout.error.code, 'verify_timeout');
});

test('media UI renders target room, escapes file data, hides owner without capability and gates guests per scope', () => {
  const owner = grant('room_owner');
  const dev = device({ name: 'סלון <script>' });
  const baseState = {
    lang: 'he',
    media: {
      status: 'ready',
      busy: false,
      file: { name: '<img src=x>' },
      fileName: '<img src=x>',
      mediaType: 'image/jpeg',
      sizeBytes: 1024,
      width: 3,
      height: 2,
      previewUrl: 'data:image/jpeg;base64,/9j/synthetic-preview',
      digest: SHA_A,
      transferId: null,
      feedback: null,
    },
  };
  const html = renderMediaPanelOnly(baseState, dev, owner);
  assert.match(html, /data-form="media"/);
  assert.match(html, /id="media-file-input"/);
  assert.match(html, /accept="image\/jpeg,image\/png"/);
  assert.match(html, /data-slot="media-target"/);
  assert.equal(html.includes('סלון &lt;script&gt;'), true);
  assert.equal(html.includes('סלון <script>'), false);
  assert.equal(html.includes('<img src=x>'), false);
  assert.equal(html.includes('&lt;img src=x&gt;'), true);
  assert.match(html, /data-slot="media-digest"/);
  assert.equal(html.includes(SHA_A), true);
  assert.match(html, /HEIC/);
  assert.match(html, /וידאו/);
  assert.match(html, /data-action="media-clear"/);
  assert.equal(html.includes('data-action="media-cancel"'), false);

  assert.equal(renderMediaPanelOnly(baseState, device({ transfers: null }), owner), '');
  assert.equal(renderMediaPanelOnly(baseState, dev, grant('family_remote')), '');
  assert.equal(renderMediaPanelOnly({ lang: 'en', media: { status: 'idle' } }, device({ transfers: { supported: true, images: false } }), owner), '');

  const guest = grant('guest_share');
  const guestHtml = renderMediaPanelOnly({ lang: 'en', media: { status: 'idle' } }, device({ transfers: null, availability: null }), guest);
  assert.match(guestHtml, /Request physical TV approval/);
  assert.match(guestHtml, /data-slot="media-target"/);
  assert.match(guestHtml, /Accept|accept="image\/jpeg,image\/png"/);
  assert.equal(guestHtml.includes('data-action="media-cancel"'), false);

  const exhausted = renderMediaPanelOnly({
    lang: 'en', media: { status: 'idle' },
  }, device({ transfers: null, availability: null }), grant('guest_share', {
    scope: { kind: 'single_link_item', remainingItems: 0, requiresTvApprovalPerItem: true },
  }));
  assert.match(exhausted, /No items remain in the guest grant/);
  assert.match(exhausted, /id="media-file-input"[^>]*disabled/);
  assert.match(exhausted, /id="media-send-btn"[^>]*disabled/);

  const uploading = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'uploading',
      busy: true,
      file: { name: 'photo.jpg' },
      fileName: 'photo.jpg',
      mediaType: 'image/jpeg',
      sizeBytes: 10,
      receivedBytes: 4,
      nextOffset: 4,
      totalBytes: 10,
      transferId: TRANSFER_ID,
      maxChunkBytes: 4,
      digest: SHA_A,
      feedback: { tone: 'pending', key: 'media.status.uploading' },
    },
  }, dev, owner);
  assert.match(uploading, /<progress[^>]*max="10"[^>]*value="4"/);
  assert.match(uploading, /data-action="media-cancel"/);
  assert.match(uploading, /Uploading chunks/);

  const paused = renderMediaPanelOnly({
    lang: 'he',
    media: {
      ...baseState.media,
      status: 'paused',
      previewUrl: null,
      transferId: TRANSFER_ID,
      receivedBytes: 4,
      nextOffset: 4,
    },
  }, dev, owner);
  assert.match(paused, /data-action="media-resume"/);
  assert.match(paused, /data-action="media-cancel"/);

  const ready = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'ready_for_target', busy: false, transferId: TRANSFER_ID,
      sizeBytes: 10, receivedBytes: 10, totalBytes: 10, mediaType: 'image/jpeg',
      receipt: receipt({ sizeBytes: 10 }),
      feedback: { tone: 'ok', key: 'media.status.ready' },
    },
  }, dev, owner);
  assert.match(ready, /not been displayed or played/);
  assert.equal(ready.includes('Playing'), false);
  assert.match(ready, /data-slot="media-receipt"/);
  assert.equal(ready.includes('data-action="media-cancel"'), false);

  const verifying = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'verifying', busy: true, transferId: TRANSFER_ID,
      sizeBytes: 10, receivedBytes: 10, totalBytes: 10, mediaType: 'image/jpeg',
      feedback: { tone: 'pending', key: 'media.status.verifying' },
    },
  }, dev, owner);
  assert.match(verifying, /not ready for the TV yet/);
  assert.equal(verifying.includes('data-slot="media-receipt"'), false);
  assert.equal(verifying.includes('not been displayed or played yet'), false);

  const pending = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'pending_approval',
      busy: false,
      file: { name: 'photo.jpg' },
      fileName: 'photo.jpg',
      mediaType: 'image/jpeg',
      sizeBytes: 10,
      digest: SHA_A,
      approval: { approvalId: 'trappr_synthetic_0001', expiresAt: '2026-12-16T10:00:30Z' },
      feedback: { tone: 'pending', key: 'media.status.pendingApproval' },
    },
  }, device({ transfers: null, availability: null }), guest);
  assert.match(pending, /Check approval and try again/);
  assert.match(pending, /id="media-send-btn"[^>]*data-focus-key="media-send"/);
  assert.equal(/id="media-send-btn"[^>]*disabled/.test(pending), false);
  assert.match(pending, /data-slot="media-approval"/);
  assert.match(pending, /id="media-file-input"[^>]*disabled/);

  const screen = renderMediaScreenOnly({ lang: 'en', media: { status: 'idle' } }, dev, owner);
  assert.match(screen, /data-screen="media"/);
  assert.match(screen, /data-action="nav-media"/);
});
