import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import {
  CaptureController,
  describeCaptureError,
  describeDisplaySurface,
  detectDisplayCapabilities,
  readAudioReport,
  readVideoTrackReport,
  stopStreamTracks,
  summarizeStream,
} from '../core.mjs';

function makeTrack(kind, settings = {}) {
  const listeners = new Map();
  const track = {
    kind,
    readyState: 'live',
    enabled: true,
    muted: false,
    stopCalls: 0,
    getSettings() {
      return { ...settings };
    },
    addEventListener(type, listener) {
      if (!listeners.has(type)) {
        listeners.set(type, new Set());
      }
      listeners.get(type).add(listener);
    },
    removeEventListener(type, listener) {
      listeners.get(type)?.delete(listener);
    },
    listenerCount(type) {
      return listeners.get(type)?.size ?? 0;
    },
    dispatch(type) {
      for (const listener of [...(listeners.get(type) ?? [])]) {
        listener({ type });
      }
    },
    stop() {
      this.stopCalls += 1;
      this.readyState = 'ended';
    },
  };
  return track;
}

function makeStream(videoTracks = [], audioTracks = []) {
  const tracks = [...videoTracks, ...audioTracks];
  return {
    getTracks: () => tracks,
    getVideoTracks: () => videoTracks,
    getAudioTracks: () => audioTracks,
  };
}

function makeVideo({ videoWidth = 0, videoHeight = 0 } = {}) {
  const listeners = new Map();
  return {
    srcObject: null,
    muted: false,
    playsInline: false,
    hidden: false,
    videoWidth,
    videoHeight,
    playCalls: 0,
    pauseCalls: 0,
    loadCalls: 0,
    removedAttributes: [],
    addEventListener(type, listener) {
      if (!listeners.has(type)) {
        listeners.set(type, new Set());
      }
      listeners.get(type).add(listener);
    },
    removeEventListener(type, listener) {
      listeners.get(type)?.delete(listener);
    },
    listenerCount(type) {
      return listeners.get(type)?.size ?? 0;
    },
    dispatch(type) {
      for (const listener of [...(listeners.get(type) ?? [])]) {
        listener({ type });
      }
    },
    play() {
      this.playCalls += 1;
      return Promise.resolve();
    },
    pause() {
      this.pauseCalls += 1;
    },
    load() {
      this.loadCalls += 1;
    },
    removeAttribute(name) {
      this.removedAttributes.push(name);
    },
  };
}

test('feature detection requires both a secure context and getDisplayMedia', () => {
  const getDisplayMedia = () => {};
  assert.deepEqual(
    detectDisplayCapabilities({
      isSecureContext: true,
      navigator: { mediaDevices: { getDisplayMedia } },
    }),
    {
      secureContext: true,
      hasMediaDevices: true,
      hasGetDisplayMedia: true,
      supported: true,
    },
  );
  assert.equal(
    detectDisplayCapabilities({
      isSecureContext: false,
      navigator: { mediaDevices: { getDisplayMedia } },
    }).supported,
    false,
  );
  assert.equal(
    detectDisplayCapabilities({
      isSecureContext: true,
      navigator: { mediaDevices: {} },
    }).supported,
    false,
  );
  assert.equal(detectDisplayCapabilities({}).supported, false);
});

test('displaySurface is reported conservatively and never inferred', () => {
  const missing = describeDisplaySurface(undefined);
  assert.equal(missing.reported, false);
  assert.equal(missing.value, null);
  assert.match(missing.label, /לא דווח/);

  const monitor = describeDisplaySurface('monitor');
  assert.equal(monitor.reported, true);
  assert.equal(monitor.value, 'monitor');
  assert.match(monitor.label, /monitor/);
  assert.match(monitor.note, /אינה הוכחה/);

  const unknown = describeDisplaySurface('virtual-camera');
  assert.equal(unknown.value, 'virtual-camera');
  assert.match(unknown.label, /virtual-camera/);
});

test('dimensions prefer track.getSettings and fall back only to video metadata', () => {
  const fromSettings = readVideoTrackReport(
    makeTrack('video', {
      width: 1170,
      height: 2532,
      displaySurface: 'monitor',
      frameRate: 30,
    }),
    makeVideo({ videoWidth: 640, videoHeight: 480 }),
  );
  assert.equal(fromSettings.width, 1170);
  assert.equal(fromSettings.height, 2532);
  assert.equal(fromSettings.dimensionSource, 'track.getSettings()');
  assert.equal(fromSettings.displaySurface.value, 'monitor');
  assert.equal(fromSettings.frameRate, 30);

  const fromMetadata = readVideoTrackReport(
    makeTrack('video', {}),
    makeVideo({ videoWidth: 1290, videoHeight: 2796 }),
  );
  assert.equal(fromMetadata.width, 1290);
  assert.equal(fromMetadata.height, 2796);
  assert.equal(fromMetadata.dimensionSource, 'video metadata');
  assert.equal(fromMetadata.displaySurface.reported, false);
  assert.equal(fromMetadata.frameRate, null);

  const unavailable = readVideoTrackReport(
    makeTrack('video', { width: 0, height: -1, frameRate: Number.NaN }),
    makeVideo({ videoWidth: 0, videoHeight: 100 }),
  );
  assert.equal(unavailable.width, null);
  assert.equal(unavailable.height, null);
  assert.equal(unavailable.dimensionSource, 'unavailable');
  assert.equal(unavailable.frameRate, null);
});

test('audio is never requested and unexpected audio tracks are counted honestly', () => {
  const noAudio = readAudioReport(makeStream([makeTrack('video')], []));
  assert.equal(noAudio.requested, false);
  assert.equal(noAudio.trackCount, 0);
  assert.equal(noAudio.state, 'none');
  assert.match(noAudio.note, /audio:false/);

  const unexpected = readAudioReport(
    makeStream([makeTrack('video')], [makeTrack('audio'), makeTrack('audio')]),
  );
  assert.equal(unexpected.requested, false);
  assert.equal(unexpected.trackCount, 2);
  assert.equal(unexpected.state, 'present');
  assert.match(unexpected.label, /2/);
});

test('summarizeStream handles missing video tracks without inventing values', () => {
  const audioOnly = summarizeStream(makeStream([], [makeTrack('audio')]));
  assert.equal(audioOnly.hasVideo, false);
  assert.equal(audioOnly.videoTrackCount, 0);
  assert.equal(audioOnly.video, null);
  assert.equal(audioOnly.audio.trackCount, 1);

  const stream = makeStream(
    [makeTrack('video', { width: 390, height: 844, displaySurface: 'browser' })],
    [],
  );
  const report = summarizeStream(stream, makeVideo());
  assert.equal(report.hasVideo, true);
  assert.equal(report.video.displaySurface.value, 'browser');
  assert.equal(report.video.displaySurface.label.includes('browser'), true);
});

test('stopStreamTracks attempts every track even if one stop throws', () => {
  const first = makeTrack('video');
  const failing = makeTrack('audio');
  failing.stop = () => {
    throw new Error('stop failed');
  };
  const last = makeTrack('audio');
  const stream = makeStream([first], [failing, last]);

  assert.equal(stopStreamTracks(stream), 2);
  assert.equal(first.stopCalls, 1);
  assert.equal(last.stopCalls, 1);
});

test('controller attaches local preview and manual stop clears everything once', () => {
  const video = makeVideo();
  const videoTrack = makeTrack('video', {
    width: 390,
    height: 844,
    displaySurface: 'monitor',
  });
  const audioTrack = makeTrack('audio');
  const stream = makeStream([videoTrack], [audioTrack]);
  const events = [];
  const controller = new CaptureController({
    video,
    onChange: (event) => events.push(event),
  });

  const report = controller.attach(stream);
  assert.equal(controller.active, true);
  assert.equal(video.muted, true);
  assert.equal(video.playsInline, true);
  assert.equal(video.srcObject, stream);
  assert.equal(video.playCalls, 1);
  assert.equal(report.video.displaySurface.value, 'monitor');
  assert.equal(videoTrack.listenerCount('ended'), 1);
  assert.equal(audioTrack.listenerCount('ended'), 1);
  assert.equal(video.listenerCount('loadedmetadata'), 1);
  assert.equal(events.at(-1).reason, 'active');

  const eventCountBeforeStop = events.length;
  assert.equal(controller.stop('user'), true);
  assert.equal(controller.active, false);
  assert.equal(videoTrack.stopCalls, 1);
  assert.equal(audioTrack.stopCalls, 1);
  assert.equal(video.srcObject, null);
  assert.equal(video.pauseCalls, 1);
  assert.equal(video.loadCalls, 1);
  assert.equal(videoTrack.listenerCount('ended'), 0);
  assert.equal(audioTrack.listenerCount('ended'), 0);
  assert.equal(video.listenerCount('loadedmetadata'), 0);
  assert.equal(events.length, eventCountBeforeStop + 1);
  assert.equal(events.at(-1).reason, 'stopped');
  assert.equal(events.at(-1).state, 'stopped');

  assert.equal(controller.stop('user'), false);
  assert.equal(events.length, eventCountBeforeStop + 1);
  assert.equal(videoTrack.stopCalls, 1);
});

test('ended track triggers full cleanup for every track and clears preview', () => {
  const video = makeVideo();
  const videoTrack = makeTrack('video', { width: 390, height: 844 });
  const audioTrack = makeTrack('audio');
  const stream = makeStream([videoTrack], [audioTrack]);
  const events = [];
  const controller = new CaptureController({
    video,
    onChange: (event) => events.push(event),
  });

  controller.attach(stream);
  videoTrack.dispatch('ended');

  assert.equal(controller.active, false);
  assert.equal(controller.state, 'ended');
  assert.equal(videoTrack.stopCalls, 1);
  assert.equal(audioTrack.stopCalls, 1);
  assert.equal(video.srcObject, null);
  assert.equal(videoTrack.listenerCount('ended'), 0);
  assert.equal(audioTrack.listenerCount('ended'), 0);

  const endedEvents = events.filter((event) => event.reason === 'track-ended');
  assert.equal(endedEvents.length, 1);
  assert.equal(endedEvents[0].active, false);
  assert.equal(endedEvents[0].state, 'ended');

  // אירוע ended מאוחר מרצועה שנייה לא אמור להפעיל ניקוי נוסף.
  audioTrack.dispatch('ended');
  assert.equal(events.filter((event) => event.reason === 'track-ended').length, 1);
});

test('metadata events refresh dimensions from the preview element', () => {
  const video = makeVideo();
  const videoTrack = makeTrack('video', {});
  const stream = makeStream([videoTrack], []);
  const events = [];
  const controller = new CaptureController({
    video,
    onChange: (event) => events.push(event),
  });

  controller.attach(stream);
  video.videoWidth = 1290;
  video.videoHeight = 2796;
  video.dispatch('loadedmetadata');

  const metadataEvent = events.at(-1);
  assert.equal(metadataEvent.reason, 'metadata');
  assert.equal(metadataEvent.report.video.width, 1290);
  assert.equal(metadataEvent.report.video.height, 2796);
  assert.equal(metadataEvent.report.video.dimensionSource, 'video metadata');
});

test('a stream without video tracks is rejected and its tracks are stopped', () => {
  const video = makeVideo();
  const audioTrack = makeTrack('audio');
  const stream = makeStream([], [audioTrack]);
  const events = [];
  const controller = new CaptureController({
    video,
    onChange: (event) => events.push(event),
  });

  assert.throws(() => controller.attach(stream), /רצועת וידאו/);
  assert.equal(controller.active, false);
  assert.equal(audioTrack.stopCalls, 1);
  assert.equal(video.srcObject, null);
  assert.equal(events.length, 0);
});

test('capture errors are mapped to concise truthful messages', () => {
  assert.match(
    describeCaptureError({ name: 'NotAllowedError' }),
    /נדחתה או שבוטלה/,
  );
  assert.match(describeCaptureError({ name: 'NotFoundError' }), /מקור שיתוף/);
  assert.match(describeCaptureError({ name: 'InvalidStateError' }), /לחיצה תקפה/);
  assert.match(describeCaptureError({ name: 'SecurityError' }), /SecurityError/);
  assert.equal(describeCaptureError(null), 'הבקשה נכשלה.');
});

test('page files have no storage, telemetry, external resources or camera/mic calls', async () => {
  const files = ['index.html', 'main.mjs', 'core.mjs', 'styles.css'];
  const contents = await Promise.all(
    files.map((name) =>
      readFile(new URL(`../${name}`, import.meta.url), 'utf8'),
    ),
  );
  const source = contents.join('\n');

  const forbidden = [
    /\blocalStorage\b/,
    /\bsessionStorage\b/,
    /\bindexedDB\b/,
    /\bcaches\b/,
    /\bdocument\.cookie\b/,
    /\bfetch\s*\(/,
    /\bXMLHttpRequest\b/,
    /\bnavigator\.sendBeacon\b/,
    /\bWebSocket\b/,
    /\bEventSource\b/,
    /\bRTCPeerConnection\b/,
    /\bMediaRecorder\b/,
    /\bgetUserMedia\b/,
    /https?:\/\//,
  ];
  for (const pattern of forbidden) {
    assert.equal(pattern.test(source), false, `forbidden pattern: ${pattern}`);
  }

  const html = contents[0];
  assert.match(html, /<html lang="he" dir="rtl">/);
  assert.match(html, /<meta http-equiv="Content-Security-Policy"/);
  assert.match(html, /default-src 'none'/);
  assert.match(html, /connect-src 'none'/);
  assert.match(html, /<input type="checkbox" id="consent">/);
  assert.match(html, /id="stop-button"/);
  assert.match(html, /<video[^>]*playsinline[^>]*muted/);
  assert.equal(/<script(?![^>]*src=)/.test(html), false);

  const main = contents[1];
  assert.equal((main.match(/getDisplayMedia\(/g) ?? []).length, 1);
  assert.match(main, /getDisplayMedia\(\{\s*video: true,\s*audio: false,?\s*\}\)/);
  assert.match(main, /addEventListener\('click', beginRequest\)/);
});

import { previewFrames, resumePreview } from '../core.mjs';

test('return only resumes an existing paused live preview', async () => {
  const live = { readyState: 'live', enabled: true };
  let calls = 0;
  const video = { paused: true, play() { calls++; this.paused = false; } };
  assert.equal(await resumePreview(video, { ...live, readyState: 'ended' }), 'ended');
  assert.equal(await resumePreview(video, { ...live, muted: true }), 'muted');
  assert.equal(await resumePreview(video, live), 'resumed');
  assert.equal(await resumePreview(video, live), 'running');
  assert.equal(calls, 1);
  assert.equal(await resumePreview({ paused: true, play: async () => { throw Error(); } }, live), 'blocked');
});

test('missing preview counters are distinct from zero', () => {
  assert.equal(previewFrames({}), null);
  assert.equal(previewFrames({ webkitDecodedFrameCount: 0 }), 0);
  assert.equal(previewFrames({ getVideoPlaybackQuality: () => ({ totalVideoFrames: 24 }) }), 24);
});
