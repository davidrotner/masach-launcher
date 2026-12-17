import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import {
  AUTHORIZATION_TIMEOUT_MS,
  SENDER_LIMITATIONS,
  SenderAuthorizationGuard,
  SenderTrialController,
  buildProbeFrame,
  buildRtcConfiguration,
  classifyCaptureTrack,
  detectSenderCapabilities,
  extractOwnerRooms,
  senderReasonText,
  validateLocalCandidate,
  validateLocalSdp,
  validateSessionPayload,
  validateSignalingSnapshot,
} from '../sender-core.mjs';
import { createSenderApi, SenderApiError } from '../sender-api.mjs';

function makeSdp(kind = 'offer', extraLines = []) {
  const lines = [
    'v=0',
    'o=- 123456789 2 IN IP4 127.0.0.1',
    's=-',
    't=0 0',
    'a=group:BUNDLE 0',
    'a=ice-ufrag:syntheticUfrag',
    'a=ice-pwd:syntheticPassword0123456789',
    `a=fingerprint:sha-256 ${Array.from({ length: 32 }, () => 'AA').join(':')}`,
    'm=video 9 UDP/TLS/RTP/SAVPF 96',
    'c=IN IP4 0.0.0.0',
    'a=mid:0',
    kind === 'offer' ? 'a=sendonly' : 'a=recvonly',
    'a=rtcp-mux',
    'a=rtpmap:96 H264/90000',
    ...extraLines,
  ];
  return `${lines.join('\r\n')}\r\n`;
}

function makeCandidate(address = '192.168.1.10', port = '50000', overrides = {}) {
  const {
    candidate = `candidate:1 1 udp 2122260223 ${address} ${port} typ host`,
    sdpMid = '0',
    sdpMLineIndex = 0,
  } = overrides;
  return { candidate, sdpMid, sdpMLineIndex };
}

function makeTrack(kind = 'video') {
  const listeners = new Map();
  return {
    kind,
    readyState: 'live',
    enabled: true,
    muted: false,
    stopped: 0,
    addEventListener(type, listener) {
      if (!listeners.has(type)) listeners.set(type, new Set());
      listeners.get(type).add(listener);
    },
    removeEventListener(type, listener) {
      listeners.get(type)?.delete(listener);
    },
    listenerCount(type) {
      return listeners.get(type)?.size ?? 0;
    },
    dispatch(type) {
      for (const listener of [...(listeners.get(type) ?? [])]) listener({ type });
    },
    stop() {
      this.stopped += 1;
      this.readyState = 'ended';
    },
  };
}

function makeStream(videoTracks = [], audioTracks = []) {
  const all = [...videoTracks, ...audioTracks];
  return {
    getTracks: () => all,
    getVideoTracks: () => videoTracks,
    getAudioTracks: () => audioTracks,
  };
}

function makeTimers() {
  const timers = new Map();
  let nextId = 1;
  return {
    setTimer(fn, ms) {
      const id = nextId;
      nextId += 1;
      timers.set(id, { fn, ms });
      return id;
    },
    clearTimer(id) {
      timers.delete(id);
    },
    pending() {
      return timers.size;
    },
    pendingDelays() {
      return [...timers.values()].map((item) => item.ms);
    },
  };
}

function makeIdentity() {
  return {
    sessionId: 'session_1',
    ownerId: 'owner:room_1',
    roomId: 'room_1',
    party: 'ios',
    deviceId: 'ios_synthetic',
  };
}

function makePayload({
  state = 'pending_approval',
  tv = false,
  iosConsent = false,
  canStart = false,
  active = false,
  stopReason = null,
} = {}) {
  return {
    protocolVersion: '3.0',
    sessionId: 'session_1',
    state,
    tvPhysicalApproved: tv,
    iosConsentGranted: iosConsent,
    canStart,
    mediaAllowed: active,
    stopRequired: !active,
    clearFrame: !active,
    stopCapture: !active,
    autoRestart: false,
    stopReason,
    tvDeviceId: 'tv_room_1',
    constraints: {
      directEncryptedHomeLan: true,
      recording: false,
      microphone: false,
      camera: false,
      hubTransportsMedia: false,
      autoRestart: false,
    },
    identity: makeIdentity(),
  };
}

function makeDecision(frame, overrides = {}) {
  return {
    protocolVersion: '3.0',
    type: 'mirroring.decision',
    probeId: frame.probeId,
    sessionId: frame.sessionId,
    ownerId: frame.ownerId,
    roomId: frame.roomId,
    party: frame.party,
    deviceId: frame.deviceId,
    state: 'active',
    allowed: true,
    reason: 'active',
    sequence: frame.sequence,
    validForMillis: 5000,
    checkIntervalMillis: 1000,
    freshnessWasOverdue: false,
    stopLocal: false,
    clearFrame: false,
    stopCapture: false,
    autoRestart: false,
    ...overrides,
  };
}

class FakePeerConnection {
  static instances = [];
  static createOfferGate = null;

  constructor(config) {
    this.config = config;
    this.connectionState = 'new';
    this.localDescription = null;
    this.remoteDescription = null;
    this.addedTracks = [];
    this.iceCandidatesAdded = [];
    this.offerCalls = 0;
    this.closeCalls = 0;
    this.closed = false;
    FakePeerConnection.instances.push(this);
  }

  addTrack(track, stream) {
    this.addedTracks.push({ track, stream });
  }

  async createOffer() {
    this.offerCalls += 1;
    if (FakePeerConnection.createOfferGate) {
      await FakePeerConnection.createOfferGate;
    }
    return { type: 'offer', sdp: makeSdp('offer') };
  }

  async setLocalDescription(description) {
    this.localDescription = { ...description };
  }

  async setRemoteDescription(description) {
    this.remoteDescription = { ...description };
  }

  async addIceCandidate(candidate) {
    this.iceCandidatesAdded.push(candidate);
  }

  emitIce(candidate) {
    this.onicecandidate?.({ candidate });
  }

  emitConnectionState(state) {
    this.connectionState = state;
    this.onconnectionstatechange?.();
  }

  close() {
    this.closed = true;
    this.connectionState = 'closed';
    this.closeCalls += 1;
  }
}

function makeApi(overrides = {}) {
  const calls = [];
  const state = {
    statusPayload: makePayload({
      state: 'pending_approval',
      tv: true,
      iosConsent: false,
      canStart: false,
    }),
    probeCalls: 0,
    signaling: {
      protocolVersion: '3.0',
      offer: makeSdp('offer'),
      answer: makeSdp('answer'),
      revision: 2,
      iceCandidates: { ios: [], tv: [makeCandidate('192.168.1.30', '52000')] },
    },
  };
  const api = {
    calls,
    state,
    async getSession() {
      calls.push(['getSession']);
      return {
        protocolVersion: '1.0',
        csrfToken: 'synthetic-csrf-token-0001',
        grants: [
          {
            grantId: 'grant_1',
            deviceId: 'device_room_1',
            room: { id: 'room_1', name: 'סלון' },
            role: 'room_owner',
            permissions: ['device.read'],
            status: 'active',
            revokedAt: null,
          },
          {
            grantId: 'grant_2',
            deviceId: 'device_family',
            room: { id: 'room_1', name: 'סלון' },
            role: 'family_remote',
            permissions: ['device.read'],
            status: 'active',
            revokedAt: null,
          },
        ],
      };
    },
    async createSession(deviceId) {
      calls.push(['createSession', deviceId]);
      if (overrides.createSession) return overrides.createSession(deviceId);
      return makePayload();
    },
    async getStatus(deviceId, sessionId) {
      calls.push(['getStatus', deviceId, sessionId]);
      if (overrides.getStatus) return overrides.getStatus(deviceId, sessionId);
      return state.statusPayload;
    },
    async consent(deviceId, sessionId) {
      calls.push(['consent', deviceId, sessionId]);
      if (overrides.consent) return overrides.consent(deviceId, sessionId);
      return makePayload({
        state: 'ready',
        tv: true,
        iosConsent: true,
        canStart: true,
      });
    },
    async start(deviceId, sessionId) {
      calls.push(['start', deviceId, sessionId]);
      if (overrides.start) return overrides.start(deviceId, sessionId);
      return makePayload({
        state: 'active',
        tv: true,
        iosConsent: true,
        canStart: false,
        active: true,
      });
    },
    async stop(deviceId, sessionId) {
      calls.push(['stop', deviceId, sessionId]);
      if (overrides.stop) return overrides.stop(deviceId, sessionId);
      return makePayload({ state: 'stopped', stopReason: 'stopped_by_ios' });
    },
    async disconnect(deviceId, sessionId) {
      calls.push(['disconnect', deviceId, sessionId]);
      return makePayload({ state: 'stopped', stopReason: 'ios_disconnected' });
    },
    async mediaDisconnect(deviceId, sessionId) {
      calls.push(['mediaDisconnect', deviceId, sessionId]);
      return makePayload({ state: 'stopped', stopReason: 'media_disconnected' });
    },
    async permissionRevoked(deviceId, sessionId) {
      calls.push(['permissionRevoked', deviceId, sessionId]);
      return makePayload({ state: 'stopped', stopReason: 'permission_revoked' });
    },
    async probe(deviceId, sessionId, frame) {
      state.probeCalls += 1;
      calls.push(['probe', deviceId, sessionId, frame]);
      if (overrides.probe) return overrides.probe(deviceId, sessionId, frame);
      return makeDecision(frame);
    },
    async getSignaling(deviceId, sessionId) {
      calls.push(['getSignaling', deviceId, sessionId]);
      if (overrides.getSignaling) return overrides.getSignaling(deviceId, sessionId);
      return state.signaling;
    },
    async postOffer(deviceId, sessionId, sdp) {
      calls.push(['postOffer', deviceId, sessionId, sdp]);
      if (overrides.postOffer) return overrides.postOffer(deviceId, sessionId, sdp);
      return state.signaling;
    },
    async postCandidate(deviceId, sessionId, candidate) {
      calls.push(['postCandidate', deviceId, sessionId, candidate]);
      if (overrides.postCandidate) return overrides.postCandidate(deviceId, sessionId, candidate);
      return state.signaling;
    },
  };
  return api;
}

function makeController(api, { capabilities, timers = makeTimers() } = {}) {
  let now = 1000;
  const events = [];
  const controller = new SenderTrialController({
    api,
    rtcFactory: (config) => new FakePeerConnection(config),
    capabilities: capabilities ?? {
      secureContext: true,
      hasGetDisplayMedia: true,
      hasRTCPeerConnection: true,
      supported: true,
    },
    clock: () => now,
    setTimer: timers.setTimer,
    clearTimer: timers.clearTimer,
    onChange: (event) => events.push(event),
  });
  return {
    controller,
    events,
    timers,
    advance(ms) {
      now += ms;
    },
    now() {
      return now;
    },
  };
}

async function flushAsync() {
  await new Promise((resolve) => setImmediate(resolve));
}

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

async function preparePending(api, context) {
  await context.controller.authenticate();
  await context.controller.setSendConsent(true);
  const requested = await context.controller.requestSendSession('device_room_1');
  assert.equal(requested, true);
  const refreshed = await context.controller.refreshPending();
  assert.equal(refreshed, true);
  assert.equal(context.controller.pending.payload.tvPhysicalApproved, true);
}

async function prepareActive(api, context, stream) {
  await context.controller.authenticate();
  await context.controller.setSendConsent(true);
  const requested = await context.controller.requestSendSession('device_room_1');
  assert.equal(requested, true);
  const refreshed = await context.controller.refreshPending();
  assert.equal(refreshed, true);
  assert.equal(context.controller.pending.payload.tvPhysicalApproved, true);
  const started = await context.controller.startSending(stream, {
    stopCapture: () => {
      context.stoppedCapture = true;
    },
  });
  assert.equal(
    started,
    true,
    `startSending failed: status=${context.controller.status} reason=${context.controller.stopReason} calls=${JSON.stringify(api.calls.map((call) => call[0]))}`,
  );
  await flushAsync();
  return FakePeerConnection.instances.at(-1);
}

test('capabilities fail closed and RTC config has no STUN or TURN servers', () => {
  assert.deepEqual(
    detectSenderCapabilities({
      isSecureContext: true,
      navigator: { mediaDevices: { getDisplayMedia() {} } },
      RTCPeerConnection: class {},
    }),
    {
      secureContext: true,
      hasGetDisplayMedia: true,
      hasRTCPeerConnection: true,
      supported: true,
    },
  );
  assert.equal(
    detectSenderCapabilities({
      isSecureContext: false,
      navigator: { mediaDevices: { getDisplayMedia() {} } },
      RTCPeerConnection: class {},
    }).supported,
    false,
  );
  assert.equal(
    detectSenderCapabilities({
      isSecureContext: true,
      navigator: { mediaDevices: { getDisplayMedia() {} } },
    }).supported,
    false,
  );
  assert.equal(
    detectSenderCapabilities({
      isSecureContext: true,
      navigator: { mediaDevices: {} },
      RTCPeerConnection: class {},
    }).supported,
    false,
  );
  const config = buildRtcConfiguration();
  assert.equal(Array.isArray(config.iceServers), true);
  assert.equal(config.iceServers.length, 0);
  assert.equal(Object.isFrozen(config), true);
  assert.equal(Object.isFrozen(config.iceServers), true);
});

test('owner room extraction ignores family, guest and malformed grants', () => {
  const rooms = extractOwnerRooms({
    csrfToken: 'never-returned',
    grants: [
      {
        deviceId: 'dev_1',
        room: { id: 'room_1', name: 'סלון' },
        role: 'room_owner',
        permissions: ['device.read'],
        status: 'active',
        revokedAt: null,
      },
      {
        deviceId: 'dev_2',
        room: { id: 'room_1', name: 'סלון' },
        role: 'family_remote',
        permissions: ['device.read'],
        status: 'active',
      },
      {
        deviceId: 'dev_3',
        room: { id: 'room_1', name: 'סלון' },
        role: 'room_owner',
        permissions: [],
        status: 'active',
      },
      {
        deviceId: '../bad',
        room: { id: 'room_1', name: 'סלון' },
        role: 'room_owner',
        permissions: ['device.read'],
        status: 'active',
      },
    ],
  });
  assert.deepEqual(rooms, [{ deviceId: 'dev_1', roomId: 'room_1', roomName: 'סלון' }]);
  assert.deepEqual(extractOwnerRooms(null), []);
});

test('local candidate and SDP validation allow only direct LAN video paths', () => {
  const goodCandidates = [
    makeCandidate('192.168.1.10', '50000'),
    makeCandidate('10.0.0.4', '50001'),
    makeCandidate('172.16.4.9', '50002'),
    makeCandidate('fd12:3456:789a::5', '50003'),
    makeCandidate('synthetic-device.local', '50004'),
  ];
  for (const candidate of goodCandidates) {
    assert.equal(validateLocalCandidate(candidate).ok, true, candidate.candidate);
  }
  const badCandidates = [
    makeCandidate('8.8.8.8', '50000'),
    makeCandidate('127.0.0.1', '50000'),
    makeCandidate('169.254.1.1', '50000'),
    makeCandidate('100.64.0.1', '50000'),
    makeCandidate('224.0.0.1', '50000'),
    makeCandidate('fe80::1', '50000'),
    makeCandidate('example.com', '50000'),
    makeCandidate('192.168.1.2', '0'),
    makeCandidate('192.168.1.2', '50000', { sdpMLineIndex: 1 }),
    makeCandidate('192.168.1.2', '50000', { sdpMid: null, sdpMLineIndex: null }),
    makeCandidate('192.168.1.2', '50000', {
      candidate: 'candidate:1 1 udp 2122260223 192.168.1.2 50000 typ srflx',
    }),
    makeCandidate('192.168.1.2', '50000', {
      candidate: 'candidate:1 1 udp 2122260223 192.168.1.2 50000 typ relay',
    }),
    makeCandidate('192.168.1.2', '50000', {
      candidate: 'candidate:1 1 tcp 2122260223 192.168.1.2 50000 typ host tcptype active',
    }),
    { ...makeCandidate(), extra: 'x' },
  ];
  for (const candidate of badCandidates) {
    assert.equal(validateLocalCandidate(candidate).ok, false, JSON.stringify(candidate));
  }

  assert.equal(validateLocalSdp(makeSdp('offer'), 'offer').ok, true);
  assert.equal(
    validateLocalSdp(
      makeSdp('answer', ['a=candidate:1 1 udp 2122260223 192.168.1.11 50001 typ host']),
      'answer',
    ).ok,
    true,
  );
  for (const bad of [
    makeSdp('offer', ['m=audio 9 UDP/TLS/RTP/SAVPF 111']),
    makeSdp('offer', ['m=application 9 UDP/DTLS/SCTP webrtc-datachannel']),
    makeSdp('offer', ['a=candidate:1 1 udp 2122260223 8.8.8.8 50000 typ host']),
    makeSdp('offer', ['a=candidate:1 1 udp 2122260223 192.168.1.2 50000 typ srflx']),
    makeSdp('offer').replace('a=fingerprint:sha-256', 'x-fingerprint'),
    makeSdp('offer').replace('a=ice-ufrag:syntheticUfrag\r\n', ''),
    makeSdp('offer') + 'a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:AAAA\r\n',
  ]) {
    assert.equal(validateLocalSdp(bad, 'offer').ok, false, bad.slice(0, 100));
  }
  assert.equal(validateLocalSdp('x'.repeat(40000), 'offer').ok, false);
});

test('signaling snapshot validation is closed and bounded', () => {
  const good = {
    protocolVersion: '3.0',
    offer: makeSdp('offer'),
    answer: makeSdp('answer'),
    revision: 3,
    iceCandidates: {
      ios: [makeCandidate('192.168.1.20', '51000')],
      tv: [makeCandidate('fd12:3456:789a::8', '52000')],
    },
  };
  assert.equal(validateSignalingSnapshot(good).ok, true);
  for (const bad of [
    { ...good, extra: true },
    { ...good, protocolVersion: '1.0' },
    { ...good, answer: makeSdp('answer', ['m=audio 9 UDP/TLS/RTP/SAVPF 111']) },
    { ...good, iceCandidates: { ...good.iceCandidates, tv: [makeCandidate('8.8.8.8', '5000')] } },
    { ...good, iceCandidates: { ...good.iceCandidates, ios: new Array(33).fill(makeCandidate()) } },
    { ...good, iceCandidates: { ios: [], tv: [], extra: [] } },
  ]) {
    assert.equal(validateSignalingSnapshot(bad).ok, false);
  }
});

test('session payload validation rejects unsupported constraints and auto restart', () => {
  assert.equal(validateSessionPayload(makePayload()).ok, true);
  assert.equal(
    validateSessionPayload(makePayload({ state: 'active', tv: true, iosConsent: true, active: true }), {
      expectActive: true,
    }).ok,
    true,
  );
  for (const bad of [
    { ...makePayload(), autoRestart: true },
    { ...makePayload(), constraints: { ...makePayload().constraints, microphone: true } },
    { ...makePayload(), constraints: { ...makePayload().constraints, hubTransportsMedia: true } },
    { ...makePayload(), identity: { ...makeIdentity(), party: 'tv' } },
    { ...makePayload(), sessionId: '../bad' },
    { ...makePayload(), protocolVersion: '1.0' },
  ]) {
    assert.equal(validateSessionPayload(bad).ok, false);
  }
  assert.equal(
    validateSessionPayload(makePayload(), { expectActive: true }).ok,
    false,
  );
});

test('authorization guard enforces probe binding, delayed-reply cap and local cutoff', () => {
  const identity = makeIdentity();
  const guard = new SenderAuthorizationGuard({ identity });
  guard.start(1000);
  assert.equal(guard.probeDue(1000), true);
  const first = guard.beginProbe('ios-1', 1000);
  assert.deepEqual(first, { probeId: 'ios-1', sequence: 1 });
  assert.equal(guard.probeDue(1500), false);
  const frame1 = buildProbeFrame(identity, first.sequence, first.probeId);
  assert.equal(guard.acceptDecision(makeDecision(frame1), { probeId: 'ios-1', now: 1100 }), true);
  assert.equal(guard.mediaAllowed(5999), true);
  assert.equal(guard.tick(5999), true);

  // Unknown/old probes never extend authorization.
  const second = guard.beginProbe('ios-2', 2500);
  assert.equal(second.sequence, 2);
  const frame2 = buildProbeFrame(identity, second.sequence, second.probeId);
  assert.equal(guard.acceptDecision(makeDecision(frame1), { probeId: 'ios-1', now: 2600 }), false);
  assert.equal(guard.tick(5999), true);
  // A delayed reply arriving at the computed deadline stops instead of extending.
  assert.equal(guard.acceptDecision(makeDecision(frame2), { probeId: 'ios-2', now: 7500 }), false);
  assert.equal(guard.stopped, true);
  assert.equal(guard.stopReason, 'authorization_timeout');
  assert.equal(guard.mediaAllowed(7600), false);
  assert.throws(() => guard.start(8000), /guard_already_started/);

  const timeoutGuard = new SenderAuthorizationGuard({ identity });
  timeoutGuard.start(0);
  const probe = timeoutGuard.beginProbe('ios-1', 0);
  const frame = buildProbeFrame(identity, probe.sequence, probe.probeId);
  assert.equal(timeoutGuard.acceptDecision(makeDecision(frame), { probeId: 'ios-1', now: 100 }), true);
  assert.equal(timeoutGuard.tick(5000), false);
  assert.equal(timeoutGuard.stopReason, 'authorization_timeout');

  const deniedGuard = new SenderAuthorizationGuard({ identity });
  deniedGuard.start(0);
  const deniedProbe = deniedGuard.beginProbe('ios-1', 0);
  const deniedFrame = buildProbeFrame(identity, deniedProbe.sequence, deniedProbe.probeId);
  const denied = makeDecision(deniedFrame, {
    state: 'stopped',
    allowed: false,
    reason: 'device_locked',
    validForMillis: 0,
    stopLocal: true,
    clearFrame: true,
    stopCapture: true,
  });
  assert.equal(deniedGuard.acceptDecision(denied, { probeId: 'ios-1', now: 100 }), false);
  assert.equal(deniedGuard.stopped, true);
  assert.equal(deniedGuard.stopReason, 'device_locked');

  const badGuard = new SenderAuthorizationGuard({ identity });
  badGuard.start(0);
  const badProbe = badGuard.beginProbe('ios-1', 0);
  const badFrame = buildProbeFrame(identity, badProbe.sequence, badProbe.probeId);
  assert.equal(
    badGuard.acceptDecision(makeDecision(badFrame, { autoRestart: true }), {
      probeId: 'ios-1',
      now: 100,
    }),
    false,
  );
  assert.equal(badGuard.stopReason, 'invalid_decision');
});

test('controller requires explicit send consent, approval, local-only signaling and clears on stop', async () => {
  FakePeerConnection.instances = [];
  const api = makeApi();
  const context = makeController(api);
  const { controller, events } = context;

  assert.equal((await controller.authenticate()).length, 1);
  assert.equal(controller.ownerRooms[0].deviceId, 'device_room_1');
  // Consent is separate from authentication and from local preview consent.
  assert.equal(await controller.requestSendSession('device_room_1'), false);
  assert.equal(api.calls.some((call) => call[0] === 'createSession'), false);
  assert.equal(controller.status, 'error');
  assert.equal(controller.stopReason, 'send_consent_required');

  await controller.setSendConsent(true);
  assert.equal(await controller.requestSendSession('device_room_1'), true);
  assert.equal(controller.status, 'pending_approval');
  assert.equal((await controller.refreshPending()), true);
  assert.equal(controller.pending.payload.tvPhysicalApproved, true);
  assert.equal(controller.status, 'pending_approval');
  assert.equal(controller.pending.payload.canStart, false);

  const videoTrack = makeTrack('video');
  const stream = makeStream([videoTrack], []);
  let stopCaptureCalls = 0;
  const started = await controller.startSending(stream, {
    stopCapture: () => {
      stopCaptureCalls += 1;
    },
  });
  assert.equal(started, true);
  await flushAsync();
  assert.equal(controller.active, true);
  assert.equal(controller.status, 'active');
  assert.equal(api.calls.some((call) => call[0] === 'consent'), true);
  assert.equal(api.calls.some((call) => call[0] === 'start'), true);

  const pc = FakePeerConnection.instances.at(-1);
  assert.deepEqual(pc.config, { iceServers: [] });
  assert.equal(pc.addedTracks.length, 1);
  assert.equal(pc.addedTracks[0].track, videoTrack);
  assert.equal(pc.addedTracks[0].stream, stream);
  assert.equal(api.calls.some((call) => call[0] === 'postOffer'), true);

  pc.emitIce(makeCandidate('192.168.1.20', '51000'));
  await flushAsync();
  const candidateCall = api.calls.find((call) => call[0] === 'postCandidate');
  assert.ok(candidateCall);
  assert.equal(candidateCall[3].candidate.includes('192.168.1.20'), true);

  // Answer and TV local candidate are fetched and applied.
  await controller.tick();
  assert.equal(pc.remoteDescription.type, 'answer');
  assert.equal(pc.iceCandidatesAdded.length, 1);
  assert.equal(pc.iceCandidatesAdded[0].candidate.includes('192.168.1.30'), true);
  assert.equal(events.at(-1).autoRestart, false);

  // Local stop tears down capture, closes PC, notifies hub and never restarts.
  assert.equal(await controller.stop('user'), true);
  assert.equal(controller.active, false);
  assert.equal(controller.status, 'stopped');
  assert.equal(controller.stopReason, 'user');
  assert.equal(pc.closed, true);
  assert.equal(pc.closeCalls, 1);
  assert.equal(videoTrack.stopped, 1);
  assert.equal(videoTrack.listenerCount('ended'), 0);
  assert.equal(stopCaptureCalls, 1);
  assert.equal(api.calls.some((call) => call[0] === 'stop'), true);
  const callsBefore = api.calls.length;
  assert.equal(await controller.tick(), false);
  assert.equal(FakePeerConnection.instances.length, 1);
  assert.equal(await controller.startSending(stream), false);
  assert.equal(api.calls.length, callsBefore);
});

test('controller fails closed on unexpected audio or non-video stream', async () => {
  FakePeerConnection.instances = [];
  const api = makeApi();
  const context = makeController(api);
  await context.controller.authenticate();
  await context.controller.setSendConsent(true);
  await context.controller.requestSendSession('device_room_1');
  await context.controller.refreshPending();
  const videoTrack = makeTrack('video');
  const audioTrack = makeTrack('audio');
  const stream = makeStream([videoTrack], [audioTrack]);
  let stopCaptureCalls = 0;
  const started = await context.controller.startSending(stream, {
    stopCapture: () => {
      stopCaptureCalls += 1;
    },
  });
  assert.equal(started, false);
  assert.equal(videoTrack.stopped, 1);
  assert.equal(audioTrack.stopped, 1);
  assert.equal(stopCaptureCalls, 1);
  assert.equal(context.controller.active, false);
  assert.equal(context.controller.status, 'stopped');
  assert.equal(context.controller.stopReason, 'unsupported_stream');
  assert.equal(FakePeerConnection.instances.length, 0);
  assert.equal(api.calls.some((call) => call[0] === 'stop'), true);
});

test('controller rejects unsupported candidates, remote paths and candidate limits', async () => {
  FakePeerConnection.instances = [];
  for (const scenario of ['local-public', 'local-relay', 'remote-public', 'limit']) {
    const api = makeApi();
    const context = makeController(api);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const pc = await prepareActive(api, context, stream);
    if (scenario === 'remote-public') {
      api.getSignaling = async () => ({
        protocolVersion: '3.0',
        offer: makeSdp('offer'),
        answer: makeSdp('answer'),
        revision: 3,
        iceCandidates: { ios: [], tv: [makeCandidate('8.8.8.8', '52000')] },
      });
    }
    if (scenario === 'local-public') {
      pc.emitIce(makeCandidate('8.8.8.8', '51000'));
      await flushAsync();
      assert.equal(context.controller.stopReason, 'unsupported_candidate');
    } else if (scenario === 'local-relay') {
      pc.emitIce(makeCandidate('192.168.1.2', '51000', {
        candidate: 'candidate:1 1 udp 2122260223 192.168.1.2 51000 typ relay',
      }));
      await flushAsync();
      assert.equal(context.controller.stopReason, 'unsupported_candidate');
    } else if (scenario === 'remote-public') {
      context.advance(1000);
      await context.controller.tick();
      assert.equal(context.controller.stopReason, 'invalid_signaling');
    } else {
      for (let index = 0; index < 33; index += 1) {
        pc.emitIce(makeCandidate('192.168.1.20', String(51000 + index)));
      }
      await flushAsync();
      assert.equal(context.controller.stopReason, 'candidate_limit');
    }
    assert.equal(context.controller.active, false);
    assert.equal(videoTrack.stopped, 1);
    assert.equal(pc.closed, true);
  }
});

test('controller stops independently after five seconds without authorization even if media continues', async () => {
  FakePeerConnection.instances = [];
  let failProbess = false;
  const api = makeApi({
    probe: async (_deviceId, _sessionId, frame) => {
      if (failProbess) {
        throw new SenderApiError(0, 'network_error');
      }
      return makeDecision(frame);
    },
  });
  const context = makeController(api);
  const videoTrack = makeTrack('video');
  const stream = makeStream([videoTrack], []);
  const pc = await prepareActive(api, context, stream);
  assert.equal(pc.connectionState, 'new');
  pc.connectionState = 'connected';
  failProbess = true;
  context.advance(AUTHORIZATION_TIMEOUT_MS);
  assert.equal(await context.controller.tick(), false);
  assert.equal(context.controller.active, false);
  assert.equal(context.controller.status, 'stopped');
  assert.equal(context.controller.stopReason, 'authorization_timeout');
  assert.equal(videoTrack.stopped, 1);
  assert.equal(pc.closed, true);
  assert.equal(context.stoppedCapture, true);
  const callsBefore = api.calls.length;
  assert.equal(await context.controller.tick(), false);
  assert.equal(FakePeerConnection.instances.length, 1);
  assert.equal(api.calls.length, callsBefore);
});

test('controller stops on denied probe, signaling conflict, track end, media loss and consent withdrawal', async () => {
  FakePeerConnection.instances = [];
  const scenarios = [
    {
      name: 'locked-probe',
      setup(api, context) {
        api.probe = async (_d, _s, frame) => makeDecision(frame, {
          state: 'stopped',
          allowed: false,
          reason: 'device_locked',
          validForMillis: 0,
          stopLocal: true,
          clearFrame: true,
          stopCapture: true,
        });
      },
      trigger: async (context) => {
        context.advance(1000);
        await context.controller.tick();
      },
      expectedReason: 'device_locked',
      expectedApi: null,
    },
    {
      name: 'revoked-signaling',
      setup(api) {
        api.getSignaling = async () => {
          throw new SenderApiError(409, 'conflict');
        };
      },
      trigger: async (context) => {
        context.advance(1000);
        await context.controller.tick();
      },
      expectedReason: 'authorization_revoked',
      expectedApi: null,
    },
    {
      name: 'track-ended',
      setup() {},
      trigger: async (context, _pc, track) => {
        track.dispatch('ended');
        await flushAsync();
      },
      expectedReason: 'permission_revoked',
      expectedApi: 'permissionRevoked',
    },
    {
      name: 'media-disconnected',
      setup() {},
      trigger: async (_context, pc) => {
        pc.emitConnectionState('disconnected');
        await flushAsync();
      },
      expectedReason: 'media_disconnected',
      expectedApi: 'mediaDisconnect',
    },
    {
      name: 'consent-withdrawn',
      setup() {},
      trigger: async (context) => {
        await context.controller.setSendConsent(false);
      },
      expectedReason: 'consent_withdrawn',
      expectedApi: 'stop',
    },
  ];
  for (const scenario of scenarios) {
    FakePeerConnection.instances = [];
    const api = makeApi();
    const context = makeController(api);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const pc = await prepareActive(api, context, stream);
    scenario.setup(api);
    await scenario.trigger(context, pc, videoTrack);
    assert.equal(context.controller.active, false, scenario.name);
    assert.equal(context.controller.status, 'stopped', scenario.name);
    assert.equal(context.controller.stopReason, scenario.expectedReason, scenario.name);
    assert.equal(videoTrack.stopped, 1, scenario.name);
    assert.equal(pc.closed, true, scenario.name);
    if (scenario.expectedApi) {
      assert.equal(
        api.calls.some((call) => call[0] === scenario.expectedApi),
        true,
        scenario.name,
      );
    }
    assert.equal(context.controller.stopReason === 'authorization_timeout', false, scenario.name);
  }
});

test('controller handles pending session stop without automatic restart', async () => {
  FakePeerConnection.instances = [];
  const api = makeApi({
    getStatus: async () => makePayload({
      state: 'stopped',
      stopReason: 'stopped_by_tv',
    }),
  });
  const context = makeController(api);
  await context.controller.authenticate();
  await context.controller.setSendConsent(true);
  assert.equal(await context.controller.requestSendSession('device_room_1'), true);
  assert.equal(await context.controller.refreshPending(), false);
  assert.equal(context.controller.pending, null);
  assert.equal(context.controller.status, 'stopped');
  assert.equal(context.controller.stopReason, 'stopped_by_tv');
  assert.equal(FakePeerConnection.instances.length, 0);
});

test('sender API stays same-origin relative and sends CSRF only on mutations', async () => {
  const calls = [];
  const fetchImpl = async (path, init) => {
    calls.push({ path, init });
    if (path === '/v1/session') {
      return {
        ok: true,
        status: 200,
        text: async () => JSON.stringify({
          protocolVersion: '1.0',
          csrfToken: 'synthetic-csrf-token-0001',
          grants: [],
        }),
      };
    }
    if (path.endsWith('/signaling')) {
      return {
        ok: true,
        status: 200,
        text: async () => JSON.stringify({
          protocolVersion: '3.0',
          offer: null,
          answer: null,
          revision: 0,
          iceCandidates: { ios: [], tv: [] },
        }),
      };
    }
    return {
      ok: true,
      status: 200,
      text: async () => JSON.stringify({ protocolVersion: '3.0' }),
    };
  };
  const api = createSenderApi({ fetchImpl });
  await api.getSession();
  assert.equal(calls[0].init.credentials, 'same-origin');
  assert.equal(calls[0].init.cache, 'no-store');
  assert.equal(calls[0].init.redirect, 'error');
  assert.equal(calls[0].init.headers['X-Masach-CSRF'], undefined);
  await api.createSession('device_room_1');
  assert.equal(calls[1].path, '/v1/devices/device_room_1/mirroring/sessions');
  assert.equal(calls[1].init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-0001');
  await api.getSignaling('device_room_1', 'session_1');
  assert.equal(calls[2].init.headers['X-Masach-CSRF'], undefined);
  assert.equal(calls[2].path, '/v1/devices/device_room_1/mirroring/sessions/session_1/signaling');
  await api.postOffer('device_room_1', 'session_1', makeSdp('offer'));
  assert.equal(calls[3].init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-0001');
  assert.deepEqual(JSON.parse(calls[3].init.body).type, 'offer');
  await api.postCandidate('device_room_1', 'session_1', makeCandidate());
  assert.equal(JSON.parse(calls[4].init.body).protocolVersion, '3.0');
  await api.probe('device_room_1', 'session_1', { type: 'mirroring.probe' });
  assert.equal(calls[5].path.endsWith('/probe'), true);
  assert.equal(calls[5].init.headers['X-Masach-CSRF'], 'synthetic-csrf-token-0001');
  for (const call of calls) {
    assert.equal(call.path.startsWith('/v1/'), true);
  }
  assert.throws(() => api.createSession('../evil'), SenderApiError);
  const failingApi = createSenderApi({
    fetchImpl: async () => ({
      ok: false,
      status: 409,
      text: async () => JSON.stringify({ error: { code: 'conflict' } }),
    }),
  });
  await assert.rejects(() => failingApi.getStatus('device_room_1', 'session_1'), (error) => {
    assert.equal(error.status, 409);
    assert.equal(error.code, 'conflict');
    return true;
  });
});

test('sender files keep privacy rules, local-only config and default local preview', async () => {
  const root = new URL('../', import.meta.url);
  const files = ['sender.html', 'sender.mjs', 'sender-core.mjs', 'sender-api.mjs'];
  const contents = await Promise.all(files.map((name) => readFile(new URL(name, root), 'utf8')));
  const [html, main, core, api] = contents;
  const source = contents.join('\n');

  const forbidden = [
    /\blocalStorage\b/,
    /\bsessionStorage\b/,
    /\bindexedDB\b/,
    /\bcaches\b/,
    /\bdocument\.cookie\b/,
    /\bMediaRecorder\b/,
    /\bgetUserMedia\b/,
    /\bnavigator\.sendBeacon\b/,
    /\bXMLHttpRequest\b/,
    /\bWebSocket\b/,
    /\bEventSource\b/,
    /\bconsole\./,
    /https?:\/\//,
    /\bstun:/i,
    /\bturn:/i,
    /audio\s*:\s*true/,
  ];
  for (const pattern of forbidden) {
    assert.equal(pattern.test(source), false, `forbidden pattern: ${pattern}`);
  }
  assert.equal(/\bfetch\s*\(/.test(main), false);
  assert.equal(/\bfetch\s*\(/.test(core), false);
  assert.match(api, /fetchImpl\(path, init\)/);
  assert.match(api, /credentials: 'same-origin'/);
  assert.match(core, /Object\.freeze\(\{ iceServers \}\)|iceServers = Object\.freeze\(\[\]\)/);
  assert.equal(/iceServers\s*:\s*\[[^\]]/.test(source), false);

  assert.match(html, /<html lang="he" dir="rtl">/);
  assert.match(html, /Content-Security-Policy/);
  assert.match(html, /connect-src 'self'/);
  assert.match(html, /id="send-consent"/);
  assert.match(html, /id="room-select"/);
  assert.match(html, /id="auth-button"/);
  assert.match(html, /id="create-session-button"/);
  assert.match(html, /id="start-send-button"/);
  assert.match(html, /id="stop-send-button"/);
  assert.match(html, /השידור פועל רק כשהדף פתוח/);
  assert.equal(/<script(?![^>]*src=)/.test(html), false);
  assert.equal(/https?:\/\//.test(html), false);
  // Live sender stays free of diagnostics, jargon and unavailable local links.
  for (const stale of [
    /sender-report/,
    /sender-cap-/,
    /preview-consent/,
    /preview-start/,
    /background\.html/,
    /roomId/,
    /WebRTC/,
    /signaling/i,
    /getDisplayMedia/,
    /RTCPeerConnection/,
  ]) {
    assert.equal(stale.test(html), false, `stale technical UI: ${stale}`);
  }
  assert.equal(/<a\s/.test(html), false);

  const displayCalls = [...main.matchAll(/getDisplayMedia\(\{\s*video: true,\s*audio: false,?\s*\}\)/g)];
  assert.ok(displayCalls.length >= 1);
  assert.equal((main.match(/getDisplayMedia\(/g) ?? []).length, displayCalls.length);
  assert.match(main, /new window\.RTCPeerConnection\(config\)/);

  const index = await readFile(new URL('index.html', root), 'utf8');
  const defaultMain = await readFile(new URL('main.mjs', root), 'utf8');
  assert.equal(/sender\.mjs/.test(index), false);
  assert.equal(/RTCPeerConnection/.test(index), false);
  assert.equal(/RTCPeerConnection/.test(defaultMain), false);
  assert.match(index, /connect-src 'none'/);
});


test('suspended timers cannot cause post-cutoff sends on tick, return, or late PC events', async () => {
  for (const scenario of ['tick', 'return', 'ice']) {
    FakePeerConnection.instances = [];
    FakePeerConnection.createOfferGate = null;
    const api = makeApi();
    const context = makeController(api);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const pc = await prepareActive(api, context, stream);
    assert.equal(context.controller.mediaAllowed, true, scenario);
    const callsBefore = api.calls.length;
    context.advance(AUTHORIZATION_TIMEOUT_MS + 1000);

    // Reading status after the local deadline passed must not mutate the guard
    // or invent fresh authorization.
    assert.equal(context.controller.mediaAllowed, false, scenario);
    assert.equal(context.controller.status, 'active', scenario);

    if (scenario === 'tick') {
      assert.equal(await context.controller.tick(), false);
    } else if (scenario === 'return') {
      assert.equal(await context.controller.handleForegroundReturn(), true);
    } else {
      pc.emitIce(makeCandidate('192.168.1.20', '51000'));
      await flushAsync();
    }

    assert.equal(context.controller.active, false, scenario);
    assert.equal(context.controller.status, 'stopped', scenario);
    assert.equal(context.controller.stopReason, 'authorization_timeout', scenario);
    assert.equal(api.calls.length, callsBefore, scenario);
    assert.equal(
      api.calls.some((call) => ['probe', 'getSignaling', 'postOffer', 'postCandidate']
        .includes(call[0]) && api.calls.indexOf(call) >= callsBefore),
      false,
      scenario,
    );
    assert.equal(videoTrack.stopped, 1, scenario);
    assert.equal(pc.closed, true, scenario);
    assert.equal(context.stoppedCapture, true, scenario);
    assert.equal(await context.controller.tick(), false, scenario);
    assert.equal(FakePeerConnection.instances.length, 1, scenario);
  }
});

test('fresh foreground return stops sending immediately without probing or polling', async () => {
  for (const method of ['handleBackground', 'handleForegroundReturn']) {
    FakePeerConnection.instances = [];
    const api = makeApi();
    const context = makeController(api);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const pc = await prepareActive(api, context, stream);
    const callsBefore = api.calls.length;
    context.advance(1000);

    const stopped = await context.controller[method]();
    assert.equal(stopped, true, method);
    assert.equal(context.controller.active, false, method);
    assert.equal(context.controller.status, 'stopped', method);
    assert.equal(context.controller.stopReason, 'foreground_only', method);
    const newCalls = api.calls.slice(callsBefore).map((call) => call[0]);
    assert.deepEqual(newCalls, ['stop'], method);
    assert.equal(context.controller.mediaAllowed, false, method);
    assert.equal(videoTrack.stopped, 1, method);
    assert.equal(pc.closed, true, method);
    assert.equal(context.stoppedCapture, true, method);
    assert.equal(videoTrack.listenerCount('ended'), 0, method);
    assert.equal(videoTrack.listenerCount('mute'), 0, method);
  }
});

test('late async start, probe and offer resolutions cannot send or revive after stop or cutoff', async () => {
  // Stop during consent must prevent start/probe/offer and must not throw.
  FakePeerConnection.instances = [];
  const consentGate = deferred();
  {
    const api = makeApi({ consent: () => consentGate.promise });
    const context = makeController(api);
    await preparePending(api, context);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const starting = context.controller.startSending(stream, {
      stopCapture: () => { context.stoppedCapture = true; },
    });
    await flushAsync();
    assert.equal(api.calls.some((call) => call[0] === 'consent'), true);
    assert.equal(context.controller.active, true);
    assert.equal(await context.controller.stop('user'), true);
    consentGate.resolve(makePayload({
      state: 'ready', tv: true, iosConsent: true, canStart: true,
    }));
    assert.equal(await starting, false);
    assert.equal(api.calls.some((call) => call[0] === 'start'), false);
    assert.equal(api.calls.some((call) => call[0] === 'probe'), false);
    assert.equal(api.calls.some((call) => call[0] === 'postOffer'), false);
    assert.equal(context.controller.active, false);
    assert.equal(context.controller.stopReason, 'user');
    assert.equal(videoTrack.stopped, 1);
    assert.equal(context.stoppedCapture, true);
    assert.equal(FakePeerConnection.instances.length, 0);
  }

  // Deadline expiry while the first probe is in flight must not create a PC
  // or send an offer even if the response says allowed.
  FakePeerConnection.instances = [];
  const probeGate = deferred();
  let probeFrame = null;
  {
    const api = makeApi({
      probe: async (_deviceId, _sessionId, frame) => {
        probeFrame = frame;
        return probeGate.promise;
      },
    });
    const context = makeController(api);
    await preparePending(api, context);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const starting = context.controller.startSending(stream, {
      stopCapture: () => { context.stoppedCapture = true; },
    });
    await flushAsync();
    assert.ok(probeFrame);
    context.advance(AUTHORIZATION_TIMEOUT_MS + 1000);
    probeGate.resolve(makeDecision(probeFrame));
    assert.equal(await starting, false);
    assert.equal(context.controller.active, false);
    assert.equal(context.controller.stopReason, 'authorization_timeout');
    assert.equal(api.calls.some((call) => call[0] === 'postOffer'), false);
    assert.equal(FakePeerConnection.instances.length, 0);
    assert.equal(videoTrack.stopped, 1);
    assert.equal(context.stoppedCapture, true);
  }

  // Deadline expiry while createOffer is pending must not post the offer.
  FakePeerConnection.instances = [];
  const offerGate = deferred();
  FakePeerConnection.createOfferGate = offerGate.promise;
  try {
    const api = makeApi();
    const context = makeController(api);
    await preparePending(api, context);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const starting = context.controller.startSending(stream, {
      stopCapture: () => { context.stoppedCapture = true; },
    });
    await flushAsync();
    await flushAsync();
    assert.equal(FakePeerConnection.instances.length, 1);
    assert.equal(api.calls.some((call) => call[0] === 'postOffer'), false);
    context.advance(AUTHORIZATION_TIMEOUT_MS + 1000);
    offerGate.resolve();
    assert.equal(await starting, false);
    assert.equal(api.calls.some((call) => call[0] === 'postOffer'), false);
    assert.equal(context.controller.stopReason, 'authorization_timeout');
    const pc = FakePeerConnection.instances.at(-1);
    assert.equal(pc.closed, true);
    assert.equal(videoTrack.stopped, 1);
    assert.equal(context.stoppedCapture, true);
  } finally {
    FakePeerConnection.createOfferGate = null;
  }

  // A stop while postOffer is in flight must not resume signaling after it resolves.
  FakePeerConnection.instances = [];
  const postOfferGate = deferred();
  {
    const api = makeApi({ postOffer: () => postOfferGate.promise });
    const context = makeController(api);
    await preparePending(api, context);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    let stopCaptureCalls = 0;
    const starting = context.controller.startSending(stream, {
      stopCapture: () => { stopCaptureCalls += 1; },
    });
    await flushAsync();
    await flushAsync();
    assert.equal(api.calls.some((call) => call[0] === 'postOffer'), true);
    assert.equal(await context.controller.stop('user'), true);
    const signalingCallsBefore = api.calls.filter((call) => call[0] === 'getSignaling').length;
    postOfferGate.resolve(api.state.signaling);
    assert.equal(await starting, false);
    assert.equal(
      api.calls.filter((call) => call[0] === 'getSignaling').length,
      signalingCallsBefore,
    );
    assert.equal(context.controller.active, false);
    assert.equal(context.controller.stopReason, 'user');
    assert.equal(videoTrack.stopped, 1);
    assert.equal(stopCaptureCalls, 1);
  }
});

test('late pending status response after stop is ignored instead of reviving status', async () => {
  const statusGate = deferred();
  const api = makeApi({ getStatus: () => statusGate.promise });
  const context = makeController(api);
  await context.controller.authenticate();
  await context.controller.setSendConsent(true);
  assert.equal(await context.controller.requestSendSession('device_room_1'), true);
  const refreshing = context.controller.refreshPending();
  await flushAsync();
  assert.equal(api.calls.some((call) => call[0] === 'getStatus'), true);
  assert.equal(await context.controller.stop('user'), true);
  assert.equal(context.controller.pending, null);
  assert.equal(context.controller.status, 'stopped');
  assert.equal(context.controller.stopReason, 'user');
  const eventsBefore = context.events.length;
  statusGate.resolve(makePayload({
    state: 'active', tv: true, iosConsent: true, active: true,
  }));
  assert.equal(await refreshing, false);
  assert.equal(context.controller.pending, null);
  assert.equal(context.controller.status, 'stopped');
  assert.equal(context.controller.stopReason, 'user');
  assert.equal(context.events.length, eventsBefore);
  assert.equal(context.events.some((event) => event.type === 'pending_update'), false);
});

test('muted or ended capture stops active sending, rejects starts, and clears listeners', async () => {
  // Track mute event while active.
  FakePeerConnection.instances = [];
  {
    const api = makeApi();
    const context = makeController(api);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const pc = await prepareActive(api, context, stream);
    videoTrack.muted = true;
    videoTrack.dispatch('mute');
    await flushAsync();
    assert.equal(context.controller.active, false);
    assert.equal(context.controller.status, 'stopped');
    assert.equal(context.controller.stopReason, 'capture_muted');
    assert.equal(api.calls.some((call) => call[0] === 'stop'), true);
    assert.equal(videoTrack.stopped, 1);
    assert.equal(videoTrack.listenerCount('mute'), 0);
    assert.equal(videoTrack.listenerCount('ended'), 0);
    assert.equal(pc.closed, true);
    assert.equal(context.stoppedCapture, true);
  }

  // readyState=ended or muted property observed on the next local tick.
  for (const scenario of ['ended-state', 'muted-property']) {
    FakePeerConnection.instances = [];
    const api = makeApi();
    const context = makeController(api);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    const pc = await prepareActive(api, context, stream);
    if (scenario === 'ended-state') {
      videoTrack.readyState = 'ended';
    } else {
      videoTrack.muted = true;
    }
    context.advance(250);
    assert.equal(await context.controller.tick(), false, scenario);
    assert.equal(context.controller.active, false, scenario);
    assert.equal(
      context.controller.stopReason,
      scenario === 'ended-state' ? 'permission_revoked' : 'capture_muted',
      scenario,
    );
    const teardown = scenario === 'ended-state' ? 'permissionRevoked' : 'stop';
    assert.equal(api.calls.some((call) => call[0] === teardown), true, scenario);
    assert.equal(videoTrack.stopped, 1, scenario);
    assert.equal(pc.closed, true, scenario);
  }

  // Starting with already ended or muted capture fails closed before consent/start.
  for (const scenario of ['ended', 'muted']) {
    FakePeerConnection.instances = [];
    const api = makeApi();
    const context = makeController(api);
    await preparePending(api, context);
    const videoTrack = makeTrack('video');
    if (scenario === 'ended') {
      videoTrack.readyState = 'ended';
    } else {
      videoTrack.muted = true;
    }
    const stream = makeStream([videoTrack], []);
    let stopCaptureCalls = 0;
    const started = await context.controller.startSending(stream, {
      stopCapture: () => { stopCaptureCalls += 1; },
    });
    assert.equal(started, false, scenario);
    assert.equal(context.controller.active, false, scenario);
    assert.equal(context.controller.status, 'stopped', scenario);
    assert.equal(
      context.controller.stopReason,
      scenario === 'ended' ? 'permission_revoked' : 'capture_muted',
      scenario,
    );
    assert.equal(videoTrack.stopped, 1, scenario);
    assert.equal(stopCaptureCalls, 1, scenario);
    assert.equal(api.calls.some((call) => call[0] === 'consent'), false, scenario);
    assert.equal(api.calls.some((call) => call[0] === 'start'), false, scenario);
    assert.equal(api.calls.some((call) => call[0] === 'probe'), false, scenario);
    assert.equal(FakePeerConnection.instances.length, 0, scenario);
  }

  // Capture that dies while consent is in flight must stop before start/probe.
  for (const scenario of ['ended-during-consent', 'muted-during-consent']) {
    FakePeerConnection.instances = [];
    const consentGate = deferred();
    const api = makeApi({ consent: () => consentGate.promise });
    const context = makeController(api);
    await preparePending(api, context);
    const videoTrack = makeTrack('video');
    const stream = makeStream([videoTrack], []);
    let stopCaptureCalls = 0;
    const starting = context.controller.startSending(stream, {
      stopCapture: () => { stopCaptureCalls += 1; },
    });
    await flushAsync();
    if (scenario === 'ended-during-consent') {
      videoTrack.readyState = 'ended';
    } else {
      videoTrack.muted = true;
    }
    consentGate.resolve(makePayload({
      state: 'ready', tv: true, iosConsent: true, canStart: true,
    }));
    assert.equal(await starting, false, scenario);
    assert.equal(context.controller.active, false, scenario);
    assert.equal(
      context.controller.stopReason,
      scenario === 'ended-during-consent' ? 'permission_revoked' : 'capture_muted',
      scenario,
    );
    assert.equal(api.calls.some((call) => call[0] === 'start'), false, scenario);
    assert.equal(api.calls.some((call) => call[0] === 'probe'), false, scenario);
    assert.equal(api.calls.some((call) => call[0] === 'postOffer'), false, scenario);
    assert.equal(videoTrack.stopped, 1, scenario);
    assert.equal(stopCaptureCalls, 1, scenario);
    assert.equal(FakePeerConnection.instances.length, 0, scenario);
  }
});

test('capture classifier distinguishes live, paused/muted and true ended states', () => {
  assert.equal(classifyCaptureTrack(null), 'missing');
  assert.equal(classifyCaptureTrack({ readyState: 'live', enabled: true, muted: false }), 'live');
  assert.equal(classifyCaptureTrack({ readyState: 'live', enabled: false, muted: false }), 'muted');
  assert.equal(classifyCaptureTrack({ readyState: 'live', enabled: true, muted: true }), 'muted');
  assert.equal(classifyCaptureTrack({ readyState: 'ended', enabled: true, muted: false }), 'ended');
});

test('stop status is immediate and a late teardown response cannot overwrite a new pending session', async () => {
  FakePeerConnection.instances = [];
  const stopGate = deferred();
  const api = makeApi({ stop: () => stopGate.promise });
  const context = makeController(api);
  const videoTrack = makeTrack('video');
  const stream = makeStream([videoTrack], []);
  await prepareActive(api, context, stream);
  const stopping = context.controller.stop('user');
  assert.equal(context.controller.active, false);
  assert.equal(context.controller.status, 'stopped');
  assert.equal(context.controller.stopReason, 'user');
  assert.equal(context.events.at(-1).type, 'stopped');
  assert.equal(await context.controller.requestSendSession('device_room_1'), true);
  assert.equal(context.controller.status, 'pending_approval');
  stopGate.resolve(makePayload({ state: 'stopped', stopReason: 'stopped_by_ios' }));
  assert.equal(await stopping, true);
  assert.equal(context.controller.pending?.sessionId, 'session_1');
  assert.equal(context.controller.status, 'pending_approval');
  assert.equal(context.controller.stopReason, null);
});

test('sender UI handles foreground-only fallback, muted/ended capture and explicit Hebrew retry guidance', async () => {
  const root = new URL('../', import.meta.url);
  const [html, main, core, api] = await Promise.all(
    ['sender.html', 'sender.mjs', 'sender-core.mjs', 'sender-api.mjs']
      .map((name) => readFile(new URL(name, root), 'utf8')),
  );
  const source = [html, main, core, api].join('\n');

  // Foreground-only behavior is explicit and does not use background workarounds.
  assert.match(main, /visibilitychange/);
  assert.match(main, /handleBackground/);
  assert.match(main, /handleForegroundReturn/);
  assert.match(main, /getDisplayMedia\(\{\s*video: true,\s*audio: false,?\s*\}\)/);
  assert.match(html, /id="send-consent"/);
  assert.match(html, /id="start-send-button"/);
  assert.match(html, /id="stop-send-button"/);
  assert.match(html, /השידור פועל רק כשהדף פתוח/);
  assert.match(main, /לסיבוב התמונה/);
  assert.match(main, /ימינה או שמאלה/);
  assert.equal(/id="preview-resume"/.test(html), false);
  assert.equal(/preview-resume/.test(main), false);
  assert.equal(
    /\bwakeLock\b|\bAudioContext\b|\bmediaSession\b|\bserviceWorker\b|\bSharedWorker\b|\bnew\s+Worker\b/i
      .test(source),
    false,
  );

  const requiredGuidance = [
    'authorization_timeout',
    'foreground_only',
    'capture_muted',
    'permission_revoked',
    'media_disconnected',
    'user',
  ];
  for (const reason of requiredGuidance) {
    const text = senderReasonText(reason);
    assert.match(text, /אין חידוש אוטומטי/, reason);
    assert.match(text, /לנסות שוב/, reason);
    assert.equal(/WebRTC|signaling|getDisplayMedia|RTCPeerConnection|muted/i.test(text), false, reason);
  }
  assert.match(senderReasonText('foreground_only'), /חזית/);
  assert.match(senderReasonText('foreground_only'), /ברקע/);
  assert.match(senderReasonText('capture_muted'), /הושתקה|מושתק/);
  assert.equal(
    SENDER_LIMITATIONS.some((line) => /חזית/.test(line) && /ברקע/.test(line)),
    true,
  );
});
