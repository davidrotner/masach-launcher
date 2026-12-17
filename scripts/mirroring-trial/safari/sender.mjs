import { describeCaptureError, stopStreamTracks } from './core.mjs';
import { createSenderApi } from './sender-api.mjs';
import {
  SenderTrialController,
  detectSenderCapabilities,
  describeSenderError,
  senderReasonText,
} from './sender-core.mjs';

const byId = (id) => document.getElementById(id);

const UI = {
  warning: byId('sender-warning'),
  authButton: byId('auth-button'),
  authStatus: byId('auth-status'),
  roomField: byId('room-field'),
  roomSelect: byId('room-select'),
  consentField: byId('consent-field'),
  foregroundNote: byId('foreground-note'),
  sendConsent: byId('send-consent'),
  createSessionButton: byId('create-session-button'),
  startSendButton: byId('start-send-button'),
  stopSendButton: byId('stop-send-button'),
  senderStatus: byId('sender-status'),
};

const capabilities = detectSenderCapabilities(window);
const api = createSenderApi();
let senderStarting = false;
let pageLeaving = false;
let startRequestToken = 0;
let authFailed = false;
let lastSenderEvent = null;
let pendingCaptureStream = null;

const ACTIVE_TIP = 'השידור פעיל. לסיבוב התמונה לחצו ימינה או שמאלה בשלט הטלוויזיה.';

function setText(node, text) {
  if (node) {
    node.textContent = text;
  }
}

function setStatus(node, message, tone = '') {
  if (!node) {
    return;
  }
  node.textContent = message;
  node.hidden = message === '';
  if (tone) {
    node.dataset.tone = tone;
  } else {
    delete node.dataset.tone;
  }
}

function renderCapabilities() {
  if (capabilities.supported) {
    UI.warning.hidden = true;
    setText(UI.warning, '');
    return;
  }
  UI.warning.hidden = false;
  setText(
    UI.warning,
    capabilities.secureContext
      ? 'הדפדפן הזה לא תומך בשידור מהדף.'
      : 'צריך לפתוח את הדף בכתובת מאובטחת כדי לשדר.',
  );
}

function hasAuthenticatedOwner() {
  return senderController.ownerRooms.length > 0;
}

function senderEventMessage(event) {
  if (!event) {
    return '';
  }
  if (event.type === 'stopped') {
    return senderReasonText(event.stopReason);
  }
  if (event.type === 'error') {
    switch (event.stopReason) {
      case 'send_consent_required':
        return 'צריך לאשר שיתוף מסך לפני בקשת שידור.';
      case 'unsupported':
        return 'הדפדפן הזה לא תומך בשידור מהדף.';
      case 'not_authenticated':
      case 'authentication_failed':
        return 'לא הצלחנו להתחבר לחשבון. נסו שוב מהדף הזה.';
      case 'no_owner_room':
        return 'לא נמצאה טלוויזיה מחוברת.';
      case 'room_not_approved':
        return 'הטלוויזיה הזו לא זמינה כרגע.';
      case 'session_busy':
        return 'כבר יש בקשת שידור פתוחה. אפשר לבטל אותה ולנסות שוב.';
      case 'approval_required':
        return 'צריך לאשר שידור בטלוויזיה.';
      case 'session_not_ready':
        return 'אין בקשת שידור ממתינה.';
      default:
        return 'הבקשה לא נשלחה. נסו שוב.';
    }
  }
  if (event.type === 'starting') {
    return 'מתחבר לטלוויזיה…';
  }
  if (event.type === 'active') {
    return ACTIVE_TIP;
  }
  if (event.type === 'pending') {
    return 'בקשת השידור נשלחה. אשרו אותה בשלט של הטלוויזיה.';
  }
  if (event.type === 'pending_update' || event.type === 'signaling') {
    if (senderController.active) {
      return ACTIVE_TIP;
    }
    if (event.tvPhysicalApproved) {
      return 'הטלוויזיה מוכנה. לחצו על «התחל שידור».';
    }
    return 'ממתינים לאישור בטלוויזיה. אשרו בשלט הפיזי.';
  }
  if (event.type === 'pending_transient_error') {
    return 'אין חיבור כרגע. מנסים שוב…';
  }
  return '';
}

function syncControls() {
  const active = senderController.active;
  const pendingSession = Boolean(senderController.pending);
  const authenticated = hasAuthenticatedOwner();
  const roomChosen = Boolean(UI.roomSelect.value);
  const sendConsent = UI.sendConsent.checked;
  const busy = senderStarting;
  const multipleRooms = senderController.ownerRooms.length > 1;

  UI.authButton.hidden = !(capabilities.supported && authFailed);
  UI.authButton.disabled = !capabilities.supported || active || busy;
  UI.authStatus.hidden = UI.authStatus.textContent.trim() === '';

  UI.roomField.hidden = !(authenticated && multipleRooms) || active || pendingSession || busy;
  UI.roomSelect.disabled = !capabilities.supported || !authenticated || active || pendingSession || busy;

  UI.consentField.hidden = !capabilities.supported || !authenticated || active || pendingSession || busy;
  UI.foregroundNote.hidden = UI.consentField.hidden;
  UI.sendConsent.disabled = !capabilities.supported || !authenticated || active || pendingSession || busy;

  UI.createSessionButton.hidden = !(
    capabilities.supported
    && authenticated
    && !active
    && !pendingSession
    && !busy
  );
  UI.createSessionButton.disabled = !(
    capabilities.supported
    && authenticated
    && roomChosen
    && sendConsent
    && !active
    && !pendingSession
    && !busy
    && !pageLeaving
  );

  const tvApproved = Boolean(senderController.pending?.payload?.tvPhysicalApproved);
  const canStart = capabilities.supported
    && authenticated
    && sendConsent
    && tvApproved
    && pendingSession
    && !active
    && !busy
    && !document.hidden
    && !pageLeaving;
  UI.startSendButton.hidden = !canStart;
  UI.startSendButton.disabled = !canStart;

  UI.stopSendButton.hidden = !(active || pendingSession);
  UI.stopSendButton.disabled = !(active || pendingSession);
  UI.stopSendButton.textContent = active ? 'עצור שידור' : 'בטל בקשה';
  UI.stopSendButton.classList.toggle('btn--danger', active);
  UI.stopSendButton.classList.toggle('btn--secondary', !active);
}

function handleSenderChange(event) {
  lastSenderEvent = event;
  if (event.type === 'authenticated') {
    authFailed = false;
    setStatus(UI.authStatus, '');
    setStatus(UI.senderStatus, '');
  } else if (
    event.type === 'error'
    && ['authentication_failed', 'not_authenticated', 'no_owner_room'].includes(event.stopReason)
  ) {
    authFailed = true;
    setStatus(UI.authStatus, senderEventMessage(event), 'error');
    setStatus(UI.senderStatus, '');
  } else {
    const tone = event.type === 'error'
      ? 'error'
      : (event.type === 'stopped' && event.stopReason !== 'user' ? 'warning' : '');
    setStatus(UI.senderStatus, senderEventMessage(event), tone);
  }
  syncControls();
}

const senderController = new SenderTrialController({
  api,
  rtcFactory: (config) => new window.RTCPeerConnection(config),
  capabilities,
  onChange: handleSenderChange,
});

function populateRooms() {
  const rooms = senderController.ownerRooms;
  const fragment = document.createDocumentFragment();
  if (rooms.length === 0) {
    const option = document.createElement('option');
    option.value = '';
    option.textContent = 'לא נמצאה טלוויזיה';
    fragment.append(option);
  } else {
    for (const room of rooms) {
      const option = document.createElement('option');
      option.value = room.deviceId;
      option.textContent = room.roomName || 'טלוויזיה';
      fragment.append(option);
    }
  }
  UI.roomSelect.replaceChildren(fragment);
  if (rooms.length === 1) {
    UI.roomSelect.value = rooms[0].deviceId;
  }
  senderController.selectRoom(UI.roomSelect.value);
}

async function handleAuthClick() {
  if (!capabilities.supported || senderController.active || senderStarting) {
    return;
  }
  authFailed = false;
  UI.authButton.hidden = true;
  setStatus(UI.authStatus, 'בודק חיבור…');
  const rooms = await senderController.authenticate();
  populateRooms();
  if (rooms.length === 0) {
    UI.sendConsent.checked = false;
    try {
      await senderController.setSendConsent(false);
    } catch {
      // אין צורך בפעולה נוספת.
    }
  }
  syncControls();
}

async function handleSendConsentChange() {
  try {
    await senderController.setSendConsent(UI.sendConsent.checked);
  } catch {
    // מצב השידור נשאר כפי שהוא; הכפתורים מתרעננים בהמשך.
  }
  syncControls();
}

async function handleCreateSession() {
  if (!UI.roomSelect.value || !UI.sendConsent.checked || senderStarting) {
    return;
  }
  UI.createSessionButton.disabled = true;
  try {
    await senderController.setSendConsent(true);
    const ok = await senderController.requestSendSession(UI.roomSelect.value);
    if (!ok) {
      syncControls();
    }
  } catch {
    syncControls();
  }
}

async function handleStartSend() {
  if (senderStarting) {
    return;
  }
  const pending = senderController.pending;
  if (
    !pending
    || !pending.payload.tvPhysicalApproved
    || !senderController.sendConsent
    || !capabilities.supported
    || senderController.active
  ) {
    return;
  }
  if (document.hidden || pageLeaving) {
    setStatus(UI.senderStatus, 'השידור פועל רק כשהדף פתוח.', 'warning');
    return;
  }
  senderStarting = true;
  const token = ++startRequestToken;
  syncControls();
  setStatus(UI.senderStatus, 'מתחבר לטלוויזיה…');

  let stream;
  let request;
  try {
    // getDisplayMedia נקרא ישירות מתוך מחוות הלחיצה, לפני await.
    request = navigator.mediaDevices.getDisplayMedia({ video: true, audio: false });
  } catch (error) {
    senderStarting = false;
    syncControls();
    setStatus(UI.senderStatus, describeCaptureError(error), 'error');
    return;
  }
  try {
    stream = await request;
  } catch (error) {
    senderStarting = false;
    syncControls();
    setStatus(UI.senderStatus, describeCaptureError(error), 'error');
    return;
  }
  if (!stream) {
    senderStarting = false;
    syncControls();
    setStatus(UI.senderStatus, 'לא התקבל מקור שיתוף. נסו שוב.', 'error');
    return;
  }
  pendingCaptureStream = stream;
  if (token !== startRequestToken || pageLeaving || document.hidden) {
    stopStreamTracks(stream);
    pendingCaptureStream = null;
    senderStarting = false;
    if (!pageLeaving) {
      setStatus(UI.senderStatus, 'השידור פועל רק כשהדף פתוח. חזרו לדף ולחצו שוב.', 'warning');
    }
    syncControls();
    return;
  }

  try {
    const ok = await senderController.startSending(stream, {
      stopCapture: () => {
        try {
          stopStreamTracks(stream);
        } catch {
          // אין צורך בפעולה נוספת.
        }
      },
    });
    if (!ok) {
      stopStreamTracks(stream);
      if (!lastSenderEvent || lastSenderEvent.type === 'starting') {
        setStatus(UI.senderStatus, describeSenderError(null), 'error');
      }
    }
  } catch {
    try {
      await senderController.stop('failed');
    } catch {
      // אין ניסיון חוזר אוטומטי.
    }
    stopStreamTracks(stream);
    if (token === startRequestToken && !pageLeaving && !document.hidden) {
      setStatus(UI.senderStatus, 'השידור נכשל ונעצר. אפשר לנסות שוב מבקשה חדשה.', 'error');
    }
  }
  if (pendingCaptureStream === stream) {
    pendingCaptureStream = null;
  }
  senderStarting = false;
  syncControls();
}

async function handleStopSend() {
  startRequestToken += 1;
  if (!senderController.active && !senderController.pending) {
    return;
  }
  await senderController.stop('user');
  syncControls();
}

UI.sendConsent.addEventListener('change', () => {
  handleSendConsentChange().catch(() => {});
});
UI.authButton.addEventListener('click', () => {
  handleAuthClick().catch(() => syncControls());
});
UI.roomSelect.addEventListener('change', () => {
  senderController.selectRoom(UI.roomSelect.value);
  syncControls();
});
UI.createSessionButton.addEventListener('click', () => {
  if (UI.createSessionButton.disabled) {
    return;
  }
  handleCreateSession().catch(() => syncControls());
});
UI.startSendButton.addEventListener('click', () => {
  handleStartSend().catch(() => syncControls());
});
UI.stopSendButton.addEventListener('click', () => {
  handleStopSend().catch(() => syncControls());
});

document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    startRequestToken += 1;
    if (senderController.active) {
      senderController.handleBackground().catch(() => {});
    }
    syncControls();
    return;
  }
  if (senderController.active) {
    senderController.handleForegroundReturn().catch(() => {});
  }
  syncControls();
});

window.addEventListener('pagehide', () => {
  pageLeaving = true;
  startRequestToken += 1;
  if (pendingCaptureStream) {
    stopStreamTracks(pendingCaptureStream);
    pendingCaptureStream = null;
  }
  if (senderController.active || senderController.pending) {
    senderController.dispose().catch(() => {});
  }
});

window.addEventListener('pageshow', () => {
  pageLeaving = false;
  syncControls();
});

renderCapabilities();
if (!capabilities.supported) {
  setStatus(UI.authStatus, '');
}
syncControls();
if (capabilities.supported) {
  handleAuthClick().catch(() => syncControls());
}
