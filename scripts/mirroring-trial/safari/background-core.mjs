// Pure, DOM-free diagnostic state for the local background-observation page.
// No network, storage, logging, capture start, or automatic restart lives here.

export const BACKGROUND_DIAGNOSTIC_SCHEMA_VERSION = 1;
export const DEFAULT_TICK_INTERVAL_MS = 1000;
export const DEFAULT_SUSPENSION_GAP_MS = 2500;
export const DEFAULT_MAX_TIMELINE_EVENTS = 200;

export const BACKGROUND_LIMITATIONS = Object.freeze([
  'זהו אבחון מקומי בלבד: אין שידור ואין חיבור WebRTC, אין רשת, אין אחסון ואין שמירת פריימים או וידאו. התצוגה המקדימה נשארת בזיכרון הדף ונמחקת ברענון או בעצירה.',
  'הדף אינו מנסה לשייך חי או לפתוח opt-in לשידור ברקע. Safari אינו מספק הבחנה אמינה בין נעילת מכשיר לבין מעבר אפליקציה, ו־visibilitychange hidden אינו מוכיח לא שהמכשיר לא נעול ולא שהלכידה נמשכת.',
  'כשהדף מוסתר, הטיימרים והסקריפט שלו עלולים להיות מושהים או מוקפאים. לכן אי אפשר להבטיח עצירה עצמאית בתוך חמש שניות בזמן שהדף ברקע; ה־sender החי נשאר foreground-only ונעצר מיד כשהדף מוסתר.',
  'מצב hidden, mute או ended נצפה ואינו מומר להסקה על נעילה או על לכידה. פריימים שנספרו בזמן hidden אינם הוכחה שהלכידה נמשכה ברקע או שהמכשיר לא היה נעול.',
  'פער בין טיקים של הטיימר או אירועי freeze/resume נמדדים רק אחרי שהסקריפט חוזר לרוץ. היעדר פער אינו מוכיח שהדף לא הוקפא או שהמכשיר לא ננעל.',
  'אין עקיפת נעילה, DRM או מסך מוגן, ואין מיקרופון, מצלמה, שמע או הקלטה. תוכן מוגן עשוי להופיע שחור או לא להופיע בלכידה.',
  'זה אינו ניסוי S1/S2/QA10 ואינו מודד שיהוי, קצב פריימים, איכות, סנכרון שמע או יציבות ל־20 דקות. אין חידוש אוטומטי של לכידה; אחרי עצירה או ended צריך להתחיל בלחיצה מפורשת חדשה.',
]);

export const BACKGROUND_STATUS_LABELS = Object.freeze({
  unsupported: 'לא נתמך — getDisplayMedia אינו זמין או שההקשר אינו מאובטח. זו אינה עצירה של שיתוף.',
  not_started: 'טרם הופעל אבחון. אין לכידה ואין חידוש אוטומטי.',
  active: 'הדף גלוי והרצועה חיה לפי הדפדפן. אין בכך הוכחה ללכידה ברקע או למצב המכשיר.',
  hidden_unverified: 'הדף הוסתר. מצב הלכידה והמכשיר אינו ידוע; אין לקבוע שהמכשיר נעול או שהלכידה נמשכת.',
  muted: 'הרצועה מושתקת (muted). ייתכן שהלכידה הוקפאה, הושתקה או נעצרה; אין אישור לתמונה.',
  ended: 'הרצועה הסתיימה (ended) או שהשיתוף בוטל. הלכידה נעצרה ואין חידוש אוטומטי.',
  track_unknown: 'הדף גלוי אך מצב הרצועה אינו מדווח או אינו מוכר. אין להסיק שהלכידה פעילה או נעצרה.',
  stopped_by_user: 'העצירה בוצעה בלחיצה מפורשת. הרצועות הופסקו והתצוגה נוקתה; אין חידוש אוטומטי.',
  stopped_unexpected_audio: 'התקבלה רצועת שמע חריגה למרות audio:false. כל הרצועות הופסקו ואין חידוש אוטומטי.',
  stopped_no_video: 'הזרם אינו מכיל בדיוק רצועת וידאו אחת. כל הרצועות הופסקו ואין חידוש אוטומטי.',
  error: 'הבקשה נכשלה או נדחתה. אין לכידה פעילה ואין חידוש אוטומטי.',
});

export const BACKGROUND_TRACK_LABELS = Object.freeze({
  missing: 'אין רצועת וידאו',
  live: 'רצועה חיה (live) — אינו מוכיח שהלכידה נמשכת ברקע',
  muted: 'מושתקת (muted) — ייתכן שהלכידה הוקפאה או הושתקה; אין אישור לתמונה',
  ended: 'הסתיימה (ended) — הלכידה נעצרה',
  unknown: 'מצב רצועה לא ידוע — אין להסיק שהיא חיה או נעצרה',
});

export const BACKGROUND_VERDICT_LABELS = Object.freeze({
  not_observed: 'לא נצפה מעבר לרקע בסבב הזה. אין נתון על התנהגות ברקע.',
  unknown: 'הדף הוסתר, אבל מצב הלכידה ברקע אינו ידוע. ייתכן שהמכשיר נעול, שהאפליקציה הוחלפה או שהלכידה הוקפאה; אין אישור שהלכידה נמשכה.',
  ended_observed: 'נצפה סיום רצועה בזמן שהדף הוסתר; הלכידה נעצרה ואין חידוש אוטומטי.',
  muted_observed: 'נצפה mute בזמן שהדף הוסתר; ייתכן שהלכידה הוקפאה או הושתקה. אין אישור לתמונה ואין הסקה על נעילה.',
});

export const BACKGROUND_SUSPENSION_LABELS = Object.freeze({
  not_measured: 'טרם נמדד פער טיימרים; נדרשים לפחות שני טיקים.',
  no_gap_observed: 'לא נצפה פער טיימרים עד כה. אין להסיק מכך שהדף לא הוקפא או שהמכשיר לא ננעל.',
  gap_observed: 'נצפה פער בין טיקים של שעון הדף. זה מעיד על השהיית טיימרים או הקפאת הדף; אינו מוכיח נעילה ואינו מוכיח לכידה ברקע.',
});

export const BACKGROUND_LIFECYCLE_LABELS = Object.freeze({
  not_observed: 'לא נצפו אירועי freeze/resume/pagehide/pageshow. ייתכן שהדפדפן אינו תומך בהם או שלא התרחשו.',
  observed: 'נצפו אירועי מחזור חיים של הדף. הם אינם מזהים נעילה או מעבר אפליקציה באופן אמין.',
});

function defaultNow() {
  if (typeof globalThis !== 'undefined' && globalThis.performance
    && typeof globalThis.performance.now === 'function') {
    return globalThis.performance.now();
  }
  return Date.now();
}

function safeCount(value) {
  return Number.isInteger(value) && value >= 0 ? value : 0;
}

function safePositiveInteger(value, fallback) {
  return Number.isInteger(value) && value > 0 ? value : fallback;
}

function safeSettings(track) {
  if (!track || typeof track.getSettings !== 'function') {
    return {};
  }
  try {
    const settings = track.getSettings();
    return settings && typeof settings === 'object' && !Array.isArray(settings)
      ? settings
      : {};
  } catch {
    return {};
  }
}

export function detectBackgroundCapabilities(win = globalThis) {
  const secureContext = win?.isSecureContext === true;
  const mediaDevices = win?.navigator?.mediaDevices;
  const hasMediaDevices = Boolean(mediaDevices);
  const hasGetDisplayMedia = Boolean(
    mediaDevices && typeof mediaDevices.getDisplayMedia === 'function',
  );
  return {
    secureContext,
    hasMediaDevices,
    hasGetDisplayMedia,
    supported: secureContext && hasGetDisplayMedia,
  };
}

export function readObservedTrack(track) {
  if (!track) {
    return {
      state: 'missing',
      readyState: null,
      muted: null,
      enabled: null,
      displaySurface: null,
      displaySurfaceReported: false,
    };
  }
  const readyState = typeof track.readyState === 'string' ? track.readyState : 'unknown';
  const muted = typeof track.muted === 'boolean' ? track.muted : null;
  const enabled = typeof track.enabled === 'boolean' ? track.enabled : null;
  const settings = safeSettings(track);
  const rawSurface = typeof settings.displaySurface === 'string'
    ? settings.displaySurface.trim()
    : '';
  let state = 'unknown';
  if (readyState === 'ended' || readyState === 'closed') {
    state = 'ended';
  } else if (muted === true || enabled === false) {
    state = 'muted';
  } else if (readyState === 'live') {
    state = 'live';
  }
  return {
    state,
    readyState,
    muted,
    enabled,
    displaySurface: rawSurface || null,
    displaySurfaceReported: Boolean(rawSurface),
  };
}

export class BackgroundDiagnostics {
  constructor({
    supported = false,
    clock = defaultNow,
    tickIntervalMs = DEFAULT_TICK_INTERVAL_MS,
    suspensionGapMs = DEFAULT_SUSPENSION_GAP_MS,
    maxTimelineEvents = DEFAULT_MAX_TIMELINE_EVENTS,
  } = {}) {
    this.supported = supported === true;
    this.clock = clock;
    this.tickIntervalMs = safePositiveInteger(tickIntervalMs, DEFAULT_TICK_INTERVAL_MS);
    this.suspensionGapMs = safePositiveInteger(suspensionGapMs, DEFAULT_SUSPENSION_GAP_MS);
    this.maxTimelineEvents = safePositiveInteger(maxTimelineEvents, DEFAULT_MAX_TIMELINE_EVENTS);
    this._resetState();
  }

  _resetState() {
    this.active = false;
    this.startedAtMs = null;
    this.frameCounterSupported = false;
    this._stoppedStatus = null;
    this._timeline = [];
    this._timelineOmitted = 0;
    this._frames = {
      total: null,
      whileHidden: null,
      firstFrameAtMs: null,
      lastFrameAtMs: null,
      maxGapMs: null,
      _lastFrameClockMs: null,
    };
    this._track = {
      videoCount: null,
      audioCount: null,
      state: 'unknown',
      readyState: null,
      muted: null,
      enabled: null,
      displaySurface: null,
      displaySurfaceReported: false,
      endedEvents: 0,
      muteEvents: 0,
      unmuteEvents: 0,
      unexpectedAudio: false,
      endedWhileHidden: 0,
      mutedWhileHidden: 0,
    };
    this._visibility = {
      current: 'visible',
      hiddenEvents: 0,
      visibleEvents: 0,
      hiddenSinceMs: null,
      totalHiddenMs: 0,
      lastChangedAtMs: null,
    };
    this._suspension = {
      tickCount: 0,
      gapEvents: 0,
      maxGapMs: null,
      lastGapAtMs: null,
      _lastTickClockMs: null,
      lifecycle: {
        freeze: 0,
        resume: 0,
        pagehide: 0,
        pageshow: 0,
      },
    };
  }

  setUnsupported() {
    if (this.active) {
      return false;
    }
    this.supported = false;
    this._stoppedStatus = null;
    return true;
  }

  start({ visibility = 'visible', frameCounterSupported = false } = {}) {
    if (!this.supported) {
      this.active = false;
      return false;
    }
    if (this.active) {
      return false;
    }
    this._resetState();
    this.active = true;
    this.startedAtMs = this.clock();
    this.frameCounterSupported = frameCounterSupported === true;
    if (this.frameCounterSupported) {
      this._frames.total = 0;
      this._frames.whileHidden = 0;
    }
    const hidden = visibility === 'hidden';
    this._visibility.current = hidden ? 'hidden' : 'visible';
    this._record('start', { visibility: hidden ? 'hidden' : 'visible' });
    if (hidden) {
      this._visibility.hiddenEvents = 1;
      this._visibility.hiddenSinceMs = 0;
      this._visibility.lastChangedAtMs = 0;
      this._record('visibility_hidden', { visibilityState: 'hidden' });
    }
    return true;
  }

  _elapsed(now = this.clock()) {
    if (this.startedAtMs === null) {
      return 0;
    }
    const raw = now - this.startedAtMs;
    return Number.isFinite(raw) && raw > 0 ? raw : 0;
  }

  _record(type, detail = {}, now = this.clock()) {
    const event = {
      atMs: Math.round(this._elapsed(now) * 10) / 10,
      type,
      ...detail,
    };
    if (this._timeline.length >= this.maxTimelineEvents) {
      this._timeline.shift();
      this._timelineOmitted += 1;
    }
    this._timeline.push(event);
  }

  _isTracking() {
    return this.supported && this.active && this.startedAtMs !== null;
  }

  recordStreamInfo({ videoCount, audioCount, snapshot } = {}, now = this.clock()) {
    if (!this._isTracking()) {
      return { ok: false, reason: 'not_tracking' };
    }
    const videos = safeCount(videoCount);
    const audios = safeCount(audioCount);
    this._track.videoCount = videos;
    this._track.audioCount = audios;
    if (audios > 0) {
      this._track.unexpectedAudio = true;
    }
    if (snapshot) {
      this._applyTrackSnapshot(snapshot, now);
    } else {
      this._applyTrackSnapshot({
        state: videos === 0 ? 'missing' : 'unknown',
        readyState: null,
        muted: null,
        enabled: null,
        displaySurface: null,
        displaySurfaceReported: false,
      }, now, { log: false });
    }
    this._record('stream_info', {
      videoCount: videos,
      audioCount: audios,
      trackState: this._track.state,
      displaySurface: this._track.displaySurfaceReported
        ? this._track.displaySurface
        : 'not_reported',
    }, now);
    if (audios > 0) {
      return { ok: false, reason: 'unexpected_audio' };
    }
    if (videos !== 1) {
      return { ok: false, reason: 'no_video' };
    }
    if (this._track.state === 'ended' || !this.active) {
      return { ok: false, reason: 'track_ended' };
    }
    return { ok: true, reason: null };
  }

  recordTrackSnapshot(snapshot, now = this.clock()) {
    if (!this._isTracking()) {
      return false;
    }
    if (!snapshot || typeof snapshot !== 'object') {
      return false;
    }
    this._applyTrackSnapshot(snapshot, now);
    return true;
  }

  _applyTrackSnapshot(snapshot, now, { log = true } = {}) {
    const previous = this._track.state;
    const nextState = Object.prototype.hasOwnProperty.call(BACKGROUND_TRACK_LABELS, snapshot.state)
      ? snapshot.state
      : 'unknown';
    this._track.state = nextState;
    this._track.readyState = typeof snapshot.readyState === 'string'
      ? snapshot.readyState
      : null;
    this._track.muted = typeof snapshot.muted === 'boolean' ? snapshot.muted : null;
    this._track.enabled = typeof snapshot.enabled === 'boolean' ? snapshot.enabled : null;
    this._track.displaySurface = typeof snapshot.displaySurface === 'string'
      && snapshot.displaySurface
      ? snapshot.displaySurface
      : null;
    this._track.displaySurfaceReported = snapshot.displaySurfaceReported === true;
    if (!log) {
      return;
    }
    if (nextState === 'ended' && previous !== 'ended') {
      this._track.endedEvents += 1;
      if (this._visibility.current === 'hidden') {
        this._track.endedWhileHidden += 1;
      }
      this._stoppedStatus = 'ended';
      this.active = false;
      this._record('track_ended', {
        whileHidden: this._visibility.current === 'hidden',
      }, now);
      return;
    }
    if (nextState === 'muted' && previous !== 'muted') {
      this._track.muteEvents += 1;
      if (this._visibility.current === 'hidden') {
        this._track.mutedWhileHidden += 1;
      }
      this._record('track_mute', {
        whileHidden: this._visibility.current === 'hidden',
      }, now);
      return;
    }
    if (previous === 'muted' && nextState !== 'muted' && nextState !== 'ended') {
      this._track.unmuteEvents += 1;
      this._record('track_unmute', {
        state: nextState,
        whileHidden: this._visibility.current === 'hidden',
      }, now);
      return;
    }
    if (nextState !== previous && nextState !== 'ended'
      && !(previous === 'unknown' && nextState === 'live')) {
      this._record('track_state', {
        state: nextState,
        whileHidden: this._visibility.current === 'hidden',
      }, now);
    }
  }

  recordVisibility(state, now = this.clock()) {
    if (!this._isTracking()) {
      return false;
    }
    if (state !== 'hidden' && state !== 'visible') {
      return false;
    }
    if (this._visibility.current === state) {
      return true;
    }
    const elapsed = this._elapsed(now);
    this._visibility.current = state;
    this._visibility.lastChangedAtMs = elapsed;
    if (state === 'hidden') {
      this._visibility.hiddenEvents += 1;
      this._visibility.hiddenSinceMs = elapsed;
      this._record('visibility_hidden', { visibilityState: 'hidden' }, now);
      return true;
    }
    this._visibility.visibleEvents += 1;
    if (this._visibility.hiddenSinceMs !== null) {
      const hiddenMs = Math.max(0, elapsed - this._visibility.hiddenSinceMs);
      this._visibility.totalHiddenMs += hiddenMs;
      this._visibility.hiddenSinceMs = null;
      this._record('visibility_visible', {
        visibilityState: 'visible',
        hiddenMs: Math.round(hiddenMs),
        note: 'background_capture_unknown',
      }, now);
    } else {
      this._record('visibility_visible', { visibilityState: 'visible' }, now);
    }
    return true;
  }

  recordPageLifecycle(type, now = this.clock()) {
    if (!this._isTracking()) {
      return false;
    }
    if (!Object.prototype.hasOwnProperty.call(this._suspension.lifecycle, type)) {
      return false;
    }
    this._suspension.lifecycle[type] += 1;
    this._record(`lifecycle_${type}`, {
      note: 'lifecycle_event_not_lock_identification',
    }, now);
    return true;
  }

  recordTick(now = this.clock()) {
    if (!this._isTracking()) {
      return false;
    }
    this._suspension.tickCount += 1;
    const previous = this._suspension._lastTickClockMs;
    this._suspension._lastTickClockMs = now;
    if (previous === null) {
      return true;
    }
    const gapMs = Math.max(0, now - previous);
    if (this._suspension.maxGapMs === null || gapMs > this._suspension.maxGapMs) {
      this._suspension.maxGapMs = Math.round(gapMs);
    }
    if (gapMs >= this.suspensionGapMs) {
      this._suspension.gapEvents += 1;
      this._suspension.lastGapAtMs = Math.round(this._elapsed(now));
      this._record('timer_gap', {
        gapMs: Math.round(gapMs),
        note: 'timer_suspension_not_proof_of_lock_or_capture',
      }, now);
    }
    return true;
  }

  recordFrame(now = this.clock()) {
    if (!this._isTracking() || !this.frameCounterSupported) {
      return false;
    }
    const elapsed = this._elapsed(now);
    this._frames.total += 1;
    if (this._visibility.current === 'hidden') {
      this._frames.whileHidden += 1;
    }
    if (this._frames.firstFrameAtMs === null) {
      this._frames.firstFrameAtMs = Math.round(elapsed);
      this._record('first_frame', {
        whileHidden: this._visibility.current === 'hidden',
      }, now);
    }
    if (this._frames._lastFrameClockMs !== null) {
      const gapMs = Math.max(0, now - this._frames._lastFrameClockMs);
      if (this._frames.maxGapMs === null || gapMs > this._frames.maxGapMs) {
        this._frames.maxGapMs = Math.round(gapMs);
      }
      if (gapMs >= this.suspensionGapMs) {
        this._record('frame_gap', {
          gapMs: Math.round(gapMs),
          whileHidden: this._visibility.current === 'hidden',
        }, now);
      }
    }
    this._frames._lastFrameClockMs = now;
    this._frames.lastFrameAtMs = Math.round(elapsed);
    return true;
  }

  stop(reason = 'user', now = this.clock()) {
    if (!this.supported) {
      return false;
    }
    if (!this.active) {
      return false;
    }
    let status;
    if (reason === 'track_ended') {
      status = 'ended';
      this._track.endedEvents += 1;
      if (this._visibility.current === 'hidden') {
        this._track.endedWhileHidden += 1;
      }
    } else if (reason === 'unexpected_audio') {
      status = 'stopped_unexpected_audio';
      this._track.unexpectedAudio = true;
    } else if (reason === 'no_video') {
      status = 'stopped_no_video';
    } else if (reason === 'error') {
      status = 'error';
    } else {
      status = 'stopped_by_user';
    }
    this._stoppedStatus = status;
    this.active = false;
    this._record('stop', {
      reason,
      status,
      visibility: this._visibility.current,
    }, now);
    return true;
  }

  _deriveStatus() {
    if (!this.supported) {
      return 'unsupported';
    }
    if (this._stoppedStatus) {
      return this._stoppedStatus;
    }
    if (this.startedAtMs === null) {
      return 'not_started';
    }
    if (this._track.state === 'ended') {
      return 'ended';
    }
    if (this._track.state === 'muted') {
      return 'muted';
    }
    if (this._visibility.current === 'hidden') {
      return 'hidden_unverified';
    }
    if (this._track.state === 'live') {
      return 'active';
    }
    return 'track_unknown';
  }

  _backgroundVerdict() {
    if (this._visibility.hiddenEvents === 0) {
      return 'not_observed';
    }
    if (this._track.endedWhileHidden > 0) {
      return 'ended_observed';
    }
    if (this._track.mutedWhileHidden > 0) {
      return 'muted_observed';
    }
    return 'unknown';
  }

  _suspensionVerdict() {
    if (this._suspension.tickCount < 2) {
      return 'not_measured';
    }
    return this._suspension.gapEvents > 0 ? 'gap_observed' : 'no_gap_observed';
  }

  getSummary(now = this.clock()) {
    const status = this._deriveStatus();
    const elapsedMs = this.startedAtMs === null ? 0 : Math.round(this._elapsed(now));
    const currentHiddenMs = this._visibility.hiddenSinceMs === null
      ? 0
      : Math.max(0, elapsedMs - this._visibility.hiddenSinceMs);
    const backgroundVerdict = this._backgroundVerdict();
    const suspensionVerdict = this._suspensionVerdict();
    const lifecycle = { ...this._suspension.lifecycle };
    const lifecycleObserved = lifecycle.freeze + lifecycle.resume
      + lifecycle.pagehide + lifecycle.pageshow > 0;
    return {
      schemaVersion: BACKGROUND_DIAGNOSTIC_SCHEMA_VERSION,
      localOnly: true,
      transmitted: false,
      stored: false,
      savedPixels: false,
      audioRequested: false,
      autoRestart: false,
      supported: this.supported,
      active: this.active,
      started: this.startedAtMs !== null,
      status,
      statusLabel: BACKGROUND_STATUS_LABELS[status],
      elapsedMs,
      frames: {
        method: this.frameCounterSupported
          ? 'requestVideoFrameCallback'
          : 'not_supported',
        counted: this.frameCounterSupported,
        total: this.frameCounterSupported ? this._frames.total : null,
        whileHidden: this.frameCounterSupported ? this._frames.whileHidden : null,
        firstFrameAtMs: this._frames.firstFrameAtMs,
        lastFrameAtMs: this._frames.lastFrameAtMs,
        maxGapMs: this._frames.maxGapMs,
      },
      track: {
        videoCount: this._track.videoCount,
        audioCount: this._track.audioCount,
        state: this._track.state,
        stateLabel: BACKGROUND_TRACK_LABELS[this._track.state],
        readyState: this._track.readyState,
        muted: this._track.muted,
        enabled: this._track.enabled,
        displaySurface: this._track.displaySurfaceReported
          ? this._track.displaySurface
          : null,
        displaySurfaceReported: this._track.displaySurfaceReported,
        endedEvents: this._track.endedEvents,
        muteEvents: this._track.muteEvents,
        unmuteEvents: this._track.unmuteEvents,
        unexpectedAudio: this._track.unexpectedAudio,
      },
      visibility: {
        current: this._visibility.current,
        hiddenEvents: this._visibility.hiddenEvents,
        visibleEvents: this._visibility.visibleEvents,
        hiddenSinceMs: this._visibility.hiddenSinceMs === null
          ? null
          : Math.round(this._visibility.hiddenSinceMs),
        totalHiddenMs: Math.round(this._visibility.totalHiddenMs + currentHiddenMs),
        lastChangedAtMs: this._visibility.lastChangedAtMs,
      },
      background: {
        verdict: backgroundVerdict,
        verdictLabel: BACKGROUND_VERDICT_LABELS[backgroundVerdict],
        hiddenEvents: this._visibility.hiddenEvents,
        framesWhileHidden: this.frameCounterSupported
          ? this._frames.whileHidden
          : null,
        endedWhileHidden: this._track.endedWhileHidden,
        mutedWhileHidden: this._track.mutedWhileHidden,
        captureProof: false,
        lockDetection: 'not_available',
      },
      suspension: {
        timerIntervalMs: this.tickIntervalMs,
        thresholdMs: this.suspensionGapMs,
        tickCount: this._suspension.tickCount,
        gapEvents: this._suspension.gapEvents,
        maxGapMs: this._suspension.maxGapMs,
        lastGapAtMs: this._suspension.lastGapAtMs,
        verdict: suspensionVerdict,
        verdictLabel: BACKGROUND_SUSPENSION_LABELS[suspensionVerdict],
        lifecycle,
        lifecycleObserved,
        lifecycleLabel: lifecycleObserved
          ? BACKGROUND_LIFECYCLE_LABELS.observed
          : BACKGROUND_LIFECYCLE_LABELS.not_observed,
        lockDetection: 'not_available',
      },
      timeline: this._timeline.map((event) => ({ ...event })),
      timelineOmitted: this._timelineOmitted,
      maxTimelineEvents: this.maxTimelineEvents,
    };
  }
}

export function formatBackgroundEvent(event) {
  if (!event || typeof event !== 'object') {
    return '';
  }
  const atMs = Number.isFinite(event.atMs) ? event.atMs : 0;
  const seconds = Math.round(atMs) / 1000;
  const parts = [`+${seconds.toFixed(1)}s`, String(event.type ?? 'unknown')];
  if (event.gapMs !== undefined) {
    parts.push(`${event.gapMs}ms`);
  }
  if (event.hiddenMs !== undefined) {
    parts.push(`${event.hiddenMs}ms`);
  }
  if (event.whileHidden === true) {
    parts.push('hidden');
  }
  if (event.trackState !== undefined) {
    parts.push(`track=${event.trackState}`);
  }
  if (event.reason !== undefined) {
    parts.push(`reason=${event.reason}`);
  }
  return parts.join(' · ');
}
