export const LIMITATIONS = Object.freeze([
  'הדף בודק זמינות בסיסית של getDisplayMedia ומציג רק מה שהדפדפן דיווח. הוא לא מודד שיהוי, קצב פריימים, איכות, סנכרון שמע או יציבות לאורך 20 דקות.',
  'displaySurface וממדים הם דיווח של Safari על הרצועה שנבחרה. הם לא מוכיחים מה בחרתם ואין להסיק מהם שהשיתוף הוא מסך מלא, חלון או לשונית.',
  'אי אפשר לדעת מהדף אם השיתוף ממשיך כשהדף או Safari עוברים לרקע. ייתכן שהמערכת תעצור או תקפיא את הרצועה, ולכן צריך לבדוק את זה במכשיר אמיתי.',
  'הדף מבקש וידאו בלבד (audio: false). הוא לא מבקש מיקרופון, מצלמה או שמע, לא מקליט, לא שומר ולא שולח דבר. תמיכת שמע בשיתוף מסך לא נבדקת כאן.',
  'תוכן מוגן או DRM עשוי להופיע שחור או מוסתר. הניסוי לא מנסה לעקוף הגנה כזו.',
  'זה לא מקבל AirPlay ולא מחליף את ניסוי ScreenCaptureKit, S1, S2 או QA10. התוצאות כאן הן תצפית בדפדפן בלבד ואינן אישור לפרודקשן.',
]);

const SURFACE_LABELS = Object.freeze({
  monitor: 'מסך מלא (monitor)',
  window: 'חלון (window)',
  browser: 'לשונית או חלון דפדפן (browser)',
});

export function detectDisplayCapabilities(win = globalThis) {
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

function positiveNumber(value) {
  return typeof value === 'number' && Number.isFinite(value) && value > 0
    ? value
    : null;
}

function safeSettings(track) {
  if (!track || typeof track.getSettings !== 'function') {
    return {};
  }
  try {
    const settings = track.getSettings();
    return settings && typeof settings === 'object' ? settings : {};
  } catch {
    return {};
  }
}

function safeTrackList(stream, method) {
  if (!stream || typeof stream[method] !== 'function') {
    return [];
  }
  try {
    const tracks = stream[method]();
    return Array.isArray(tracks) ? tracks : [];
  } catch {
    return [];
  }
}

export function describeDisplaySurface(value) {
  const raw = typeof value === 'string' && value.trim() ? value.trim() : null;
  if (!raw) {
    return {
      value: null,
      reported: false,
      label: 'לא דווח על ידי הדפדפן',
      note: 'אין להסיק מכך שהשיתוף הוא מסך מלא או לשונית.',
    };
  }
  return {
    value: raw,
    reported: true,
    label: SURFACE_LABELS[raw] ?? `ערך לא מוכר: ${raw}`,
    note: 'כפי שדווח על ידי Safari. זו אינה הוכחה לתוכן שנלכד.',
  };
}

export function readVideoTrackReport(track, videoElement = null) {
  const settings = safeSettings(track);
  const settingsWidth = positiveNumber(settings.width);
  const settingsHeight = positiveNumber(settings.height);
  const metadataWidth = positiveNumber(videoElement?.videoWidth);
  const metadataHeight = positiveNumber(videoElement?.videoHeight);

  let width = null;
  let height = null;
  let dimensionSource = 'unavailable';

  if (settingsWidth && settingsHeight) {
    width = settingsWidth;
    height = settingsHeight;
    dimensionSource = 'track.getSettings()';
  } else if (metadataWidth && metadataHeight) {
    width = metadataWidth;
    height = metadataHeight;
    dimensionSource = 'video metadata';
  }

  return {
    kind: 'video',
    readyState: typeof track?.readyState === 'string' ? track.readyState : 'unknown',
    muted: Boolean(track?.muted),
    enabled: track?.enabled !== false,
    displaySurface: describeDisplaySurface(settings.displaySurface),
    width,
    height,
    dimensionSource,
    frameRate: positiveNumber(settings.frameRate),
  };
}

export function readAudioReport(stream) {
  const trackCount = safeTrackList(stream, 'getAudioTracks').length;
  if (trackCount === 0) {
    return {
      requested: false,
      trackCount: 0,
      state: 'none',
      label: 'לא התבקש; לא התקבלו רצועות שמע',
      note: 'הבקשה השתמשה ב־audio:false. תמיכת שמע בשיתוף מסך אינה נבדקת בדף הזה.',
    };
  }
  return {
    requested: false,
    trackCount,
    state: 'present',
    label:
      trackCount === 1
        ? 'הופיעה רצועת שמע אחת למרות audio:false'
        : `הופיעו ${trackCount} רצועות שמע למרות audio:false`,
    note: 'זו תוצאה חריגה. הרצועה תיעצר עם סיום השיתוף, ואין להסיק ממנה תמיכת שמע.',
  };
}

export function summarizeStream(stream, videoElement = null) {
  const videoTracks = safeTrackList(stream, 'getVideoTracks');
  const firstVideoTrack = videoTracks[0] ?? null;
  return {
    hasVideo: videoTracks.length > 0,
    videoTrackCount: videoTracks.length,
    video: firstVideoTrack
      ? readVideoTrackReport(firstVideoTrack, videoElement)
      : null,
    audio: readAudioReport(stream),
  };
}

export function stopStreamTracks(stream) {
  let stopped = 0;
  for (const track of safeTrackList(stream, 'getTracks')) {
    if (!track || typeof track.stop !== 'function') {
      continue;
    }
    try {
      track.stop();
      stopped += 1;
    } catch {
      // ממשיכים לעצור את שאר הרצועות גם אם רצועה אחת נכשלה.
    }
  }
  return stopped;
}

export function describeCaptureError(error) {
  const name = error && typeof error.name === 'string' ? error.name : '';
  switch (name) {
    case 'NotAllowedError':
      return 'ההרשאה נדחתה או שבוטלה. לא נלכד מסך.';
    case 'NotFoundError':
      return 'לא נמצא מקור שיתוף זמין.';
    case 'NotReadableError':
      return 'לא ניתן היה לקרוא את מקור השיתוף. ייתכן שיש נעילה או שגיאת מערכת.';
    case 'InvalidStateError':
      return 'הבקשה לא נקשרה ללחיצה תקפה, או שהדף אינו פעיל או בפוקוס.';
    case 'TypeError':
      return 'אפשרויות הבקשה אינן נתמכות על ידי הדפדפן.';
    case 'AbortError':
      return 'הבקשה הופסקה.';
    default:
      return name ? `הבקשה נכשלה (${name}).` : 'הבקשה נכשלה.';
  }
}

export class CaptureController {
  constructor({ video = null, onChange = () => {} } = {}) {
    this.video = video;
    this.onChange = onChange;
    this.stream = null;
    this.state = 'idle';
    this.lastReport = null;
    this._trackListeners = [];
    this._videoListeners = [];
  }

  get active() {
    return Boolean(this.stream);
  }

  attach(stream) {
    if (safeTrackList(stream, 'getVideoTracks').length === 0) {
      stopStreamTracks(stream);
      throw new Error('הזרם אינו מכיל רצועת וידאו.');
    }

    if (this.stream) {
      this.stop('replaced');
    }

    this.stream = stream;
    this.state = 'active';
    this._bindTrackEnded(stream);
    this._bindVideoMetadata();

    if (this.video) {
      this.video.muted = true;
      this.video.playsInline = true;
      try {
        this.video.srcObject = stream;
      } catch {
        // אם הדפדפן מסרב לצרף את הזרם, עדיין נשארים העצירה והניקוי.
      }
      if (typeof this.video.play === 'function') {
        try {
          const playing = this.video.play();
          if (playing && typeof playing.catch === 'function') {
            playing.catch(() => {});
          }
        } catch {
          // תצוגה מקומית נכשלה; הניקוי והעצירה ימשיכו לעבוד.
        }
      }
    }

    this.lastReport = summarizeStream(stream, this.video);
    this._emit('active');
    return this.lastReport;
  }

  refreshReport(reason = 'update') {
    if (this.stream) {
      this.lastReport = summarizeStream(this.stream, this.video);
      this._emit(reason);
    }
    return this.lastReport;
  }

  stop(reason = 'user') {
    if (!this.stream) {
      this._clearPreview();
      return false;
    }

    const stream = this.stream;
    this.stream = null;
    this._unbindTrackEnded();
    this._unbindVideoMetadata();
    this._clearPreview();
    stopStreamTracks(stream);

    let eventReason = 'stopped';
    if (reason === 'track-ended') {
      this.state = 'ended';
      eventReason = 'track-ended';
    } else if (reason === 'replaced') {
      this.state = 'replaced';
      eventReason = 'replaced';
    } else {
      this.state = 'stopped';
    }

    this._emit(eventReason);
    return true;
  }

  _bindTrackEnded(stream) {
    for (const track of safeTrackList(stream, 'getTracks')) {
      if (!track || typeof track.addEventListener !== 'function') {
        continue;
      }
      const listener = () => {
        this.stop('track-ended');
      };
      track.addEventListener('ended', listener);
      this._trackListeners.push({ track, listener });
    }
  }

  _unbindTrackEnded() {
    for (const { track, listener } of this._trackListeners) {
      try {
        track.removeEventListener('ended', listener);
      } catch {
        // מתעלמים מכשל בהסרת מאזין בזמן ניקוי.
      }
    }
    this._trackListeners = [];
  }

  _bindVideoMetadata() {
    if (!this.video || typeof this.video.addEventListener !== 'function') {
      return;
    }
    for (const eventName of ['loadedmetadata', 'resize']) {
      const listener = () => {
        this.refreshReport('metadata');
      };
      this.video.addEventListener(eventName, listener);
      this._videoListeners.push({ eventName, listener });
    }
  }

  _unbindVideoMetadata() {
    if (this.video && typeof this.video.removeEventListener === 'function') {
      for (const { eventName, listener } of this._videoListeners) {
        try {
          this.video.removeEventListener(eventName, listener);
        } catch {
          // מתעלמים מכשל בהסרת מאזין בזמן ניקוי.
        }
      }
    }
    this._videoListeners = [];
  }

  _clearPreview() {
    const video = this.video;
    if (!video) {
      return;
    }
    try {
      if (typeof video.pause === 'function') {
        video.pause();
      }
    } catch {
      // ממשיכים לנתק את הזרם גם אם pause נכשל.
    }
    try {
      video.srcObject = null;
    } catch {
      // srcObject אינו זמין ב־mock מסוים.
    }
    try {
      if (typeof video.removeAttribute === 'function') {
        video.removeAttribute('src');
      }
    } catch {
      // אין src להסרה.
    }
    try {
      if (typeof video.load === 'function') {
        video.load();
      }
    } catch {
      // load אינו זמין ב־mock מסוים.
    }
  }

  _emit(reason) {
    try {
      this.onChange({
        active: this.active,
        state: this.state,
        reason,
        report: this.lastReport,
      });
    } catch {
      // תקלה בממשק לא תמנע ניקוי או עצירת רצועות.
    }
  }
}

// Preview counters describe rendering only, never continuity of screen capture.
export function previewFrames(video) {
  try {
    const count = video.getVideoPlaybackQuality?.().totalVideoFrames ?? video.webkitDecodedFrameCount;
    return Number.isSafeInteger(count) && count >= 0 ? count : null;
  } catch { return null; }
}

export async function resumePreview(video, track) {
  if (track.readyState === 'ended') return 'ended';
  if (track.readyState !== 'live' || !track.enabled || track.muted) return 'muted';
  if (!video.paused) return 'running';
  try {
    await video.play();
    return video.paused ? 'blocked' : 'resumed';
  } catch { return 'blocked'; }
}
