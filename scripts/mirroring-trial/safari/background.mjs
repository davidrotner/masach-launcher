import { describeCaptureError, stopStreamTracks } from './core.mjs';
import {
  BACKGROUND_LIMITATIONS,
  BackgroundDiagnostics,
  detectBackgroundCapabilities,
  formatBackgroundEvent,
  readObservedTrack,
} from './background-core.mjs';

const byId = (id) => document.getElementById(id);

const UI = {
  capSecure: byId('cap-secure'),
  capDisplay: byId('cap-display'),
  capSupported: byId('cap-supported'),
  capWarning: byId('cap-warning'),
  diagState: byId('diag-state'),
  consent: byId('diag-consent'),
  start: byId('diag-start'),
  resume: byId('diag-resume'),
  stop: byId('diag-stop'),
  status: byId('diag-status'),
  preview: byId('preview'),
  previewPlaceholder: byId('preview-placeholder'),
  reportStatus: byId('report-status'),
  reportBackground: byId('report-background'),
  reportTrack: byId('report-track'),
  reportFrames: byId('report-frames'),
  reportVisibility: byId('report-visibility'),
  reportSuspension: byId('report-suspension'),
  timeline: byId('timeline'),
  timelineNote: byId('timeline-note'),
  limitations: byId('diag-limitations'),
};

const capabilities = detectBackgroundCapabilities(window);
const diagnostics = new BackgroundDiagnostics({
  supported: capabilities.supported,
  clock: () => performance.now(),
});

let pending = false;
let pageLeaving = false;
let requestToken = 0;
let stream = null;
let videoTrack = null;
let trackListeners = [];
let videoListeners = [];
let frameCallbackId = null;
let tickTimer = null;
let lastSummaryRenderMs = -1000;

function setText(node, text) {
  if (node) {
    node.textContent = text;
  }
}

function setStatus(message, tone = '') {
  if (!UI.status) {
    return;
  }
  UI.status.textContent = message;
  if (tone) {
    UI.status.dataset.tone = tone;
  } else {
    delete UI.status.dataset.tone;
  }
}

function renderLimitations() {
  const fragment = document.createDocumentFragment();
  for (const line of BACKGROUND_LIMITATIONS) {
    const item = document.createElement('li');
    item.textContent = line;
    fragment.append(item);
  }
  UI.limitations.replaceChildren(fragment);
}

function renderCapabilities() {
  setText(UI.capSecure, capabilities.secureContext ? 'כן' : 'לא');
  setText(UI.capDisplay, capabilities.hasGetDisplayMedia ? 'קיים' : 'לא קיים');
  setText(
    UI.capSupported,
    capabilities.supported
      ? 'אבחון מקומי זמין; בלי שידור ורק לאחר לחיצה מפורשת'
      : 'לא נתמך — אין אבחון ואין ניסיון לעקוף',
  );
  if (!capabilities.secureContext) {
    UI.capWarning.hidden = false;
    setText(
      UI.capWarning,
      'צריך לפתוח את הדף בכתובת מאובטחת.',
    );
  } else if (!capabilities.hasGetDisplayMedia) {
    UI.capWarning.hidden = false;
    setText(
      UI.capWarning,
      'הדפדפן הזה לא תומך בשיתוף מסך.',
    );
  } else {
    UI.capWarning.hidden = true;
    setText(UI.capWarning, '');
  }
}

function setPreviewView(visible, label) {
  UI.preview.hidden = !visible;
  UI.previewPlaceholder.hidden = visible;
  UI.diagState.dataset.active = visible ? 'true' : 'false';
  setText(UI.diagState, label);
}

function frameCounterSupported() {
  return typeof UI.preview.requestVideoFrameCallback === 'function';
}

function syncControls() {
  const summary = diagnostics.getSummary();
  const captureActive = Boolean(stream);
  UI.start.disabled = !(
    capabilities.supported
    && UI.consent.checked
    && !pending
    && !captureActive
    && !summary.active
    && !document.hidden
    && !pageLeaving
  );
  UI.stop.disabled = !(captureActive || summary.active);
  UI.consent.disabled = !capabilities.supported || pending || captureActive;
  UI.resume.hidden = !(captureActive && Boolean(UI.preview.paused));
}

function renderSummary() {
  const summary = diagnostics.getSummary();
  setText(UI.reportStatus, summary.statusLabel);
  setText(UI.reportBackground, `${summary.background.verdictLabel} (captureProof=${summary.background.captureProof}, lockDetection=${summary.background.lockDetection})`);

  const surface = summary.track.displaySurfaceReported
    ? `displaySurface=${summary.track.displaySurface}`
    : 'displaySurface=לא דווח';
  const counts = `וידאו=${summary.track.videoCount ?? 'לא ידוע'}, שמע=${summary.track.audioCount ?? 'לא ידוע'}`;
  setText(
    UI.reportTrack,
    `${summary.track.stateLabel}; ${counts}; mute=${summary.track.muteEvents}, unmute=${summary.track.unmuteEvents}, ended=${summary.track.endedEvents}; ${surface}`,
  );

  if (!summary.frames.counted) {
    setText(
      UI.reportFrames,
      'לא נמדד: requestVideoFrameCallback אינו זמין. אין להסיק מהעדרו שהלכידה לא רצה או שכן.',
    );
  } else {
    const hiddenFrames = summary.frames.whileHidden === null
      ? 'לא ידוע'
      : String(summary.frames.whileHidden);
    setText(
      UI.reportFrames,
      `סה״כ=${summary.frames.total}, בזמן hidden=${hiddenFrames}, ראשון=${summary.frames.firstFrameAtMs === null ? 'אין' : `+${summary.frames.firstFrameAtMs}ms`}, אחרון=${summary.frames.lastFrameAtMs === null ? 'אין' : `+${summary.frames.lastFrameAtMs}ms`}, פער מקסימלי=${summary.frames.maxGapMs === null ? 'אין' : `${summary.frames.maxGapMs}ms`}`,
    );
  }

  const hiddenNow = summary.visibility.current === 'hidden' ? 'מוסתר כרגע' : 'גלוי כרגע';
  setText(
    UI.reportVisibility,
    `${hiddenNow}; אירועי hidden=${summary.visibility.hiddenEvents}, visible=${summary.visibility.visibleEvents}, סה״כ זמן hidden=${summary.visibility.totalHiddenMs}ms`,
  );

  const life = summary.suspension.lifecycle;
  setText(
    UI.reportSuspension,
    `${summary.suspension.verdictLabel} טיקים=${summary.suspension.tickCount}, פערים=${summary.suspension.gapEvents}, פער מקסימלי=${summary.suspension.maxGapMs === null ? 'אין' : `${summary.suspension.maxGapMs}ms`}, freeze=${life.freeze}, resume=${life.resume}, pagehide=${life.pagehide}, pageshow=${life.pageshow}. ${summary.suspension.lifecycleLabel}`,
  );

  const fragment = document.createDocumentFragment();
  for (const event of summary.timeline) {
    const item = document.createElement('li');
    item.textContent = formatBackgroundEvent(event);
    fragment.append(item);
  }
  UI.timeline.replaceChildren(fragment);
  if (summary.timeline.length === 0) {
    setText(UI.timelineNote, 'אין אירועים עדיין.');
  } else if (summary.timelineOmitted > 0) {
    setText(
      UI.timelineNote,
      `מוצגים ${summary.timeline.length} האירועים האחרונים בתוך זיכרון מוגבל; ${summary.timelineOmitted} אירועים קודמים הושמטו מהציר (המצטבר נשמר).`,
    );
  } else {
    setText(UI.timelineNote, `זמן יחסי מתחילת הסבב; ${summary.timeline.length} אירועים בזיכרון.`);
  }

  if (summary.status === 'unsupported') {
    setText(UI.diagState, 'לא נתמך');
  } else if (summary.status === 'not_started') {
    setText(UI.diagState, 'לא פעיל');
  } else if (summary.active) {
    setText(
      UI.diagState,
      summary.status === 'hidden_unverified' ? 'ברקע, מצב לא ידוע' : 'פעיל',
    );
  } else {
    setText(UI.diagState, 'נעצר או הסתיים');
  }
}

function unbindTrackListeners() {
  for (const { track, type, listener } of trackListeners) {
    try {
      track.removeEventListener(type, listener);
    } catch {
      // ממשיכים בניקוי גם אם הסרה נכשלה.
    }
  }
  trackListeners = [];
}

function unbindVideoListeners() {
  for (const { type, listener } of videoListeners) {
    try {
      UI.preview.removeEventListener(type, listener);
    } catch {
      // ממשיכים בניקוי גם אם הסרה נכשלה.
    }
  }
  videoListeners = [];
}

function cancelFrameLoop() {
  if (frameCallbackId !== null && typeof UI.preview.cancelVideoFrameCallback === 'function') {
    try {
      UI.preview.cancelVideoFrameCallback(frameCallbackId);
    } catch {
      // אין המשך; הלולאה בודקת גם שהזרם עדיין נוכח.
    }
  }
  frameCallbackId = null;
}

function clearLocalCapture() {
  unbindTrackListeners();
  unbindVideoListeners();
  cancelFrameLoop();
  if (tickTimer !== null) {
    clearInterval(tickTimer);
    tickTimer = null;
  }
  const oldStream = stream;
  stream = null;
  videoTrack = null;
  try {
    UI.preview.pause();
  } catch {
    // ממשיכים בניקוי.
  }
  try {
    UI.preview.srcObject = null;
  } catch {
    // srcObject אינו זמין.
  }
  try {
    UI.preview.removeAttribute('src');
    UI.preview.load();
  } catch {
    // אין src לניקוי.
  }
  if (oldStream) {
    stopStreamTracks(oldStream);
  }
  UI.resume.hidden = true;
  setPreviewView(false, 'לא פעיל');
}

function refreshTrackState() {
  if (!stream || !videoTrack) {
    return;
  }
  const snapshot = readObservedTrack(videoTrack);
  diagnostics.recordTrackSnapshot(snapshot);
  renderSummary();
  if (snapshot.state === 'ended') {
    clearLocalCapture();
    UI.consent.checked = false;
    setStatus(
      'הרצועה הסתיימה או בוטלה. הלכידה נעצרה והתצוגה נוקתה; אין חידוש אוטומטי. אפשר להתחיל סבב חדש רק בסימון הסכמה ולחיצה מפורשת.',
      'error',
    );
    syncControls();
    return;
  }
  if (snapshot.state === 'muted') {
    setStatus(
      'הרצועה מושתקת (muted). ייתכן ש־Safari הקפיא או השתיק את הלכידה; אין אישור שהתמונה ממשיכה ואין חידוש אוטומטי.',
      'warning',
    );
  } else if (snapshot.state === 'live' && !document.hidden) {
    setStatus(
      'הרצועה חיה והדף גלוי. אין בכך הוכחה ללכידה ברקע או למצב המכשיר.',
    );
  }
  syncControls();
}

function bindTrackEvents(track) {
  for (const type of ['ended', 'mute', 'unmute']) {
    const listener = () => {
      if (stream && videoTrack === track) {
        refreshTrackState();
      }
    };
    try {
      track.addEventListener(type, listener);
      trackListeners.push({ track, type, listener });
    } catch {
      // אין מאזין לאירוע; בדיקת החזרה תעדכן snapshot אם צריך.
    }
  }
}

function bindVideoEvents() {
  for (const type of ['pause', 'play', 'emptied']) {
    const listener = () => {
      renderSummary();
      syncControls();
    };
    try {
      UI.preview.addEventListener(type, listener);
      videoListeners.push({ type, listener });
    } catch {
      // אין מאזין; התצפית ממשיכה דרך הטיימר והפריימים.
    }
  }
}

function startFrameLoop() {
  cancelFrameLoop();
  if (!frameCounterSupported()) {
    return;
  }
  const onFrame = () => {
    frameCallbackId = null;
    if (!stream || !videoTrack || !diagnostics.getSummary().active) {
      return;
    }
    const now = performance.now();
    diagnostics.recordFrame(now);
    if (now - lastSummaryRenderMs >= 500) {
      lastSummaryRenderMs = now;
      renderSummary();
    }
    scheduleFrame();
  };
  const scheduleFrame = () => {
    if (!stream || !videoTrack || !diagnostics.getSummary().active) {
      return;
    }
    try {
      frameCallbackId = UI.preview.requestVideoFrameCallback(onFrame);
    } catch {
      frameCallbackId = null;
    }
  };
  scheduleFrame();
}

function startTickLoop() {
  if (tickTimer !== null) {
    clearInterval(tickTimer);
  }
  // Passive observation only: this timer never starts capture, wakes locks,
  // plays audio, or keeps media alive; Safari may suspend it in the background.
  tickTimer = setInterval(() => {
    if (!diagnostics.getSummary().active) {
      return;
    }
    diagnostics.recordTick(performance.now());
    renderSummary();
    syncControls();
  }, diagnostics.tickIntervalMs);
}

function attachValidStream(newStream, newTrack) {
  stream = newStream;
  videoTrack = newTrack;
  const frameSupported = frameCounterSupported();
  diagnostics.start({
    visibility: document.hidden ? 'hidden' : 'visible',
    frameCounterSupported: frameSupported,
  });
  const snapshot = readObservedTrack(newTrack);
  const info = diagnostics.recordStreamInfo({
    videoCount: 1,
    audioCount: 0,
    snapshot,
  });
  if (!info.ok) {
    diagnostics.stop(info.reason || 'error');
    clearLocalCapture();
    UI.consent.checked = false;
    setStatus('הזרם אינו תקין לאבחון. כל הרצועות הופסקו ואין חידוש אוטומטי.', 'error');
    renderSummary();
    syncControls();
    return false;
  }

  UI.preview.muted = true;
  UI.preview.playsInline = true;
  try {
    UI.preview.srcObject = newStream;
  } catch {
    // אם הצמדת התצוגה נכשלה, עדיין נשארים זיהוי הרצועה והעצירה.
  }
  if (typeof UI.preview.play === 'function') {
    try {
      const playing = UI.preview.play();
      if (playing && typeof playing.catch === 'function') {
        playing.catch(() => {});
      }
    } catch {
      // התצוגה לא תפעל; האבחון עדיין מדווח על הרצועה והנראות.
    }
  }
  setPreviewView(true, document.hidden ? 'ברקע, מצב לא ידוע' : 'פעיל');
  bindTrackEvents(newTrack);
  bindVideoEvents();
  startFrameLoop();
  startTickLoop();
  UI.consent.checked = true;
  UI.consent.disabled = true;
  setStatus(
    document.hidden
      ? 'הדף הוסתר בזמן קבלת הזרם. אין אישור שהלכידה פעילה או מה מצב המכשיר; אין חידוש אוטומטי.'
      : 'הבדיקה פעילה. אפשר לעבור לאפליקציה אחרת ולחזור; הדף יתעד רק מה שנצפה.',
    document.hidden ? 'warning' : '',
  );
  renderSummary();
  syncControls();
  return true;
}

function rejectAcquiredStream(acquired) {
  stopStreamTracks(acquired);
  pending = false;
  UI.consent.checked = false;
  setPreviewView(false, 'לא פעיל');
  setStatus(
    'הבקשה בוטלה כי הדף אינו בחזית או שאינו זמין. כל הרצועות הופסקו ואין חידוש אוטומטי.',
    'warning',
  );
  renderSummary();
  syncControls();
}

function beginDiagnostic() {
  if (
    pending
    || stream
    || diagnostics.getSummary().active
    || !capabilities.supported
    || !UI.consent.checked
  ) {
    return;
  }
  if (document.hidden || pageLeaving) {
    setStatus(
      'הדף אינו גלוי כרגע. אי אפשר להתחיל אבחון; חזרו לדף ואז לחצו במפורש.',
      'warning',
    );
    return;
  }
  pending = true;
  const token = ++requestToken;
  syncControls();
  setStatus('בוחרים מקור שיתוף…');

  let request;
  try {
    // getDisplayMedia נקרא ישירות מתוך מחוות הלחיצה, לפני await.
    request = navigator.mediaDevices.getDisplayMedia({
      video: true,
      audio: false,
    });
  } catch (error) {
    pending = false;
    UI.consent.checked = false;
    syncControls();
    setStatus(describeCaptureError(error), 'error');
    return;
  }

  Promise.resolve(request)
    .then((acquired) => {
      pending = false;
      if (token !== requestToken || pageLeaving || document.hidden || !acquired) {
        if (acquired) {
          rejectAcquiredStream(acquired);
        } else {
          syncControls();
        }
        return;
      }
      let videoTracks = [];
      let audioTracks = [];
      try {
        videoTracks = acquired.getVideoTracks();
        audioTracks = acquired.getAudioTracks();
      } catch {
        rejectAcquiredStream(acquired);
        return;
      }
      if (!Array.isArray(audioTracks) || audioTracks.length > 0) {
        diagnostics.start({ visibility: 'visible', frameCounterSupported: false });
        diagnostics.recordStreamInfo({
          videoCount: Array.isArray(videoTracks) ? videoTracks.length : 0,
          audioCount: Array.isArray(audioTracks) ? audioTracks.length : 1,
        });
        diagnostics.stop('unexpected_audio');
        stopStreamTracks(acquired);
        UI.consent.checked = false;
        setPreviewView(false, 'לא פעיל');
        setStatus(
          'התקבלה רצועת שמע חריגה למרות audio:false. כל הרצועות הופסקו ואין חידוש אוטומטי.',
          'error',
        );
        renderSummary();
        syncControls();
        return;
      }
      if (!Array.isArray(videoTracks) || videoTracks.length !== 1) {
        diagnostics.start({ visibility: 'visible', frameCounterSupported: false });
        diagnostics.recordStreamInfo({
          videoCount: Array.isArray(videoTracks) ? videoTracks.length : 0,
          audioCount: 0,
        });
        diagnostics.stop('no_video');
        stopStreamTracks(acquired);
        UI.consent.checked = false;
        setPreviewView(false, 'לא פעיל');
        setStatus(
          'הזרם אינו מכיל בדיוק רצועת וידאו אחת. כל הרצועות הופסקו ואין חידוש אוטומטי.',
          'error',
        );
        renderSummary();
        syncControls();
        return;
      }
      attachValidStream(acquired, videoTracks[0]);
    })
    .catch((error) => {
      pending = false;
      if (token !== requestToken || pageLeaving) {
        syncControls();
        return;
      }
      UI.consent.checked = false;
      setPreviewView(false, 'לא פעיל');
      setStatus(describeCaptureError(error), 'error');
      renderSummary();
      syncControls();
    });
}

function stopDiagnostic(reason = 'user') {
  requestToken += 1;
  if (diagnostics.getSummary().active) {
    diagnostics.stop(reason);
  }
  const hadStream = Boolean(stream);
  clearLocalCapture();
  UI.consent.checked = false;
  UI.consent.disabled = false;
  if (reason === 'user') {
    setStatus(
      hadStream || diagnostics.getSummary().started
        ? 'הבדיקה הופסקה. אין חידוש אוטומטי; אפשר להתחיל שוב רק בלחיצה מפורשת.'
        : 'אין בדיקה פעילה.',
    );
  }
  renderSummary();
  syncControls();
}

UI.consent.addEventListener('change', syncControls);
UI.start.addEventListener('click', beginDiagnostic);
UI.resume.addEventListener('click', () => {
  if (document.hidden || pageLeaving || !stream) {
    return;
  }
  if (UI.preview.paused) {
    setStatus(
      'מנסה להמשיך רק את תצוגת הזרם הקיים. זו אינה לכידה חדשה ואין קריאה ל־getDisplayMedia.',
    );
    try {
      const playing = UI.preview.play();
      if (playing && typeof playing.catch === 'function') {
        playing.catch(() => {});
      }
    } catch {
      // התצוגה נשארת מושהית; אין חידוש לכידה.
    }
  }
  syncControls();
});
UI.stop.addEventListener('click', () => {
  stopDiagnostic('user');
});

document.addEventListener('visibilitychange', () => {
  const summary = diagnostics.getSummary();
  if (summary.started && summary.active) {
    if (document.hidden) {
      diagnostics.recordVisibility('hidden');
      UI.status.dataset.tone = 'warning';
      setText(
        UI.status,
        'הדף עבר לרקע. מצב הלכידה אינו ידוע: ייתכן נעילת מכשיר, מעבר אפליקציה או הקפאת לכידה. אין אישור שהלכידה נמשכת ואין חידוש אוטומטי.',
      );
      setPreviewView(true, 'ברקע, מצב לא ידוע');
    } else {
      diagnostics.recordVisibility('visible');
      if (stream && videoTrack) {
        refreshTrackState();
      }
      if (diagnostics.getSummary().active) {
        setStatus(
          'הדף חזר לחזית. מצב הלכידה בזמן hidden נשאר לא ידוע או מתועד רק כפי שנצפה; אין חידוש לכידה אוטומטי.',
          'warning',
        );
      }
      renderSummary();
    }
  }
  syncControls();
});

for (const lifecycleType of ['freeze', 'resume']) {
  try {
    document.addEventListener(lifecycleType, () => {
      if (diagnostics.getSummary().active) {
        diagnostics.recordPageLifecycle(lifecycleType);
        renderSummary();
      }
    });
  } catch {
    // הדפדפן אינו תומך באירוע; הוא יסומן כלא נצפה ולא כמצב עצירה.
  }
}

window.addEventListener('pagehide', () => {
  pageLeaving = true;
  requestToken += 1;
  if (diagnostics.getSummary().active) {
    diagnostics.recordPageLifecycle('pagehide');
  }
  stopDiagnostic('user');
});

window.addEventListener('pageshow', () => {
  pageLeaving = false;
  syncControls();
});

renderLimitations();
renderCapabilities();
renderSummary();
syncControls();
