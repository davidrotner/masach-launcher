const PROTOCOL_VERSION = '3.0';
const OPAQUE_ID_RE = /^[A-Za-z0-9._:-]{1,64}$/;

export class SenderApiError extends Error {
  constructor(status, code) {
    super('sender_api_error');
    this.name = 'SenderApiError';
    this.status = status;
    this.code = code;
  }
}

function opaqueId(value) {
  if (typeof value !== 'string' || !OPAQUE_ID_RE.test(value)) {
    throw new SenderApiError(0, 'invalid_id');
  }
  return encodeURIComponent(value);
}

function validateRelativePath(path) {
  if (typeof path !== 'string' || !path.startsWith('/v1/')
    || path.includes('://') || path.includes('//') || path.includes('\\')
    || /[\r\n\s]/.test(path)) {
    throw new SenderApiError(0, 'invalid_path');
  }
}

export function createSenderApi({ fetchImpl = globalThis.fetch?.bind(globalThis) } = {}) {
  let csrfToken = null;

  async function request(path, { method = 'GET', body = null, csrf = false } = {}) {
    validateRelativePath(path);
    if (typeof fetchImpl !== 'function') {
      throw new SenderApiError(0, 'fetch_unavailable');
    }
    const headers = {};
    if (body !== null) {
      headers['Content-Type'] = 'application/json';
    }
    if (csrf) {
      if (typeof csrfToken !== 'string' || csrfToken.length < 16) {
        throw new SenderApiError(0, 'csrf_missing');
      }
      headers['X-Masach-CSRF'] = csrfToken;
    }
    const init = {
      method,
      credentials: 'same-origin',
      cache: 'no-store',
      redirect: 'error',
      referrerPolicy: 'strict-origin',
      headers,
    };
    if (body !== null) {
      init.body = JSON.stringify(body);
    }
    let response;
    try {
      response = await fetchImpl(path, init);
    } catch {
      throw new SenderApiError(0, 'network_error');
    }
    let data = null;
    try {
      const text = await response.text();
      data = text ? JSON.parse(text) : null;
    } catch {
      data = null;
    }
    if (!response.ok) {
      const code = data && data.error && typeof data.error.code === 'string'
        ? data.error.code.slice(0, 64)
        : 'request_failed';
      throw new SenderApiError(response.status, code);
    }
    if (!data || typeof data !== 'object' || Array.isArray(data)) {
      throw new SenderApiError(response.status, 'invalid_response');
    }
    return data;
  }

  function sessionPath(deviceId, sessionId) {
    return `/v1/devices/${opaqueId(deviceId)}/mirroring/sessions/${opaqueId(sessionId)}`;
  }

  return {
    async getSession() {
      const data = await request('/v1/session');
      if (typeof data.csrfToken !== 'string' || data.csrfToken.length < 16
        || !Array.isArray(data.grants)) {
        throw new SenderApiError(200, 'invalid_response');
      }
      csrfToken = data.csrfToken;
      return data;
    },

    clearSession() {
      csrfToken = null;
    },

    createSession(deviceId) {
      const id = opaqueId(deviceId);
      return request(`/v1/devices/${id}/mirroring/sessions`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION },
      });
    },

    getStatus(deviceId, sessionId) {
      return request(sessionPath(deviceId, sessionId));
    },

    consent(deviceId, sessionId) {
      return request(`${sessionPath(deviceId, sessionId)}/consent`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION, consent: true },
      });
    },

    start(deviceId, sessionId) {
      return request(`${sessionPath(deviceId, sessionId)}/start`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION },
      });
    },

    stop(deviceId, sessionId) {
      return request(`${sessionPath(deviceId, sessionId)}/stop`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION },
      });
    },

    disconnect(deviceId, sessionId) {
      return request(`${sessionPath(deviceId, sessionId)}/disconnect`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION },
      });
    },

    mediaDisconnect(deviceId, sessionId) {
      return request(`${sessionPath(deviceId, sessionId)}/media-disconnect`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION },
      });
    },

    permissionRevoked(deviceId, sessionId) {
      return request(`${sessionPath(deviceId, sessionId)}/permission-revoked`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION },
      });
    },

    probe(deviceId, sessionId, frame) {
      return request(`${sessionPath(deviceId, sessionId)}/probe`, {
        method: 'POST',
        csrf: true,
        body: frame,
      });
    },

    getSignaling(deviceId, sessionId) {
      return request(`${sessionPath(deviceId, sessionId)}/signaling`);
    },

    postOffer(deviceId, sessionId, sdp) {
      return request(`${sessionPath(deviceId, sessionId)}/signaling/offer`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION, type: 'offer', sdp },
      });
    },

    postCandidate(deviceId, sessionId, candidate) {
      return request(`${sessionPath(deviceId, sessionId)}/signaling/candidates`, {
        method: 'POST',
        csrf: true,
        body: { protocolVersion: PROTOCOL_VERSION, candidate },
      });
    },
  };
}
