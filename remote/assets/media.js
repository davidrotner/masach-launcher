// Bounded browser-side transfer runner for 2.2 JPEG/PNG images and MP4 video.
// Pure orchestration (no DOM, storage or logging) so it can be tested offline.
// Media bytes stay in memory; only small validated JSON/status metadata is
// returned to the UI. Chunks are bounded by the contract and server quota.

import {
  IMAGE_TRANSFER_MAX_CHUNK_BYTES,
  deriveTransferChunkResponse,
  deriveTransferCompleteResponse,
  deriveTransferStatusResponse,
  planChunkRange,
  sha256Hex,
} from './domain.js';
import { Sha256 } from './sha256.js';

export const MEDIA_HASH_SLICE_BYTES = 1048576;
export const IMAGE_VERIFY_POLL_TIMEOUT_MS = 30000;
// Hub video worker wall timeout is 45 s and verification concurrency defaults
// to 1. A queued second video can wait behind one full wall timeout plus its
// own (45 s + 45 s = 90 s); 120 s leaves 30 s margin for queue/scheduling,
// polling interval and bounded status requests without ever trusting a false
// ready state.
export const VIDEO_VERIFY_WORKER_WALL_TIMEOUT_MS = 45000;
export const VIDEO_VERIFY_POLL_TIMEOUT_MS = 120000;

export function verifyPollTimeoutMs(transfer) {
  const kind = transfer && (transfer.kind || (transfer.mediaType === 'video/mp4' ? 'video' : 'image'));
  return kind === 'video' ? VIDEO_VERIFY_POLL_TIMEOUT_MS : IMAGE_VERIFY_POLL_TIMEOUT_MS;
}

export class MediaFlowError extends Error {
  constructor(code, key = null) {
    super(code);
    this.name = 'MediaFlowError';
    this.code = code;
    this.key = key;
  }
}

function aborted(signal) {
  return Boolean(signal && signal.aborted);
}

// Streaming SHA-256 over bounded file slices. Never calls file.arrayBuffer();
// checks cancellation/room-session drift before and after every slice.
export async function hashFileIncremental(file, {
  sliceBytes = MEDIA_HASH_SLICE_BYTES,
  signal = null,
  isCurrent = () => true,
  onProgress = () => {},
} = {}) {
  const stale = () => new MediaFlowError('stale_request');
  if (!file || typeof file.slice !== 'function'
    || !Number.isInteger(file.size) || file.size < 0) {
    throw new MediaFlowError('read_error');
  }
  const boundedSlice = Number.isInteger(sliceBytes) && sliceBytes >= 1
    ? Math.min(sliceBytes, MEDIA_HASH_SLICE_BYTES)
    : MEDIA_HASH_SLICE_BYTES;
  const hasher = new Sha256();
  let offset = 0;
  let slices = 0;
  if (!isCurrent() || aborted(signal)) throw stale();
  while (offset < file.size) {
    if (!isCurrent() || aborted(signal)) throw stale();
    const end = Math.min(offset + boundedSlice, file.size);
    const expected = end - offset;
    let part;
    try {
      part = file.slice(offset, end);
    } catch {
      throw new MediaFlowError('read_error');
    }
    if (!part || typeof part.arrayBuffer !== 'function') {
      throw new MediaFlowError('read_error');
    }
    let buffer;
    try {
      buffer = await part.arrayBuffer();
    } catch {
      if (!isCurrent() || aborted(signal)) throw stale();
      throw new MediaFlowError('read_error');
    }
    if (!isCurrent() || aborted(signal)) throw stale();
    if (!buffer || typeof buffer.byteLength !== 'number' || buffer.byteLength !== expected) {
      throw new MediaFlowError('read_error');
    }
    const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
    if (bytes.byteLength !== expected) throw new MediaFlowError('read_error');
    hasher.update(bytes);
    offset = end;
    slices += 1;
    onProgress({ hashedBytes: offset, totalBytes: file.size, slices });
  }
  if (!isCurrent() || aborted(signal)) throw stale();
  return hasher.digestHex();
}

function defaultSleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function isStaleError(err) {
  return Boolean(err && err.code === 'stale_request');
}

function sliceReader(file) {
  if (!file || typeof file.slice !== 'function') {
    return async () => null;
  }
  return async (start, endExclusive) => {
    const part = file.slice(start, endExclusive);
    if (!part || typeof part.arrayBuffer !== 'function') return null;
    return part.arrayBuffer();
  };
}

export async function runTransferUpload({
  api,
  file,
  transfer,
  startOffset = 0,
  signal = null,
  isCurrent = () => true,
  digestBytes = sha256Hex,
  sleep = defaultSleep,
  pollIntervalMs = 350,
  maxVerifyMs = null,
  now = () => Date.now(),
  onStage = () => {},
  onProgress = () => {},
}) {
  if (!isCurrent()) return { outcome: 'stale' };
  const verifyTimeoutMs = Number.isFinite(maxVerifyMs) && maxVerifyMs > 0
    ? maxVerifyMs
    : verifyPollTimeoutMs(transfer);
  if (!api || !transfer || typeof transfer.transferId !== 'string'
    || !Number.isInteger(transfer.sizeBytes) || transfer.sizeBytes < 1
    || !Number.isInteger(transfer.maxChunkBytes) || transfer.maxChunkBytes < 1
    || typeof transfer.sha256 !== 'string') {
    return { outcome: 'paused', phase: 'invalid', error: new MediaFlowError('invalid_transfer'), receivedBytes: 0 };
  }
  if (!Number.isInteger(startOffset) || startOffset < 0 || startOffset > transfer.sizeBytes) {
    return { outcome: 'paused', phase: 'invalid', error: new MediaFlowError('invalid_offset'), receivedBytes: 0 };
  }
  const readRange = sliceReader(file);
  const expected = {
    transferId: transfer.transferId,
    deviceId: transfer.deviceId || null,
    mediaType: transfer.mediaType || null,
    sizeBytes: transfer.sizeBytes,
    sha256: transfer.sha256,
  };
  let offset = startOffset;
  let maxChunkBytes = Math.min(transfer.maxChunkBytes, IMAGE_TRANSFER_MAX_CHUNK_BYTES);
  if (!isCurrent()) return { outcome: 'stale' };
  onStage({ stage: 'uploading', receivedBytes: offset, nextOffset: offset, maxChunkBytes });
  onProgress({ receivedBytes: offset, nextOffset: offset, maxChunkBytes });

  while (offset < transfer.sizeBytes) {
    if (!isCurrent()) return { outcome: 'stale' };
    const range = planChunkRange(offset, transfer.sizeBytes, maxChunkBytes);
    if (!range.ok) {
      return { outcome: 'paused', phase: 'chunk', error: new MediaFlowError('invalid_chunk_plan'), receivedBytes: offset };
    }
    let buffer;
    try {
      buffer = await readRange(range.start, range.end + 1);
    } catch {
      if (!isCurrent()) return { outcome: 'stale' };
      return { outcome: 'paused', phase: 'chunk', error: new MediaFlowError('read_error'), receivedBytes: offset };
    }
    if (!isCurrent()) return { outcome: 'stale' };
    if (!buffer || typeof buffer.byteLength !== 'number' || buffer.byteLength !== range.length) {
      return { outcome: 'paused', phase: 'chunk', error: new MediaFlowError('read_error'), receivedBytes: offset };
    }
    const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
    let chunkSha;
    try {
      chunkSha = await digestBytes(bytes);
    } catch {
      if (!isCurrent()) return { outcome: 'stale' };
      return { outcome: 'paused', phase: 'chunk', error: new MediaFlowError('crypto_unavailable'), receivedBytes: offset };
    }
    if (!isCurrent()) return { outcome: 'stale' };
    if (typeof chunkSha !== 'string' || !/^[0-9a-f]{64}$/.test(chunkSha)) {
      return { outcome: 'paused', phase: 'chunk', error: new MediaFlowError('crypto_unavailable'), receivedBytes: offset };
    }
    let raw;
    try {
      raw = await api.putTransferChunk(transfer.transferId, {
        start: range.start,
        end: range.end,
        total: range.total,
        bytes,
        sha256: chunkSha,
        signal,
      });
    } catch (err) {
      if (!isCurrent() || isStaleError(err)) return { outcome: 'stale' };
      return { outcome: 'paused', phase: 'chunk', error: err, receivedBytes: offset };
    }
    if (!isCurrent()) return { outcome: 'stale' };
    const parsed = deriveTransferChunkResponse(raw, {
      transferId: transfer.transferId,
      expectedOffset: range.start,
      chunkLength: range.length,
      sizeBytes: transfer.sizeBytes,
    });
    if (!parsed.valid) {
      return {
        outcome: 'paused', phase: 'chunk',
        error: new MediaFlowError('invalid_response'), receivedBytes: offset,
      };
    }
    offset = parsed.nextOffset;
    maxChunkBytes = Math.min(parsed.maxChunkBytes, IMAGE_TRANSFER_MAX_CHUNK_BYTES);
    onProgress({
      receivedBytes: parsed.receivedBytes,
      nextOffset: parsed.nextOffset,
      maxChunkBytes,
      updatedAt: parsed.updatedAt,
      expiresAt: parsed.expiresAt,
    });
  }

  if (!isCurrent()) return { outcome: 'stale' };
  onStage({ stage: 'completing', receivedBytes: transfer.sizeBytes, nextOffset: transfer.sizeBytes });
  let completeRaw;
  try {
    completeRaw = await api.completeTransfer(transfer.transferId, {
      sha256: transfer.sha256,
      sizeBytes: transfer.sizeBytes,
      signal,
    });
  } catch (err) {
    if (!isCurrent() || isStaleError(err)) return { outcome: 'stale' };
    // The completion request may have reached the hub and started one
    // background verification even though its response was lost. Reconcile
    // through status first; never blindly repeat complete.
    if (err && (err.code === 'network' || err.retryable === true)) {
      const reconciled = await reconcileTransferAfterCompleteLoss({
        api,
        transfer,
        signal,
        isCurrent,
        sleep,
        pollIntervalMs,
        maxVerifyMs: verifyTimeoutMs,
        now,
        onStage,
      });
      if (reconciled) return reconciled;
    }
    return { outcome: 'paused', phase: 'complete', error: err, receivedBytes: transfer.sizeBytes };
  }
  if (!isCurrent()) return { outcome: 'stale' };
  const complete = deriveTransferCompleteResponse(completeRaw, expected);
  if (!complete.valid) {
    return {
      outcome: 'paused', phase: 'complete',
      error: new MediaFlowError('invalid_response'), receivedBytes: transfer.sizeBytes,
    };
  }
  if (complete.state === 'ready_for_target') {
    return { outcome: 'ready', receipt: complete.receipt, state: complete.state };
  }
  if (complete.state === 'rejected') {
    return { outcome: 'terminal', state: 'rejected', rejectionReason: complete.rejectionReason, receipt: null };
  }
  if (complete.state === 'expired') {
    return { outcome: 'terminal', state: 'expired', rejectionReason: null, receipt: null };
  }
  // verifying: poll the status endpoint (bounded) before deciding anything.
  return pollTransferVerification({
    api,
    transfer,
    signal,
    isCurrent,
    sleep,
    pollIntervalMs,
    maxVerifyMs: verifyTimeoutMs,
    now,
    onStage,
  });
}

async function reconcileTransferAfterCompleteLoss({
  api,
  transfer,
  signal,
  isCurrent,
  sleep,
  pollIntervalMs,
  maxVerifyMs,
  now,
  onStage,
}) {
  if (!isCurrent()) return { outcome: 'stale' };
  const expected = {
    transferId: transfer.transferId,
    deviceId: transfer.deviceId || null,
    mediaType: transfer.mediaType || null,
    sizeBytes: transfer.sizeBytes,
    sha256: transfer.sha256,
  };
  let raw;
  try {
    raw = await api.getTransferStatus(transfer.transferId, { signal });
  } catch (err) {
    if (!isCurrent() || isStaleError(err)) return { outcome: 'stale' };
    // Status itself is unavailable/transient; caller keeps the paused state
    // and can resume later without assuming completion failed.
    return null;
  }
  if (!isCurrent()) return { outcome: 'stale' };
  const parsed = deriveTransferStatusResponse(raw, expected);
  if (!parsed.valid) {
    return {
      outcome: 'paused', phase: 'complete',
      error: new MediaFlowError('invalid_response'), receivedBytes: transfer.sizeBytes,
    };
  }
  if (parsed.state === 'ready_for_target') {
    return { outcome: 'ready', receipt: parsed.receipt, state: parsed.state };
  }
  if (parsed.state === 'rejected') {
    return { outcome: 'terminal', state: 'rejected', rejectionReason: null, receipt: null };
  }
  if (parsed.state === 'expired' || parsed.state === 'cancelled') {
    return { outcome: 'terminal', state: parsed.state, rejectionReason: null, receipt: null };
  }
  if (parsed.state === 'verifying') {
    return pollTransferVerification({
      api,
      transfer,
      signal,
      isCurrent,
      sleep,
      pollIntervalMs,
      maxVerifyMs,
      now,
      onStage,
    });
  }
  return null;
}

export async function pollTransferVerification({
  api,
  transfer,
  signal = null,
  isCurrent = () => true,
  sleep = defaultSleep,
  pollIntervalMs = 350,
  maxVerifyMs = null,
  now = () => Date.now(),
  onStage = () => {},
}) {
  if (!isCurrent()) return { outcome: 'stale' };
  const verifyTimeoutMs = Number.isFinite(maxVerifyMs) && maxVerifyMs > 0
    ? maxVerifyMs
    : verifyPollTimeoutMs(transfer);
  const expected = {
    transferId: transfer.transferId,
    deviceId: transfer.deviceId || null,
    mediaType: transfer.mediaType || null,
    sizeBytes: transfer.sizeBytes,
    sha256: transfer.sha256,
  };
  onStage({ stage: 'verifying', receivedBytes: transfer.sizeBytes, nextOffset: transfer.sizeBytes });
  const started = now();
  while (now() - started < verifyTimeoutMs) {
    if (!isCurrent()) return { outcome: 'stale' };
    await sleep(pollIntervalMs);
    if (!isCurrent()) return { outcome: 'stale' };
    let raw;
    try {
      raw = await api.getTransferStatus(transfer.transferId, { signal });
    } catch (err) {
      if (!isCurrent() || isStaleError(err)) return { outcome: 'stale' };
      return { outcome: 'paused', phase: 'verify', error: err, receivedBytes: transfer.sizeBytes };
    }
    if (!isCurrent()) return { outcome: 'stale' };
    const parsed = deriveTransferStatusResponse(raw, expected);
    if (!parsed.valid) {
      return {
        outcome: 'paused', phase: 'verify',
        error: new MediaFlowError('invalid_response'), receivedBytes: transfer.sizeBytes,
      };
    }
    if (parsed.state === 'verifying') continue;
    if (parsed.state === 'ready_for_target') {
      return { outcome: 'ready', receipt: parsed.receipt, state: parsed.state };
    }
    if (parsed.state === 'rejected') {
      return { outcome: 'terminal', state: 'rejected', rejectionReason: null, receipt: null };
    }
    if (parsed.state === 'expired' || parsed.state === 'cancelled') {
      return { outcome: 'terminal', state: parsed.state, rejectionReason: null, receipt: null };
    }
    return {
      outcome: 'paused', phase: 'verify',
      error: new MediaFlowError('invalid_state'), receivedBytes: parsed.nextOffset,
    };
  }
  return {
    outcome: 'paused', phase: 'verify',
    error: new MediaFlowError('verify_timeout'), receivedBytes: transfer.sizeBytes,
  };
}
