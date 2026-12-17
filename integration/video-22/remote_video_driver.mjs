// Integration driver for the actual Masach 2.2 remote video transfer JS.
// Test-only: imports real remote/assets modules from a snapshot directory and
// talks to the real loopback hub through an ephemeral test CA. No browser,
// external network, mock hub, or fake local storage is used.

import https from 'node:https';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const remoteDir = process.env.MASACH_REMOTE_DIR
  || path.resolve(__dirname, '../../remote');
const [apiMod, domain, media, ui] = await Promise.all([
  import(pathToFileURL(path.join(remoteDir, 'assets/api.js')).href),
  import(pathToFileURL(path.join(remoteDir, 'assets/domain.js')).href),
  import(pathToFileURL(path.join(remoteDir, 'assets/media.js')).href),
  import(pathToFileURL(path.join(remoteDir, 'assets/ui.js')).href),
]);
const { createApi, ApiError } = apiMod;

class CookieJar {
  constructor(seed = {}) {
    this.values = new Map(Object.entries(seed));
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
      const attrs = raw.split(';').slice(1).map((part) => part.trim().toLowerCase());
      if (value === '' || attrs.some((part) => part === 'max-age=0')) {
        this.values.delete(name);
      } else {
        this.values.set(name, value);
      }
      this.events.push({ ...context, raw });
    }
  }
}

function findHeader(headers, name) {
  const wanted = name.toLowerCase();
  for (const key of Object.keys(headers)) {
    if (key.toLowerCase() === wanted) return headers[key];
  }
  return null;
}

function setHeader(headers, name, value) {
  const wanted = name.toLowerCase();
  for (const key of Object.keys(headers)) {
    if (key.toLowerCase() === wanted) delete headers[key];
  }
  headers[name] = String(value);
}

function httpsRequest({
  origin,
  connectHost,
  caPath,
  method,
  reqPath,
  headers,
  payload,
  signal,
}) {
  return new Promise((resolve, reject) => {
    const ca = fs.readFileSync(caPath);
    const requestHeaders = { ...headers };
    if (!Object.keys(requestHeaders).some((key) => key.toLowerCase() === 'host')) {
      requestHeaders.Host = origin.host;
    }
    const options = {
      host: connectHost,
      port: Number(origin.port || 443),
      path: reqPath,
      method,
      headers: requestHeaders,
      ca,
      rejectUnauthorized: true,
      servername: origin.hostname,
      agent: false,
    };
    let settled = false;
    const finish = (fn) => {
      if (settled) return;
      settled = true;
      if (signal && onAbort) {
        try { signal.removeEventListener('abort', onAbort); } catch { /* ignore */ }
      }
      fn();
    };
    const req = https.request(options, (res) => {
      const chunks = [];
      res.on('data', (chunk) => chunks.push(chunk));
      res.on('end', () => {
        const headerMap = {};
        for (let i = 0; i < res.rawHeaders.length; i += 2) {
          const name = res.rawHeaders[i].toLowerCase();
          (headerMap[name] ||= []).push(res.rawHeaders[i + 1]);
        }
        finish(() => resolve({
          status: res.statusCode || 0,
          text: Buffer.concat(chunks).toString('utf8'),
          headers: headerMap,
          setCookies: Array.isArray(res.headers['set-cookie']) ? res.headers['set-cookie'] : [],
        }));
      });
    });
    const onAbort = () => {
      const error = new Error('aborted');
      error.name = 'AbortError';
      req.destroy(error);
    };
    req.on('error', (error) => finish(() => reject(error)));
    req.setTimeout(120000, () => req.destroy(new Error('loopback request timeout')));
    if (signal) {
      if (signal.aborted) {
        onAbort();
      } else if (typeof signal.addEventListener === 'function') {
        signal.addEventListener('abort', onAbort, { once: true });
      }
    }
    if (payload) req.write(payload);
    req.end();
  });
}

function makeFetch({
  publicOrigin,
  connectHost,
  caPath,
  jar,
  requests,
  fault = null,
}) {
  const origin = new URL(publicOrigin);
  return async (url, init = {}) => {
    const target = new URL(url);
    if (target.origin !== origin.origin) {
      throw new TypeError('test fetch refused cross-origin request');
    }
    const method = String(init.method || 'GET').toUpperCase();
    const headers = {};
    for (const [key, value] of Object.entries(init.headers || {})) {
      headers[key] = String(value);
    }
    // Browsers attach Origin to same-origin non-GET/HEAD requests. api.js
    // deliberately does not set it itself.
    if (!['GET', 'HEAD'].includes(method) && findHeader(headers, 'Origin') == null) {
      headers.Origin = publicOrigin;
    }
    const cookie = jar.header();
    if (cookie) setHeader(headers, 'Cookie', cookie);
    const reqPath = `${target.pathname}${target.search}`;
    const range = findHeader(headers, 'Content-Range');
    const entry = {
      method,
      path: target.pathname,
      hasOrigin: findHeader(headers, 'Origin') === publicOrigin,
      hasCsrf: Boolean(findHeader(headers, 'X-Masach-CSRF')),
      hasCookie: Boolean(cookie),
      range: range ? String(range) : null,
      status: null,
    };
    requests.push(entry);
    if (fault && fault.armed && method === 'PUT' && typeof range === 'string') {
      const match = /^bytes ([0-9]+)-/.exec(range);
      if (match && Number(match[1]) > 0) {
        fault.armed = false;
        fault.triggered = true;
        entry.failed = 'synthetic_loopback_interruption';
        // Inject one local transport interruption before the second chunk is
        // sent; the hub/worker/remote modules themselves are never mocked.
        throw new TypeError('synthetic loopback interruption');
      }
    }
    let payload = null;
    if (init.body !== undefined && init.body !== null) {
      if (typeof init.body === 'string') {
        payload = Buffer.from(init.body, 'utf8');
      } else if (Buffer.isBuffer(init.body)) {
        payload = init.body;
      } else if (ArrayBuffer.isView(init.body)) {
        payload = Buffer.from(init.body.buffer, init.body.byteOffset, init.body.byteLength);
      } else if (init.body instanceof ArrayBuffer) {
        payload = Buffer.from(init.body);
      } else {
        payload = Buffer.from(String(init.body), 'utf8');
      }
      setHeader(headers, 'Content-Length', String(payload.length));
    }
    let response;
    try {
      response = await httpsRequest({
        origin,
        connectHost,
        caPath,
        method,
        reqPath,
        headers,
        payload,
        signal: init.signal,
      });
    } catch {
      entry.failed = 'network';
      throw new TypeError('loopback fetch network failure');
    }
    entry.status = response.status;
    // Simulate a response lost after the hub accepted and started a
    // background verification. The server processed the request; only the
    // loopback browser transport drops the response.
    if (fault && fault.dropCompleteArmed && method === 'POST'
      && target.pathname.endsWith('/complete')) {
      fault.dropCompleteArmed = false;
      fault.dropCompleteTriggered = true;
      entry.failed = 'synthetic_lost_complete_response';
      throw new TypeError('synthetic loopback lost complete response');
    }
    jar.store(response.setCookies, { method, path: target.pathname, status: response.status });
    const headerMap = response.headers;
    return {
      ok: response.status >= 200 && response.status < 300,
      status: response.status,
      headers: {
        get(name) {
          const values = headerMap[String(name).toLowerCase()];
          return values ? values[0] : null;
        },
      },
      text: async () => response.text,
    };
  };
}

function apiErrorSummary(error) {
  if (error instanceof ApiError || (error && typeof error.code === 'string')) {
    return {
      name: error.name || 'Error',
      code: error.code || 'unknown',
      status: Number(error.status || 0),
      retryable: Boolean(error.retryable),
      details: error.details || null,
    };
  }
  return {
    name: 'Error',
    code: 'unexpected_error',
    message: String(error?.message || error),
  };
}

function readSourceFile(config) {
  const bytes = new Uint8Array(fs.readFileSync(config.sourcePath));
  if (bytes.byteLength !== config.sizeBytes) {
    throw new Error('synthetic source size mismatch');
  }
  return {
    bytes,
    file: {
      name: 'synthetic-large-moov-end.mp4',
      type: 'video/mp4',
      size: bytes.byteLength,
      slice(start, end) {
        const piece = bytes.subarray(start, end);
        return {
          async arrayBuffer() {
            return piece.buffer.slice(piece.byteOffset, piece.byteOffset + piece.byteLength);
          },
        };
      },
      async arrayBuffer() {
        throw new Error('whole_file_arrayBuffer_must_not_be_called');
      },
    },
  };
}

async function connectOwner(config, requests, fault = null) {
  const jar = new CookieJar({ '__Host-masach_session': config.ownerCookie });
  const fetchImpl = makeFetch({
    publicOrigin: config.publicOrigin,
    connectHost: config.connectHost,
    caPath: config.caPath,
    jar,
    requests,
    fault,
  });
  const api = createApi({ baseUrl: config.publicOrigin, fetchImpl });
  const session = await api.getSession();
  return { api, session, jar };
}

function ownerGrant(session, device) {
  const grant = domain.grantForDevice(session, device);
  if (!grant || grant.role !== 'room_owner') {
    throw new Error('authenticated owner grant missing for device');
  }
  if (!domain.hasPermission(grant, 'transfer.create')) {
    throw new Error('owner grant lacks transfer.create');
  }
  return grant;
}

function selection(device, grant, file, headerBytes) {
  const policy = domain.mediaSelectionPolicy(grant, device);
  const checked = domain.validateMediaSelection({
    fileName: file.name,
    declaredType: file.type,
    sizeBytes: file.size,
    headerBytes,
    allowImages: policy.allowImages,
    allowVideo: policy.allowVideo,
  });
  return {
    policy: { allowImages: policy.allowImages, allowVideo: policy.allowVideo },
    canStartVideo: domain.canStartVideoTransfer(grant, device),
    videoCapability: { ...domain.videoTransferCapability(device) },
    checked: {
      ok: checked.ok === true,
      reason: checked.reason || null,
      kind: checked.kind || null,
      mediaType: checked.mediaType || null,
    },
  };
}

async function capabilityMode(config) {
  const requests = [];
  const { api, session } = await connectOwner(config, requests);
  const device = (await api.getDevice(config.deviceId)).device;
  const grant = ownerGrant(session, device);
  const { bytes, file } = readSourceFile(config);
  const headerLength = Math.min(file.size, domain.IMAGE_TRANSFER_HEADER_BYTES);
  const headerBuffer = await file.slice(0, headerLength).arrayBuffer();
  const selectionInfo = selection(device, grant, file, new Uint8Array(headerBuffer));
  let create;
  try {
    const raw = await api.createTransfer(device.id, {
      kind: 'video',
      mediaType: 'video/mp4',
      sizeBytes: file.size,
      sha256: config.sha256,
    });
    create = { ok: true, valueKeys: Object.keys(raw) };
  } catch (error) {
    create = { ok: false, error: apiErrorSummary(error) };
  }
  const panelHtml = ui.renderMediaPanelOnly(
    { lang: 'en', media: { status: 'idle' } },
    device,
    grant,
  );
  return {
    mode: 'capability',
    session: {
      role: grant.role,
      grantId: grant.grantId,
      hasTransferCreate: domain.hasPermission(grant, 'transfer.create'),
    },
    device: {
      id: device.id,
      roomId: device.roomId,
      availability: device.availability,
      capabilitiesTransfers: device.capabilities?.transfers || null,
      stateCapabilitiesTransfers: device.state?.capabilities?.transfers || null,
    },
    selection: selectionInfo,
    panel: {
      hasVideoInput: panelHtml.includes('accept="video/mp4"'),
      showsVideoNotOffered: panelHtml.includes(
        'Video is not offered here because the target TV does not explicitly advertise video transfer support.',
      ),
      hasVideoMeta: panelHtml.includes('data-slot="media-video-meta"'),
    },
    create,
    requests,
    sourceByteLength: bytes.byteLength,
  };
}

function readyPanelEvidence(device, grant, file, digest, transferId, receipt) {
  const readyState = {
    lang: 'en',
    media: {
      status: 'ready_for_target',
      busy: false,
      kind: 'video',
      file,
      fileName: file.name,
      mediaType: 'video/mp4',
      sizeBytes: file.size,
      totalBytes: file.size,
      receivedBytes: file.size,
      nextOffset: file.size,
      digest,
      transferId,
      receipt,
      feedback: { tone: 'ok', key: 'media.status.readyVideo' },
    },
  };
  const html = ui.renderMediaPanelOnly(readyState, device, grant);
  return {
    hasReadyVideoStatus: html.includes(
      'The video is ready for the TV receiver; it has not been displayed or played yet and does not start playing automatically.',
    ),
    hasReceiptMeta: html.includes('data-slot="media-receipt"'),
    hasVideoElement: html.includes('<video'),
    hasAutoplay: html.includes('autoplay'),
    hasBlobUrl: html.includes('blob:'),
    hasDataVideoUrl: html.includes('data:video'),
    hasReceiptDisplayedClaim: /displayed or played/i.test(html)
      && !html.includes('has not been displayed or played yet'),
  };
}

async function uploadMode(config) {
  const requests = [];
  const fault = {
    armed: Boolean(config.interruptSecondPutOnce),
    triggered: false,
    dropCompleteArmed: Boolean(config.dropCompleteResponseOnce),
    dropCompleteTriggered: false,
  };
  const { api, session } = await connectOwner(config, requests, fault);
  const device = (await api.getDevice(config.deviceId)).device;
  const grant = ownerGrant(session, device);
  const { bytes, file } = readSourceFile(config);
  const headerLength = Math.min(file.size, domain.IMAGE_TRANSFER_HEADER_BYTES);
  const headerBuffer = await file.slice(0, headerLength).arrayBuffer();
  const selectionInfo = selection(device, grant, file, new Uint8Array(headerBuffer));
  if (!selectionInfo.checked.ok || selectionInfo.checked.kind !== 'video') {
    throw new Error(`video preflight failed: ${JSON.stringify(selectionInfo)}`);
  }

  const hashProgress = [];
  const digest = await media.hashFileIncremental(file, {
    sliceBytes: media.MEDIA_HASH_SLICE_BYTES,
    onProgress: (item) => hashProgress.push(item),
  });
  if (digest !== config.sha256) {
    throw new Error('streaming JS SHA-256 did not match Python source SHA-256');
  }
  const createdRaw = await api.createTransfer(device.id, {
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: file.size,
    sha256: digest,
  });
  const created = domain.deriveTransferCreateResponse(createdRaw, {
    deviceId: device.id,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: file.size,
    sha256: digest,
  });
  if (!created.valid) throw new Error('real server create response invalid');
  if (file.size <= created.maxChunkBytes) {
    throw new Error('synthetic source must exceed one upload chunk');
  }
  const transfer = {
    transferId: created.transferId,
    deviceId: created.deviceId,
    kind: created.kind,
    mediaType: created.mediaType,
    sizeBytes: created.sizeBytes,
    sha256: created.sha256,
    maxChunkBytes: created.maxChunkBytes,
  };

  const firstStages = [];
  const first = await media.runTransferUpload({
    api,
    file,
    transfer,
    startOffset: 0,
    maxVerifyMs: media.VIDEO_VERIFY_POLL_TIMEOUT_MS,
    onStage: (stage) => firstStages.push(stage.stage),
  });
  if (config.interruptSecondPutOnce && !fault.triggered) {
    throw new Error('synthetic chunk interruption was not triggered');
  }
  if (config.dropCompleteResponseOnce && !fault.dropCompleteTriggered) {
    throw new Error('synthetic lost complete response was not triggered');
  }
  if (first.outcome !== 'paused' || first.phase !== 'chunk') {
    throw new Error(`expected paused chunk interruption, got ${JSON.stringify(first)}`);
  }
  const firstSummary = {
    outcome: first.outcome,
    phase: first.phase,
    receivedBytes: first.receivedBytes,
    error: first.error ? apiErrorSummary(first.error) : null,
    stages: firstStages,
    hasReceipt: Object.prototype.hasOwnProperty.call(first, 'receipt'),
  };

  const beforeResumeRaw = await api.getTransferStatus(created.transferId);
  const beforeResume = domain.deriveTransferStatusResponse(beforeResumeRaw, {
    transferId: created.transferId,
    deviceId: device.id,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: file.size,
    sha256: digest,
  });
  if (!beforeResume.valid || beforeResume.receipt !== null) {
    throw new Error('status before resume invalid or unexpectedly carried a receipt');
  }
  const beforeResumeSummary = {
    valid: beforeResume.valid,
    state: beforeResume.state,
    receivedBytes: beforeResume.receivedBytes,
    nextOffset: beforeResume.nextOffset,
    hasReceipt: beforeResume.receipt !== null,
  };
  if (config.interruptSecondPutOnce && beforeResume.nextOffset !== created.maxChunkBytes) {
    throw new Error('hub nextOffset after interruption does not match first chunk boundary');
  }

  const secondStages = [];
  const second = await media.runTransferUpload({
    api,
    file,
    transfer,
    startOffset: beforeResume.nextOffset,
    maxVerifyMs: media.VIDEO_VERIFY_POLL_TIMEOUT_MS,
    onStage: (stage) => secondStages.push(stage.stage),
  });
  if (second.outcome !== 'ready' || second.state !== 'ready_for_target' || !second.receipt) {
    throw new Error(`resume upload did not reach verified ready state: ${JSON.stringify(second)}`);
  }
  const receipt = second.receipt;
  const expectedReceiptKeys = [
    'expiresAt', 'mediaType', 'readyAt', 'receiptId', 'sha256', 'sizeBytes',
    'targetDeviceId', 'transferId',
  ];
  if (JSON.stringify(Object.keys(receipt).sort()) !== JSON.stringify(expectedReceiptKeys)) {
    throw new Error('receipt has unexpected fields');
  }
  if (receipt.mediaType !== 'video/mp4' || receipt.sizeBytes !== file.size
    || receipt.sha256 !== digest || receipt.targetDeviceId !== device.id
    || receipt.transferId !== created.transferId) {
    throw new Error('receipt does not match target/source/video');
  }
  if (receipt.displayed !== undefined || receipt.played !== undefined) {
    throw new Error('receipt must not claim display/playback');
  }

  const readyStatusRaw = await api.getTransferStatus(created.transferId);
  const readyStatus = domain.deriveTransferStatusResponse(readyStatusRaw, {
    transferId: created.transferId,
    deviceId: device.id,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: file.size,
    sha256: digest,
  });
  const readyPanel = readyPanelEvidence(
    device, grant, file, digest, created.transferId, receipt,
  );
  return {
    mode: 'upload',
    session: {
      role: grant.role,
      grantId: grant.grantId,
      hasTransferCreate: domain.hasPermission(grant, 'transfer.create'),
    },
    selection: selectionInfo,
    source: {
      byteLength: bytes.byteLength,
      sha256: digest,
      hashSliceCount: hashProgress.length,
      hashLastHashedBytes: hashProgress.at(-1)?.hashedBytes ?? null,
      hashSliceBytes: media.MEDIA_HASH_SLICE_BYTES,
    },
    created: {
      valid: created.valid,
      transferId: created.transferId,
      kind: created.kind,
      mediaType: created.mediaType,
      sizeBytes: created.sizeBytes,
      maxChunkBytes: created.maxChunkBytes,
      state: created.state,
    },
    first: firstSummary,
    beforeResume: beforeResumeSummary,
    second: {
      outcome: second.outcome,
      state: second.state,
      stages: secondStages,
      verificationPollingUsed: secondStages.includes('verifying'),
    },
    readyStatus: {
      valid: readyStatus.valid,
      state: readyStatus.state,
      hasReceipt: readyStatus.receipt !== null,
    },
    receipt,
    readyPanel,
    constants: {
      imageVerifyPollTimeoutMs: media.IMAGE_VERIFY_POLL_TIMEOUT_MS,
      videoVerifyPollTimeoutMs: media.VIDEO_VERIFY_POLL_TIMEOUT_MS,
      mediaHashSliceBytes: media.MEDIA_HASH_SLICE_BYTES,
      chunkCapBytes: domain.IMAGE_TRANSFER_MAX_CHUNK_BYTES,
    },
    requests,
  };
}

async function cancelMode(config) {
  const requests = [];
  const { api } = await connectOwner(config, requests);
  const expected = {
    transferId: config.transferId,
    deviceId: config.deviceId,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: config.sizeBytes,
    sha256: config.sha256,
  };
  const before = domain.deriveTransferStatusResponse(
    await api.getTransferStatus(config.transferId),
    expected,
  );
  const cancelled = domain.deriveTransferCancelResponse(
    await api.cancelTransfer(config.transferId),
    { transferId: config.transferId },
  );
  const after = domain.deriveTransferStatusResponse(
    await api.getTransferStatus(config.transferId),
    expected,
  );
  return {
    mode: 'cancel',
    before: {
      valid: before.valid,
      state: before.state,
      hasReceipt: before.receipt !== null,
    },
    cancel: {
      valid: cancelled.valid,
      state: cancelled.state,
      cancelledAt: cancelled.cancelledAt,
    },
    after: {
      valid: after.valid,
      state: after.state,
      receipt: after.receipt,
    },
    requests,
  };
}

async function delayedVerifyMode(config) {
  const requests = [];
  const fault = {
    dropCompleteArmed: Boolean(config.dropCompleteResponseOnce),
    dropCompleteTriggered: false,
  };
  const { api, session } = await connectOwner(config, requests, fault);
  const device = (await api.getDevice(config.deviceId)).device;
  const grant = ownerGrant(session, device);
  const { bytes, file } = readSourceFile(config);
  const headerLength = Math.min(file.size, domain.IMAGE_TRANSFER_HEADER_BYTES);
  const headerBuffer = await file.slice(0, headerLength).arrayBuffer();
  const selectionInfo = selection(device, grant, file, new Uint8Array(headerBuffer));
  if (!selectionInfo.checked.ok || selectionInfo.checked.kind !== 'video') {
    throw new Error(`video preflight failed: ${JSON.stringify(selectionInfo)}`);
  }
  const digest = await media.hashFileIncremental(file, {
    sliceBytes: media.MEDIA_HASH_SLICE_BYTES,
  });
  if (digest !== config.sha256) {
    throw new Error('streaming JS SHA-256 did not match Python source SHA-256');
  }
  const createdRaw = await api.createTransfer(device.id, {
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: file.size,
    sha256: digest,
  });
  const created = domain.deriveTransferCreateResponse(createdRaw, {
    deviceId: device.id,
    kind: 'video',
    mediaType: 'video/mp4',
    sizeBytes: file.size,
    sha256: digest,
  });
  if (!created.valid) throw new Error('real server create response invalid');
  const transfer = {
    transferId: created.transferId,
    deviceId: created.deviceId,
    kind: created.kind,
    mediaType: created.mediaType,
    sizeBytes: created.sizeBytes,
    sha256: created.sha256,
    maxChunkBytes: created.maxChunkBytes,
  };
  const stages = [];
  // Deliberately omit maxVerifyMs so the runner must derive the video poll
  // timeout from the transfer kind (not the old 30 s image default).
  const result = await media.runTransferUpload({
    api,
    file,
    transfer,
    startOffset: 0,
    onStage: (stage) => stages.push(stage.stage),
  });
  if (config.dropCompleteResponseOnce && !fault.dropCompleteTriggered) {
    throw new Error('synthetic lost complete response was not triggered');
  }
  if (!result || result.outcome !== 'ready' || !result.receipt) {
    throw new Error(`delayed upload did not become ready: ${JSON.stringify(result)}`);
  }
  const receipt = result.receipt;
  return {
    mode: 'delayed',
    session: {
      role: grant.role,
      grantId: grant.grantId,
      hasTransferCreate: domain.hasPermission(grant, 'transfer.create'),
    },
    source: { byteLength: bytes.byteLength, sha256: digest },
    created: {
      valid: created.valid,
      transferId: created.transferId,
      state: created.state,
      maxChunkBytes: created.maxChunkBytes,
    },
    result: {
      outcome: result.outcome,
      state: result.state,
      receipt,
      stages,
    },
    lostResponseTriggered: Boolean(fault.dropCompleteTriggered),
    defaultVerifyTimeoutMs: media.verifyPollTimeoutMs(transfer),
    imageVerifyPollTimeoutMs: media.IMAGE_VERIFY_POLL_TIMEOUT_MS,
    videoVerifyPollTimeoutMs: media.VIDEO_VERIFY_POLL_TIMEOUT_MS,
    videoWorkerWallTimeoutMs: media.VIDEO_VERIFY_WORKER_WALL_TIMEOUT_MS,
    requests,
  };
}

async function main() {
  const mode = process.argv[2];
  const config = JSON.parse(fs.readFileSync(process.argv[3], 'utf8'));
  let result;
  if (mode === 'capability') result = await capabilityMode(config);
  else if (mode === 'upload') result = await uploadMode(config);
  else if (mode === 'cancel') result = await cancelMode(config);
  else if (mode === 'delayed') result = await delayedVerifyMode(config);
  else throw new Error(`unknown mode: ${mode}`);
  process.stdout.write(`${JSON.stringify(result)}\n`);
}

main().catch((error) => {
  process.stderr.write(`${error?.stack || String(error)}\n`);
  process.exit(1);
});
