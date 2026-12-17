import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { createApi, ApiError } from '../assets/api.js';
import {
  VIDEO_TRANSFER_MAX_BYTES,
  canOpenMediaPanel,
  canStartImageTransfer,
  canStartVideoTransfer,
  deriveTransferChunkResponse,
  deriveTransferCompleteResponse,
  deriveTransferCreateResponse,
  deriveTransferStatusResponse,
  mediaSelectionPolicy,
  parseMp4Header,
  sha256Hex,
  transferRejectionKey,
  validateMediaSelection,
  validateVideoSelection,
  videoTransferCapability,
} from '../assets/domain.js';
import { Sha256, sha256StreamHex } from '../assets/sha256.js';
import {
  IMAGE_VERIFY_POLL_TIMEOUT_MS,
  MEDIA_HASH_SLICE_BYTES,
  VIDEO_VERIFY_POLL_TIMEOUT_MS,
  hashFileIncremental,
  runTransferUpload,
} from '../assets/media.js';
import { renderMediaPanelOnly } from '../assets/ui.js';
import { MESSAGES } from '../assets/i18n.js';

const DEVICE_ID = 'dev_synthetic_living';
const TRANSFER_ID = 'transfer_synthetic_video01';
const SHA_A = 'a'.repeat(64);
const PNG_SHA = '1f163b441b8543d3d4c6386b76dde285497ed42a474e80f9d6e3f933041e00d9';
const PNG_BYTES = new Uint8Array(Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2nGQAAAAASUVORK5CYII=',
  'base64',
));

function nodeSha(bytesOrParts) {
  const hash = createHash('sha256');
  if (Array.isArray(bytesOrParts)) {
    for (const part of bytesOrParts) hash.update(part);
  } else {
    hash.update(bytesOrParts);
  }
  return hash.digest('hex');
}

function mp4Header({
  major = 'isom',
  compatible = ['isom', 'mp42'],
  size = null,
  bytes = null,
} = {}) {
  const length = 16 + (compatible.length * 4);
  const out = bytes || new Uint8Array(length);
  if (!bytes) {
    const declared = size == null ? length : size;
    out[0] = (declared >>> 24) & 0xFF;
    out[1] = (declared >>> 16) & 0xFF;
    out[2] = (declared >>> 8) & 0xFF;
    out[3] = declared & 0xFF;
    out.set(Buffer.from('ftyp'), 4);
    out.set(Buffer.from(major), 8);
    out.set(Buffer.from('0000'), 12);
    compatible.forEach((brand, index) => out.set(Buffer.from(brand), 16 + (index * 4)));
  }
  return out;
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

function device({
  transfers = { supported: true, images: true, video: false },
  name = 'סלון',
  id = DEVICE_ID,
} = {}) {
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
    availability: 'online',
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

function quota() {
  return {
    temporaryQuotaBytes: 2147483648,
    reservedFreeDiskBytes: 1073741824,
    maxChunkBytes: 4194304,
    maxConcurrentPerRoom: 1,
    maxConcurrentPerHome: 2,
    absoluteExpirySeconds: 7200,
    abandonedDeleteSeconds: 600,
    unusedTempDeleteSeconds: 900,
  };
}

function videoReceipt(extra = {}) {
  return {
    receiptId: 'receipt_synthetic_video01',
    transferId: TRANSFER_ID,
    targetDeviceId: DEVICE_ID,
    mediaType: 'video/mp4',
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES,
    sha256: SHA_A,
    readyAt: '2026-12-16T10:00:02Z',
    expiresAt: '2026-12-16T12:00:00Z',
    ...extra,
  };
}

function videoCreate(extra = {}) {
  return {
    protocolVersion: '1.0',
    transferId: TRANSFER_ID,
    deviceId: DEVICE_ID,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES,
    sha256: SHA_A,
    state: 'created',
    createdAt: '2026-12-16T10:00:00Z',
    expiresAt: '2026-12-16T12:00:00Z',
    quota: quota(),
    ...extra,
  };
}

function videoStatus(extra = {}) {
  return {
    protocolVersion: '1.0',
    transferId: TRANSFER_ID,
    deviceId: DEVICE_ID,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES,
    state: 'verifying',
    receivedBytes: VIDEO_TRANSFER_MAX_BYTES,
    nextOffset: VIDEO_TRANSFER_MAX_BYTES,
    createdAt: '2026-12-16T10:00:00Z',
    expiresAt: '2026-12-16T12:00:00Z',
    receipt: null,
    ...extra,
  };
}

function makeResponse(status, payload) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(),
    text: async () => JSON.stringify(payload),
  };
}

function patternAt(index) {
  return ((index * 31) + (index >>> 8) + (index >>> 16)) & 0xFF;
}

function fillPattern(start, end) {
  const out = new Uint8Array(end - start);
  for (let i = 0; i < out.length; i += 1) out[i] = patternAt(start + i);
  return out;
}

function fakeBlobFile(size, { fill = fillPattern, reads = null } = {}) {
  return {
    size,
    slice(start, end) {
      if (reads) reads.push({ start, end, length: end - start });
      return {
        async arrayBuffer() {
          const bytes = fill(start, end);
          return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
        },
      };
    },
    async arrayBuffer() {
      throw new Error('whole_file_arrayBuffer_must_not_be_called');
    },
  };
}

test('streaming SHA-256 matches known vectors and Node crypto across split boundaries', () => {
  const vectors = [
    ['', 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855'],
    ['abc', 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'],
    ['abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq', '248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1'],
  ];
  for (const [text, expected] of vectors) {
    const bytes = new TextEncoder().encode(text);
    for (const split of [1, 2, 3, 7, 64]) {
      const hasher = new Sha256();
      for (let offset = 0; offset < bytes.length; offset += split) {
        hasher.update(bytes.subarray(offset, Math.min(offset + split, bytes.length)));
      }
      assert.equal(hasher.digestHex(), expected);
      assert.equal(hasher.digestHex(), expected);
    }
    assert.equal(sha256StreamHex([bytes]), expected);
  }
  const million = new Uint8Array(1_000_000).fill(0x61);
  const millionHasher = new Sha256();
  for (let offset = 0; offset < million.length; offset += 4096) {
    millionHasher.update(million.subarray(offset, Math.min(offset + 4096, million.length)));
  }
  assert.equal(millionHasher.digestHex(), 'cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0');
  const binary = new Uint8Array(256 * 5);
  for (let i = 0; i < binary.length; i += 1) binary[i] = i & 0xFF;
  for (const split of [1, 3, 55, 56, 57, 63, 64, 65, 127, 129]) {
    const hasher = new Sha256();
    for (let offset = 0; offset < binary.length; offset += split) {
      hasher.update(binary.subarray(offset, Math.min(offset + split, binary.length)));
    }
    assert.equal(hasher.digestHex(), nodeSha(binary));
  }
});

test('incremental file hashing reads bounded slices, matches Node crypto and cancels promptly on fake large blobs', async () => {
  const size = (2 * 1024 * 1024) + 123;
  const reads = [];
  const progress = [];
  const digest = await hashFileIncremental(fakeBlobFile(size, { reads }), {
    sliceBytes: 128 * 1024,
    onProgress: (item) => progress.push(item),
  });
  const reference = createHash('sha256');
  for (let offset = 0; offset < size; offset += 64 * 1024) {
    reference.update(fillPattern(offset, Math.min(offset + 64 * 1024, size)));
  }
  assert.equal(digest, reference.digest('hex'));
  assert.ok(reads.length > 1);
  assert.ok(reads.every((item) => item.length <= 128 * 1024));
  assert.equal(reads[0].start, 0);
  assert.equal(reads.at(-1).end, size);
  for (let i = 1; i < reads.length; i += 1) assert.equal(reads[i].start, reads[i - 1].end);
  assert.equal(progress.at(-1).hashedBytes, size);
  assert.equal(progress.at(-1).totalBytes, size);
  assert.equal(progress.at(-1).slices, reads.length);

  // Hostile oversized sliceBytes still clamps to the bounded 1 MiB reader slice.
  const clampReads = [];
  const clamped = await hashFileIncremental(fakeBlobFile((2 * 1024 * 1024) + 5, { reads: clampReads }), {
    sliceBytes: 500 * 1024 * 1024,
  });
  assert.equal(clamped.length, 64);
  assert.ok(clampReads.every((item) => item.length <= MEDIA_HASH_SLICE_BYTES));
  assert.ok(clampReads.length >= 3);

  // Fake 500 MiB blob: cancel after the first bounded read; no full allocation/read.
  const largeReads = [];
  const signal = { aborted: false };
  await assert.rejects(
    () => hashFileIncremental(fakeBlobFile(VIDEO_TRANSFER_MAX_BYTES, { reads: largeReads }), {
      signal,
      onProgress: () => { signal.aborted = true; },
    }),
    (err) => err.code === 'stale_request',
  );
  assert.equal(largeReads.length, 1);
  assert.ok(largeReads[0].length <= MEDIA_HASH_SLICE_BYTES);
  assert.ok(largeReads[0].length < VIDEO_TRANSFER_MAX_BYTES);

  let current = true;
  const driftReads = [];
  await assert.rejects(
    () => hashFileIncremental(fakeBlobFile(VIDEO_TRANSFER_MAX_BYTES, { reads: driftReads }), {
      isCurrent: () => current,
      onProgress: () => { current = false; },
    }),
    (err) => err.code === 'stale_request',
  );
  assert.equal(driftReads.length, 1);

  const badFile = {
    size: 10,
    slice() {
      return { async arrayBuffer() { return new ArrayBuffer(4); } };
    },
  };
  await assert.rejects(() => hashFileIncremental(badFile), (err) => err.code === 'read_error');
});

test('video capability is explicit and guest/image owner flows stay intact', () => {
  const owner = grant('room_owner');
  assert.deepEqual({ ...videoTransferCapability(device()) }, { supported: false, video: false });
  assert.deepEqual({ ...videoTransferCapability(device({ transfers: { supported: true, images: true, video: true } })) }, { supported: true, video: true });
  assert.deepEqual({ ...videoTransferCapability(device({ transfers: { supported: false, images: true, video: true } })) }, { supported: false, video: true });
  assert.deepEqual({ ...videoTransferCapability(device({ transfers: { supported: true, images: true } })) }, { supported: false, video: false });
  assert.deepEqual({ ...videoTransferCapability(device({ transfers: null })) }, { supported: false, video: false });

  const imageOnly = device({ transfers: { supported: true, images: true, video: false } });
  assert.equal(canStartImageTransfer(owner, imageOnly), true);
  assert.equal(canStartVideoTransfer(owner, imageOnly), false);
  assert.deepEqual({ ...mediaSelectionPolicy(owner, imageOnly) }, { allowImages: true, allowVideo: false });

  const videoOnly = device({ transfers: { supported: true, images: false, video: true } });
  assert.equal(canStartImageTransfer(owner, videoOnly), false);
  assert.equal(canStartVideoTransfer(owner, videoOnly), true);
  assert.equal(canOpenMediaPanel(owner, videoOnly), true);
  assert.deepEqual({ ...mediaSelectionPolicy(owner, videoOnly) }, { allowImages: false, allowVideo: true });

  assert.equal(canStartVideoTransfer({ ...owner, permissions: ['device.read'] }, device({ transfers: { supported: true, images: true, video: true } })), false);
  assert.equal(canStartVideoTransfer(grant('family_remote'), device({ transfers: { supported: true, images: true, video: true } })), false);
  assert.equal(canOpenMediaPanel(grant('family_remote'), device({ transfers: { supported: true, images: true, video: true } })), false);
  const unsupported = device({ transfers: { supported: false, images: true, video: true } });
  assert.equal(mediaSelectionPolicy(owner, unsupported).allowVideo, false);
  assert.equal(canOpenMediaPanel(owner, unsupported), false);
  assert.equal(canOpenMediaPanel(owner, unsupported, { status: 'paused', transferId: TRANSFER_ID }), true);

  const guest = grant('guest_share');
  const guestDeviceWithVideo = device({ transfers: { supported: true, images: true, video: true } });
  assert.equal(canStartImageTransfer(guest, guestDeviceWithVideo), true);
  assert.equal(canStartVideoTransfer(guest, guestDeviceWithVideo), false);
  assert.deepEqual({ ...mediaSelectionPolicy(guest, guestDeviceWithVideo) }, { allowImages: true, allowVideo: false });
  assert.equal(validateMediaSelection({
    fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: 1000,
    headerBytes: mp4Header(), allowImages: true, allowVideo: false,
  }).reason, 'video');
  assert.equal(validateMediaSelection({
    fileName: 'photo.png', declaredType: 'image/png', sizeBytes: PNG_BYTES.length,
    headerBytes: PNG_BYTES, allowImages: true, allowVideo: false,
  }).ok, true);

  const bothDevice = device({ transfers: { supported: true, images: true, video: true } });
  assert.deepEqual({ ...mediaSelectionPolicy(owner, bothDevice) }, { allowImages: true, allowVideo: true });
  assert.equal(validateMediaSelection({
    fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: 1000,
    headerBytes: mp4Header(), allowImages: true, allowVideo: true,
  }).mediaType, 'video/mp4');
  assert.equal(validateMediaSelection({
    fileName: 'photo.png', declaredType: 'image/png', sizeBytes: PNG_BYTES.length,
    headerBytes: PNG_BYTES, allowImages: true, allowVideo: true,
  }).mediaType, 'image/png');
  assert.equal(validateMediaSelection({
    fileName: 'photo.png', declaredType: 'image/png', sizeBytes: PNG_BYTES.length,
    headerBytes: PNG_BYTES, allowImages: false, allowVideo: true,
  }).ok, false);
  assert.ok(VIDEO_VERIFY_POLL_TIMEOUT_MS > IMAGE_VERIFY_POLL_TIMEOUT_MS);
});

test('video preflight matches worker/contract brands and limits without decoding video', () => {
  assert.equal(parseMp4Header(mp4Header()).ok, true);
  assert.equal(parseMp4Header(mp4Header({ major: 'avc1', compatible: ['avc1', 'mp42'] })).ok, true);
  assert.equal(parseMp4Header(mp4Header({ major: 'M4V ', compatible: ['M4V ', 'mp42'] })).ok, true);
  assert.equal(parseMp4Header(mp4Header({ major: 'qt  ', compatible: ['qt  '] })).ok, false);
  assert.equal(parseMp4Header(mp4Header({ major: 'isom', compatible: ['isom', 'dash'] })).reason, 'playlist');
  assert.equal(parseMp4Header(mp4Header({ size: 999 })).ok, false);
  assert.equal(parseMp4Header(new Uint8Array(Buffer.from('<html>not mp4</html>'))).ok, false);

  const valid = validateVideoSelection({
    fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: VIDEO_TRANSFER_MAX_BYTES,
    headerBytes: mp4Header(),
  });
  assert.equal(valid.ok, true);
  assert.equal(valid.kind, 'video');
  assert.equal(valid.mediaType, 'video/mp4');
  assert.equal(valid.sizeBytes, VIDEO_TRANSFER_MAX_BYTES);

  const expect = (input, reason, keyPrefix = 'media.error.') => {
    const result = validateVideoSelection(input);
    assert.equal(result.ok, false);
    assert.equal(result.reason, reason);
    assert.match(result.key, new RegExp(`^${keyPrefix}`));
  };
  expect({ fileName: 'empty.mp4', declaredType: 'video/mp4', sizeBytes: 0, headerBytes: mp4Header() }, 'empty');
  expect({
    fileName: 'big.mp4', declaredType: 'video/mp4', sizeBytes: VIDEO_TRANSFER_MAX_BYTES + 1, headerBytes: mp4Header(),
  }, 'too_large');
  expect({ fileName: 'photo.heic', declaredType: 'image/heic', sizeBytes: 1000, headerBytes: mp4Header() }, 'heic');
  expect({
    fileName: 'photo.heic', declaredType: '', sizeBytes: 1000,
    headerBytes: new Uint8Array(Buffer.from('\x00\x00\x00\x18ftypheic0000mif1', 'binary')),
  }, 'heic');
  expect({ fileName: 'clip.mov', declaredType: 'video/quicktime', sizeBytes: 1000, headerBytes: mp4Header() }, 'video_format');
  expect({ fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: 1000, headerBytes: mp4Header({ major: 'qt  ', compatible: ['qt  '] }) }, 'video_format');
  expect({ fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: 1000, headerBytes: mp4Header({ major: 'dash', compatible: ['dash'] }) }, 'video_format');
  expect({ fileName: 'clip.avi', declaredType: 'video/x-msvideo', sizeBytes: 1000, headerBytes: mp4Header() }, 'video_format');
  expect({ fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: 1000, headerBytes: new Uint8Array(Buffer.from('<html>')) }, 'format');
  expect({ fileName: 'photo.jpg', declaredType: 'image/jpeg', sizeBytes: 1000, headerBytes: mp4Header() }, 'format');

  const checks = validateVideoSelection({
    fileName: 'clip.mp4', declaredType: 'video/mp4', sizeBytes: 1000,
    headerBytes: new Uint8Array(Buffer.concat([Buffer.from(mp4Header()), Buffer.alloc(32)])),
  });
  assert.equal(checks.ok, true);
  assert.equal(MESSAGES.en['media.videoLimits'].includes('500 MiB'), true);
  assert.equal(MESSAGES.en['media.videoLimits'].includes('H.264'), true);
  assert.equal(MESSAGES.en['media.videoLimits'].includes('AAC'), true);
  assert.equal(MESSAGES.en['media.videoLimits'].includes('1080p'), true);
  assert.equal(MESSAGES.en['media.videoLimits'].includes('SDR'), true);
  assert.equal(MESSAGES.he['media.videoLimits'].includes('500 MiB'), true);
});

test('transfer response validators accept video only within 500 MiB and matching kind/media/receipt', () => {
  const expectedCreate = {
    deviceId: DEVICE_ID, kind: 'video', mediaType: 'video/mp4',
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES, sha256: SHA_A,
  };
  const created = deriveTransferCreateResponse(videoCreate(), expectedCreate);
  assert.equal(created.valid, true);
  assert.equal(created.kind, 'video');
  assert.equal(created.maxChunkBytes, 4194304);
  assert.equal(deriveTransferCreateResponse(videoCreate({ kind: 'image' }), expectedCreate).valid, false);
  assert.equal(deriveTransferCreateResponse(videoCreate({ mediaType: 'image/jpeg', sizeBytes: 1000 }), expectedCreate).valid, false);
  assert.equal(deriveTransferCreateResponse(videoCreate({ sizeBytes: VIDEO_TRANSFER_MAX_BYTES + 1 }), {
    ...expectedCreate, sizeBytes: VIDEO_TRANSFER_MAX_BYTES + 1,
  }).valid, false);
  assert.equal(deriveTransferCreateResponse(videoCreate({ sha256: 'b'.repeat(64) }), expectedCreate).valid, false);

  const expectedStatus = {
    transferId: TRANSFER_ID, deviceId: DEVICE_ID, kind: 'video', mediaType: 'video/mp4',
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES, sha256: SHA_A,
  };
  assert.equal(deriveTransferStatusResponse(videoStatus(), expectedStatus).valid, true);
  assert.equal(deriveTransferStatusResponse(videoStatus({ kind: 'image' }), expectedStatus).valid, false);
  assert.equal(deriveTransferStatusResponse(videoStatus({ mediaType: 'image/jpeg' }), expectedStatus).valid, false);
  const readyStatus = deriveTransferStatusResponse(videoStatus({
    state: 'ready_for_target', receipt: videoReceipt(),
  }), expectedStatus);
  assert.equal(readyStatus.valid, true);
  assert.equal(readyStatus.receipt.mediaType, 'video/mp4');
  assert.equal(deriveTransferStatusResponse(videoStatus({
    state: 'ready_for_target', receipt: videoReceipt({ mediaType: 'image/jpeg', sizeBytes: 1000 }),
  }), expectedStatus).valid, false);
  assert.equal(deriveTransferStatusResponse(videoStatus({
    state: 'ready_for_target', receipt: videoReceipt({ targetDeviceId: 'dev_other_0001' }),
  }), expectedStatus).valid, false);

  const expectedComplete = {
    transferId: TRANSFER_ID, deviceId: DEVICE_ID, kind: 'video', mediaType: 'video/mp4',
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES, sha256: SHA_A,
  };
  const complete = deriveTransferCompleteResponse({
    protocolVersion: '1.0', transferId: TRANSFER_ID, deviceId: DEVICE_ID,
    state: 'ready_for_target', receipt: videoReceipt(),
  }, expectedComplete);
  assert.equal(complete.valid, true);
  assert.equal(complete.receipt.mediaType, 'video/mp4');
  assert.equal(deriveTransferCompleteResponse({
    protocolVersion: '1.0', transferId: TRANSFER_ID, deviceId: DEVICE_ID,
    state: 'ready_for_target', receipt: videoReceipt({ sha256: 'b'.repeat(64) }),
  }, expectedComplete).valid, false);
  const rejected = deriveTransferCompleteResponse({
    protocolVersion: '1.0', transferId: TRANSFER_ID, deviceId: DEVICE_ID,
    state: 'rejected', receipt: null, rejectionReason: 'unsupported_video_codec',
  }, expectedComplete);
  assert.equal(rejected.valid, true);
  assert.equal(transferRejectionKey(rejected.rejectionReason), 'media.rejected.videoLimits');
  assert.equal(transferRejectionKey('malformed_mp4'), 'media.rejected.videoFormat');
  assert.equal(transferRejectionKey('video_size_exceeded'), 'media.rejected.videoLimits');
  assert.equal(transferRejectionKey('worker_timeout'), 'media.rejected.videoLimits');
  assert.equal(transferRejectionKey('source_truncated', 'video/mp4'), 'media.rejected.videoFormat');
  assert.equal(transferRejectionKey('sha256_mismatch'), 'media.rejected.hash');

  const chunk = deriveTransferChunkResponse({
    protocolVersion: '1.0', transferId: TRANSFER_ID, state: 'uploading',
    receivedBytes: VIDEO_TRANSFER_MAX_BYTES, nextOffset: VIDEO_TRANSFER_MAX_BYTES,
    maxChunkBytes: 4194304, updatedAt: '2026-12-16T10:00:20Z', expiresAt: '2026-12-16T12:00:00Z',
  }, {
    transferId: TRANSFER_ID,
    expectedOffset: VIDEO_TRANSFER_MAX_BYTES - 4,
    chunkLength: 4,
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES,
  });
  assert.equal(chunk.valid, true);
});

test('browser API sends video create kind, raw chunks, abort semantics and safe details', async () => {
  const calls = [];
  const api = createApi({
    baseUrl: 'https://hub.example.com',
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (url === 'https://hub.example.com/v1/session') {
        return makeResponse(200, { protocolVersion: '1.0', csrfToken: 'synthetic-csrf-token-value-0001', grants: [] });
      }
      if (init.method === 'POST' && url.endsWith('/transfers')) return makeResponse(201, videoCreate());
      if (init.method === 'PUT') return makeResponse(200, {
        protocolVersion: '1.0', transferId: TRANSFER_ID, state: 'uploading',
        receivedBytes: 4, nextOffset: 4, maxChunkBytes: 4194304,
        updatedAt: '2026-12-16T10:00:02Z', expiresAt: '2026-12-16T12:00:00Z',
      });
      if (init.method === 'POST' && url.endsWith('/complete')) {
        return makeResponse(202, {
          protocolVersion: '1.0', transferId: TRANSFER_ID, deviceId: DEVICE_ID,
          state: 'ready_for_target', receipt: videoReceipt(),
        });
      }
      return makeResponse(200, videoStatus());
    },
  });
  await api.getSession();
  await api.createTransfer(DEVICE_ID, {
    kind: 'video', mediaType: 'video/mp4', sizeBytes: VIDEO_TRANSFER_MAX_BYTES, sha256: SHA_A,
  });
  const createCall = calls[1];
  assert.equal(createCall.url, 'https://hub.example.com/v1/devices/dev_synthetic_living/transfers');
  assert.equal(createCall.init.method, 'POST');
  assert.deepEqual(JSON.parse(createCall.init.body), {
    protocolVersion: '1.0', kind: 'video', mediaType: 'video/mp4',
    sizeBytes: VIDEO_TRANSFER_MAX_BYTES, sha256: SHA_A,
  });
  assert.equal(createCall.init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-value-0001');

  const chunkBytes = new Uint8Array([9, 8, 7, 6]);
  const chunkDigest = await sha256Hex(chunkBytes);
  await api.putTransferChunk(TRANSFER_ID, {
    start: 0, end: 3, total: VIDEO_TRANSFER_MAX_BYTES, bytes: chunkBytes, sha256: chunkDigest,
  });
  const putCall = calls[2];
  assert.equal(putCall.init.headers['Content-Type'], 'application/octet-stream');
  assert.equal(putCall.init.headers['Content-Range'], `bytes 0-3/${VIDEO_TRANSFER_MAX_BYTES}`);
  assert.equal(putCall.init.headers['X-Masach-Chunk-SHA256'], chunkDigest);
  assert.equal(putCall.init.body, chunkBytes);
  assert.equal(putCall.init.cache, 'no-store');
  assert.equal(putCall.init.redirect, 'error');
  assert.equal(putCall.init.referrerPolicy, 'strict-origin');

  await api.completeTransfer(TRANSFER_ID, { sha256: SHA_A, sizeBytes: VIDEO_TRANSFER_MAX_BYTES });
  assert.deepEqual(JSON.parse(calls[3].init.body), {
    protocolVersion: '1.0', sha256: SHA_A, sizeBytes: VIDEO_TRANSFER_MAX_BYTES,
  });
  const status = await api.getTransferStatus(TRANSFER_ID);
  assert.equal(status.kind, 'video');

  const conflict = createApi({
    fetchImpl: async (url) => {
      if (url === '/v1/session') {
        return makeResponse(200, { protocolVersion: '1.0', csrfToken: 'synthetic-csrf-token-value-0001', grants: [] });
      }
      return makeResponse(409, {
        error: {
          code: 'conflict', message: 'conflict', supportCode: 'SUP-VID001', retryable: false,
          details: { reason: 'offset_mismatch', expectedNextOffset: VIDEO_TRANSFER_MAX_BYTES, fileName: 'clip.mp4', sha256: SHA_A },
        },
      });
    },
  });
  await conflict.getSession();
  await assert.rejects(() => conflict.putTransferChunk(TRANSFER_ID, {
    start: 0, end: 3, total: VIDEO_TRANSFER_MAX_BYTES, bytes: chunkBytes, sha256: chunkDigest,
  }), (err) => {
    assert.ok(err instanceof ApiError);
    assert.deepEqual(err.details, { reason: 'offset_mismatch', expectedNextOffset: VIDEO_TRANSFER_MAX_BYTES });
    assert.equal(JSON.stringify(err).includes('clip.mp4'), false);
    return true;
  });

  let aborted = false;
  const apiAbort = createApi({
    fetchImpl: (url, init) => {
      if (url === '/v1/session') {
        return Promise.resolve(makeResponse(200, { protocolVersion: '1.0', csrfToken: 'synthetic-csrf-token-value-0001', grants: [] }));
      }
      return new Promise((resolve, reject) => {
        init.signal.addEventListener('abort', () => {
          aborted = true;
          reject(new DOMException('Aborted', 'AbortError'));
        });
      });
    },
  });
  await apiAbort.getSession();
  const controller = new AbortController();
  const pending = apiAbort.putTransferChunk(TRANSFER_ID, {
    start: 0, end: 3, total: VIDEO_TRANSFER_MAX_BYTES, bytes: chunkBytes, sha256: chunkDigest,
    signal: controller.signal,
  });
  controller.abort();
  await assert.rejects(() => pending, (err) => err instanceof ApiError && err.code === 'stale_request');
  assert.equal(aborted, true);
});

test('video upload runner uses bounded 4 MiB chunks, hashes locally, verifies and reports ready only with receipt', async () => {
  const size = (5 * 1024 * 1024) + 17;
  const reads = [];
  const file = fakeBlobFile(size, { reads });
  const reference = createHash('sha256');
  for (let offset = 0; offset < size; offset += 64 * 1024) {
    reference.update(fillPattern(offset, Math.min(offset + 64 * 1024, size)));
  }
  const wholeSha = reference.digest('hex');
  const ranges = [];
  const chunkShaSeen = [];
  const api = {
    async putTransferChunk(transferId, chunk) {
      assert.equal(transferId, TRANSFER_ID);
      assert.ok(chunk.end - chunk.start + 1 <= 4194304);
      assert.equal(chunk.bytes.length, chunk.end - chunk.start + 1);
      const expectedChunkSha = createHash('sha256').update(chunk.bytes).digest('hex');
      assert.equal(chunk.sha256, expectedChunkSha);
      chunkShaSeen.push(chunk.sha256);
      ranges.push(`${chunk.start}-${chunk.end}`);
      const next = chunk.end + 1;
      return {
        protocolVersion: '1.0', transferId: TRANSFER_ID, state: 'uploading',
        receivedBytes: next, nextOffset: next, maxChunkBytes: 4194304,
        updatedAt: '2026-12-16T10:00:20Z', expiresAt: '2026-12-16T12:00:00Z',
      };
    },
    async completeTransfer(transferId, body) {
      assert.equal(transferId, TRANSFER_ID);
      assert.deepEqual(body, { sha256: wholeSha, sizeBytes: size, signal: null });
      return {
        protocolVersion: '1.0', transferId: TRANSFER_ID, deviceId: DEVICE_ID,
        state: 'ready_for_target',
        receipt: videoReceipt({ sizeBytes: size, sha256: wholeSha }),
      };
    },
    async getTransferStatus() { throw new Error('not used'); },
  };
  const result = await runTransferUpload({
    api,
    file,
    transfer: {
      transferId: TRANSFER_ID, deviceId: DEVICE_ID, kind: 'video', mediaType: 'video/mp4',
      sizeBytes: size, sha256: wholeSha, maxChunkBytes: 4194304,
    },
    digestBytes: sha256Hex,
    sleep: async () => {},
  });
  assert.equal(result.outcome, 'ready');
  assert.equal(result.receipt.mediaType, 'video/mp4');
  assert.equal(result.receipt.sizeBytes, size);
  assert.equal(result.receipt.sha256, wholeSha);
  assert.deepEqual(ranges, [`0-${4194303}`, `4194304-${size - 1}`]);
  assert.equal(chunkShaSeen.length, 2);
  assert.ok(reads.every((item) => item.length <= 4194304));
  assert.equal(reads.reduce((sum, item) => sum + item.length, 0), size);
});

test('video media UI is capability-gated, has no video decode/auto-play preview and keeps guest image flow', () => {
  const owner = grant('room_owner');
  const videoOnly = device({ name: 'סלון <script>', transfers: { supported: true, images: false, video: true } });
  const idle = renderMediaPanelOnly({ lang: 'en', media: { status: 'idle' } }, videoOnly, owner);
  assert.match(idle, /accept="video\/mp4"/);
  assert.equal(idle.includes('accept="image/jpeg,image/png"'), false);
  assert.match(idle, /500 MiB/);
  assert.match(idle, /H\.264/);
  assert.match(idle, /1080p/);
  assert.match(idle, /SDR/);
  assert.match(idle, /AAC/);
  assert.match(idle, /Send a video to the TV/);
  assert.match(idle, /Selected target: סלון &lt;script&gt;/);
  assert.equal(idle.includes('סלון <script>'), false);
  assert.equal(idle.includes('not offered here'), false);
  assert.equal(idle.includes('<video'), false);
  assert.equal(idle.includes('autoplay'), false);
  assert.match(idle, /id="media-send-btn"[^>]*disabled/);

  const both = renderMediaPanelOnly({
    lang: 'en', media: { status: 'idle' },
  }, device({ transfers: { supported: true, images: true, video: true } }), owner);
  assert.match(both, /accept="image\/jpeg,image\/png,video\/mp4"/);
  assert.match(both, /JPEG or PNG only/);
  assert.match(both, /Video: MP4 only/);
  assert.match(both, /Send an image or video to the TV/);

  const imageOnly = renderMediaPanelOnly({
    lang: 'en', media: { status: 'idle' },
  }, device({ transfers: { supported: true, images: true, video: false } }), owner);
  assert.match(imageOnly, /accept="image\/jpeg,image\/png"/);
  assert.equal(imageOnly.includes('video/mp4'), false);
  assert.match(imageOnly, /Video is not offered here/);

  const guestDevice = device({ transfers: { supported: true, images: true, video: true } });
  const guestHtml = renderMediaPanelOnly({ lang: 'en', media: { status: 'idle' } }, guestDevice, grant('guest_share'));
  assert.match(guestHtml, /accept="image\/jpeg,image\/png"/);
  assert.equal(guestHtml.includes('video/mp4'), false);
  assert.equal(guestHtml.includes('Video: MP4 only'), false);
  assert.match(guestHtml, /Request physical TV approval/);

  const hashing = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'hashing',
      busy: true,
      kind: 'video',
      file: { name: 'clip<1>.mp4' },
      fileName: 'clip<1>.mp4',
      mediaType: 'video/mp4',
      sizeBytes: 1000,
      receivedBytes: 400,
      nextOffset: 400,
      totalBytes: 1000,
      digest: SHA_A,
      feedback: { tone: 'pending', key: 'media.status.hashing' },
    },
  }, videoOnly, owner);
  assert.match(hashing, /data-slot="media-video-meta"/);
  assert.match(hashing, /clip&lt;1&gt;\.mp4/);
  assert.equal(hashing.includes('clip<1>.mp4'), false);
  assert.match(hashing, /No preview or playback/);
  assert.match(hashing, /data-slot="media-digest"/);
  assert.equal(hashing.includes(SHA_A), true);
  assert.match(hashing, /<progress[^>]*max="1000"[^>]*value="400"/);
  assert.match(hashing, /Hashed/);
  assert.match(hashing, /data-action="media-cancel-local"/);
  assert.equal(hashing.includes('data-action="media-cancel"'), false);
  assert.equal(hashing.includes('<video'), false);
  assert.equal(hashing.includes('<img'), false);
  assert.equal(hashing.includes('autoplay'), false);
  assert.equal(hashing.includes('blob:'), false);
  assert.equal(hashing.includes('data:video'), false);

  const paused = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'paused', busy: false, kind: 'video', file: { name: 'clip.mp4' },
      fileName: 'clip.mp4', mediaType: 'video/mp4', sizeBytes: 1000,
      receivedBytes: 400, nextOffset: 400, transferId: TRANSFER_ID,
      maxChunkBytes: 4194304, digest: SHA_A,
      feedback: { tone: 'warn', key: 'media.status.paused' },
    },
  }, videoOnly, owner);
  assert.match(paused, /data-action="media-resume"/);
  assert.match(paused, /data-action="media-cancel"/);
  assert.equal(paused.includes('data-action="media-cancel-local"'), false);

  const ready = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'ready_for_target', busy: false, kind: 'video', transferId: TRANSFER_ID,
      sizeBytes: 1000, receivedBytes: 1000, totalBytes: 1000, mediaType: 'video/mp4',
      receipt: videoReceipt({ sizeBytes: 1000 }),
      feedback: { tone: 'ok', key: 'media.status.readyVideo' },
    },
  }, videoOnly, owner);
  assert.match(ready, /not been displayed or played/);
  assert.match(ready, /does not start playing automatically/);
  assert.match(ready, /data-slot="media-receipt"/);
  assert.equal(ready.includes('data-action="media-cancel"'), false);
  assert.equal(ready.includes('data-action="media-cancel-local"'), false);
  assert.equal(ready.includes('<video'), false);
  assert.equal(ready.includes('autoplay'), false);
  assert.equal(ready.includes('Playing'), false);

  const verifying = renderMediaPanelOnly({
    lang: 'en',
    media: {
      status: 'verifying', busy: true, kind: 'video', transferId: TRANSFER_ID,
      sizeBytes: 1000, receivedBytes: 1000, totalBytes: 1000, mediaType: 'video/mp4',
      feedback: { tone: 'pending', key: 'media.status.verifyingVideo' },
    },
  }, videoOnly, owner);
  assert.match(verifying, /not ready for the TV yet/);
  assert.equal(verifying.includes('data-slot="media-receipt"'), false);
  assert.equal(verifying.includes('not been displayed or played yet'), false);

  const rejected = renderMediaPanelOnly({
    lang: 'he',
    media: {
      status: 'rejected', busy: false, kind: 'video', transferId: TRANSFER_ID,
      sizeBytes: 1000, receivedBytes: 1000, totalBytes: 1000, mediaType: 'video/mp4',
      rejectionReason: 'unsupported_video_codec',
      feedback: { tone: 'error', key: 'media.rejected.videoLimits' },
    },
  }, videoOnly, owner);
  assert.match(rejected, /אימות הווידאו נדחה/);
  assert.match(rejected, /H\.264/);
  assert.equal(rejected.includes('data-action="media-cancel"'), false);
});
