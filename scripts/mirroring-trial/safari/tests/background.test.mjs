import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import {
  BACKGROUND_LIMITATIONS,
  BACKGROUND_STATUS_LABELS,
  BackgroundDiagnostics,
  detectBackgroundCapabilities,
  formatBackgroundEvent,
  readObservedTrack,
} from '../background-core.mjs';

function makeClock(start = 0) {
  let now = start;
  const clock = () => now;
  clock.advance = (ms) => {
    now += ms;
    return now;
  };
  clock.set = (ms) => {
    now = ms;
    return now;
  };
  return clock;
}

function liveSnapshot(extra = {}) {
  return {
    state: 'live',
    readyState: 'live',
    muted: false,
    enabled: true,
    displaySurface: null,
    displaySurfaceReported: false,
    ...extra,
  };
}

function startedController({ clock, frameCounterSupported = true, ...options } = {}) {
  const tickClock = clock ?? makeClock(1000);
  const diagnostics = new BackgroundDiagnostics({
    supported: true,
    clock: tickClock,
    ...options,
  });
  assert.equal(diagnostics.start({
    visibility: 'visible',
    frameCounterSupported,
  }), true);
  const info = diagnostics.recordStreamInfo({
    videoCount: 1,
    audioCount: 0,
    snapshot: liveSnapshot(),
  });
  assert.equal(info.ok, true);
  return { diagnostics, clock: tickClock };
}

test('unsupported and unknown are distinct from stopped and hidden is never capture proof', () => {
  const unsupported = new BackgroundDiagnostics({ supported: false, clock: () => 0 });
  const unsupportedSummary = unsupported.getSummary();
  assert.equal(unsupportedSummary.status, 'unsupported');
  assert.match(unsupportedSummary.statusLabel, /לא נתמך/);
  assert.match(unsupportedSummary.statusLabel, /אינה עצירה/);
  assert.equal(unsupportedSummary.active, false);
  assert.equal(unsupported.start(), false);
  assert.equal(BACKGROUND_STATUS_LABELS.unsupported, unsupportedSummary.statusLabel);

  assert.deepEqual(
    detectBackgroundCapabilities({
      isSecureContext: true,
      navigator: { mediaDevices: { getDisplayMedia() {} } },
    }),
    {
      secureContext: true,
      hasMediaDevices: true,
      hasGetDisplayMedia: true,
      supported: true,
    },
  );
  assert.equal(detectBackgroundCapabilities({ isSecureContext: false }).supported, false);

  const unknownTrack = readObservedTrack({ readyState: 'weird' });
  assert.equal(unknownTrack.state, 'unknown');
  const notStarted = new BackgroundDiagnostics({ supported: true, clock: () => 0 });
  assert.equal(notStarted.getSummary().status, 'not_started');
  assert.equal(notStarted.getSummary().active, false);
  const { diagnostics, clock } = startedController();
  diagnostics.recordTrackSnapshot(unknownTrack);
  const unknownSummary = diagnostics.getSummary();
  assert.equal(unknownSummary.status, 'track_unknown');
  assert.match(unknownSummary.statusLabel, /אינו מדווח או אינו מוכר/);
  assert.notEqual(unknownSummary.status, 'stopped_by_user');
  assert.notEqual(unknownSummary.status, 'unsupported');

  diagnostics.recordTrackSnapshot(liveSnapshot());
  assert.equal(diagnostics.getSummary().status, 'active');
  clock.advance(2000);
  diagnostics.recordTick();
  diagnostics.recordVisibility('hidden', clock());
  const hidden = diagnostics.getSummary();
  assert.equal(hidden.status, 'hidden_unverified');
  assert.equal(hidden.active, true);
  assert.equal(hidden.background.verdict, 'unknown');
  assert.match(hidden.background.verdictLabel, /אינו ידוע/);
  assert.equal(hidden.background.captureProof, false);
  assert.equal(hidden.background.lockDetection, 'not_available');
  assert.match(hidden.statusLabel, /אינו ידוע/);
  assert.match(hidden.statusLabel, /אין לקבוע/);

  diagnostics.recordFrame(clock());
  diagnostics.recordVisibility('visible', clock());
  const returned = diagnostics.getSummary();
  assert.equal(returned.status, 'active');
  assert.equal(returned.background.verdict, 'unknown');
  assert.equal(returned.background.framesWhileHidden, 1);
  assert.equal(returned.background.captureProof, false);
  assert.match(returned.background.verdictLabel, /אין אישור שהלכידה נמשכה/);
});

test('mute, unmute, ended and hidden timestamps and aggregates are recorded honestly', () => {
  const { diagnostics, clock } = startedController();
  diagnostics.recordVisibility('hidden', clock());
  clock.advance(1000);
  diagnostics.recordTrackSnapshot({
    state: 'muted',
    readyState: 'live',
    muted: true,
    enabled: true,
    displaySurface: 'monitor',
    displaySurfaceReported: true,
  });
  let summary = diagnostics.getSummary();
  assert.equal(summary.status, 'muted');
  assert.equal(summary.track.muteEvents, 1);
  assert.equal(summary.background.mutedWhileHidden, 1);
  assert.equal(summary.background.verdict, 'muted_observed');
  assert.equal(summary.track.displaySurface, 'monitor');
  assert.equal(summary.track.displaySurfaceReported, true);

  clock.advance(500);
  diagnostics.recordTrackSnapshot(liveSnapshot());
  summary = diagnostics.getSummary();
  assert.equal(summary.status, 'hidden_unverified');
  assert.equal(summary.track.unmuteEvents, 1);
  assert.equal(summary.track.muteEvents, 1);

  clock.advance(500);
  diagnostics.recordVisibility('visible', clock());
  summary = diagnostics.getSummary();
  assert.equal(summary.status, 'active');
  assert.equal(summary.visibility.hiddenEvents, 1);
  assert.equal(summary.visibility.visibleEvents, 1);
  assert.equal(summary.visibility.totalHiddenMs, 2000);
  assert.equal(summary.background.verdict, 'muted_observed');

  diagnostics.recordVisibility('hidden', clock());
  clock.advance(1000);
  diagnostics.recordTrackSnapshot({
    state: 'ended',
    readyState: 'ended',
    muted: false,
    enabled: true,
  });
  summary = diagnostics.getSummary();
  assert.equal(summary.status, 'ended');
  assert.equal(summary.active, false);
  assert.equal(summary.track.endedEvents, 1);
  assert.equal(summary.background.endedWhileHidden, 1);
  assert.equal(summary.background.verdict, 'ended_observed');
  assert.match(summary.background.verdictLabel, /נעצרה/);
  assert.equal(diagnostics.stop('user'), false);
  const types = summary.timeline.map((event) => event.type);
  assert.deepEqual(types, [
    'start',
    'stream_info',
    'visibility_hidden',
    'track_mute',
    'track_unmute',
    'visibility_visible',
    'visibility_hidden',
    'track_ended',
  ]);
  for (let index = 1; index < summary.timeline.length; index += 1) {
    assert.ok(summary.timeline[index].atMs >= summary.timeline[index - 1].atMs);
  }
  assert.match(formatBackgroundEvent(summary.timeline.at(-1)), /^\+3\.0s · track_ended/);
});

test('unexpected audio, missing video, initial ended and manual stop have distinct stopped states', () => {
  const clock = makeClock(0);
  const audioDiag = new BackgroundDiagnostics({ supported: true, clock });
  audioDiag.start({ visibility: 'visible' });
  const audioInfo = audioDiag.recordStreamInfo({
    videoCount: 1,
    audioCount: 1,
    snapshot: liveSnapshot(),
  });
  assert.deepEqual(audioInfo, { ok: false, reason: 'unexpected_audio' });
  audioDiag.stop('unexpected_audio');
  assert.equal(audioDiag.getSummary().status, 'stopped_unexpected_audio');
  assert.equal(audioDiag.getSummary().track.unexpectedAudio, true);
  assert.equal(audioDiag.getSummary().active, false);

  const noVideoDiag = new BackgroundDiagnostics({ supported: true, clock });
  noVideoDiag.start({ visibility: 'visible' });
  assert.deepEqual(
    noVideoDiag.recordStreamInfo({ videoCount: 2, audioCount: 0 }),
    { ok: false, reason: 'no_video' },
  );
  noVideoDiag.stop('no_video');
  assert.equal(noVideoDiag.getSummary().status, 'stopped_no_video');

  const endedDiag = new BackgroundDiagnostics({ supported: true, clock });
  endedDiag.start({ visibility: 'visible' });
  const endedInfo = endedDiag.recordStreamInfo({
    videoCount: 1,
    audioCount: 0,
    snapshot: { state: 'ended', readyState: 'ended', muted: false, enabled: true },
  });
  assert.deepEqual(endedInfo, { ok: false, reason: 'track_ended' });
  assert.equal(endedDiag.getSummary().status, 'ended');
  assert.equal(endedDiag.getSummary().track.endedEvents, 1);

  const userDiag = new BackgroundDiagnostics({ supported: true, clock });
  userDiag.start({ visibility: 'visible' });
  userDiag.recordStreamInfo({ videoCount: 1, audioCount: 0, snapshot: liveSnapshot() });
  assert.equal(userDiag.stop('user'), true);
  const userSummary = userDiag.getSummary();
  assert.equal(userSummary.status, 'stopped_by_user');
  assert.match(userSummary.statusLabel, /בלחיצה מפורשת/);
  assert.equal(userSummary.active, false);
  assert.equal(userSummary.autoRestart, false);
  assert.equal(userSummary.localOnly, true);
  assert.equal(userSummary.transmitted, false);
  assert.equal(userSummary.stored, false);
  assert.equal(userSummary.savedPixels, false);
  assert.equal(userSummary.audioRequested, false);
});

test('timer suspension gaps and lifecycle events are observations, not lock detection', () => {
  const clock = makeClock(0);
  const { diagnostics } = startedController({ clock, suspensionGapMs: 2500 });
  assert.equal(diagnostics.recordTick(clock()), true);
  let summary = diagnostics.getSummary();
  assert.equal(summary.suspension.tickCount, 1);
  assert.equal(summary.suspension.verdict, 'not_measured');

  clock.set(1000);
  diagnostics.recordTick(clock());
  summary = diagnostics.getSummary();
  assert.equal(summary.suspension.tickCount, 2);
  assert.equal(summary.suspension.gapEvents, 0);
  assert.equal(summary.suspension.maxGapMs, 1000);
  assert.equal(summary.suspension.verdict, 'no_gap_observed');
  assert.match(summary.suspension.verdictLabel, /אין להסיק/);

  clock.set(5000);
  diagnostics.recordTick(clock());
  summary = diagnostics.getSummary();
  assert.equal(summary.suspension.gapEvents, 1);
  assert.equal(summary.suspension.maxGapMs, 4000);
  assert.equal(summary.suspension.lastGapAtMs, 5000);
  assert.equal(summary.suspension.verdict, 'gap_observed');
  assert.match(summary.suspension.verdictLabel, /אינו מוכיח נעילה/);
  assert.equal(summary.suspension.lockDetection, 'not_available');

  diagnostics.recordPageLifecycle('freeze', clock());
  diagnostics.recordPageLifecycle('resume', clock());
  diagnostics.recordPageLifecycle('pagehide', clock());
  diagnostics.recordPageLifecycle('pageshow', clock());
  assert.equal(diagnostics.recordPageLifecycle('lock', clock()), false);
  summary = diagnostics.getSummary();
  assert.deepEqual(summary.suspension.lifecycle, {
    freeze: 1,
    resume: 1,
    pagehide: 1,
    pageshow: 1,
  });
  assert.equal(summary.suspension.lifecycleObserved, true);
  assert.match(summary.suspension.lifecycleLabel, /אינם מזהים נעילה/);
  const lifecycleEvents = summary.timeline.filter((event) => event.type.startsWith('lifecycle_'));
  assert.equal(lifecycleEvents.length, 4);
});

test('frame counting distinguishes unsupported measurement from zero and bounds the timeline', () => {
  const clock = makeClock(0);
  const noCounter = startedController({ clock, frameCounterSupported: false }).diagnostics;
  assert.equal(noCounter.recordFrame(clock()), false);
  let summary = noCounter.getSummary();
  assert.equal(summary.frames.counted, false);
  assert.equal(summary.frames.method, 'not_supported');
  assert.equal(summary.frames.total, null);
  assert.equal(summary.frames.whileHidden, null);
  assert.equal(summary.background.framesWhileHidden, null);

  const { diagnostics } = startedController({
    clock,
    frameCounterSupported: true,
    maxTimelineEvents: 5,
  });
  clock.set(50);
  assert.equal(diagnostics.recordFrame(clock()), true);
  clock.set(300);
  assert.equal(diagnostics.recordFrame(clock()), true);
  summary = diagnostics.getSummary();
  assert.equal(summary.frames.counted, true);
  assert.equal(summary.frames.method, 'requestVideoFrameCallback');
  assert.equal(summary.frames.total, 2);
  assert.equal(summary.frames.firstFrameAtMs, 50);
  assert.equal(summary.frames.lastFrameAtMs, 300);
  assert.equal(summary.frames.maxGapMs, 250);
  assert.equal(summary.frames.whileHidden, 0);
  assert.equal(summary.timeline[0].type, 'start');
  assert.equal(summary.timeline[0].atMs, 0);

  for (let index = 0; index < 5; index += 1) {
    clock.advance(1000);
    diagnostics.recordVisibility(index % 2 === 0 ? 'hidden' : 'visible', clock());
  }
  summary = diagnostics.getSummary();
  assert.equal(summary.timeline.length, 5);
  assert.ok(summary.timelineOmitted > 0);
  assert.equal(summary.maxTimelineEvents, 5);
  const original = diagnostics.getSummary();
  original.timeline[0].type = 'mutated';
  assert.notEqual(diagnostics.getSummary().timeline[0].type, 'mutated');
});

test('limitations and Hebrew labels state the no-background-live decision honestly', () => {
  const joined = BACKGROUND_LIMITATIONS.join('\n');
  assert.match(joined, /אין שידור/);
  assert.match(joined, /אין עקיפת נעילה/);
  assert.match(joined, /foreground-only/);
  assert.match(joined, /חמש שניות/);
  assert.match(joined, /אינו מספק הבחנה אמינה/);
  assert.match(joined, /אינו ניסוי S1\/S2\/QA10/);
  for (const status of [
    'unsupported',
    'not_started',
    'active',
    'hidden_unverified',
    'muted',
    'ended',
    'track_unknown',
    'stopped_by_user',
    'stopped_unexpected_audio',
    'stopped_no_video',
    'error',
  ]) {
    assert.equal(typeof BACKGROUND_STATUS_LABELS[status], 'string', status);
  }
});

test('background page files stay local-only with no transmission, storage, recording or auto restart', async () => {
  const root = new URL('../', import.meta.url);
  const files = ['background.html', 'background.mjs', 'background-core.mjs'];
  const contents = await Promise.all(files.map((name) => readFile(new URL(name, root), 'utf8')));
  const [html, main, core] = contents;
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
    /\bconsole\./,
    /https?:\/\//,
    /\bwakeLock\b/,
    /\bAudioContext\b/,
    /\bmediaSession\b/,
    /\bserviceWorker\b/,
    /\bSharedWorker\b/,
    /\bnew\s+Worker\b/,
    /\bcanvas\b/i,
    /\btoBlob\b/,
    /\bcreateObjectURL\b/,
    /\bdownload\b/,
    /\baudio\s*:\s*true/,
  ];
  for (const pattern of forbidden) {
    assert.equal(pattern.test(source), false, `forbidden pattern: ${pattern}`);
  }
  assert.equal(/<script(?![^>]*src=)/.test(html), false);
  assert.equal(/background\.mjs/.test(html), true);
  assert.equal(/sender\.mjs|main\.mjs/.test(html), false);
  assert.match(html, /<html lang="he" dir="rtl">/);
  assert.match(html, /<meta http-equiv="Content-Security-Policy"/);
  assert.match(html, /default-src 'none'/);
  assert.match(html, /connect-src 'none'/);
  assert.match(html, /id="diag-consent"/);
  assert.match(html, /id="diag-start"/);
  assert.match(html, /id="diag-stop"/);
  assert.match(html, /<video[^>]*playsinline[^>]*muted/);
  assert.match(html, /opt-in לשידור חי ברקע/);
  assert.equal(/https?:\/\//.test(html), false);

  const displayCalls = [...main.matchAll(/getDisplayMedia\(\{\s*video: true,\s*audio: false,?\s*\}\)/g)];
  assert.equal(displayCalls.length, 1);
  assert.equal((main.match(/getDisplayMedia\(/g) ?? []).length, 1);
  assert.match(main, /addEventListener\('click', beginDiagnostic\)/);
  assert.match(main, /requestVideoFrameCallback/);
  assert.match(main, /visibilitychange/);
  assert.match(main, /addEventListener\('ended'|\[?'ended', 'mute', 'unmute'\]/);
  assert.match(main, /recordVisibility/);
  assert.match(main, /recordTrackSnapshot/);
  assert.match(main, /recordPageLifecycle/);
  assert.match(main, /no automatic restart|אין חידוש אוטומטי/);
  assert.match(main, /resumeLocalView|getDisplayMedia|play\(\)/);
  assert.match(core, /autoRestart: false/);
  assert.match(core, /captureProof: false/);
  assert.match(core, /lockDetection: 'not_available'/);
  assert.match(core, /transmitted: false/);
  assert.match(core, /stored: false/);
  assert.match(core, /savedPixels: false/);
});

test('live sender remains foreground-only, simple and free of unavailable local links', async () => {
  const root = new URL('../', import.meta.url);
  const [senderHtml, senderCore, senderMain] = await Promise.all(
    ['sender.html', 'sender-core.mjs', 'sender.mjs']
      .map((name) => readFile(new URL(name, root), 'utf8')),
  );
  assert.equal(/background\.(?:html|mjs)/.test(senderHtml), false);
  assert.equal(/background\.mjs/.test(senderMain), false);
  assert.equal(/<a\s/.test(senderHtml), false);
  assert.match(senderHtml, /השידור פועל רק כשהדף פתוח/);
  assert.match(senderHtml, /id="send-consent"/);
  assert.match(senderHtml, /id="start-send-button"/);
  assert.match(senderHtml, /id="stop-send-button"/);
  assert.match(senderMain, /לסיבוב התמונה/);
  assert.equal(/sender-report|sender-cap-|preview-consent|RTCPeerConnection|WebRTC|signaling/.test(senderHtml), false);
  assert.match(senderCore, /אין opt-in לשידור חי במעבר אפליקציה/);
  assert.match(senderCore, /handleBackground\(\)/);
  assert.match(senderCore, /_finishActive\(this\._active, 'foreground_only'/);
  assert.match(senderCore, /visibilitychange|handleBackground/);
  assert.match(senderMain, /handleBackground/);
  assert.equal(/localStorage|sessionStorage|indexedDB|MediaRecorder|getUserMedia/.test(
    senderHtml + senderCore + senderMain,
  ), false);
});
