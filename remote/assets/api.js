// Same-origin API client for Masach Remote v1.
// - The CSRF token lives only in this module's memory, never in Web Storage.
// - Cookies are HttpOnly and handled by the browser (credentials: same-origin).
// - Errors never include submitted links, codes, proofs, keys or tokens.

import { PROTOCOL_VERSION } from './domain.js';

// Bounded transfer request timeouts. Verification itself runs in the hub's
// background after a quick 202 and is bounded by media.js status polling, not
// by holding the complete fetch open.
export const TRANSFER_STATUS_REQUEST_TIMEOUT_MS = 15000;
export const TRANSFER_MUTATION_REQUEST_TIMEOUT_MS = 60000;
export const TRANSFER_COMPLETE_REQUEST_TIMEOUT_MS = 60000;

export class ApiError extends Error {
  constructor({
    code = 'internal_error',
    status = 0,
    supportCode = null,
    retryable = false,
    retryAfter = null,
    details = null,
  } = {}) {
    super(code);
    this.name = 'ApiError';
    this.code = code;
    this.status = status;
    this.supportCode = supportCode;
    this.retryable = retryable;
    this.retryAfter = retryAfter;
    this.details = details;
  }
}

const PROFILE_CONFLICT_ETAG = /^"masach-profile-v1:[0-9]+:(owner|family)"$/;
const PROFILE_CONFLICT_PATHS = new Set([
  'selectionMode', 'order', 'hidden', 'wallpaperId', 'motionEnabled', 'nickname', 'roomName',
]);

function safeConflictDetails(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const details = {};
  if (typeof raw.expectedEtag === 'string' && PROFILE_CONFLICT_ETAG.test(raw.expectedEtag)) {
    details.expectedEtag = raw.expectedEtag;
  }
  if (typeof raw.currentEtag === 'string' && PROFILE_CONFLICT_ETAG.test(raw.currentEtag)) {
    details.currentEtag = raw.currentEtag;
  }
  if (Number.isInteger(raw.currentRevision) && raw.currentRevision >= 0) {
    details.currentRevision = raw.currentRevision;
  }
  if (Array.isArray(raw.conflictPaths)) {
    details.conflictPaths = raw.conflictPaths.filter((field) => PROFILE_CONFLICT_PATHS.has(field));
  }
  if (raw.conflictSide === 'source' || raw.conflictSide === 'target') {
    details.conflictSide = raw.conflictSide;
  }
  return Object.keys(details).length ? details : null;
}

const TRANSFER_REASON = /^[a-z0-9_]{1,64}$/;
const TRANSFER_OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$/;

function safeTransferDetails(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const details = {};
  if (typeof raw.reason === 'string' && TRANSFER_REASON.test(raw.reason)) {
    details.reason = raw.reason;
  }
  if (typeof raw.approvalId === 'string' && TRANSFER_OPAQUE_ID.test(raw.approvalId)) {
    details.approvalId = raw.approvalId;
  }
  if (typeof raw.expiresAt === 'string' && raw.expiresAt.length <= 40
    && Number.isFinite(Date.parse(raw.expiresAt))) {
    details.expiresAt = raw.expiresAt;
  }
  if (Number.isInteger(raw.expectedNextOffset) && raw.expectedNextOffset >= 0
    && raw.expectedNextOffset <= 536870912) {
    details.expectedNextOffset = raw.expectedNextOffset;
  }
  return Object.keys(details).length ? details : null;
}

function safeErrorFromResponse(status, payload, headers) {
  const raw = payload && typeof payload === 'object' ? payload.error : null;
  const code = raw && typeof raw.code === 'string' && /^[a-z_]{3,48}$/.test(raw.code)
    ? raw.code
    : status === 429
      ? 'rate_limited'
      : status === 401
        ? 'unauthenticated'
        : status === 403
          ? 'forbidden'
          : status === 404
            ? 'not_found'
            : status === 503
              ? 'device_unavailable'
              : status === 500
                ? 'internal_error'
                : 'invalid_response';
  const supportCode = raw && typeof raw.supportCode === 'string' && /^SUP-[A-Z0-9]{6}$/.test(raw.supportCode)
    ? raw.supportCode
    : null;
  const retryable = Boolean(raw?.retryable);
  const details = code === 'profile_conflict'
    ? safeConflictDetails(raw?.details)
    : safeTransferDetails(raw?.details);
  let retryAfter = null;
  const headerValue = typeof headers?.get === 'function' ? headers.get('Retry-After') : null;
  if (headerValue != null) {
    const parsed = Number(headerValue);
    if (Number.isFinite(parsed) && parsed >= 1 && parsed <= 3600) retryAfter = parsed;
  }
  return new ApiError({ code, status, supportCode, retryable, retryAfter, details });
}

export function newRequestId(prefix = 'cmd') {
  const safePrefix = /^[a-z]{2,8}$/.test(prefix) ? prefix : 'req';
  let randomPart;
  if (globalThis.crypto && typeof globalThis.crypto.randomUUID === 'function') {
    randomPart = globalThis.crypto.randomUUID();
  } else {
    const bytes = new Uint8Array(16);
    globalThis.crypto.getRandomValues(bytes);
    randomPart = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  }
  const id = `${safePrefix}_${randomPart}`;
  return id.slice(0, 120);
}

export function createApi({
  fetchImpl = (...args) => globalThis.fetch(...args),
  baseUrl = '',
  onUnauthorized = null,
} = {}) {
  let csrfToken = null;
  let sessionGeneration = 0;
  const pendingControllers = new Set();

  function setSession(session) {
    if (session && typeof session.csrfToken === 'string' && session.csrfToken.length >= 16) {
      csrfToken = session.csrfToken;
    }
  }

  function clearSession() {
    csrfToken = null;
    sessionGeneration += 1;
    for (const controller of pendingControllers) {
      try { controller.abort(); } catch { /* ignore */ }
    }
    pendingControllers.clear();
  }

  function staleError() {
    return new ApiError({ code: 'stale_request', status: 0 });
  }

  function ensureFresh(generation, signal) {
    if (generation !== sessionGeneration || signal?.aborted) {
      throw staleError();
    }
  }

  async function request(path, {
    method = 'GET',
    body,
    rawBody,
    contentType,
    auth = true,
    csrf = false,
    headers = {},
    signal = null,
    timeoutMs = null,
  } = {}) {
    const upper = method.toUpperCase();
    const target = `${baseUrl}${path}`;
    if (globalThis.location && new URL(target, globalThis.location.href).origin !== globalThis.location.origin) {
      throw new ApiError({ code: 'origin_not_allowed', status: 0 });
    }
    const finalHeaders = {
      Accept: 'application/json',
      ...headers,
    };
    if (rawBody !== undefined) {
      if (typeof contentType === 'string' && contentType) {
        finalHeaders['Content-Type'] = contentType;
      }
    } else if (body !== undefined) {
      finalHeaders['Content-Type'] = 'application/json';
    }
    if (csrf) {
      if (!csrfToken) {
        throw new ApiError({ code: 'csrf_missing', status: 0 });
      }
      finalHeaders['X-Masach-CSRF'] = csrfToken;
    }

    const generation = sessionGeneration;
    const init = {
      method: upper,
      headers: finalHeaders,
      credentials: 'same-origin',
      cache: 'no-store',
      mode: upper === 'GET' ? 'same-origin' : 'cors',
      redirect: 'error',
      // WebKit needs an origin-bearing referrer on mutations. Never send the path.
      referrerPolicy: 'strict-origin',
    };
    if (rawBody !== undefined) init.body = rawBody;
    else if (body !== undefined) init.body = JSON.stringify(body);

    let controller = null;
    let abortListener = null;
    if (typeof AbortController === 'function') {
      controller = new AbortController();
      pendingControllers.add(controller);
      init.signal = controller.signal;
      if (signal) {
        if (signal.aborted) {
          controller.abort();
        } else if (typeof signal.addEventListener === 'function') {
          abortListener = () => controller.abort();
          signal.addEventListener('abort', abortListener, { once: true });
        }
      }
    }

    const effectiveTimeoutMs = Number.isFinite(timeoutMs) && timeoutMs > 0 ? timeoutMs : null;
    let timeoutId = null;
    let timedOut = false;
    let timeoutPromise = null;
    if (effectiveTimeoutMs !== null && typeof setTimeout === 'function') {
      timeoutPromise = new Promise((_, reject) => {
        timeoutId = setTimeout(() => {
          timedOut = true;
          try { controller?.abort(); } catch { /* ignore */ }
          reject(new ApiError({ code: 'network', status: 0, retryable: true }));
        }, effectiveTimeoutMs);
      });
      timeoutPromise.catch(() => {});
    }
    const bounded = (promise) => (
      timeoutPromise ? Promise.race([promise, timeoutPromise]) : promise
    );

    try {
      let response;
      try {
        response = await bounded(fetchImpl(target, init));
      } catch (err) {
        ensureFresh(generation, signal);
        if (timedOut) {
          throw new ApiError({ code: 'network', status: 0, retryable: true });
        }
        if (controller?.signal.aborted) {
          throw staleError();
        }
        throw new ApiError({ code: 'network', status: 0, retryable: true });
      }
      ensureFresh(generation, signal);

      let text = '';
      try {
        text = typeof response.text === 'function' ? await bounded(response.text()) : '';
      } catch (err) {
        ensureFresh(generation, signal);
        if (timedOut) {
          throw new ApiError({ code: 'network', status: 0, retryable: true });
        }
        if (controller?.signal.aborted) {
          throw staleError();
        }
        throw new ApiError({ code: 'network', status: 0, retryable: true });
      }
      ensureFresh(generation, signal);

      let payload = null;
      if (text) {
        try {
          payload = JSON.parse(text);
        } catch {
          if (response.ok) {
            throw new ApiError({ code: 'invalid_response', status: response.status || 0 });
          }
          payload = null;
        }
      }

      if (!response.ok) {
        if (response.status === 401 && auth) {
          csrfToken = null;
          if (typeof onUnauthorized === 'function') onUnauthorized();
        }
        throw safeErrorFromResponse(response.status || 0, payload, response.headers);
      }
      if (payload === null) {
        if (response.status === 204) payload = {};
        else throw new ApiError({ code: 'invalid_response', status: response.status || 0 });
      }
      if (typeof payload !== 'object' || Array.isArray(payload)) {
        throw new ApiError({ code: 'invalid_response', status: response.status || 0 });
      }
      return payload;
    } finally {
      if (timeoutId !== null) {
        try { clearTimeout(timeoutId); } catch { /* ignore */ }
      }
      if (controller) pendingControllers.delete(controller);
      if (signal && abortListener) {
        try { signal.removeEventListener('abort', abortListener); } catch { /* ignore */ }
      }
    }
  }

  return {
    setSession,
    clearSession,
    get hasCsrfToken() {
      return typeof csrfToken === 'string' && csrfToken.length > 0;
    },

    async getSession() {
      const data = await request('/v1/session', { auth: false });
      if (typeof data.csrfToken !== 'string' || data.csrfToken.length < 16 || !Array.isArray(data.grants)) {
        throw new ApiError({ code: 'invalid_response', status: 200 });
      }
      setSession(data);
      return data;
    },

    async logout() {
      const data = await request('/v1/session', { method: 'DELETE', csrf: true });
      if (!data || (data.status !== 'logged_out' && Object.keys(data).length !== 0)) {
        throw new ApiError({ code: 'invalid_response', status: 200 });
      }
      // Drop in-memory CSRF and abort any other pending browser requests.
      clearSession();
      return data;
    },

    createChallenge(purpose = 'browser_claim') {
      return request('/v1/pairings/challenges', {
        method: 'POST',
        auth: false,
        body: { protocolVersion: PROTOCOL_VERSION, purpose },
      });
    },

    claimPairing(claimBody) {
      return request('/v1/pairings/claim', {
        method: 'POST',
        auth: false,
        body: { protocolVersion: PROTOCOL_VERSION, ...claimBody },
      });
    },

    pollPairingClaim(claimId, pollSecret) {
      return request(`/v1/pairings/claims/${encodeURIComponent(claimId)}/status`, {
        method: 'POST',
        auth: false,
        body: { protocolVersion: PROTOCOL_VERSION, pollSecret },
      });
    },

    listDevices() {
      return request('/v1/devices');
    },

    getDevice(deviceId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}`);
    },

    getProfile(deviceId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/profile`);
    },

    putProfile(deviceId, ifMatch, body) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/profile`, {
        method: 'PUT',
        csrf: true,
        headers: { 'If-Match': String(ifMatch ?? '') },
        body,
      });
    },

    previewProfileCopy(targetDeviceId, { sourceDeviceId, fields }) {
      return request(`/v1/devices/${encodeURIComponent(targetDeviceId)}/profile/copy-preview`, {
        method: 'POST',
        csrf: true,
        body: {
          protocolVersion: PROTOCOL_VERSION,
          sourceDeviceId,
          fields,
        },
      });
    },

    copyProfile(targetDeviceId, {
      sourceDeviceId, sourceEtag, fields, acknowledgedMissingPackageIds, ifMatch,
    }) {
      return request(`/v1/devices/${encodeURIComponent(targetDeviceId)}/profile/copy`, {
        method: 'POST',
        csrf: true,
        headers: { 'If-Match': String(ifMatch ?? '') },
        body: {
          protocolVersion: PROTOCOL_VERSION,
          sourceDeviceId,
          sourceEtag,
          fields,
          confirmed: true,
          acknowledgedMissingPackageIds,
        },
      });
    },

    requestHome(deviceId, mode) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/home`, {
        method: 'POST', csrf: true, body: { mode },
      });
    },

    requestVolume(deviceId, key) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/volume`, {
        method: 'POST', csrf: true, body: { key },
      });
    },

    getAppCatalog(deviceId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/apps`);
    },

    submitCommand(deviceId, { requestId, action, params = {} }) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/commands`, {
        method: 'POST',
        csrf: true,
        body: {
          protocolVersion: PROTOCOL_VERSION,
          requestId,
          action,
          params,
        },
      });
    },

    getCommandStatus(deviceId, requestId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/commands/${encodeURIComponent(requestId)}`);
    },

    typeLocalField(deviceId, { requestId, fieldToken, focusId, text }) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/commands`, {
        method: 'POST',
        csrf: true,
        body: {
          protocolVersion: PROTOCOL_VERSION,
          requestId,
          action: 'field.type',
          params: { fieldToken, focusId, text },
        },
      });
    },

    requestScreenshot(deviceId, { requestId }) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/screenshots`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION, requestId },
      });
    },

    getScreenshotStatus(deviceId, requestId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/screenshots/${encodeURIComponent(requestId)}`);
    },

    getScreenshotContent(deviceId, requestId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/screenshots/${encodeURIComponent(requestId)}/content`);
    },

    createTransfer(deviceId, { kind = 'image', mediaType, sizeBytes, sha256, signal = null }) {
      const body = {
        protocolVersion: PROTOCOL_VERSION,
        kind,
        mediaType,
        sizeBytes,
        sha256,
      };
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/transfers`, {
        method: 'POST',
        csrf: true,
        body,
        signal,
        timeoutMs: TRANSFER_MUTATION_REQUEST_TIMEOUT_MS,
      });
    },

    putTransferChunk(transferId, {
      start, end, total, bytes, sha256, signal = null,
    }) {
      return request(`/v1/transfers/${encodeURIComponent(transferId)}`, {
        method: 'PUT',
        csrf: true,
        headers: {
          'Content-Range': `bytes ${start}-${end}/${total}`,
          'X-Masach-Chunk-SHA256': sha256,
        },
        rawBody: bytes,
        contentType: 'application/octet-stream',
        signal,
        timeoutMs: TRANSFER_MUTATION_REQUEST_TIMEOUT_MS,
      });
    },

    getTransferStatus(transferId, { signal = null } = {}) {
      return request(`/v1/transfers/${encodeURIComponent(transferId)}`, {
        signal,
        timeoutMs: TRANSFER_STATUS_REQUEST_TIMEOUT_MS,
      });
    },

    completeTransfer(transferId, { sha256, sizeBytes, signal = null }) {
      return request(`/v1/transfers/${encodeURIComponent(transferId)}/complete`, {
        method: 'POST',
        csrf: true,
        body: {
          protocolVersion: PROTOCOL_VERSION,
          sha256,
          sizeBytes,
        },
        signal,
        timeoutMs: TRANSFER_COMPLETE_REQUEST_TIMEOUT_MS,
      });
    },

    cancelTransfer(transferId, { signal = null } = {}) {
      return request(`/v1/transfers/${encodeURIComponent(transferId)}`, {
        method: 'DELETE',
        csrf: true,
        signal,
        timeoutMs: TRANSFER_MUTATION_REQUEST_TIMEOUT_MS,
      });
    },

    getGrants(deviceId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/grants`);
    },

    revokeGrant(deviceId, grantId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/grants/${encodeURIComponent(grantId)}`, {
        method: 'DELETE',
        csrf: true,
      });
    },

    getUpdateState(deviceId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/updates`);
    },

    submitUpdateCommand(deviceId, { requestId, action, mode }) {
      const body = {
        protocolVersion: PROTOCOL_VERSION,
        requestId,
        action,
      };
      if (action === 'setMode') body.mode = mode;
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/updates/commands`, {
        method: 'POST',
        csrf: true,
        body,
      });
    },

    getUpdateCommandStatus(deviceId, requestId) {
      return request(`/v1/devices/${encodeURIComponent(deviceId)}/updates/commands/${encodeURIComponent(requestId)}`);
    },
  };
}
