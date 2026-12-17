import {
  CaptureController,
  describeCaptureError,
  detectDisplayCapabilities,
  resumePreview,
} from './core.mjs';

const byId = (id) => document.getElementById(id);

const UI = {
  secureWarning: byId('secure-warning'),
  consent: byId('consent'),
  start: byId('start-button'),
  stop: byId('stop-button'),
  resume: byId('resume-preview'),
  status: byId('status'),
  preview: byId('preview'),
  placeholder: byId('preview-placeholder'),
};

const capabilities = detectDisplayCapabilities(window);
let pending = false;
let pageLeaving = false;
let wasActive = false;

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
  UI.status.hidden = message === '';
  if (tone) {
    UI.status.dataset.tone = tone;
  } else {
    delete UI.status.dataset.tone;
  }
}

function renderCapabilities() {
  if (capabilities.supported) {
    UI.secureWarning.hidden = true;
    setText(UI.secureWarning, '');
    return;
  }
  UI.secureWarning.hidden = false;
  setText(
    UI.secureWarning,
    capabilities.secureContext
      ? 'הדפדפן הזה לא תומך בשיתוף מסך.'
      : 'צריך לפתוח את הדף בכתובת מאובטחת.',
  );
}

function syncControls() {
  const active = controller.active;
  UI.start.disabled = !(
    capabilities.supported
    && UI.consent.checked
    && !pending
    && !active
  );
  UI.start.hidden = active;
  UI.stop.hidden = !active;
  UI.stop.disabled = !active;
  UI.consent.disabled = !capabilities.supported || pending || active;
}

function setPreviewActive(active) {
  UI.preview.hidden = !active;
  UI.placeholder.hidden = active;
}

async function checkReturn() {
  const track = controller.stream?.getVideoTracks?.()[0];
  if (!track || document.hidden) {
    return;
  }
  if (track.readyState === 'ended') {
    controller.stop('track-ended');
    return;
  }
  const result = await resumePreview(UI.preview, track);
  if (document.hidden || controller.stream?.getVideoTracks?.()[0] !== track) {
    return;
  }
  UI.resume.hidden = result !== 'blocked';
  setStatus({
    muted: 'התמונה מושהת. ממתינים שתחזור.',
    running: 'השיתוף פעיל.',
    resumed: 'התצוגה חזרה לפעול.',
    blocked: 'התצוגה נעצרה. לחצו על «חדש תצוגה».',
  }[result]);
}

function handleControllerChange(event) {
  if (!event.active) {
    UI.resume.hidden = true;
  }
  if (event.reason === 'active') {
    UI.consent.checked = true;
    UI.consent.disabled = true;
    UI.resume.hidden = true;
    setPreviewActive(true);
    setStatus('השיתוף פעיל. אפשר לעצור בכל רגע.');
  } else if (event.reason === 'metadata') {
    setPreviewActive(true);
  } else if (event.reason === 'replaced') {
    // החלפת זרם פנימית; מיד מגיע אירוע active חדש.
  } else if (event.reason === 'track-ended') {
    UI.consent.checked = false;
    setPreviewActive(false);
    setStatus('השיתוף נעצר. אפשר להתחיל שוב בלחיצה על הכפתור.', 'warning');
  } else if (event.reason === 'stopped') {
    UI.consent.checked = false;
    setPreviewActive(false);
    setStatus('השיתוף הופסק.');
  }
  wasActive = event.active;
  syncControls();
}

const controller = new CaptureController({
  video: UI.preview,
  onChange: handleControllerChange,
});

function beginRequest() {
  if (pending || controller.active || !capabilities.supported || !UI.consent.checked) {
    return;
  }
  pending = true;
  syncControls();
  setStatus('בוחרים מקור שיתוף…');

  let request;
  try {
    // getDisplayMedia נקרא ישירות מתוך מחוות הלחיצה, לפני await.
    request = navigator.mediaDevices.getDisplayMedia({ video: true, audio: false });
  } catch (error) {
    pending = false;
    UI.consent.checked = false;
    syncControls();
    setStatus(describeCaptureError(error), 'error');
    return;
  }

  Promise.resolve(request)
    .then((stream) => {
      pending = false;
      try {
        if (pageLeaving) {
          stream.getTracks().forEach((track) => track.stop());
          return;
        }
        controller.attach(stream);
      } catch (error) {
        UI.consent.checked = false;
        syncControls();
        setPreviewActive(false);
        setStatus(describeCaptureError(error), 'error');
      }
    })
    .catch((error) => {
      pending = false;
      UI.consent.checked = false;
      syncControls();
      setPreviewActive(false);
      setStatus(describeCaptureError(error), 'error');
    });
}

UI.consent.addEventListener('change', syncControls);
UI.start.addEventListener('click', beginRequest);
UI.stop.addEventListener('click', () => {
  if (controller.active) {
    controller.stop('user');
  }
});
UI.resume.addEventListener('click', () => {
  if (!document.hidden && !pageLeaving) {
    checkReturn().catch(() => {});
  }
});

document.addEventListener('visibilitychange', () => {
  if (!controller.active) {
    return;
  }
  if (!document.hidden) {
    checkReturn().catch(() => {});
  } else if (wasActive) {
    UI.resume.hidden = true;
  }
});

window.addEventListener('pageshow', () => {
  pageLeaving = false;
  syncControls();
});
window.addEventListener('pagehide', () => {
  pageLeaving = true;
  if (controller.active) {
    controller.stop('user');
  }
});

renderCapabilities();
syncControls();
setPreviewActive(false);
setStatus(capabilities.supported ? 'טרם הופעל שיתוף.' : '');
if (!capabilities.supported) {
  UI.consent.checked = false;
  syncControls();
}
