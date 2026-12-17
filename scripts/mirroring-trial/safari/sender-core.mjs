import { stopStreamTracks } from './core.mjs';

export const SIGNALING_PROTOCOL_VERSION = '3.0';
export const AUTHORIZATION_TIMEOUT_MS = 5000;
export const FRESHNESS_INTERVAL_MS = 1000;
export const CUTOFF_TICK_MS = 250;
export const MAX_SDP_BYTES = 32768;
export const MAX_CANDIDATE_BYTES = 1024;
export const MAX_CANDIDATES_PER_PARTY = 32;
const MAX_SDP_LINE_BYTES = 2048;

export const SENDER_LIMITATIONS = Object.freeze([
  'זהו ניסוי שליחה אופציונלי בדף סטטי. ברירת המחדל של דף הניסוי הרגיל נשארת תצוגה מקדימה מקומית בלבד; אין שידור אוטומטי.',
  'נדרשים הקשר מאובטח, getDisplayMedia ו־RTCPeerConnection. אם אחד מהם חסר או שהדף אינו נטען מאותו מקור מאומת של השרת, הניסוי נכשל סגור ואינו מנסה לעקוף.',
  'המדיה אמורה לעבור ישירות ב־WebRTC מוצפן ברשת הביתית. השרת מעביר רק signaling מוגבל (offer/answer/ICE מקומי) ואינו מעביר וידאו או שמע. אין STUN או TURN חיצוניים.',
  'אין מיקרופון, מצלמה, שמע, הקלטה או שמירה. שמע לא יתבקש; רצועת שמע חריגה תגרום לעצירה מיידית. אין אחסון דפדפן, cookies או יומן.',
  'השידור דורש סשן 3.0 פעיל של בעל החדר ואישור פיזי בטלוויזיה. אישור הטלוויזיה אינו ניתן מהדף; מקלט הטלוויזיה חייב לאשר פיזית ולמשוך/לפרסם signaling דרך ה־API המאומת שלו.',
  'השידור נתמך רק כשהדף גלוי בחזית. מעבר לאפליקציה אחרת או הסתרת הדף עוצרים את השידור מיד ומנקים את הלכידה; אין ניסיון להמשיך ברקע, אין עקיפות רקע ואין חידוש אוטומטי. אחרי החזרה צריך לחזור לדף ולהתחיל שוב במפורש. אין opt-in לשידור חי במעבר אפליקציה: Safari אינו מספק הבחנה אמינה בין נעילה לבין מעבר אפליקציה, וטיימרים בדף עלולים להיות מושהים ברקע, ולכן אי אפשר לאכוף cutoff עצמאי של חמש שניות בזמן שהדף מוסתר.',
  'שני הקצוות עוצרים עצמאית אחרי חמש שניות ללא אישור מהשרת, גם אם המדיה הישירה ממשיכה. עצירה, נעילה, ביטול הרשאה, ניתוק או סיום הרצועה מנקים את הפריים ואין חידוש אוטומטי.',
  'אין כאן בדיקת דפדפן, מכשיר אמיתי או פריסה. תמיכת Safari ב־getDisplayMedia, ב־WebRTC ובהמשך ריצה ברקע אינה מובטחת ואינה מוכחת בדף; תוכן מוגן עשוי להישאר שחור.',
  'הדף אינו מחליף S1/S2/QA10 ואינו קובע שיהוי, קצב פריימים, שמע יישום או שיקוף מערכתי. כל תוצאה חייבת אימות במכשיר אמיתי ללא תוכן אישי.',
]);

const ID_RE = /^[A-Za-z0-9._:-]{1,64}$/;
const MID_RE = /^[A-Za-z0-9._:-]{1,32}$/;
const FOUNDATION_RE = /^[A-Za-z0-9+/_.-]{1,32}$/;
const UINT_RE = /^[0-9]{1,10}$/;
const TOKEN_RE = /^[A-Za-z0-9._-]{1,64}$/;
const LABEL_RE = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;
const UNSUPPORTED_CANDIDATE_EXTENSIONS = new Set([
  'raddr',
  'rport',
  'tcptype',
  'priority',
]);
const ALLOWED_CANDIDATE_EXTENSIONS = new Set([
  'generation',
  'ufrag',
  'network-cost',
  'network-id',
]);
const STOP_REASONS = new Set([
  'active',
  'not_started',
  'stopped_by_tv',
  'stopped_by_ios',
  'device_locked',
  'permission_revoked',
  'authorization_revoked',
  'tv_disconnected',
  'ios_disconnected',
  'media_disconnected',
  'authorization_timeout',
]);
const SAFE_REASONS = new Set([
  'user',
  'consent_withdrawn',
  'permission_revoked',
  'authorization_revoked',
  'authorization_timeout',
  'media_disconnected',
  'ios_disconnected',
  'unsupported_candidate',
  'unsupported_stream',
  'candidate_limit',
  'invalid_signaling',
  'signaling_failed',
  'policy_violation',
  'invalid_decision',
  'stopped_by_tv',
  'device_locked',
  'tv_disconnected',
  'stopped_by_ios',
  'send_consent_required',
  'unsupported',
  'not_authenticated',
  'authentication_failed',
  'no_owner_room',
  'room_not_approved',
  'session_busy',
  'invalid_session',
  'request_failed',
  'start_denied',
  'approval_required',
  'session_not_ready',
  'authorization_failed',
  'invalid_sequence',
  'invalid_candidate',
  'invalid_sdp',
  'sdp_too_large',
  'forbidden_media',
  'session_not_active',
  'invalid_identity',
  'invalid_probe',
  'guard_already_started',
  'invalid_timing',
  'capture_muted',
  'foreground_only',
  'failed',
]);
const DECISION_KEYS = Object.freeze([
  'protocolVersion',
  'type',
  'probeId',
  'sessionId',
  'ownerId',
  'roomId',
  'party',
  'deviceId',
  'state',
  'allowed',
  'reason',
  'sequence',
  'validForMillis',
  'checkIntervalMillis',
  'freshnessWasOverdue',
  'stopLocal',
  'clearFrame',
  'stopCapture',
  'autoRestart',
]);
const SESSION_STATES = new Set(['pending_approval', 'ready', 'active', 'stopped']);

function defaultNow() {
  if (typeof globalThis !== 'undefined' && globalThis.performance
    && typeof globalThis.performance.now === 'function') {
    return globalThis.performance.now();
  }
  return Date.now();
}

function utf8Length(value) {
  if (typeof TextEncoder === 'function') {
    return new TextEncoder().encode(value).length;
  }
  return value.length;
}

function isPlainObject(value) {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value);
}

function hasExactKeys(value, keys) {
  if (!isPlainObject(value)) {
    return false;
  }
  const actual = Object.keys(value);
  if (actual.length !== keys.length) {
    return false;
  }
  return keys.every((key) => Object.prototype.hasOwnProperty.call(value, key));
}

function safeErrorReason(reason) {
  return typeof reason === 'string' && SAFE_REASONS.has(reason) ? reason : 'failed';
}

export function classifyCaptureTrack(track) {
  if (!track) {
    return 'missing';
  }
  if (track.readyState === 'ended' || track.readyState === 'closed') {
    return 'ended';
  }
  if (track.muted === true || track.enabled === false) {
    return 'muted';
  }
  return 'live';
}

export function detectSenderCapabilities(win = globalThis) {
  const secureContext = win?.isSecureContext === true;
  const mediaDevices = win?.navigator?.mediaDevices;
  const hasGetDisplayMedia = Boolean(
    mediaDevices && typeof mediaDevices.getDisplayMedia === 'function',
  );
  const hasRTCPeerConnection = typeof win?.RTCPeerConnection === 'function';
  return {
    secureContext,
    hasGetDisplayMedia,
    hasRTCPeerConnection,
    supported: secureContext && hasGetDisplayMedia && hasRTCPeerConnection,
  };
}

export function buildRtcConfiguration() {
  const iceServers = Object.freeze([]);
  return Object.freeze({ iceServers });
}

export function extractOwnerRooms(session) {
  if (!isPlainObject(session) || !Array.isArray(session.grants)) {
    return [];
  }
  const seen = new Set();
  const rooms = [];
  for (const grant of session.grants) {
    if (!isPlainObject(grant)) {
      continue;
    }
    if (grant.role !== 'room_owner' || grant.status !== 'active' || grant.revokedAt) {
      continue;
    }
    if (!Array.isArray(grant.permissions) || !grant.permissions.includes('device.read')) {
      continue;
    }
    const deviceId = grant.deviceId;
    const room = grant.room;
    if (typeof deviceId !== 'string' || !ID_RE.test(deviceId)) {
      continue;
    }
    if (!isPlainObject(room) || typeof room.id !== 'string' || !ID_RE.test(room.id)) {
      continue;
    }
    const roomName = typeof room.name === 'string' && room.name.trim()
      ? room.name.trim().slice(0, 120)
      : room.id;
    if (seen.has(deviceId)) {
      continue;
    }
    seen.add(deviceId);
    rooms.push(Object.freeze({
      deviceId,
      roomId: room.id,
      roomName,
    }));
  }
  return rooms;
}

function isValidIpv4(address) {
  const parts = address.split('.');
  if (parts.length !== 4) {
    return null;
  }
  const octets = [];
  for (const part of parts) {
    if (!/^[0-9]{1,3}$/.test(part) || (part.length > 1 && part.startsWith('0'))) {
      return null;
    }
    const value = Number(part);
    if (!Number.isInteger(value) || value < 0 || value > 255) {
      return null;
    }
    octets.push(value);
  }
  return octets;
}

function isValidUlaIpv6(address) {
  if (!address.includes(':') || !/^[0-9a-fA-F:]+$/.test(address)) {
    return false;
  }
  const halves = address.split('::');
  if (halves.length > 2) {
    return false;
  }
  const groups = address.split(':');
  if (groups.some((group) => group.length > 4)) {
    return false;
  }
  const nonEmpty = groups.filter((group) => group.length > 0);
  if (nonEmpty.some((group) => !/^[0-9a-fA-F]{1,4}$/.test(group))) {
    return false;
  }
  if (halves.length === 1 && groups.length !== 8) {
    return false;
  }
  if (halves.length === 2 && nonEmpty.length > 7) {
    return false;
  }
  const firstColon = address.indexOf(':');
  const firstGroup = firstColon <= 0 ? '' : address.slice(0, firstColon);
  if (!/^[0-9a-fA-F]{1,4}$/.test(firstGroup)) {
    return false;
  }
  const firstValue = Number.parseInt(firstGroup, 16);
  return (firstValue & 0xfe00) === 0xfc00;
}

export function isAllowedLocalAddress(address) {
  if (typeof address !== 'string' || !address || address.length > 255) {
    return false;
  }
  const lower = address.toLowerCase();
  if (lower.endsWith('.local')) {
    const host = lower.slice(0, -6);
    if (!host) {
      return false;
    }
    const labels = host.split('.');
    if (labels.length > 8) {
      return false;
    }
    return labels.every((label) => LABEL_RE.test(label));
  }
  const ipv4 = isValidIpv4(address);
  if (ipv4) {
    const [a, b] = ipv4;
    return a === 10
      || (a === 172 && b >= 16 && b <= 31)
      || (a === 192 && b === 168);
  }
  if (address.includes(':')) {
    return isValidUlaIpv6(address);
  }
  return false;
}

export function validateLocalCandidate(candidate) {
  try {
    if (!hasExactKeys(candidate, ['candidate', 'sdpMid', 'sdpMLineIndex'])) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    if (typeof candidate.candidate !== 'string') {
      return { ok: false, reason: 'invalid_candidate' };
    }
    const raw = candidate.candidate;
    if (!raw || raw !== raw.trim() || utf8Length(raw) > MAX_CANDIDATE_BYTES) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    if ([...raw].some((ch) => ch.charCodeAt(0) < 0x20 || ch.charCodeAt(0) === 0x7f)) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    const line = raw.startsWith('a=') ? raw.slice(2) : raw;
    if (!line.startsWith('candidate:')) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    const tokens = line.split(' ');
    if (tokens.length < 8) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    if (!tokens[0].startsWith('candidate:')) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    const foundation = tokens[0].slice('candidate:'.length);
    if (!FOUNDATION_RE.test(foundation)) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    if (tokens[1] !== '1') {
      return { ok: false, reason: 'unsupported_candidate' };
    }
    if (tokens[2] !== 'udp' && tokens[2] !== 'UDP') {
      return { ok: false, reason: 'unsupported_candidate' };
    }
    if (!UINT_RE.test(tokens[3])) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    const priority = Number(tokens[3]);
    if (!Number.isInteger(priority) || priority <= 0 || priority > 2147483647) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    if (!isAllowedLocalAddress(tokens[4])) {
      return { ok: false, reason: 'unsupported_candidate' };
    }
    if (!UINT_RE.test(tokens[5])) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    const port = Number(tokens[5]);
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    if (tokens[6] !== 'typ' || tokens[7] !== 'host') {
      return { ok: false, reason: 'unsupported_candidate' };
    }
    const rest = tokens.slice(8);
    if (rest.length % 2 !== 0) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    for (let index = 0; index < rest.length; index += 2) {
      const key = rest[index];
      const value = rest[index + 1];
      if (UNSUPPORTED_CANDIDATE_EXTENSIONS.has(key) || !ALLOWED_CANDIDATE_EXTENSIONS.has(key)) {
        return { ok: false, reason: 'unsupported_candidate' };
      }
      if (key === 'ufrag') {
        if (!TOKEN_RE.test(value)) {
          return { ok: false, reason: 'invalid_candidate' };
        }
      } else if (!UINT_RE.test(value)) {
        return { ok: false, reason: 'invalid_candidate' };
      }
    }
    if (candidate.sdpMid !== null && candidate.sdpMid !== undefined) {
      if (typeof candidate.sdpMid !== 'string' || !MID_RE.test(candidate.sdpMid)) {
        return { ok: false, reason: 'invalid_candidate' };
      }
    }
    if (candidate.sdpMLineIndex !== null && candidate.sdpMLineIndex !== undefined) {
      if (!Number.isInteger(candidate.sdpMLineIndex) || candidate.sdpMLineIndex !== 0) {
        return { ok: false, reason: 'unsupported_candidate' };
      }
    }
    if (candidate.sdpMid == null && candidate.sdpMLineIndex == null) {
      return { ok: false, reason: 'invalid_candidate' };
    }
    return {
      ok: true,
      value: {
        candidate: line,
        sdpMid: candidate.sdpMid ?? null,
        sdpMLineIndex: candidate.sdpMLineIndex ?? null,
      },
    };
  } catch {
    return { ok: false, reason: 'invalid_candidate' };
  }
}

export function validateLocalSdp(sdp, kind) {
  try {
    if (kind !== 'offer' && kind !== 'answer') {
      return { ok: false, reason: 'invalid_sdp' };
    }
    if (typeof sdp !== 'string' || !sdp) {
      return { ok: false, reason: 'invalid_sdp' };
    }
    if (utf8Length(sdp) > MAX_SDP_BYTES) {
      return { ok: false, reason: 'sdp_too_large' };
    }
    for (const ch of sdp) {
      const code = ch.charCodeAt(0);
      if ((code < 0x20 && ch !== '\r' && ch !== '\n' && ch !== '\t') || code === 0x7f) {
        return { ok: false, reason: 'invalid_sdp' };
      }
    }
    const normalized = sdp.replace(/\r\n/g, '\n');
    if (normalized.includes('\r')) {
      return { ok: false, reason: 'invalid_sdp' };
    }
    const lines = normalized.split('\n');
    if (lines.length === 0 || lines[0] !== 'v=0') {
      return { ok: false, reason: 'invalid_sdp' };
    }
    if (lines.some((line) => utf8Length(line) > MAX_SDP_LINE_BYTES)) {
      return { ok: false, reason: 'invalid_sdp' };
    }
    for (const prefix of ['o=', 's=', 't=']) {
      if (!lines.some((line) => line.startsWith(prefix))) {
        return { ok: false, reason: 'invalid_sdp' };
      }
    }
    const mediaLines = lines.filter((line) => line.startsWith('m='));
    if (mediaLines.length !== 1 || !mediaLines[0].startsWith('m=video ')) {
      return { ok: false, reason: 'forbidden_media' };
    }
    let candidateCount = 0;
    for (const line of lines) {
      if (line.startsWith('m=') && line !== mediaLines[0]) {
        return { ok: false, reason: 'forbidden_media' };
      }
      if (line.startsWith('a=candidate')) {
        if (!line.startsWith('a=candidate:')) {
          return { ok: false, reason: 'invalid_candidate' };
        }
        candidateCount += 1;
        if (candidateCount > MAX_CANDIDATES_PER_PARTY) {
          return { ok: false, reason: 'candidate_limit' };
        }
        const checked = validateLocalCandidate({
          candidate: line.slice(2),
          sdpMid: '0',
          sdpMLineIndex: 0,
        });
        if (!checked.ok) {
          return { ok: false, reason: checked.reason };
        }
      }
    }
    if (!lines.some((line) => line.startsWith('a=ice-ufrag:'))
      || !lines.some((line) => line.startsWith('a=ice-pwd:'))) {
      return { ok: false, reason: 'invalid_sdp' };
    }
    if (!lines.some((line) => line.toLowerCase().startsWith('a=fingerprint:sha-256 '))) {
      return { ok: false, reason: 'invalid_sdp' };
    }
    if (lines.some((line) => line.startsWith('a=crypto:'))) {
      return { ok: false, reason: 'unsupported_candidate' };
    }
    return { ok: true, value: sdp };
  } catch {
    return { ok: false, reason: 'invalid_sdp' };
  }
}

export function validateSignalingSnapshot(snapshot) {
  if (!hasExactKeys(snapshot, [
    'protocolVersion',
    'offer',
    'answer',
    'revision',
    'iceCandidates',
  ])) {
    return { ok: false, reason: 'invalid_signaling' };
  }
  if (snapshot.protocolVersion !== SIGNALING_PROTOCOL_VERSION) {
    return { ok: false, reason: 'invalid_signaling' };
  }
  if (!Number.isInteger(snapshot.revision) || snapshot.revision < 0 || snapshot.revision > 1000000) {
    return { ok: false, reason: 'invalid_signaling' };
  }
  if (snapshot.offer !== null) {
    if (typeof snapshot.offer !== 'string' || !validateLocalSdp(snapshot.offer, 'offer').ok) {
      return { ok: false, reason: 'invalid_signaling' };
    }
  }
  if (snapshot.answer !== null) {
    if (typeof snapshot.answer !== 'string' || !validateLocalSdp(snapshot.answer, 'answer').ok) {
      return { ok: false, reason: 'invalid_signaling' };
    }
  }
  if (!hasExactKeys(snapshot.iceCandidates, ['ios', 'tv'])) {
    return { ok: false, reason: 'invalid_signaling' };
  }
  const candidates = { ios: [], tv: [] };
  for (const party of ['ios', 'tv']) {
    const list = snapshot.iceCandidates[party];
    if (!Array.isArray(list) || list.length > MAX_CANDIDATES_PER_PARTY) {
      return { ok: false, reason: 'invalid_signaling' };
    }
    for (const item of list) {
      const checked = validateLocalCandidate(item);
      if (!checked.ok) {
        return { ok: false, reason: 'invalid_signaling' };
      }
      candidates[party].push(checked.value);
    }
  }
  return {
    ok: true,
    value: {
      protocolVersion: snapshot.protocolVersion,
      offer: snapshot.offer,
      answer: snapshot.answer,
      revision: snapshot.revision,
      iceCandidates: candidates,
    },
  };
}

export function buildProbeFrame(identity, sequence, probeId) {
  if (!validateIdentity(identity)) {
    throw new Error('invalid_identity');
  }
  if (!Number.isInteger(sequence) || sequence < 1 || sequence > 2147483647) {
    throw new Error('invalid_sequence');
  }
  if (typeof probeId !== 'string' || !ID_RE.test(probeId)) {
    throw new Error('invalid_probe');
  }
  return {
    protocolVersion: SIGNALING_PROTOCOL_VERSION,
    type: 'mirroring.probe',
    probeId,
    sessionId: identity.sessionId,
    ownerId: identity.ownerId,
    roomId: identity.roomId,
    party: identity.party,
    deviceId: identity.deviceId,
    sequence,
  };
}

function validateIdentity(identity) {
  if (!isPlainObject(identity)) {
    return false;
  }
  return ['sessionId', 'ownerId', 'roomId', 'deviceId'].every(
    (key) => typeof identity[key] === 'string' && ID_RE.test(identity[key]),
  ) && identity.party === 'ios';
}

function validateConstraints(constraints) {
  return isPlainObject(constraints)
    && constraints.directEncryptedHomeLan === true
    && constraints.recording === false
    && constraints.microphone === false
    && constraints.camera === false
    && constraints.hubTransportsMedia === false
    && constraints.autoRestart === false;
}

export function validateSessionPayload(payload, { expectActive = false } = {}) {
  if (!isPlainObject(payload)) {
    return { ok: false, reason: 'invalid_session' };
  }
  if (payload.protocolVersion !== SIGNALING_PROTOCOL_VERSION) {
    return { ok: false, reason: 'invalid_session' };
  }
  if (typeof payload.sessionId !== 'string' || !ID_RE.test(payload.sessionId)) {
    return { ok: false, reason: 'invalid_session' };
  }
  if (!SESSION_STATES.has(payload.state)) {
    return { ok: false, reason: 'invalid_session' };
  }
  if (payload.autoRestart !== false || !validateConstraints(payload.constraints)) {
    return { ok: false, reason: 'invalid_session' };
  }
  const identity = payload.identity;
  if (!validateIdentity(identity) || identity.sessionId !== payload.sessionId) {
    return { ok: false, reason: 'invalid_session' };
  }
  for (const key of [
    'tvPhysicalApproved',
    'iosConsentGranted',
    'canStart',
    'mediaAllowed',
    'stopRequired',
    'clearFrame',
    'stopCapture',
  ]) {
    if (typeof payload[key] !== 'boolean') {
      return { ok: false, reason: 'invalid_session' };
    }
  }
  if (payload.state === 'stopped') {
    if (payload.mediaAllowed || payload.canStart) {
      return { ok: false, reason: 'invalid_session' };
    }
  }
  if (expectActive) {
    if (
      payload.state !== 'active'
      || payload.mediaAllowed !== true
      || payload.stopRequired !== false
      || payload.clearFrame !== false
      || payload.stopCapture !== false
    ) {
      return { ok: false, reason: 'session_not_active' };
    }
  }
  return { ok: true, value: payload };
}

export class SenderAuthorizationGuard {
  constructor({ identity, timeoutMs = AUTHORIZATION_TIMEOUT_MS, intervalMs = FRESHNESS_INTERVAL_MS }) {
    if (!validateIdentity(identity)) {
      throw new Error('invalid_identity');
    }
    this.identity = Object.freeze({
      sessionId: identity.sessionId,
      ownerId: identity.ownerId,
      roomId: identity.roomId,
      party: identity.party,
      deviceId: identity.deviceId,
    });
    this.timeoutMs = timeoutMs;
    this.intervalMs = intervalMs;
    this.state = 'idle';
    this.stopReason = null;
    this._sequence = 0;
    this._lastAcceptedSequence = 0;
    this._allowedOnce = false;
    this._deadline = null;
    this._nextProbeAt = null;
    this._pending = null;
  }

  get active() {
    return this.state === 'active';
  }

  get stopped() {
    return this.state === 'stopped';
  }

  get allowedOnce() {
    return this._allowedOnce;
  }

  start(now) {
    if (this.state !== 'idle') {
      throw new Error('guard_already_started');
    }
    if (this.timeoutMs !== AUTHORIZATION_TIMEOUT_MS || this.intervalMs !== FRESHNESS_INTERVAL_MS) {
      throw new Error('invalid_timing');
    }
    this.state = 'active';
    this._deadline = now + this.timeoutMs;
    this._nextProbeAt = now;
    return this;
  }

  beginProbe(probeId, now) {
    if (this.state !== 'active') {
      return null;
    }
    if (typeof probeId !== 'string' || !ID_RE.test(probeId)) {
      throw new Error('invalid_probe');
    }
    this._sequence += 1;
    if (this._sequence > 2147483647) {
      this._stop('invalid_sequence');
      return null;
    }
    const pending = { probeId, sequence: this._sequence, sentAt: now };
    // Only one probe is outstanding; replies to older probes are ignored so a
    // delayed reply can never extend or corrupt the local deadline.
    this._pending = pending;
    this._nextProbeAt = now + this.intervalMs;
    return { probeId, sequence: this._sequence };
  }

  acceptDecision(decision, { probeId, now }) {
    if (this.state !== 'active') {
      return false;
    }
    const pending = this._pending;
    if (!pending || pending.probeId !== probeId) {
      return false;
    }
    if (!hasExactKeys(decision, DECISION_KEYS)) {
      this._stop('invalid_decision');
      return false;
    }
    if (
      decision.protocolVersion !== SIGNALING_PROTOCOL_VERSION
      || decision.type !== 'mirroring.decision'
      || decision.probeId !== probeId
      || decision.sessionId !== this.identity.sessionId
      || decision.ownerId !== this.identity.ownerId
      || decision.roomId !== this.identity.roomId
      || decision.party !== this.identity.party
      || decision.deviceId !== this.identity.deviceId
      || decision.sequence !== pending.sequence
      || !Number.isInteger(decision.sequence)
      || decision.sequence <= this._lastAcceptedSequence
      || typeof decision.freshnessWasOverdue !== 'boolean'
      || decision.autoRestart !== false
    ) {
      this._stop('invalid_decision');
      return false;
    }
    if (decision.allowed === true) {
      if (
        decision.state !== 'active'
        || decision.reason !== 'active'
        || decision.stopLocal !== false
        || decision.clearFrame !== false
        || decision.stopCapture !== false
        || !Number.isInteger(decision.validForMillis)
        || decision.validForMillis < 1
        || decision.validForMillis > AUTHORIZATION_TIMEOUT_MS
        || !Number.isInteger(decision.checkIntervalMillis)
        || decision.checkIntervalMillis < 1
        || decision.checkIntervalMillis > FRESHNESS_INTERVAL_MS
      ) {
        this._stop('invalid_decision');
        return false;
      }
      const deadline = Math.min(
        pending.sentAt + this.timeoutMs,
        pending.sentAt + decision.validForMillis,
      );
      this._pending = null;
      if (now >= deadline) {
        this._stop('authorization_timeout');
        return false;
      }
      this._deadline = deadline;
      this._lastAcceptedSequence = decision.sequence;
      this._allowedOnce = true;
      return true;
    }
    if (decision.allowed === false) {
      if (
        decision.state === 'active'
        || decision.reason === 'active'
        || !STOP_REASONS.has(decision.reason)
        || decision.stopLocal !== true
        || decision.clearFrame !== true
        || decision.stopCapture !== true
        || decision.validForMillis !== 0
        || !Number.isInteger(decision.checkIntervalMillis)
        || decision.checkIntervalMillis < 1
        || decision.checkIntervalMillis > FRESHNESS_INTERVAL_MS
      ) {
        this._stop('invalid_decision');
        return false;
      }
      this._pending = null;
      this._stop(decision.reason);
      return false;
    }
    this._stop('invalid_decision');
    return false;
  }

  abandonProbe(probeId) {
    if (this._pending && this._pending.probeId === probeId) {
      this._pending = null;
    }
  }

  probeDue(now) {
    return this.state === 'active'
      && this._deadline !== null
      && now < this._deadline
      && now >= this._nextProbeAt
      && !this._pending;
  }

  tick(now) {
    if (this.state !== 'active') {
      return false;
    }
    if (this._deadline === null || now >= this._deadline) {
      this._stop('authorization_timeout');
      return false;
    }
    return true;
  }

  mediaAllowedAt(now) {
    return this.state === 'active'
      && this._allowedOnce
      && this._deadline !== null
      && now < this._deadline;
  }

  mediaAllowed(now) {
    if (!this.tick(now)) {
      return false;
    }
    return this.mediaAllowedAt(now);
  }

  stop(reason) {
    this._stop(safeErrorReason(reason));
  }

  _stop(reason) {
    if (this.state === 'stopped') {
      return;
    }
    this.state = 'stopped';
    this.stopReason = reason;
    this._pending = null;
    this._deadline = null;
    this._allowedOnce = false;
  }
}

function validateStreamForSend(stream) {
  if (!stream || typeof stream.getVideoTracks !== 'function'
    || typeof stream.getAudioTracks !== 'function') {
    return false;
  }
  const videoTracks = stream.getVideoTracks();
  const audioTracks = stream.getAudioTracks();
  if (!Array.isArray(videoTracks) || videoTracks.length !== 1) {
    return false;
  }
  if (!Array.isArray(audioTracks) || audioTracks.length !== 0) {
    return false;
  }
  if (typeof stream.getTracks === 'function') {
    const allTracks = stream.getTracks();
    if (!Array.isArray(allTracks) || allTracks.length !== 1 || allTracks[0] !== videoTracks[0]) {
      return false;
    }
  }
  return true;
}

export class SenderTrialController {
  constructor({
    api,
    rtcFactory,
    capabilities,
    clock = defaultNow,
    setTimer = (fn, ms) => setTimeout(fn, ms),
    clearTimer = (id) => clearTimeout(id),
    onChange = () => {},
    cutoffTickMs = CUTOFF_TICK_MS,
    probeIntervalMs = FRESHNESS_INTERVAL_MS,
  }) {
    if (!api || typeof rtcFactory !== 'function') {
      throw new Error('invalid_dependencies');
    }
    if (!capabilities || typeof capabilities.supported !== 'boolean') {
      throw new Error('invalid_capabilities');
    }
    this.api = api;
    this.rtcFactory = rtcFactory;
    this.capabilities = capabilities;
    this.clock = clock;
    this.setTimer = setTimer;
    this.clearTimer = clearTimer;
    this.onChange = onChange;
    this.cutoffTickMs = cutoffTickMs;
    this.probeIntervalMs = probeIntervalMs;
    this.sendConsent = false;
    this.status = 'idle';
    this.stopReason = null;
    this.ownerRooms = [];
    this._selectedGrant = null;
    this._pending = null;
    this._pendingTimer = null;
    this._active = null;
    this._activeTimer = null;
  }

  get active() {
    return Boolean(this._active && !this._active.stopped);
  }

  get mediaAllowed() {
    return Boolean(
      this.active
      && this._active.guard.mediaAllowedAt(this.clock()),
    );
  }

  get pending() {
    return this._pending;
  }

  _isCurrentActive(active) {
    return Boolean(active && !active.stopped && this._active === active);
  }

  _captureProblem(active) {
    const state = classifyCaptureTrack(active.videoTrack);
    if (state === 'ended') {
      return 'permission_revoked';
    }
    if (state === 'muted') {
      return 'capture_muted';
    }
    return null;
  }

  async _enforceFresh(active) {
    if (!this._isCurrentActive(active)) {
      return false;
    }
    if (!active.guard.tick(this.clock())) {
      await this._finishActive(
        active,
        active.guard.stopReason || 'authorization_timeout',
        { notifyHub: false },
      );
      return false;
    }
    return true;
  }

  async _enforceCapture(active) {
    if (!this._isCurrentActive(active)) {
      return false;
    }
    const problem = this._captureProblem(active);
    if (problem) {
      await this._finishActive(active, problem, { notifyHub: true });
      return false;
    }
    return true;
  }

  _emit(type) {
    const pending = this._pending;
    const active = this._active;
    const now = this.clock();
    const activeNow = Boolean(active && !active.stopped);
    const snapshot = {
      type,
      status: this.status,
      stopReason: this.stopReason,
      sendConsent: this.sendConsent,
      autoRestart: false,
      pendingState: pending ? pending.payload.state : null,
      tvPhysicalApproved: pending ? Boolean(pending.payload.tvPhysicalApproved) : false,
      iosConsentGranted: pending ? Boolean(pending.payload.iosConsentGranted) : false,
      canStart: pending ? Boolean(pending.payload.canStart) : false,
      active: activeNow,
      mediaAllowed: activeNow ? active.guard.mediaAllowedAt(now) : false,
      connectionState: active && active.pc ? active.pc.connectionState ?? null : null,
      ownerRoomCount: this.ownerRooms.length,
    };
    try {
      this.onChange(snapshot);
    } catch {
      // UI errors must never prevent cleanup.
    }
  }

  _setStatus(status, reason = null) {
    this.status = status;
    this.stopReason = reason ? safeErrorReason(reason) : null;
  }

  async authenticate() {
    if (!this.capabilities.supported) {
      this._setStatus('error', 'unsupported');
      this._emit('error');
      return [];
    }
    try {
      const session = await this.api.getSession();
      const rooms = extractOwnerRooms(session);
      this.ownerRooms = rooms;
      if (rooms.length === 0) {
        this._setStatus('error', 'no_owner_room');
        this._emit('error');
        return [];
      }
      this._setStatus('authenticated');
      this._emit('authenticated');
      return rooms;
    } catch {
      this.ownerRooms = [];
      this._setStatus('error', 'authentication_failed');
      this._emit('error');
      return [];
    }
  }

  async setSendConsent(value) {
    if (value === true) {
      this.sendConsent = true;
      this._emit('consent');
      return true;
    }
    this.sendConsent = false;
    if (this.active || this._pending) {
      await this.stop('consent_withdrawn');
    } else {
      this._emit('consent');
    }
    return true;
  }

  selectRoom(deviceId) {
    const room = this.ownerRooms.find((item) => item.deviceId === deviceId) || null;
    this._selectedGrant = room;
    return room;
  }

  async requestSendSession(deviceId) {
    if (!this.sendConsent) {
      this._setStatus('error', 'send_consent_required');
      this._emit('error');
      return false;
    }
    if (!this.capabilities.supported) {
      this._setStatus('error', 'unsupported');
      this._emit('error');
      return false;
    }
    if (!this.ownerRooms.length) {
      this._setStatus('error', 'not_authenticated');
      this._emit('error');
      return false;
    }
    const room = this.ownerRooms.find((item) => item.deviceId === deviceId) || null;
    if (!room) {
      this._setStatus('error', 'room_not_approved');
      this._emit('error');
      return false;
    }
    if (this.active || this._pending) {
      this._setStatus('error', 'session_busy');
      this._emit('error');
      return false;
    }
    try {
      const payload = await this.api.createSession(room.deviceId);
      const checked = validateSessionPayload(payload);
      if (!checked.ok || payload.state !== 'pending_approval'
        || payload.tvPhysicalApproved !== false || payload.iosConsentGranted !== false) {
        this._setStatus('error', 'invalid_session');
        this._emit('error');
        return false;
      }
      this._selectedGrant = room;
      this._pending = {
        grant: room,
        sessionId: payload.sessionId,
        identity: Object.freeze({ ...payload.identity }),
        payload,
      };
      this._setStatus('pending_approval');
      this._emit('pending');
      this._schedulePendingPoll();
      return true;
    } catch (error) {
      if (error?.status === 401 || error?.status === 403 || error?.status === 404) {
        this._setStatus('error', 'authentication_failed');
      } else if (error?.status === 409) {
        this._setStatus('error', 'session_busy');
      } else {
        this._setStatus('error', 'request_failed');
      }
      this._emit('error');
      return false;
    }
  }

  _clearPendingTimer() {
    if (this._pendingTimer !== null) {
      this.clearTimer(this._pendingTimer);
      this._pendingTimer = null;
    }
  }

  _schedulePendingPoll() {
    this._clearPendingTimer();
    if (!this._pending || this._active) {
      return;
    }
    this._pendingTimer = this.setTimer(() => {
      this._pendingTimer = null;
      this.refreshPending();
    }, this.probeIntervalMs);
  }

  async refreshPending() {
    const pending = this._pending;
    if (!pending || this._active) {
      return false;
    }
    try {
      const payload = await this.api.getStatus(pending.grant.deviceId, pending.sessionId);
      if (this._pending !== pending || this._active) {
        return false;
      }
      const checked = validateSessionPayload(payload);
      if (!checked.ok || payload.sessionId !== pending.sessionId
        || payload.identity.ownerId !== pending.identity.ownerId
        || payload.identity.roomId !== pending.identity.roomId
        || payload.identity.deviceId !== pending.identity.deviceId) {
        this._clearPendingTimer();
        this._pending = null;
        this._setStatus('stopped', 'invalid_session');
        this._emit('stopped');
        return false;
      }
      if (payload.state === 'stopped') {
        this._clearPendingTimer();
        this._pending = null;
        this._setStatus('stopped', payload.stopReason ?? 'stopped_by_tv');
        this._emit('stopped');
        return false;
      }
      pending.payload = payload;
      this._selectedGrant = pending.grant;
      if (payload.tvPhysicalApproved && payload.canStart) {
        this._setStatus('ready');
      } else {
        this._setStatus('pending_approval');
      }
      this._emit('pending_update');
      this._schedulePendingPoll();
      return true;
    } catch (error) {
      if (this._pending !== pending || this._active) {
        return false;
      }
      if (error?.status === 401 || error?.status === 403 || error?.status === 404
        || error?.status === 409) {
        this._clearPendingTimer();
        this._pending = null;
        this._setStatus('stopped', 'authorization_revoked');
        this._emit('stopped');
        return false;
      }
      this._emit('pending_transient_error');
      this._schedulePendingPoll();
      return false;
    }
  }

  async startSending(stream, { stopCapture = () => {} } = {}) {
    const pending = this._pending;
    if (!this.sendConsent) {
      this._setStatus('error', 'send_consent_required');
      this._emit('error');
      return false;
    }
    if (!this.capabilities.supported) {
      this._setStatus('error', 'unsupported');
      this._emit('error');
      return false;
    }
    if (!pending || this.active) {
      this._setStatus('error', 'session_not_ready');
      this._emit('error');
      return false;
    }
    if (pending.payload.state === 'stopped' || !pending.payload.tvPhysicalApproved) {
      this._setStatus('error', 'approval_required');
      this._emit('error');
      return false;
    }
    if (!validateStreamForSend(stream)) {
      stopStreamTracks(stream);
      try {
        stopCapture();
      } catch {}
      await this._abortPendingSession(pending, 'unsupported_stream');
      return false;
    }
    const videoTrack = stream.getVideoTracks()[0];
    const captureState = classifyCaptureTrack(videoTrack);
    if (captureState === 'ended' || captureState === 'muted') {
      stopStreamTracks(stream);
      try {
        stopCapture();
      } catch {}
      const reason = captureState === 'ended' ? 'permission_revoked' : 'capture_muted';
      await this._abortPendingSession(pending, reason);
      return false;
    }

    this._clearPendingTimer();
    const active = {
      grant: pending.grant,
      sessionId: pending.sessionId,
      identity: pending.identity,
      stream,
      videoTrack,
      stopCapture,
      pc: null,
      guard: new SenderAuthorizationGuard({
        identity: pending.identity,
        timeoutMs: AUTHORIZATION_TIMEOUT_MS,
        intervalMs: this.probeIntervalMs,
      }),
      phase: 'authorizing',
      answerApplied: false,
      appliedTvCandidates: 0,
      lastRevision: -1,
      offerStored: false,
      offerPosting: false,
      candidateFlushRunning: false,
      localQueue: [],
      localCandidateKeys: new Set(),
      localCandidateCount: 0,
      probeCounter: 0,
      nextSignalingPollAt: 0,
      stopped: false,
      stopReason: null,
      trackEndedListener: null,
      trackMuteListener: null,
      cleanupDone: false,
    };
    this._active = active;
    this._pending = null;
    this.status = 'starting';
    this.stopReason = null;

    if (typeof active.videoTrack.addEventListener === 'function') {
      active.trackEndedListener = () => {
        this.onCaptureEnded().catch(() => {});
      };
      try {
        active.videoTrack.addEventListener('ended', active.trackEndedListener);
      } catch {
        active.trackEndedListener = null;
      }
      active.trackMuteListener = () => {
        this.onCaptureMuted().catch(() => {});
      };
      try {
        active.videoTrack.addEventListener('mute', active.trackMuteListener);
      } catch {
        active.trackMuteListener = null;
      }
    }
    this._emit('starting');

    try {
      if (!pending.payload.iosConsentGranted) {
        const consented = await this.api.consent(active.grant.deviceId, active.sessionId);
        if (!this._isCurrentActive(active)) {
          return false;
        }
        const checkedConsent = validateSessionPayload(consented);
        if (!checkedConsent.ok || consented.sessionId !== active.sessionId) {
          throw new Error('invalid_session');
        }
      }
      if (!this._isCurrentActive(active)) {
        return false;
      }
      if (!(await this._enforceCapture(active))) {
        return false;
      }
      const started = await this.api.start(active.grant.deviceId, active.sessionId);
      if (!this._isCurrentActive(active)) {
        return false;
      }
      const checkedStart = validateSessionPayload(started, { expectActive: true });
      if (!checkedStart.ok || started.sessionId !== active.sessionId
        || started.identity.ownerId !== active.identity.ownerId
        || started.identity.roomId !== active.identity.roomId
        || started.identity.deviceId !== active.identity.deviceId) {
        throw new Error('invalid_session');
      }
    } catch {
      if (this._isCurrentActive(active)) {
        await this._finishActive(active, 'start_denied', { notifyHub: false });
      }
      return false;
    }
    if (!this._isCurrentActive(active)) {
      return false;
    }
    if (!(await this._enforceCapture(active))) {
      return false;
    }

    const now = this.clock();
    active.guard.start(now);
    if (!(await this._enforceCapture(active))) {
      return false;
    }
    const firstProbe = await this._sendProbe(active);
    if (!firstProbe || !this._isCurrentActive(active) || active.guard.stopped) {
      if (this._isCurrentActive(active)) {
        await this._finishActive(
          active,
          active.guard.stopReason || 'authorization_failed',
          { notifyHub: false },
        );
      }
      return false;
    }
    try {
      await this._ensurePeerConnection(active);
    } catch {
      if (this._isCurrentActive(active)) {
        await this._finishActive(active, 'signaling_failed', { notifyHub: false });
      }
      return false;
    }
    if (!this._isCurrentActive(active)) {
      return false;
    }
    if (!(await this._enforceFresh(active))) {
      return false;
    }
    if (!(await this._enforceCapture(active))) {
      return false;
    }
    if (!this._isCurrentActive(active)) {
      return false;
    }
    active.nextSignalingPollAt = this.clock() + this.probeIntervalMs;
    this.status = 'active';
    this._emit('active');
    this._scheduleActiveTick(active);
    await this._pollSignaling(active, { force: true });
    return this._isCurrentActive(active);
  }

  async _abortPendingSession(pending, reason) {
    this._clearPendingTimer();
    if (this._pending === pending) {
      this._pending = null;
    }
    this._setStatus('stopped', reason);
    this._emit('stopped');
    try {
      await this.api.stop(pending.grant.deviceId, pending.sessionId);
    } catch {}
  }

  _clearActiveTimer() {
    if (this._activeTimer !== null) {
      this.clearTimer(this._activeTimer);
      this._activeTimer = null;
    }
  }

  _scheduleActiveTick(active) {
    this._clearActiveTimer();
    if (!this._isCurrentActive(active)) {
      return;
    }
    this._activeTimer = this.setTimer(() => {
      this._activeTimer = null;
      this.tick().catch(() => {
        if (this._active === active) {
          return this._finishActive(active, 'failed', { notifyHub: false });
        }
        return undefined;
      });
    }, this.cutoffTickMs);
  }

  async tick() {
    const active = this._active;
    if (!active || active.stopped) {
      return false;
    }
    if (!(await this._enforceFresh(active))) {
      return false;
    }
    if (!(await this._enforceCapture(active))) {
      return false;
    }
    let now = this.clock();
    if (active.guard.probeDue(now)) {
      await this._sendProbe(active);
      if (!this._isCurrentActive(active)) {
        return false;
      }
      if (!(await this._enforceFresh(active))) {
        return false;
      }
      if (!(await this._enforceCapture(active))) {
        return false;
      }
      now = this.clock();
    }
    if (now >= active.nextSignalingPollAt) {
      if (!(await this._enforceFresh(active))) {
        return false;
      }
      active.nextSignalingPollAt = this.clock() + this.probeIntervalMs;
      await this._pollSignaling(active);
      if (!this._isCurrentActive(active)) {
        return false;
      }
      if (!(await this._enforceFresh(active))) {
        return false;
      }
      if (!(await this._enforceCapture(active))) {
        return false;
      }
    }
    if (!(await this._enforceFresh(active))) {
      return false;
    }
    if (!active.guard.mediaAllowed(this.clock())) {
      await this._finishActive(
        active,
        active.guard.stopReason || 'authorization_timeout',
        { notifyHub: false },
      );
      return false;
    }
    this._scheduleActiveTick(active);
    return true;
  }

  async _sendProbe(active) {
    if (!this._isCurrentActive(active) || !active.guard.active) {
      return false;
    }
    const now = this.clock();
    if (!active.guard.tick(now)) {
      await this._finishActive(
        active,
        active.guard.stopReason || 'authorization_timeout',
        { notifyHub: false },
      );
      return false;
    }
    if (!active.guard.probeDue(now) && active.guard.allowedOnce) {
      return true;
    }
    active.probeCounter += 1;
    const probeId = `ios-${active.probeCounter}`;
    const info = active.guard.beginProbe(probeId, now);
    if (!info) {
      if (this._isCurrentActive(active) && active.guard.stopped) {
        await this._finishActive(
          active,
          active.guard.stopReason || 'authorization_failed',
          { notifyHub: false },
        );
      }
      return false;
    }
    const frame = buildProbeFrame(active.identity, info.sequence, probeId);
    let response;
    try {
      response = await this.api.probe(active.grant.deviceId, active.sessionId, frame);
    } catch (error) {
      if (!this._isCurrentActive(active)) {
        return false;
      }
      if (error?.status === 401 || error?.status === 403 || error?.status === 404
        || error?.status === 409) {
        await this._finishActive(active, 'authorization_revoked', { notifyHub: false });
        return false;
      }
      active.guard.abandonProbe(probeId);
      if (!active.guard.tick(this.clock())) {
        await this._finishActive(
          active,
          active.guard.stopReason || 'authorization_timeout',
          { notifyHub: false },
        );
        return false;
      }
      return true; // timeout/cutoff remains locally enforced by the guard.
    }
    if (!this._isCurrentActive(active)) {
      return false;
    }
    const accepted = active.guard.acceptDecision(response, {
      probeId,
      now: this.clock(),
    });
    if (active.guard.stopped) {
      if (this._isCurrentActive(active)) {
        await this._finishActive(active, active.guard.stopReason || 'authorization_revoked', {
          notifyHub: false,
        });
      }
      return false;
    }
    if (!accepted) {
      return true;
    }
    return true;
  }

  async _ensurePeerConnection(active) {
    if (active.pc || !this._isCurrentActive(active)) {
      return;
    }
    if (!(await this._enforceFresh(active))) {
      return;
    }
    if (!(await this._enforceCapture(active))) {
      return;
    }
    const config = buildRtcConfiguration();
    const pc = this.rtcFactory(config);
    if (!pc || typeof pc.createOffer !== 'function'
      || typeof pc.setLocalDescription !== 'function'
      || typeof pc.addTrack !== 'function') {
      throw new Error('unsupported_rtc');
    }
    active.pc = pc;
    pc.onicecandidate = (event) => {
      if (active.stopped || !event || !event.candidate) {
        return;
      }
      const checked = validateLocalCandidate({
        candidate: event.candidate.candidate,
        sdpMid: event.candidate.sdpMid ?? null,
        sdpMLineIndex: event.candidate.sdpMLineIndex ?? null,
      });
      if (!checked.ok) {
        this._finishActive(active, checked.reason || 'unsupported_candidate', {
          notifyHub: true,
        }).catch(() => {});
        return;
      }
      this._queueLocalCandidate(active, checked.value);
    };
    pc.onconnectionstatechange = () => {
      const state = pc.connectionState;
      if (state === 'failed' || state === 'disconnected' || state === 'closed') {
        this._finishActive(active, 'media_disconnected', { notifyHub: true }).catch(() => {});
      }
    };
    pc.addTrack(active.videoTrack, active.stream);
    const offer = await pc.createOffer();
    if (!this._isCurrentActive(active)) {
      return;
    }
    if (!(await this._enforceFresh(active))) {
      return;
    }
    if (!offer || offer.type !== 'offer') {
      throw new Error('invalid_offer');
    }
    const checkedOffer = validateLocalSdp(offer.sdp, 'offer');
    if (!checkedOffer.ok) {
      throw new Error(checkedOffer.reason);
    }
    await pc.setLocalDescription({ type: 'offer', sdp: checkedOffer.value });
    if (!this._isCurrentActive(active)) {
      return;
    }
    if (!(await this._enforceFresh(active))) {
      return;
    }
    if (!(await this._enforceCapture(active))) {
      return;
    }
    const localSdp = pc.localDescription && typeof pc.localDescription.sdp === 'string'
      ? pc.localDescription.sdp
      : checkedOffer.value;
    const checkedLocal = validateLocalSdp(localSdp, 'offer');
    if (!checkedLocal.ok) {
      throw new Error(checkedLocal.reason);
    }
    if (!(await this._enforceFresh(active))) {
      return;
    }
    active.offerPosting = true;
    try {
      await this.api.postOffer(active.grant.deviceId, active.sessionId, checkedLocal.value);
      active.offerStored = true;
    } catch (error) {
      active.offerPosting = false;
      if (!this._isCurrentActive(active)) {
        return;
      }
      if (error?.status === 401 || error?.status === 403 || error?.status === 404
        || error?.status === 409) {
        await this._finishActive(active, 'authorization_revoked', { notifyHub: false });
        return;
      }
      throw error;
    }
    if (!this._isCurrentActive(active)) {
      return;
    }
    active.offerPosting = false;
    active.phase = 'offering';
    await this._flushLocalCandidates(active);
  }

  _queueLocalCandidate(active, candidate) {
    if (!this._isCurrentActive(active)) {
      return;
    }
    if (!active.guard.mediaAllowedAt(this.clock())) {
      this._finishActive(
        active,
        active.guard.stopReason || 'authorization_timeout',
        { notifyHub: false },
      ).catch(() => {});
      return;
    }
    const key = `${candidate.candidate}|${candidate.sdpMid}|${candidate.sdpMLineIndex}`;
    if (active.localCandidateKeys.has(key)) {
      return;
    }
    if (active.localCandidateCount >= MAX_CANDIDATES_PER_PARTY) {
      this._finishActive(active, 'candidate_limit', { notifyHub: true }).catch(() => {});
      return;
    }
    active.localCandidateKeys.add(key);
    active.localCandidateCount += 1;
    active.localQueue.push(candidate);
    if (active.offerStored) {
      this._flushLocalCandidates(active).catch(() => {});
    }
  }

  async _flushLocalCandidates(active) {
    if (active.candidateFlushRunning || !this._isCurrentActive(active)) {
      return;
    }
    active.candidateFlushRunning = true;
    try {
      while (this._isCurrentActive(active) && active.offerStored && active.localQueue.length > 0) {
        if (!(await this._enforceFresh(active))) {
          return;
        }
        if (!(await this._enforceCapture(active))) {
          return;
        }
        if (!this._isCurrentActive(active) || !active.offerStored || active.localQueue.length === 0) {
          return;
        }
        const candidate = active.localQueue.shift();
        try {
          await this.api.postCandidate(active.grant.deviceId, active.sessionId, candidate);
        } catch (error) {
          if (!this._isCurrentActive(active)) {
            return;
          }
          if (error?.status === 401 || error?.status === 403 || error?.status === 404
            || error?.status === 409) {
            await this._finishActive(active, 'authorization_revoked', { notifyHub: false });
          } else {
            await this._finishActive(active, 'signaling_failed', { notifyHub: false });
          }
          return;
        }
        if (!this._isCurrentActive(active)) {
          return;
        }
        if (!(await this._enforceFresh(active))) {
          return;
        }
      }
    } finally {
      active.candidateFlushRunning = false;
    }
    if (this._isCurrentActive(active) && active.offerStored && active.localQueue.length > 0) {
      this._flushLocalCandidates(active).catch(() => {});
    }
  }

  async _pollSignaling(active, { force = false } = {}) {
    if (!this._isCurrentActive(active)) {
      return false;
    }
    if (!(await this._enforceFresh(active))) {
      return false;
    }
    if (!(await this._enforceCapture(active))) {
      return false;
    }
    let raw;
    try {
      raw = await this.api.getSignaling(active.grant.deviceId, active.sessionId);
    } catch (error) {
      if (!this._isCurrentActive(active)) {
        return false;
      }
      if (error?.status === 401 || error?.status === 403 || error?.status === 404
        || error?.status === 409) {
        await this._finishActive(active, 'authorization_revoked', { notifyHub: false });
        return false;
      }
      if (!(await this._enforceFresh(active))) {
        return false;
      }
      return true;
    }
    if (!this._isCurrentActive(active)) {
      return false;
    }
    if (!(await this._enforceFresh(active))) {
      return false;
    }
    if (!(await this._enforceCapture(active))) {
      return false;
    }
    const checked = validateSignalingSnapshot(raw);
    if (!checked.ok) {
      await this._finishActive(active, 'invalid_signaling', { notifyHub: false });
      return false;
    }
    const snapshot = checked.value;
    if (snapshot.revision < active.lastRevision) {
      await this._finishActive(active, 'invalid_signaling', { notifyHub: false });
      return false;
    }
    active.lastRevision = snapshot.revision;
    if (!active.pc) {
      return true;
    }
    if (snapshot.answer !== null && !active.answerApplied) {
      try {
        await active.pc.setRemoteDescription({ type: 'answer', sdp: snapshot.answer });
        active.answerApplied = true;
      } catch {
        if (this._isCurrentActive(active)) {
          await this._finishActive(active, 'signaling_failed', { notifyHub: false });
        }
        return false;
      }
      if (!this._isCurrentActive(active)) {
        return false;
      }
      if (!(await this._enforceFresh(active))) {
        return false;
      }
    }
    const tvCandidates = snapshot.iceCandidates.tv;
    if (active.appliedTvCandidates < tvCandidates.length) {
      if (!active.answerApplied) {
        await this._finishActive(active, 'invalid_signaling', { notifyHub: false });
        return false;
      }
      while (active.appliedTvCandidates < tvCandidates.length) {
        if (!(await this._enforceFresh(active))) {
          return false;
        }
        if (!(await this._enforceCapture(active))) {
          return false;
        }
        const candidate = tvCandidates[active.appliedTvCandidates];
        const candidateCheck = validateLocalCandidate(candidate);
        if (!candidateCheck.ok) {
          await this._finishActive(active, 'unsupported_candidate', { notifyHub: false });
          return false;
        }
        try {
          await active.pc.addIceCandidate({
            candidate: candidateCheck.value.candidate,
            sdpMid: candidateCheck.value.sdpMid,
            sdpMLineIndex: candidateCheck.value.sdpMLineIndex,
          });
        } catch {
          if (this._isCurrentActive(active)) {
            await this._finishActive(active, 'signaling_failed', { notifyHub: false });
          }
          return false;
        }
        active.appliedTvCandidates += 1;
      }
    }
    if (!this._isCurrentActive(active)) {
      return false;
    }
    if (!(await this._enforceFresh(active))) {
      return false;
    }
    if (!(await this._enforceCapture(active))) {
      return false;
    }
    if (force) {
      this._emit('signaling');
    }
    return true;
  }

  onCaptureEnded() {
    if (this._isCurrentActive(this._active)) {
      return this._finishActive(this._active, 'permission_revoked', { notifyHub: true });
    }
    return Promise.resolve(false);
  }

  onCaptureMuted() {
    if (this._isCurrentActive(this._active)) {
      return this._finishActive(this._active, 'capture_muted', { notifyHub: true });
    }
    return Promise.resolve(false);
  }

  handleBackground() {
    if (this._isCurrentActive(this._active)) {
      return this._finishActive(this._active, 'foreground_only', { notifyHub: true });
    }
    return Promise.resolve(false);
  }

  async handleForegroundReturn() {
    const active = this._active;
    if (!active || active.stopped) {
      return false;
    }
    if (!active.guard.tick(this.clock())) {
      await this._finishActive(
        active,
        active.guard.stopReason || 'authorization_timeout',
        { notifyHub: false },
      );
      return true;
    }
    const problem = this._captureProblem(active);
    if (problem) {
      await this._finishActive(active, problem, { notifyHub: true });
      return true;
    }
    await this._finishActive(active, 'foreground_only', { notifyHub: true });
    return true;
  }

  async stop(reason = 'user', { notifyHub = true } = {}) {
    if (this._isCurrentActive(this._active)) {
      return this._finishActive(this._active, reason, { notifyHub });
    }
    if (this._pending) {
      const pending = this._pending;
      this._clearPendingTimer();
      this._pending = null;
      this._setStatus('stopped', reason);
      this._emit('stopped');
      if (notifyHub) {
        try {
          await this.api.stop(pending.grant.deviceId, pending.sessionId);
        } catch {}
      }
      return true;
    }
    return false;
  }

  dispose() {
    if (this.active) {
      return this._finishActive(this._active, 'ios_disconnected', { notifyHub: true });
    }
    if (this._pending) {
      return this.stop('ios_disconnected', { notifyHub: true });
    }
    return Promise.resolve(false);
  }

  async _finishActive(active, reason, { notifyHub = true } = {}) {
    if (!active || active.stopped) {
      return false;
    }
    active.stopped = true;
    const stopReason = safeErrorReason(reason);
    active.stopReason = stopReason;
    this._clearActiveTimer();
    this._clearPendingTimer();
    active.guard.stop(stopReason);
    if (active.trackEndedListener && active.videoTrack
      && typeof active.videoTrack.removeEventListener === 'function') {
      try {
        active.videoTrack.removeEventListener('ended', active.trackEndedListener);
      } catch {}
    }
    active.trackEndedListener = null;
    if (active.trackMuteListener && active.videoTrack
      && typeof active.videoTrack.removeEventListener === 'function') {
      try {
        active.videoTrack.removeEventListener('mute', active.trackMuteListener);
      } catch {}
    }
    active.trackMuteListener = null;
    if (active.pc) {
      try {
        active.pc.onicecandidate = null;
        active.pc.onconnectionstatechange = null;
      } catch {}
      try {
        if (typeof active.pc.close === 'function') {
          active.pc.close();
        }
      } catch {}
    }
    active.localQueue = [];
    active.localCandidateKeys.clear();
    stopStreamTracks(active.stream);
    if (this._active === active) {
      this._active = null;
    }
    try {
      active.stopCapture();
    } catch {}
    this._setStatus('stopped', stopReason);
    this._emit('stopped');
    if (notifyHub && active.grant && active.sessionId) {
      const deviceId = active.grant.deviceId;
      const sessionId = active.sessionId;
      try {
        if (stopReason === 'permission_revoked') {
          await this.api.permissionRevoked(deviceId, sessionId);
        } else if (stopReason === 'media_disconnected') {
          await this.api.mediaDisconnect(deviceId, sessionId);
        } else if (stopReason === 'ios_disconnected') {
          await this.api.disconnect(deviceId, sessionId);
        } else if (stopReason === 'user' || stopReason === 'consent_withdrawn'
          || stopReason === 'stopped_by_ios' || stopReason === 'capture_muted'
          || stopReason === 'foreground_only') {
          await this.api.stop(deviceId, sessionId);
        }
      } catch {}
    }
    return true;
  }
}

export function describeSenderError(error) {
  const name = error && typeof error.name === 'string' ? error.name : '';
  switch (name) {
    case 'NotAllowedError':
      return 'ההרשאה נדחתה או בוטלה. לא החל שידור. אפשר לנסות שוב בלחיצה על הכפתור.';
    case 'NotFoundError':
      return 'לא נמצא מקור שיתוף. נסו שוב.';
    case 'NotReadableError':
      return 'לא הצלחנו לקרוא את המסך. נסו שוב או בחרו מקור אחר.';
    case 'InvalidStateError':
      return 'הבקשה לא נקלטה. חזרו לדף ולחצו שוב.';
    case 'TypeError':
      return 'הדפדפן הזה לא תומך באפשרות הזו.';
    case 'AbortError':
      return 'הבקשה הופסקה. אפשר לנסות שוב.';
    default:
      return 'הבקשה נכשלה. אפשר לנסות שוב.';
  }
}

export function senderReasonText(reason) {
  switch (reason) {
    case 'authorization_timeout':
      return 'אין אישור מהטלוויזיה ברגע זה, ולכן השידור נעצר. אין חידוש אוטומטי. כדי לנסות שוב, שלחו בקשת שידור חדשה ואשרו בטלוויזיה.';
    case 'authorization_revoked':
    case 'device_locked':
    case 'permission_revoked':
      return 'השיתוף נעצר כי ההרשאה בוטלה או שהטלוויזיה ננעלה. אין חידוש אוטומטי. כדי לנסות שוב, שלחו בקשה חדשה ואשרו בטלוויזיה.';
    case 'capture_muted':
      return 'התמונה הושהתה או הושתקה על ידי Safari, ולכן השידור נעצר. אין חידוש אוטומטי. כדי לנסות שוב, אם התמונה לא חוזרת, התחילו שידור חדש.';
    case 'foreground_only':
      return 'השידור נעצר כי עברתם לאפליקציה אחרת. השידור פועל רק כשהדף פתוח בחזית ואינו ממשיך ברקע. אין חידוש אוטומטי. כדי לנסות שוב, חזרו לדף ושלחו בקשה חדשה.';
    case 'media_disconnected':
      return 'החיבור לטלוויזיה נותק והשידור נעצר. אין חידוש אוטומטי. כדי לנסות שוב, שלחו בקשה חדשה.';
    case 'signaling_failed':
      return 'לא הצלחנו לחבר את השידור לטלוויזיה. אין חידוש אוטומטי. כדי לנסות שוב, שלחו בקשה חדשה.';
    case 'unsupported_stream':
      return 'המקור שנבחר לא מתאים לשידור. השיתוף הופסק. אפשר לנסות שוב עם מקור אחר.';
    case 'unsupported_candidate':
    case 'candidate_limit':
      return 'לא הצלחנו לחבר את הטלוויזיה ברשת הביתית. השידור נעצר. אפשר לנסות שוב מבקשה חדשה.';
    case 'consent_withdrawn':
      return 'ההסכמה בוטלה והשידור נעצר. אין חידוש אוטומטי. כדי לנסות שוב, אשרו מחדש ושלחו בקשה חדשה.';
    case 'start_denied':
    case 'approval_required':
      return 'הטלוויזיה לא אישרה את השידור. כדי לנסות שוב, שלחו בקשה חדשה ואשרו בטלוויזיה.';
    case 'user':
    case 'stopped_by_ios':
      return 'השידור נעצר. כל הרצועות הופסקו והתצוגה נוקתה. אין חידוש אוטומטי. כדי לנסות שוב, שלחו בקשה חדשה ואשרו בטלוויזיה.';
    case 'ios_disconnected':
      return 'הדף נסגר והשידור נעצר. אין חידוש אוטומטי. כדי לנסות שוב, פתחו את הדף מחדש ושלחו בקשה חדשה.';
    default:
      return 'השידור נעצר והתצוגה נוקתה. אין חידוש אוטומטי. כדי לנסות שוב, שלחו בקשת שידור חדשה ואשרו בטלוויזיה.';
  }
}
