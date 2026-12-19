import { createApi, newRequestId } from './api.js?v=6';
import { beginBrowserPairing, readPairCodeFromHash, validatePairingCode } from './pairing.js?v=6';
import { validateLinkUrl } from './link-policy.js';
import {
  IMAGE_TRANSFER_HEADER_BYTES,
  PROFILE_COPY_FIELDS,
  activeGrants,
  appCatalogStateFromDerived,
  buildRoomList,
  canEditProfile,
  canLoadApps,
  canManageGrants,
  canOpenApps,
  homeMode,
  canOpenMediaPanel,
  canRequestAppOpen,
  canRequestScreenshot,
  canSaveProfile,
  canSendLink,
  canTypeInLocalField,
  mediaSelectionPolicy,
  canUseRemoteControl,
  canViewUpdates,
  cloneProfileDraft,
  commandOutcome,
  copySourceRooms,
  deriveAppCatalog,
  deriveProfileCopyPreview,
  deriveProfileCopyResult,
  deriveProfileDocument,
  deriveProfileWriteResult,
  deriveRoomStatus,
  deriveScreenshotContent,
  deriveScreenshotStatus,
  deriveTransferCancelResponse,
  deriveTransferCreateResponse,
  deriveTransferStatusResponse,
  errorPresentation,
  formatVerificationNumber,
  grantForDevice,
  guestApprovalFromError,
  hasPermission,
  isGuestApprovalRejected,
  localFieldCapability,
  moveProfilePackage,
  profileChangedFields,
  profileDraftEquals,
  profileDraftFrom,
  screenshotRejectionKey,
  sha256Hex,
  homeScreenshotCapability,
  toggleProfileHidden,
  transferErrorPresentation,
  transferRejectionKey,
  updateCommandOutcome,
  validateMediaSelection,
  validateLocalFieldText,
  validateProfileDraft,
} from './domain.js';
import {
  IMAGE_VERIFY_POLL_TIMEOUT_MS,
  MEDIA_HASH_SLICE_BYTES,
  VIDEO_VERIFY_POLL_TIMEOUT_MS,
  hashFileIncremental,
  pollTransferVerification,
  runTransferUpload,
} from './media.js';
import { formatCountdown, translate } from './i18n.js?v=6';
import {
  presentFeedback,
  renderApp,
  renderAppsCardOnly,
  renderFieldTypingCard, renderScreenshotCard,
  renderMediaPanelOnly,
  renderProfileEditorPreviewOnly,
  renderStatusCardOnly,
  renderTrustPanelOnly,
  renderUpdatePanelOnly,
  esc,
} from './ui.js?v=6';

const app = document.getElementById('app');
const announcer = document.getElementById('announcer');
const dialog = document.getElementById('confirm-dialog');

function initialProfileEditorState() {
  return {
    status: 'idle',
    profile: null,
    etag: null,
    revision: null,
    draft: null,
    dirty: false,
    busy: false,
    error: null,
    feedback: null,
    conflict: null,
    copy: {
      sourceDeviceId: '',
      fields: {
        order: true,
        hidden: true,
        selectionMode: false,
        motionEnabled: false,
        wallpaperId: false,
        roomName: false,
        nickname: false,
      },
      preview: null,
      loading: false,
      busy: false,
      feedback: null,
    },
  };
}

function initialLocalToolsState() {
  return {
    field: { draft: '', busy: false, feedback: null, focusId: null },
    screenshot: { busy: false, requestId: null, status: null, feedback: null, image: null },
  };
}

function initialMediaState() {
  return {
    status: 'idle',
    busy: false,
    cancelling: false,
    file: null,
    kind: null,
    fileName: '',
    mediaType: null,
    sizeBytes: 0,
    width: null,
    height: null,
    previewUrl: null,
    digest: null,
    transferId: null,
    approval: null,
    receivedBytes: 0,
    nextOffset: 0,
    totalBytes: 0,
    maxChunkBytes: 0,
    quota: null,
    expiresAt: null,
    receipt: null,
    rejectionReason: null,
    feedback: null,
  };
}

const lang = loadLanguage();
const initialState = {
  lang,
  route: detectPairRoute() ? 'pair' : 'app',
  mirroringEnabled: document.body?.dataset?.mirroring === 'enabled',
  gate: 'loading',
  gateNotice: null,
  gateError: null,
  pairSubmitting: false,
  pairCode: '',
  pairPending: null,
  session: null,
  devices: [],
  devicesStatus: 'idle',
  devicesError: null,
  refreshError: null,
  activeDeviceId: null,
  screen: 'rooms',
  appCatalogs: {},
  updates: {},
  grants: {},
  link: { draft: '', openMode: 'auto', busy: false, status: null },
  localTools: initialLocalToolsState(),
  media: initialMediaState(),
  profileEditor: initialProfileEditorState(),
  remoteFeedback: null,
  appsFeedback: null,
  appsBusy: false,
  remoteStopBusy: false,
  logoutBusy: false,
  nowMs: Date.now(),
};
const state = initialState;

const timers = new Map();
let pendingPair = null;
let pendingPairGen = 0;
let pairCountdownTimer = null;
let devicePollTimer = null;
let devicePollBusy = false;
let pendingConfirm = null;
let roomEpoch = 0;
let localFieldEpoch = 0;
let screenshotEpoch = 0;
let mediaEpoch = 0;
let mediaAbortController = null;
let commandQueue = [];
let queueBusy = false;
let footerAnnounceTimer = null;
let suppressUnauthorized = false;

const api = createApi({ onUnauthorized: handleUnauthorized });

function t(key, vars) {
  return translate(state.lang, key, vars);
}

function detectPairRoute() {
  const path = window.location.pathname;
  return Boolean(document.body?.dataset?.route === 'pair'
    || path === '/pair' || path === '/pair/' || path === '/pair.html');
}

function loadLanguage() {
  try {
    const saved = window.localStorage.getItem('masach.lang');
    return saved === 'en' || saved === 'he' ? saved : 'he';
  } catch {
    return 'he';
  }
}

function saveLanguage() {
  try {
    window.localStorage.setItem('masach.lang', state.lang);
  } catch {
    // Private mode or storage disabled: the UI still works in memory.
  }
}

function setTimer(key, fn, ms) {
  clearTimer(key);
  const id = window.setTimeout(() => {
    timers.delete(key);
    fn();
  }, ms);
  timers.set(key, id);
}

function clearTimer(key) {
  const id = timers.get(key);
  if (id !== undefined) {
    window.clearTimeout(id);
    timers.delete(key);
  }
}

function clearAllTimers() {
  for (const id of timers.values()) window.clearTimeout(id);
  timers.clear();
  if (pairCountdownTimer !== null) {
    window.clearInterval(pairCountdownTimer);
    pairCountdownTimer = null;
  }
  if (footerAnnounceTimer !== null) {
    window.clearTimeout(footerAnnounceTimer);
    footerAnnounceTimer = null;
  }
}

function sleep(ms) {
  return new Promise((resolve) => window.setTimeout(resolve, ms));
}

function announce(text) {
  if (!announcer) return;
  announcer.textContent = '';
  window.clearTimeout(footerAnnounceTimer);
  footerAnnounceTimer = window.setTimeout(() => {
    announcer.textContent = text;
  }, 30);
}

function isUnauthorized(err) {
  return Boolean(err && (err.status === 401 || err.code === 'unauthenticated' || err.code === 'session_expired'));
}

function isStale(err) {
  return Boolean(err && err.code === 'stale_request');
}

function presentError(err) {
  return errorPresentation(err);
}

function applyDocumentLanguage() {
  document.documentElement.lang = state.lang;
  document.documentElement.dir = state.lang === 'he' ? 'rtl' : 'ltr';
  document.title = t(state.route === 'pair' && state.gate !== 'session' ? 'gate.title' : 'app.title');
}

function captureFocus() {
  const active = document.activeElement;
  if (!active || !app || !app.contains(active)) return null;
  const key = active.getAttribute('data-focus-key');
  if (!key) return null;
  let selection = null;
  if (typeof active.selectionStart === 'number' && typeof active.selectionEnd === 'number') {
    selection = [active.selectionStart, active.selectionEnd];
  }
  return { key, selection };
}

function findFocusKey(key) {
  if (!key || !app) return null;
  const nodes = app.querySelectorAll('[data-focus-key]');
  for (const node of nodes) {
    if (node.getAttribute('data-focus-key') === key) return node;
  }
  return null;
}

function restoreFocus(snapshot) {
  if (!snapshot) return;
  const el = findFocusKey(snapshot.key);
  if (!el || el.disabled) return;
  try {
    el.focus({ preventScroll: true });
    if (snapshot.selection && typeof el.setSelectionRange === 'function') {
      el.setSelectionRange(snapshot.selection[0], snapshot.selection[1]);
    }
  } catch {
    // Focus restoration is best-effort.
  }
}

function focusScreenTitle() {
  const title = app.querySelector('[data-screen-title]');
  if (title) {
    try { title.focus({ preventScroll: true }); } catch { /* ignore */ }
  }
}

function focusPairCode() {
  const input = app.querySelector('#pair-code-input');
  if (input) {
    try { input.focus({ preventScroll: true }); input.select(); } catch { /* ignore */ }
  }
}

function render(options = {}) {
  syncLocalFieldContext();
  const focus = captureFocus();
  state.nowMs = Date.now();
  applyDocumentLanguage();
  app.innerHTML = renderApp(state, { now: () => Date.now() });
  if (options.focusKey) {
    const el = findFocusKey(options.focusKey);
    if (el) { try { el.focus({ preventScroll: true }); } catch { /* ignore */ } }
  } else {
    restoreFocus(focus);
  }
  if (options.focusTitle) focusScreenTitle();
}

function replaceInner(selector, html) {
  const el = app.querySelector(selector);
  if (!el) return;
  const focus = captureFocus();
  el.innerHTML = html;
  restoreFocus(focus);
}

function replaceElement(selector, html) {
  const old = app.querySelector(selector);
  if (!old) return;
  const focus = captureFocus();
  const holder = document.createElement('div');
  holder.innerHTML = html.trim();
  const next = holder.firstElementChild;
  if (!next) return;
  old.replaceWith(next);
  restoreFocus(focus);
}

function activeDevice() {
  if (!state.session) return null;
  const rooms = buildRoomList(state.session, state.devices);
  return rooms.find((device) => device.id === state.activeDeviceId) || null;
}

function activeGrant(device = activeDevice()) {
  if (!device || !state.session) return null;
  return grantForDevice(state.session, device);
}

function hasDeviceRead(session = state.session) {
  return activeGrants(session?.grants).some((grant) => hasPermission(grant, 'device.read'));
}

function resetRoomRuntime() {
  roomEpoch += 1;
  state.homeBusy = state.homeError = false;
  state.powerNote = null;
  localFieldEpoch += 1;
  screenshotEpoch += 1;
  resetMediaRuntime();
  commandQueue = [];
  state.remoteFeedback = null;
  state.appsFeedback = null;
  state.appsBusy = false;
  state.remoteStopBusy = false;
  state.link = { draft: '', openMode: 'auto', busy: false, status: null };
  state.localTools = initialLocalToolsState();
  state.appCatalogs = {};
  state.updates = {};
  state.grants = {};
  state.profileEditor = initialProfileEditorState();
}

function clearSessionData() {
  resetRoomRuntime();
  state.session = null;
  state.devices = [];
  state.devicesStatus = 'idle';
  state.devicesError = null;
  state.refreshError = null;
  state.activeDeviceId = null;
  state.screen = 'rooms';
  state.appCatalogs = {};
  state.updates = {};
  state.grants = {};
  state.remoteFeedback = null;
  state.appsFeedback = null;
  state.appsBusy = false;
  state.remoteStopBusy = false;
  state.link = { draft: '', openMode: 'auto', busy: false, status: null };
  state.localTools = initialLocalToolsState();
  state.pairPending = null;
  state.pairCode = '';
  state.pairSubmitting = false;
  state.logoutBusy = false;
}

/* -------------------------------------------------------------------------- */
/* Pairing                                                                    */
/* -------------------------------------------------------------------------- */

function stopPairRuntime() {
  pendingPairGen += 1;
  clearTimer('pairPoll');
  if (pairCountdownTimer !== null) {
    window.clearInterval(pairCountdownTimer);
    pairCountdownTimer = null;
  }
}

function abortPairToForm(gen, { errorKey = null, error = null, notice = null } = {}) {
  if (gen != null && gen !== pendingPairGen) return;
  stopPairRuntime();
  pendingPair = null;
  state.pairPending = null;
  state.pairCode = '';
  state.pairSubmitting = false;
  state.gate = 'pair-form';
  state.gateError = error || (errorKey ? { key: errorKey } : null);
  state.gateNotice = notice;
  render({ focusTitle: true });
}

function restartPairing() {
  stopPairRuntime();
  pendingPair = null;
  state.pairPending = null;
  state.pairCode = '';
  state.pairSubmitting = false;
  state.gate = 'pair-form';
  state.gateError = null;
  state.gateNotice = null;
  render({ focusTitle: true });
}

function startPairPending(pending) {
  pendingPairGen += 1;
  const gen = pendingPairGen;
  const parsedExpiry = Date.parse(pending.expiresAt);
  const expiresAtMs = Number.isFinite(parsedExpiry) ? parsedExpiry : Date.now() + 120000;
  pendingPair = {
    claimId: pending.claimId,
    pollSecret: pending.pollSecret,
    gen,
  };
  state.pairPending = {
    verificationNumber: pending.verificationNumber,
    expiresAtMs,
    retrying: false,
  };
  state.gate = 'pair-pending';
  state.pairCode = '';
  state.pairSubmitting = false;
  state.gateError = null;
  state.gateNotice = null;
  render({ focusTitle: true });
  const digits = String(pending.verificationNumber || '').replace(/\D/g, '').split('').join(' ');
  announce(`${t('gate.pendingTitle')}. ${t('gate.verificationAria', { digits })}`);
  startPairCountdown(gen);
  schedulePairPoll(gen, 900);
}

function startPairCountdown(gen) {
  if (pairCountdownTimer !== null) window.clearInterval(pairCountdownTimer);
  const tick = () => {
    if (gen !== pendingPairGen || state.gate !== 'pair-pending' || !state.pairPending) return;
    const remaining = state.pairPending.expiresAtMs - Date.now();
    const slot = app.querySelector('[data-slot="pair-countdown"]');
    if (slot) {
      slot.textContent = t('gate.pendingExpires', { time: formatCountdown(remaining, state.lang) });
    }
    if (remaining <= 0) {
      abortPairToForm(gen, { errorKey: 'gate.codeExpired' });
    }
  };
  tick();
  pairCountdownTimer = window.setInterval(tick, 250);
}

function updatePendingRetrySlot() {
  const slot = app.querySelector('[data-slot="pair-retrying"]');
  if (slot) slot.textContent = state.pairPending?.retrying ? t('gate.pendingRetrying') : '';
}

function schedulePairPoll(gen, delay) {
  if (gen !== pendingPairGen) return;
  clearTimer('pairPoll');
  setTimer('pairPoll', async () => {
    if (gen !== pendingPairGen || state.gate !== 'pair-pending' || !pendingPair) return;
    try {
      const res = await api.pollPairingClaim(pendingPair.claimId, pendingPair.pollSecret);
      if (gen !== pendingPairGen || state.gate !== 'pair-pending') return;
      if (res.status === 'pending_physical_approval') {
        if (res.verificationNumber && state.pairPending) {
          state.pairPending.verificationNumber = res.verificationNumber;
        }
        if (res.expiresAt && state.pairPending) {
          const parsed = Date.parse(res.expiresAt);
          if (Number.isFinite(parsed)) state.pairPending.expiresAtMs = parsed;
        }
        if (state.pairPending) state.pairPending.retrying = false;
        updatePendingRetrySlot();
        schedulePairPoll(gen, 1000);
        return;
      }
      if (res.status === 'approved') {
        stopPairRuntime();
        pendingPair = null;
        state.pairPending = null;
        await finishApprovedPairing();
        return;
      }
      if (res.status === 'rejected') {
        abortPairToForm(gen, { errorKey: 'gate.rejected' });
        return;
      }
      if (res.status === 'expired') {
        abortPairToForm(gen, { errorKey: 'gate.codeExpired' });
        return;
      }
      if (res.status === 'consumed') {
        abortPairToForm(gen, { errorKey: 'gate.consumed' });
        return;
      }
      schedulePairPoll(gen, 1200);
    } catch (err) {
      if (gen !== pendingPairGen || state.gate !== 'pair-pending') return;
      if (err && (err.code === 'network' || err.code === 'rate_limited')) {
        if (state.pairPending) state.pairPending.retrying = true;
        updatePendingRetrySlot();
        const wait = err.code === 'rate_limited'
          ? Math.max(3000, Number(err.retryAfter || 3) * 1000)
          : 3000;
        schedulePairPoll(gen, wait);
        return;
      }
      abortPairToForm(gen, { error: presentError(err) });
    }
  }, delay);
}

async function finishApprovedPairing() {
  stopPairRuntime();
  pendingPair = null;
  state.pairPending = null;
  state.gate = 'loading';
  state.gateError = null;
  render();
  try {
    const session = await api.getSession();
    await enterSession(session, { fromPair: true });
    focusScreenTitle();
  } catch (err) {
    if (isStale(err)) return;
    state.gate = 'pair-session-retry';
    state.gateError = presentError(err);
    render({ focusTitle: true });
  }
}

async function handlePairSubmit(event) {
  event.preventDefault();
  if (state.pairSubmitting) return;
  const input = app.querySelector('#pair-code-input');
  const code = input ? input.value : state.pairCode;
  state.pairCode = code;
  if (!validatePairingCode(code)) {
    state.gateError = { key: 'gate.codeInvalid' };
    render();
    focusPairCode();
    return;
  }
  state.pairSubmitting = true;
  state.gateError = null;
  state.gateNotice = null;
  render();
  try {
    const pending = await beginBrowserPairing(api, { code });
    state.pairCode = '';
    state.pairSubmitting = false;
    startPairPending(pending);
  } catch (err) {
    state.pairSubmitting = false;
    state.gateError = err && err.code === 'code_invalid'
      ? { key: 'gate.codeInvalid' }
      : presentError(err);
    render();
    focusPairCode();
  }
}

/* -------------------------------------------------------------------------- */
/* Session / devices                                                          */
/* -------------------------------------------------------------------------- */

async function boot() {
  state.route = detectPairRoute() ? 'pair' : 'app';
  if (state.route === 'pair') {
    state.gate = 'pair-form';
    const scanned = readPairCodeFromHash(window.location.hash);
    if (window.location.hash) {
      try { window.history.replaceState(null, '', window.location.pathname); } catch { /* ignore */ }
    }
    if (scanned) {
      // Scanned from the TV: code is filled in, one tap on Connect confirms.
      state.pairCode = scanned;
      state.pairScanned = true;
      render();
      const button = app.querySelector('[data-form="pair"] button[type="submit"]');
      if (button) { try { button.focus({ preventScroll: true }); } catch { /* ignore */ } }
      return;
    }
    render({ focusTitle: true });
    return;
  }
  state.gate = 'loading';
  render();
  await bootApp();
}

async function bootApp() {
  try {
    const session = await api.getSession();
    await enterSession(session, { fromPair: false });
    focusScreenTitle();
  } catch (err) {
    if (isUnauthorized(err)) {
      api.clearSession();
      state.gate = 'pair-form';
      state.gateError = null;
      state.gateNotice = null;
      render({ focusTitle: true });
      return;
    }
    if (isStale(err)) return;
    state.gate = 'boot-error';
    state.gateError = presentError(err);
    render({ focusTitle: true });
  }
}

async function enterSession(session, { fromPair }) {
  suppressUnauthorized = false;
  api.setSession(session);
  stopDevicePoll();
  clearSessionData();
  state.session = session;
  state.gate = 'session';
  state.gateError = null;
  state.gateNotice = null;
  state.pairPending = null;
  if (fromPair) {
    try { window.history.replaceState(null, '', '/'); } catch { /* ignore */ }
    state.route = 'app';
  }
  render();
  if (hasDeviceRead(session)) {
    await loadDevices({ silent: false });
  } else {
    state.devices = [];
    state.devicesStatus = 'ready';
    render();
  }
  startDevicePoll();
}

function stopDevicePoll() {
  if (devicePollTimer !== null) {
    window.clearInterval(devicePollTimer);
    devicePollTimer = null;
  }
  devicePollBusy = false;
}

function startDevicePoll() {
  stopDevicePoll();
  devicePollTimer = window.setInterval(() => {
    if (state.gate !== 'session' || document.visibilityState === 'hidden') return;
    if (hasDeviceRead()) {
      loadDevices({ silent: true });
    }
    if (state.screen === 'updates' && state.activeDeviceId) {
      const device = activeDevice();
      const grant = activeGrant(device);
      if (device && grant && canViewUpdates(grant, device)) {
        loadUpdateState(device.id, { silent: true });
      }
    }
    if (state.screen === 'remote' && state.activeDeviceId) {
      const device = activeDevice();
      const grant = activeGrant(device);
      if (device && grant && canLoadApps(grant)) {
        loadAppCatalog(device.id, { silent: true });
      }
    }
  }, 5000);
}

async function loadDevices({ silent = false }) {
  if (state.gate !== 'session') return;
  if (!hasDeviceRead()) return;
  if (!silent) {
    state.devicesStatus = 'loading';
    state.devicesError = null;
    render();
  }
  try {
    const data = await api.listDevices();
    if (state.gate !== 'session') return;
    state.devices = Array.isArray(data.devices) ? data.devices : [];
    state.devicesStatus = 'ready';
    state.devicesError = null;
    state.refreshError = null;
    applyDataUpdate();
  } catch (err) {
    if (isUnauthorized(err) || isStale(err) || state.gate !== 'session') return;
    if (!silent) {
      state.devicesStatus = 'error';
      state.devicesError = presentError(err);
      render();
    } else {
      state.refreshError = presentError(err);
      applyDataUpdate();
    }
  }
}

function applyDataUpdate() {
  if (state.gate !== 'session') return;
  state.nowMs = Date.now();
  if (!state.activeDeviceId || state.screen === 'rooms') {
    render();
    return;
  }
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) {
    resetRoomRuntime();
    state.activeDeviceId = null;
    state.screen = 'rooms';
    render();
    focusScreenTitle();
    return;
  }
  if (state.screen === 'remote') {
    patchRemoteLive();
  } else if (state.screen === 'media') {
    patchMediaPanel();
  } else if (state.screen === 'updates') {
    replaceInner('[data-slot="updates-panel"]', renderUpdatePanelOnly(state, device, grant));
  } else if (state.screen === 'trust') {
    replaceInner('[data-slot="trust-panel"]', renderTrustPanelOnly(state, device, grant));
  }
}

/* -------------------------------------------------------------------------- */
/* Room navigation & profile/apps                                             */
/* -------------------------------------------------------------------------- */

function selectRoom(deviceId) {
  if (!state.session) return;
  const rooms = buildRoomList(state.session, state.devices);
  const device = rooms.find((item) => item.id === deviceId);
  if (!device) return;
  if (state.activeDeviceId !== deviceId) {
    resetRoomRuntime();
  }
  state.activeDeviceId = deviceId;
  state.screen = 'remote';
  state.remoteFeedback = null;
  state.appsFeedback = null;
  state.remoteStopBusy = false;
  render({ focusTitle: true });
  const grant = activeGrant(device);
  if (grant && canLoadApps(grant)) {
    loadAppCatalog(deviceId, { force: true });
  }
}

function switchToRooms() {
  if (state.screen !== 'rooms') {
    resetRoomRuntime();
  }
  state.screen = 'rooms';
  render({ focusTitle: true });
}

function navigateTab(tab) {
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  if (tab === 'media') {
    if (!canOpenMediaPanel(grant, device, state.media)) return;
    state.screen = 'media';
    render({ focusTitle: true });
    return;
  }
  if (tab === 'edit') {
    if (!canEditProfile(grant)) return;
    state.screen = 'edit';
    if (state.profileEditor.status === 'idle' || state.profileEditor.status === 'error') {
      const pe = state.profileEditor;
      state.profileEditor = {
        ...pe,
        status: 'loading',
        error: null,
        feedback: null,
        conflict: null,
      };
      render({ focusTitle: true });
      loadProfileEditor(device.id);
    } else {
      render({ focusTitle: true });
    }
    return;
  }
  if (tab === 'updates') {
    if (grant.role !== 'room_owner' || !hasPermission(grant, 'update.read')) return;
    state.screen = 'updates';
    const existing = state.updates[device.id];
    if (!existing || existing.status !== 'ready') {
      state.updates[device.id] = {
        ...(existing || {}),
        status: 'loading',
        data: existing?.data || null,
        error: null,
        busy: false,
        modePending: false,
        commandStatus: existing?.commandStatus || null,
      };
      render({ focusTitle: true });
      loadUpdateState(device.id, { silent: false });
    } else {
      render({ focusTitle: true });
      loadUpdateState(device.id, { silent: true });
    }
    return;
  }
  if (tab === 'trust') {
    state.screen = 'trust';
    if (canManageGrants(grant)) {
      const existing = state.grants[device.id];
      if (!existing || existing.status === 'idle') {
        state.grants[device.id] = {
          ...(existing || {}),
          status: 'loading',
          data: existing?.data || [],
          error: null,
          busyGrantId: null,
          feedback: null,
        };
      }
      render({ focusTitle: true });
      loadGrants(device.id, { silent: existing?.status === 'ready' });
    } else {
      render({ focusTitle: true });
    }
    return;
  }
  state.screen = 'remote';
  render({ focusTitle: true });
  if (canLoadApps(grant)) loadAppCatalog(device.id);
}

async function loadAppCatalog(deviceId, { force = false, silent = false } = {}) {
  if (state.gate !== 'session') return;
  const device = buildRoomList(state.session, state.devices).find((d) => d.id === deviceId);
  const grant = device ? activeGrant(device) : null;
  if (!device || !grant || !canLoadApps(grant)) return;
  const prev = state.appCatalogs[deviceId];
  if (prev && prev.status === 'loading' && !force) return;
  if (!silent) {
    state.appCatalogs[deviceId] = {
      ...(prev || {}),
      status: 'loading',
      apps: [],
      error: null,
    };
    patchAppsSection(deviceId);
  }
  try {
    const catalog = await api.getAppCatalog(deviceId);
    if (state.gate !== 'session') return;
    const parsed = deriveAppCatalog(catalog);
    const next = appCatalogStateFromDerived(parsed);
    if (!catalogStateEqual(state.appCatalogs[deviceId], next)) {
      state.appCatalogs[deviceId] = next;
      patchAppsSection(deviceId);
    }
  } catch (err) {
    if (isUnauthorized(err) || isStale(err) || state.gate !== 'session') return;
    const next = {
      status: 'error',
      apps: [],
      error: presentError(err),
      revision: null,
      reportedAt: null,
    };
    if (!catalogStateEqual(state.appCatalogs[deviceId], next)) {
      state.appCatalogs[deviceId] = next;
      patchAppsSection(deviceId);
    }
  }
}

function catalogStateEqual(a, b) {
  if (!a || !b) return false;
  return a.status === b.status
    && a.revision === b.revision
    && a.reportedAt === b.reportedAt
    && JSON.stringify(a.apps || []) === JSON.stringify(b.apps || [])
    && JSON.stringify(a.error || null) === JSON.stringify(b.error || null);
}

function patchAppsSection(deviceId) {
  if (state.gate !== 'session' || state.screen !== 'remote' || state.activeDeviceId !== deviceId) return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant || !canLoadApps(grant)) return;
  replaceElement('[data-slot="apps-card"]', renderAppsCardOnly(state, device, grant));
}

/* -------------------------------------------------------------------------- */
/* Live patching for the remote screen                                        */
/* -------------------------------------------------------------------------- */

function patchFeedbackSlots() {
  const lang = state.lang;
  replaceInner('[data-slot="remote-feedback"]', presentFeedback(lang, state.remoteFeedback, 'status'));
  replaceInner('[data-slot="apps-feedback"]', presentFeedback(lang, state.appsFeedback, 'status'));
  replaceInner('[data-slot="link-feedback"]', presentFeedback(lang, state.link.status, 'status'));
}

function patchDpadControls(device, grant) {
  const status = deriveRoomStatus(device);
  const actions = ['nav.up', 'nav.down', 'nav.left', 'nav.right', 'select', 'back'];
  const supported = actions.every((action) => {
    const list = device.capabilities?.supportedActions || device.state?.capabilities?.supportedActions;
    return Array.isArray(list) ? list.includes(action) : true;
  });
  const enabled = canUseRemoteControl(grant, device, status) && supported;
  const buttons = app.querySelectorAll('.dpad-btn, [data-action="command"][data-command="back"]');
  for (const btn of buttons) {
    btn.disabled = !enabled;
  }
  const volumeRow = app.querySelector('.volume-row');
  if (volumeRow) {
    const canVolume = Boolean(device.pairedHome) && grant?.role === 'room_owner';
    volumeRow.hidden = !canVolume;
    for (const btn of volumeRow.querySelectorAll('button')) {
      btn.disabled = !canVolume || status.kind !== 'active';
    }
  }
  const homeBtn = app.querySelector('.key-row [data-action="go-home"]');
  if (homeBtn) homeBtn.disabled = state.homeBusy || !homeMode(grant, device);
  const notice = app.querySelector('[data-slot="dpad-disabled"]');
  if (notice) {
    notice.hidden = enabled;
    if (!enabled) notice.textContent = t('remote.dpadDisabled');
  }
}

function patchAppsControls(device, grant) {
  const status = deriveRoomStatus(device);
  const role = grant?.role || device.access?.role;
  const canOpen = (canOpenApps(grant, device, status) || homeMode(grant, device) === 'home') && role !== 'guest_share';
  const enabled = canOpen && !state.appsBusy && !state.homeBusy;
  const buttons = app.querySelectorAll('.app-btn');
  for (const btn of buttons) btn.disabled = !enabled;
  const notice = app.querySelector('[data-slot="apps-disabled"]');
  if (notice) {
    notice.hidden = canOpen;
    if (!canOpen) notice.textContent = t('remote.appsDisabled');
  }
}

function linkSendLabel(device, grant, role) {
  if (state.link.busy) return t('link.sending');
  if (role === 'guest_share') return t('link.sendGuest');
  return t('link.sendTo', { room: device.name || t('common.room') });
}

function patchLinkControls(device, grant) {
  const status = deriveRoomStatus(device);
  const role = grant?.role || device.access?.role;
  const canShare = hasPermission(grant, 'link.share') && role !== 'family_remote';
  const sendEnabled = canSendLink(grant, device, status) && !state.link.busy;
  const input = app.querySelector('#link-input');
  if (input) {
    input.disabled = !canShare;
    if (document.activeElement !== input) input.value = state.link.draft;
  }
  const fieldset = app.querySelector('.link-card fieldset');
  if (fieldset) fieldset.disabled = !canShare;
  const btn = app.querySelector('#link-send-btn');
  if (btn) {
    btn.disabled = !sendEnabled;
    const span = btn.querySelector('span');
    if (span) span.textContent = linkSendLabel(device, grant, role);
  }
  const reason = app.querySelector('[data-slot="link-disabled-reason"]');
  if (reason) {
    let why = '';
    if (!sendEnabled && !state.link.busy && canShare) {
      if (role === 'guest_share' && grant.scope?.kind === 'single_link_item'
        && typeof grant.scope.remainingItems === 'number' && grant.scope.remainingItems <= 0) {
        why = t('link.scopeExhausted');
      } else {
        why = t('link.sendDisabled');
      }
    }
    reason.hidden = !why;
    reason.textContent = why;
  }
  const stopBtn = app.querySelector('[data-action="stop-playback"]');
  if (stopBtn) stopBtn.disabled = state.remoteStopBusy;
}

function syncLocalFieldContext() {
  if (state.gate !== 'session') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  const status = device && grant ? deriveRoomStatus(device) : null;
  const canType = Boolean(device && grant && canTypeInLocalField(grant, device, status));
  const focus = canType && device.state?.localField ? device.state.localField : null;
  const expectedFocusId = focus ? focus.focusId : null;
  const fieldState = state.localTools.field;
  if (fieldState.focusId !== expectedFocusId) {
    const hadFocus = Boolean(fieldState.focusId);
    localFieldEpoch += 1;
    commandQueue = commandQueue.filter((item) => item.kind !== 'field');
    state.localTools.field = {
      draft: '',
      busy: false,
      focusId: expectedFocusId,
      feedback: expectedFocusId ? null : (hadFocus ? { tone: 'warn', key: 'field.lostFocus' } : null),
    };
  }
  const shot = state.localTools.screenshot;
  if ((shot.requestId || shot.image) && (!device || !grant || device.availability !== 'online' || !device.state)) {
    screenshotEpoch += 1;
    state.localTools.screenshot = {
      busy: false, requestId: null, status: null, feedback: null, image: null,
    };
  }
}

function invalidateScreenshotRuntime(feedback = null) {
  screenshotEpoch += 1;
  state.localTools.screenshot = {
    busy: false, requestId: null, status: null, feedback, image: null,
  };
}

function patchLocalTools() {
  if (state.gate !== 'session' || state.screen !== 'remote') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  replaceInner('[data-slot="local-tools"]', renderFieldTypingCard(state, device, grant));
  replaceInner('[data-slot="home-preview"]', renderScreenshotCard(state, device, grant));
}

function handleFieldSubmit(event) {
  event.preventDefault();
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  const field = state.localTools.field;
  if (field.busy) return;
  const input = app.querySelector('#local-field-input');
  const text = input ? input.value : field.draft;
  field.draft = text;
  const status = deriveRoomStatus(device);
  const cap = localFieldCapability(device);
  if (!cap.supported) {
    field.feedback = { tone: 'warn', key: 'field.unsupported' };
    patchLocalTools();
    return;
  }
  if (!canTypeInLocalField(grant, device, status) || !device.state?.localField) {
    field.feedback = { tone: 'warn', key: status.kind !== 'active' ? 'field.notHome' : 'field.inactive' };
    patchLocalTools();
    return;
  }
  const checked = validateLocalFieldText(text, cap.maxTextLength);
  if (!checked.ok) {
    field.feedback = { tone: 'error', key: checked.key };
    patchLocalTools();
    return;
  }
  if (commandQueue.length >= 12) {
    field.feedback = { tone: 'warn', key: 'field.timeout' };
    patchLocalTools();
    return;
  }
  const focus = device.state.localField;
  field.busy = true;
  field.feedback = { tone: 'pending', key: 'field.sending' };
  commandQueue.push({
    kind: 'field',
    action: 'field.type',
    params: { fieldToken: focus.token, focusId: focus.focusId, text },
    epoch: roomEpoch,
    deviceId: device.id,
    fieldEpoch: localFieldEpoch,
    focusId: focus.focusId,
  });
  patchLocalTools();
  processQueue();
}

async function handleRequestScreenshot() {
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  const status = deriveRoomStatus(device);
  const shot = state.localTools.screenshot;
  if (shot.busy) return;
  const cap = homeScreenshotCapability(device);
  if (!cap.supported) {
    shot.feedback = { tone: 'warn', key: 'screenshot.unsupported' };
    patchLocalTools();
    return;
  }
  if (!canRequestScreenshot(grant, device, status)) {
    shot.feedback = { tone: 'warn', key: 'screenshot.disabled' };
    patchLocalTools();
    return;
  }
  const epoch = ++screenshotEpoch;
  const requestId = newRequestId('shot');
  state.localTools.screenshot = {
    busy: true, requestId: null, status: null,
    feedback: { tone: 'pending', key: cap.requiresPhysicalApprovalPerCapture ? 'screenshot.requesting' : 'screenshot.fetching' }, image: null,
  };
  patchLocalTools();
  let receipt;
  try {
    receipt = await api.requestScreenshot(device.id, { requestId });
  } catch (err) {
    if (epoch !== screenshotEpoch || state.gate !== 'session' || state.activeDeviceId !== device.id) return;
    if (isUnauthorized(err) || isStale(err)) return;
    state.localTools.screenshot = {
      busy: false, requestId: null, status: null,
      feedback: presentError(err), image: null,
    };
    patchLocalTools();
    if (err && ['device_unavailable', 'no_live_connection', 'control_paused', 'approval_modal_active', 'conflict'].includes(err.code)) {
      loadDevices({ silent: true });
    }
    return;
  }
  if (epoch !== screenshotEpoch || state.gate !== 'session' || state.activeDeviceId !== device.id) return;
  if (!receipt || receipt.status !== 'pending_approval') {
    state.localTools.screenshot = {
      busy: false, requestId: null, status: null,
      feedback: { tone: 'error', key: 'screenshot.invalid' }, image: null,
    };
    patchLocalTools();
    return;
  }
  state.localTools.screenshot = {
    busy: true, requestId, status: { status: 'pending_approval' },
    feedback: { tone: 'pending', key: cap.requiresPhysicalApprovalPerCapture ? 'screenshot.pendingApproval' : 'screenshot.fetching' }, image: null,
  };
  patchLocalTools();
  await pollScreenshotStatus(device.id, requestId, epoch, cap);
}

async function pollScreenshotStatus(deviceId, requestId, epoch, cap) {
  const started = Date.now();
  const maxMs = 45000;
  let consecutiveErrors = 0;
  while (Date.now() - started < maxMs) {
    if (epoch !== screenshotEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return;
    let raw;
    try {
      // eslint-disable-next-line no-await-in-loop
      raw = await api.getScreenshotStatus(deviceId, requestId);
      consecutiveErrors = 0;
    } catch (err) {
      if (epoch !== screenshotEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return;
      if (isUnauthorized(err) || isStale(err)) return;
      if ((err?.code === 'network' || err?.code === 'device_unavailable') && consecutiveErrors < 2) {
        consecutiveErrors += 1;
        // eslint-disable-next-line no-await-in-loop
        await sleep(600);
        continue;
      }
      state.localTools.screenshot = {
        busy: false, requestId: null, status: null,
        feedback: presentError(err), image: null,
      };
      patchLocalTools();
      return;
    }
    if (epoch !== screenshotEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return;
    const parsed = deriveScreenshotStatus(raw, { deviceId, requestId });
    if (!parsed.valid) {
      state.localTools.screenshot = {
        busy: false, requestId: null, status: null,
        feedback: { tone: 'error', key: 'screenshot.invalid' }, image: null,
      };
      patchLocalTools();
      return;
    }
    if (parsed.status === 'pending_approval') {
      state.localTools.screenshot = {
        busy: true, requestId, status: parsed,
        feedback: { tone: 'pending', key: cap.requiresPhysicalApprovalPerCapture ? 'screenshot.pendingApproval' : 'screenshot.fetching' }, image: null,
      };
      patchLocalTools();
      // eslint-disable-next-line no-await-in-loop
      await sleep(350);
      continue;
    }
    if (parsed.status === 'ready') {
      state.localTools.screenshot = {
        busy: true, requestId, status: parsed,
        feedback: { tone: 'pending', key: 'screenshot.fetching' }, image: null,
      };
      patchLocalTools();
      let rawContent;
      try {
        // eslint-disable-next-line no-await-in-loop
        rawContent = await api.getScreenshotContent(deviceId, requestId);
      } catch (err) {
        if (epoch !== screenshotEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return;
        if (isUnauthorized(err) || isStale(err)) return;
        state.localTools.screenshot = {
          busy: false, requestId: null, status: parsed,
          feedback: presentError(err), image: null,
        };
        patchLocalTools();
        return;
      }
      if (epoch !== screenshotEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return;
      const content = deriveScreenshotContent(rawContent, { deviceId, requestId });
      if (!content.valid) {
        state.localTools.screenshot = {
          busy: false, requestId: null, status: parsed,
          feedback: { tone: 'error', key: 'screenshot.invalid' }, image: null,
        };
        patchLocalTools();
        return;
      }
      state.localTools.screenshot = {
        busy: false, requestId: null, status: parsed,
        feedback: { tone: 'ok', key: 'screenshot.delivered' }, image: content.image,
      };
      patchLocalTools();
      return;
    }
    const key = parsed.rejection ? screenshotRejectionKey(parsed.rejection.code) : 'screenshot.rejection.unknown';
    const tone = parsed.status === 'delivered' ? 'ok' : (parsed.status === 'rejected' || parsed.status === 'failed' ? 'error' : 'warn');
    state.localTools.screenshot = {
      busy: false, requestId: null, status: parsed,
      feedback: { tone, key }, image: null,
    };
    patchLocalTools();
    return;
  }
  if (epoch === screenshotEpoch && state.gate === 'session' && state.activeDeviceId === deviceId) {
    state.localTools.screenshot = {
      busy: false, requestId: null, status: null,
      feedback: { tone: 'warn', key: 'screenshot.timeout' }, image: null,
    };
    patchLocalTools();
  }
}

function clearScreenshotImage() {
  const shot = state.localTools.screenshot;
  if (!shot.image) return;
  state.localTools.screenshot = { ...shot, image: null, feedback: null };
  patchLocalTools();
}

/* -------------------------------------------------------------------------- */
/* 2.2 image picker, bounded chunks, resume & cleanup                         */
/* -------------------------------------------------------------------------- */

function releaseMediaPreview(media) {
  if (!media || typeof media.previewUrl !== 'string' || !media.previewUrl.startsWith('blob:')) return;
  try {
    if (typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
      URL.revokeObjectURL(media.previewUrl);
    }
  } catch {
    // Revocation is best effort; no preview URL is ever persisted.
  }
}

async function mediaPreviewDataUrl(buffer, mediaType) {
  if (typeof FileReader !== 'function' || typeof Blob !== 'function') return null;
  const dataUrl = await new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(typeof reader.result === 'string' ? reader.result : '');
    reader.onerror = () => reject(new Error('read_error'));
    reader.readAsDataURL(new Blob([buffer], { type: mediaType }));
  });
  if (typeof dataUrl !== 'string' || !dataUrl.startsWith(`data:${mediaType};base64,`)) return null;
  return dataUrl;
}

function abortMediaRequest() {
  if (!mediaAbortController) return;
  try { mediaAbortController.abort(); } catch { /* ignore */ }
  mediaAbortController = null;
}

function newMediaAbort() {
  abortMediaRequest();
  if (typeof AbortController !== 'function') return null;
  const controller = new AbortController();
  mediaAbortController = controller;
  return controller.signal;
}

function resetMediaRuntime() {
  mediaEpoch += 1;
  abortMediaRequest();
  if (state.media) releaseMediaPreview(state.media);
  state.media = initialMediaState();
}

function dropMediaFile(media) {
  releaseMediaPreview(media);
  return {
    ...media,
    file: null,
    previewUrl: null,
    digest: null,
    fileName: '',
    width: null,
    height: null,
  };
}

function mediaTargetOk(deviceId, grantId, epoch) {
  if (epoch !== mediaEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return false;
  const device = activeDevice();
  const grant = activeGrant(device);
  return Boolean(device && device.id === deviceId && grant && grant.grantId === grantId);
}

function mediaPanelHtml(device, grant) {
  const card = renderMediaPanelOnly(state, device, grant);
  if (card) return card;
  return `<div class="card placeholder"><p>${esc(t('media.unsupported'))}</p></div>`;
}

function patchMediaPanel() {
  if (state.gate !== 'session') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  const slot = app.querySelector('[data-slot="media-panel"]');
  if (!slot) return;
  if (state.screen === 'media') {
    replaceInner('[data-slot="media-panel"]', mediaPanelHtml(device, grant));
  } else if (state.screen === 'remote' && grant.role === 'guest_share') {
    replaceInner('[data-slot="media-panel"]', renderMediaPanelOnly(state, device, grant));
  }
}

async function handleMediaFileSelected(file) {
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant || !file || !canOpenMediaPanel(grant, device, state.media)) return;
  const current = state.media || initialMediaState();
  const terminal = ['ready_for_target', 'rejected', 'expired', 'cancelled'].includes(current.status);
  const locked = ['inspecting', 'hashing', 'creating', 'pending_approval', 'uploading', 'completing', 'verifying', 'cancelling', 'paused'].includes(current.status);
  if (current.busy || locked || (current.transferId && !terminal)) return;
  const policy = mediaSelectionPolicy(grant, device);
  if (!policy.allowImages && !policy.allowVideo) {
    state.media = {
      ...initialMediaState(),
      feedback: { tone: 'warn', key: grant.role === 'guest_share' ? 'media.scopeExhausted' : 'media.unsupported' },
    };
    patchMediaPanel();
    return;
  }
  releaseMediaPreview(current);
  const epoch = ++mediaEpoch;
  const signal = newMediaAbort();
  const currentOk = () => mediaTargetOk(device.id, grant.grantId, epoch)
    && !(signal && signal.aborted);
  state.media = {
    ...initialMediaState(),
    status: 'inspecting',
    busy: true,
    fileName: String(file.name || '').slice(0, 200),
    feedback: { tone: 'pending', key: 'media.status.inspecting' },
  };
  patchMediaPanel();
  try {
    const size = Number.isInteger(file.size) ? file.size : 0;
    const headerLength = Math.min(size, IMAGE_TRANSFER_HEADER_BYTES);
    const headerBuffer = await file.slice(0, headerLength).arrayBuffer();
    if (!currentOk()) return;
    const checked = validateMediaSelection({
      fileName: file.name,
      declaredType: file.type,
      sizeBytes: file.size,
      headerBytes: new Uint8Array(headerBuffer),
      allowImages: policy.allowImages,
      allowVideo: policy.allowVideo,
    });
    if (!checked.ok) {
      state.media = { ...initialMediaState(), feedback: { tone: 'error', key: checked.key } };
      patchMediaPanel();
      return;
    }
    if (checked.kind === 'video') {
      state.media = {
        ...initialMediaState(),
        status: 'hashing',
        busy: true,
        kind: 'video',
        fileName: String(file.name || '').slice(0, 200),
        file,
        mediaType: 'video/mp4',
        sizeBytes: checked.sizeBytes,
        totalBytes: checked.sizeBytes,
        receivedBytes: 0,
        nextOffset: 0,
        feedback: { tone: 'pending', key: 'media.status.hashing' },
      };
      patchMediaPanel();
      let lastPatch = 0;
      let digest;
      try {
        digest = await hashFileIncremental(file, {
          sliceBytes: MEDIA_HASH_SLICE_BYTES,
          signal,
          isCurrent: currentOk,
          onProgress: ({ hashedBytes, totalBytes }) => {
            if (!currentOk() || !state.media || state.media.status !== 'hashing') return;
            state.media = {
              ...state.media,
              receivedBytes: hashedBytes,
              nextOffset: hashedBytes,
              totalBytes,
            };
            const nowMs = Date.now();
            if (hashedBytes === totalBytes || nowMs - lastPatch >= 100) {
              lastPatch = nowMs;
              patchMediaPanel();
            }
          },
        });
      } catch (err) {
        if (!currentOk() || err?.code === 'stale_request') return;
        state.media = {
          ...initialMediaState(),
          feedback: { tone: 'error', key: err?.code === 'read_error' ? 'media.error.read' : 'media.error.invalidResponse' },
        };
        patchMediaPanel();
        return;
      }
      if (!currentOk()) return;
      if (typeof digest !== 'string' || !/^[0-9a-f]{64}$/.test(digest)) {
        state.media = { ...initialMediaState(), feedback: { tone: 'error', key: 'media.error.invalidResponse' } };
        patchMediaPanel();
        return;
      }
      state.media = {
        ...initialMediaState(),
        status: 'ready',
        kind: 'video',
        fileName: String(file.name || '').slice(0, 200),
        file,
        mediaType: 'video/mp4',
        sizeBytes: checked.sizeBytes,
        totalBytes: checked.sizeBytes,
        receivedBytes: 0,
        nextOffset: 0,
        previewUrl: null,
        digest,
      };
      patchMediaPanel();
      return;
    }
    const whole = await file.arrayBuffer();
    if (!currentOk()) return;
    let digest;
    try {
      digest = await sha256Hex(whole);
    } catch (err) {
      if (!currentOk()) return;
      state.media = {
        ...initialMediaState(),
        feedback: { tone: 'error', key: err?.code === 'crypto_unavailable' ? 'media.error.crypto' : 'media.error.read' },
      };
      patchMediaPanel();
      return;
    }
    if (!currentOk()) return;
    if (typeof digest !== 'string' || !/^[0-9a-f]{64}$/.test(digest)) {
      state.media = { ...initialMediaState(), feedback: { tone: 'error', key: 'media.error.invalidResponse' } };
      patchMediaPanel();
      return;
    }
    let previewUrl = null;
    try {
      previewUrl = await mediaPreviewDataUrl(whole, checked.mediaType);
    } catch {
      previewUrl = null;
    }
    if (!currentOk()) return;
    if (!previewUrl) {
      state.media = { ...initialMediaState(), feedback: { tone: 'error', key: 'media.error.read' } };
      patchMediaPanel();
      return;
    }
    state.media = {
      ...initialMediaState(),
      status: 'ready',
      kind: 'image',
      fileName: String(file.name || '').slice(0, 200),
      file,
      mediaType: checked.mediaType,
      sizeBytes: checked.sizeBytes,
      width: checked.width,
      height: checked.height,
      previewUrl,
      digest,
    };
    patchMediaPanel();
  } catch {
    if (!currentOk()) return;
    state.media = { ...initialMediaState(), feedback: { tone: 'error', key: 'media.error.read' } };
    patchMediaPanel();
  }
}

async function handleMediaSend(event) {
  if (event) event.preventDefault();
  const device = activeDevice();
  const grant = activeGrant(device);
  const media = state.media;
  if (!device || !grant || !media || media.busy) return;
  if (!media.file || !media.digest || !media.mediaType || !Number.isInteger(media.sizeBytes)) return;
  if (!['ready', 'pending_approval'].includes(media.status)) return;
  const mediaKind = media.kind || (media.mediaType === 'video/mp4' ? 'video' : 'image');
  const policy = mediaSelectionPolicy(grant, device);
  const kindAllowed = mediaKind === 'video' ? policy.allowVideo : policy.allowImages;
  if (!kindAllowed) {
    state.media = {
      ...media,
      feedback: {
        tone: 'warn',
        key: grant.role === 'guest_share' ? 'media.scopeExhausted'
          : mediaKind === 'video' ? 'media.error.video' : 'media.error.unsupported',
      },
    };
    patchMediaPanel();
    return;
  }
  const isGuest = grant.role === 'guest_share';
  const epoch = ++mediaEpoch;
  const signal = newMediaAbort();
  const payload = {
    kind: mediaKind,
    mediaType: media.mediaType,
    sizeBytes: media.sizeBytes,
    sha256: media.digest,
  };
  state.media = {
    ...media,
    busy: true,
    status: 'creating',
    cancelling: false,
    approval: null,
    transferId: null,
    receipt: null,
    rejectionReason: null,
    receivedBytes: 0,
    nextOffset: 0,
    totalBytes: media.sizeBytes,
    feedback: { tone: 'pending', key: isGuest ? 'media.guestRequesting' : 'media.status.creating' },
  };
  patchMediaPanel();
  let createdRaw;
  try {
    createdRaw = await api.createTransfer(device.id, { ...payload, signal });
  } catch (err) {
    if (!mediaTargetOk(device.id, grant.grantId, epoch)) return;
    if (isUnauthorized(err) || isStale(err)) return;
    const approval = guestApprovalFromError(err);
    if (approval) {
      state.media = {
        ...state.media,
        busy: false,
        status: 'pending_approval',
        approval,
        feedback: { tone: 'pending', key: 'media.status.pendingApproval' },
      };
      patchMediaPanel();
      return;
    }
    if (isGuestApprovalRejected(err)) {
      state.media = {
        ...state.media,
        busy: false,
        status: 'ready',
        approval: null,
        feedback: { tone: 'error', key: 'media.error.guestRejected' },
      };
      patchMediaPanel();
      return;
    }
    if (err?.code === 'forbidden' && err?.details?.reason === 'guest_item_consumed') {
      state.media = {
        ...state.media,
        busy: false,
        status: 'ready',
        feedback: transferErrorPresentation(err),
      };
      patchMediaPanel();
      refreshSessionSilent();
      return;
    }
    state.media = {
      ...state.media,
      busy: false,
      status: 'ready',
      feedback: transferErrorPresentation(err),
    };
    patchMediaPanel();
    if (err?.code === 'not_supported') loadDevices({ silent: true });
    return;
  }
  if (!mediaTargetOk(device.id, grant.grantId, epoch)) return;
  const created = deriveTransferCreateResponse(createdRaw, {
    deviceId: device.id,
    kind: payload.kind,
    mediaType: payload.mediaType,
    sizeBytes: payload.sizeBytes,
    sha256: payload.sha256,
  });
  if (!created.valid) {
    state.media = {
      ...state.media,
      busy: false,
      status: 'ready',
      feedback: { tone: 'error', key: 'media.error.invalidResponse' },
    };
    patchMediaPanel();
    return;
  }
  state.media = {
    ...state.media,
    busy: true,
    status: 'uploading',
    transferId: created.transferId,
    receivedBytes: 0,
    nextOffset: 0,
    totalBytes: created.sizeBytes,
    maxChunkBytes: created.maxChunkBytes,
    quota: created.quota,
    expiresAt: created.expiresAt,
    approval: null,
    feedback: { tone: 'pending', key: 'media.status.uploading' },
  };
  patchMediaPanel();
  if (isGuest) refreshSessionSilent();
  await runMediaUploadFlow({ epoch, device, grant, transfer: created, signal });
}

function handleMediaStage(epoch, deviceId, grantId, transferId, stage) {
  if (!mediaTargetOk(deviceId, grantId, epoch) || state.media.transferId !== transferId) return;
  if (!stage || typeof stage.stage !== 'string') return;
  if (stage.stage === 'uploading') {
    state.media = {
      ...state.media,
      status: 'uploading',
      busy: true,
      feedback: { tone: 'pending', key: 'media.status.uploading' },
    };
  } else if (stage.stage === 'completing') {
    state.media = {
      ...state.media,
      status: 'completing',
      busy: true,
      feedback: { tone: 'pending', key: 'media.status.completing' },
    };
  } else if (stage.stage === 'verifying') {
    state.media = {
      ...state.media,
      status: 'verifying',
      busy: true,
      feedback: { tone: 'pending', key: 'media.status.verifying' },
    };
  }
  patchMediaPanel();
}

function handleMediaProgress(epoch, deviceId, grantId, transferId, progress) {
  if (!mediaTargetOk(deviceId, grantId, epoch) || state.media.transferId !== transferId) return;
  if (!progress || !Number.isInteger(progress.receivedBytes)) return;
  state.media = {
    ...state.media,
    receivedBytes: progress.receivedBytes,
    nextOffset: Number.isInteger(progress.nextOffset) ? progress.nextOffset : progress.receivedBytes,
    maxChunkBytes: Number.isInteger(progress.maxChunkBytes) && progress.maxChunkBytes > 0
      ? progress.maxChunkBytes : state.media.maxChunkBytes,
    expiresAt: progress.expiresAt || state.media.expiresAt,
    feedback: state.media.status === 'uploading'
      ? { tone: 'pending', key: 'media.status.uploading' }
      : state.media.feedback,
  };
  patchMediaPanel();
}

function applyMediaTerminal(transferState, { epoch, device, grant, transferId, rejectionReason = null }) {
  if (!mediaTargetOk(device.id, grant.grantId, epoch) || state.media.transferId !== transferId) return;
  const media = state.media;
  if (transferState === 'rejected') {
    const reason = typeof rejectionReason === 'string' ? rejectionReason : media.rejectionReason;
    state.media = dropMediaFile({
      ...media,
      status: 'rejected',
      busy: false,
      cancelling: false,
      approval: null,
      receipt: null,
      rejectionReason: reason || null,
      feedback: { tone: 'error', key: reason ? transferRejectionKey(reason) : 'media.rejected.generic' },
    });
  } else if (transferState === 'expired') {
    state.media = dropMediaFile({
      ...media,
      status: 'expired',
      busy: false,
      cancelling: false,
      approval: null,
      receipt: null,
      feedback: { tone: 'warn', key: 'media.status.expired' },
    });
  } else if (transferState === 'cancelled') {
    state.media = dropMediaFile({
      ...media,
      status: 'cancelled',
      busy: false,
      cancelling: false,
      approval: null,
      receipt: null,
      feedback: { tone: 'warn', key: 'media.status.cancelled' },
    });
  } else {
    return;
  }
  patchMediaPanel();
}

function applyMediaFlowResult(result, { epoch, device, grant, transfer }) {
  if (!result || result.outcome === 'stale') return;
  if (!mediaTargetOk(device.id, grant.grantId, epoch) || state.media.transferId !== transfer.transferId) return;
  if (result.outcome === 'ready') {
    state.media = dropMediaFile({
      ...state.media,
      status: 'ready_for_target',
      busy: false,
      cancelling: false,
      receipt: result.receipt,
      rejectionReason: null,
      approval: null,
      feedback: { tone: 'ok', key: 'media.status.ready' },
    });
    patchMediaPanel();
    return;
  }
  if (result.outcome === 'terminal') {
    applyMediaTerminal(result.state, {
      epoch, device, grant, transferId: transfer.transferId, rejectionReason: result.rejectionReason,
    });
    return;
  }
  if (result.outcome === 'paused') {
    const err = result.error;
    if (isUnauthorized(err) || isStale(err)) return;
    let feedback;
    if (!err) feedback = { tone: 'warn', key: 'media.status.paused' };
    else if (err.code === 'verify_timeout') feedback = { tone: 'warn', key: 'media.error.verifyTimeout' };
    else if (err.code === 'invalid_response') feedback = { tone: 'error', key: 'media.error.invalidResponse' };
    else if (err.code === 'crypto_unavailable') feedback = { tone: 'error', key: 'media.error.crypto' };
    else if (err.code === 'read_error') feedback = { tone: 'error', key: 'media.error.read' };
    else if (err.name === 'MediaFlowError') feedback = { tone: 'error', key: 'media.error.invalidState' };
    else feedback = transferErrorPresentation(err);
    const nextOffset = Number.isInteger(result.receivedBytes)
      ? Math.min(Math.max(result.receivedBytes, 0), state.media.sizeBytes)
      : state.media.receivedBytes;
    state.media = {
      ...state.media,
      status: 'paused',
      busy: false,
      cancelling: false,
      receivedBytes: nextOffset,
      nextOffset,
      feedback,
    };
    patchMediaPanel();
  }
}

async function runMediaUploadFlow({ epoch, device, grant, transfer, signal, startOffset = 0 }) {
  const media = state.media;
  if (!media || !media.file || media.transferId !== transfer.transferId) return;
  const transferInfo = {
    transferId: transfer.transferId,
    deviceId: transfer.deviceId || device.id,
    kind: transfer.kind || media.kind || (transfer.mediaType === 'video/mp4' ? 'video' : 'image'),
    mediaType: transfer.mediaType || media.mediaType,
    sizeBytes: transfer.sizeBytes,
    sha256: transfer.sha256,
    maxChunkBytes: transfer.maxChunkBytes || media.maxChunkBytes,
  };
  let result;
  try {
    result = await runTransferUpload({
      api,
      file: media.file,
      transfer: transferInfo,
      startOffset,
      signal,
      isCurrent: () => mediaTargetOk(device.id, grant.grantId, epoch)
        && !(signal && signal.aborted)
        && state.media.transferId === transferInfo.transferId,
      digestBytes: (bytes) => sha256Hex(bytes),
      sleep,
      maxVerifyMs: transferInfo.kind === 'video' ? VIDEO_VERIFY_POLL_TIMEOUT_MS : IMAGE_VERIFY_POLL_TIMEOUT_MS,
      onStage: (stage) => handleMediaStage(epoch, device.id, grant.grantId, transferInfo.transferId, stage),
      onProgress: (progress) => handleMediaProgress(
        epoch, device.id, grant.grantId, transferInfo.transferId, progress,
      ),
    });
  } catch (err) {
    result = {
      outcome: 'paused',
      phase: 'unknown',
      error: err,
      receivedBytes: state.media.receivedBytes || 0,
    };
  }
  if (!mediaTargetOk(device.id, grant.grantId, epoch)
    || state.media.transferId !== transferInfo.transferId) return;
  applyMediaFlowResult(result, { epoch, device, grant, transfer: transferInfo });
}

async function runMediaVerificationPoll({ epoch, device, grant, transfer, signal }) {
  let result;
  try {
    result = await pollTransferVerification({
      api,
      transfer,
      signal,
      sleep,
      isCurrent: () => mediaTargetOk(device.id, grant.grantId, epoch)
        && !(signal && signal.aborted)
        && state.media.transferId === transfer.transferId,
      maxVerifyMs: transfer.kind === 'video' ? VIDEO_VERIFY_POLL_TIMEOUT_MS : IMAGE_VERIFY_POLL_TIMEOUT_MS,
      onStage: (stage) => handleMediaStage(epoch, device.id, grant.grantId, transfer.transferId, stage),
    });
  } catch (err) {
    result = {
      outcome: 'paused',
      phase: 'verify',
      error: err,
      receivedBytes: transfer.sizeBytes,
    };
  }
  if (!mediaTargetOk(device.id, grant.grantId, epoch)
    || state.media.transferId !== transfer.transferId) return;
  applyMediaFlowResult(result, { epoch, device, grant, transfer });
}

async function handleMediaResume() {
  const device = activeDevice();
  const grant = activeGrant(device);
  const media = state.media;
  if (!device || !grant || !media || media.busy || media.status !== 'paused') return;
  if (!media.transferId || !media.file || !media.digest) return;
  const epoch = ++mediaEpoch;
  const signal = newMediaAbort();
  state.media = {
    ...media,
    busy: true,
    status: 'resuming',
    cancelling: false,
    feedback: { tone: 'pending', key: 'media.status.resuming' },
  };
  patchMediaPanel();
  let raw;
  try {
    raw = await api.getTransferStatus(media.transferId, { signal });
  } catch (err) {
    if (!mediaTargetOk(device.id, grant.grantId, epoch) || state.media.transferId !== media.transferId) return;
    if (isUnauthorized(err) || isStale(err)) return;
    state.media = {
      ...state.media,
      busy: false,
      status: 'paused',
      feedback: transferErrorPresentation(err),
    };
    patchMediaPanel();
    return;
  }
  if (!mediaTargetOk(device.id, grant.grantId, epoch) || state.media.transferId !== media.transferId) return;
  const parsed = deriveTransferStatusResponse(raw, {
    transferId: media.transferId,
    deviceId: device.id,
    kind: media.kind || (media.mediaType === 'video/mp4' ? 'video' : 'image'),
    mediaType: media.mediaType,
    sizeBytes: media.sizeBytes,
    sha256: media.digest,
  });
  if (!parsed.valid) {
    state.media = {
      ...state.media,
      busy: false,
      status: 'paused',
      feedback: { tone: 'error', key: 'media.error.invalidResponse' },
    };
    patchMediaPanel();
    return;
  }
  const transferInfo = {
    transferId: media.transferId,
    deviceId: device.id,
    kind: media.kind || (media.mediaType === 'video/mp4' ? 'video' : 'image'),
    mediaType: media.mediaType,
    sizeBytes: media.sizeBytes,
    sha256: media.digest,
    maxChunkBytes: Number.isInteger(media.maxChunkBytes) && media.maxChunkBytes > 0
      ? media.maxChunkBytes : 0,
  };
  if (parsed.state === 'ready_for_target') {
    applyMediaFlowResult(
      { outcome: 'ready', receipt: parsed.receipt, state: parsed.state },
      { epoch, device, grant, transfer: transferInfo },
    );
    return;
  }
  if (['rejected', 'expired', 'cancelled'].includes(parsed.state)) {
    applyMediaTerminal(parsed.state, { epoch, device, grant, transferId: media.transferId });
    return;
  }
  if (parsed.state === 'verifying') {
    state.media = {
      ...state.media,
      busy: true,
      status: 'verifying',
      receivedBytes: parsed.nextOffset,
      nextOffset: parsed.nextOffset,
      expiresAt: parsed.expiresAt,
      feedback: { tone: 'pending', key: 'media.status.verifying' },
    };
    patchMediaPanel();
    await runMediaVerificationPoll({ epoch, device, grant, transfer: transferInfo, signal });
    return;
  }
  if (!Number.isInteger(transferInfo.maxChunkBytes) || transferInfo.maxChunkBytes < 1) {
    state.media = {
      ...state.media,
      busy: false,
      status: 'paused',
      feedback: { tone: 'error', key: 'media.error.invalidState' },
    };
    patchMediaPanel();
    return;
  }
  state.media = {
    ...state.media,
    busy: true,
    status: 'uploading',
    receivedBytes: parsed.nextOffset,
    nextOffset: parsed.nextOffset,
    expiresAt: parsed.expiresAt,
    feedback: { tone: 'pending', key: 'media.status.resuming' },
  };
  patchMediaPanel();
  await runMediaUploadFlow({
    epoch, device, grant, transfer: transferInfo, signal, startOffset: parsed.nextOffset,
  });
}

async function handleMediaCancel() {
  const device = activeDevice();
  const grant = activeGrant(device);
  const media = state.media;
  if (!device || !grant || !media || !media.transferId || media.status === 'cancelling') return;
  if (['ready_for_target', 'rejected', 'expired', 'cancelled'].includes(media.status)) return;
  const transferId = media.transferId;
  const epoch = ++mediaEpoch;
  const signal = newMediaAbort();
  state.media = {
    ...media,
    busy: true,
    status: 'cancelling',
    cancelling: true,
    feedback: { tone: 'pending', key: 'media.cancelling' },
  };
  patchMediaPanel();
  let raw;
  try {
    raw = await api.cancelTransfer(transferId, { signal });
  } catch (err) {
    if (epoch !== mediaEpoch || state.gate !== 'session' || state.activeDeviceId !== device.id
      || state.media.transferId !== transferId) return;
    if (isUnauthorized(err) || isStale(err)) return;
    const presented = transferErrorPresentation(err);
    state.media = {
      ...state.media,
      busy: false,
      status: 'paused',
      cancelling: false,
      feedback: {
        ...presented,
        key: 'media.error.cancelFailed',
      },
    };
    patchMediaPanel();
    return;
  }
  if (epoch !== mediaEpoch || state.gate !== 'session' || state.activeDeviceId !== device.id
    || state.media.transferId !== transferId) return;
  const parsed = deriveTransferCancelResponse(raw, { transferId });
  if (!parsed.valid) {
    state.media = {
      ...state.media,
      busy: false,
      status: 'paused',
      cancelling: false,
      feedback: { tone: 'error', key: 'media.error.cancelFailed' },
    };
    patchMediaPanel();
    return;
  }
  const previous = state.media;
  releaseMediaPreview(previous);
  state.media = {
    ...initialMediaState(),
    status: 'cancelled',
    transferId,
    kind: previous.kind || null,
    mediaType: previous.mediaType,
    sizeBytes: previous.sizeBytes,
    receivedBytes: previous.receivedBytes,
    totalBytes: previous.sizeBytes,
    feedback: { tone: 'warn', key: 'media.status.cancelled' },
  };
  if (signal) abortMediaRequest();
  patchMediaPanel();
}

function handleMediaLocalCancel() {
  const media = state.media;
  if (!media || !media.busy || media.transferId) return;
  if (!['inspecting', 'hashing'].includes(media.status)) return;
  mediaEpoch += 1;
  abortMediaRequest();
  releaseMediaPreview(media);
  state.media = {
    ...initialMediaState(),
    feedback: { tone: 'warn', key: 'media.cancelledLocal' },
  };
  const input = app.querySelector('#media-file-input');
  if (input) input.value = '';
  patchMediaPanel();
}

function handleMediaClear() {
  const media = state.media;
  if (!media || media.busy) return;
  const terminal = ['ready_for_target', 'rejected', 'expired', 'cancelled'].includes(media.status);
  if (media.transferId && !terminal) return;
  mediaEpoch += 1;
  abortMediaRequest();
  releaseMediaPreview(media);
  state.media = initialMediaState();
  const input = app.querySelector('#media-file-input');
  if (input) input.value = '';
  patchMediaPanel();
}

function patchRemoteLive() {
  if (state.gate !== 'session') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  syncLocalFieldContext();
  state.nowMs = Date.now();
  const statusEl = app.querySelector('[data-slot="room-status"]');
  if (statusEl) {
    const holder = document.createElement('div');
    holder.innerHTML = renderStatusCardOnly(state, device, grant).trim();
    const next = holder.firstElementChild;
    if (next) {
      const focus = captureFocus();
      statusEl.replaceWith(next);
      restoreFocus(focus);
    }
  }
  patchDpadControls(device, grant);
  patchAppsControls(device, grant);
  patchLinkControls(device, grant);
  patchLocalTools();
  patchMediaPanel();
  patchFeedbackSlots();
}

function patchUpdatesPanel() {
  if (state.gate !== 'session' || state.screen !== 'updates') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  replaceInner('[data-slot="updates-panel"]', renderUpdatePanelOnly(state, device, grant));
}

function patchTrustPanel() {
  if (state.gate !== 'session' || state.screen !== 'trust') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  replaceInner('[data-slot="trust-panel"]', renderTrustPanelOnly(state, device, grant));
}

/* -------------------------------------------------------------------------- */
/* Remote commands                                                            */
/* -------------------------------------------------------------------------- */

const TAP_ACTIONS = new Set(['nav.left', 'nav.right', 'nav.up', 'nav.down', 'select', 'back']);

function actionSupported(device, action) {
  const list = device?.capabilities?.supportedActions || device?.state?.capabilities?.supportedActions;
  return Array.isArray(list) ? list.includes(action) : true;
}

function enqueueCommand({ kind, action, params }) {
  const device = activeDevice();
  if (!device) return false;
  if (commandQueue.length >= 12) return false;
  commandQueue.push({
    kind, action, params,
    epoch: roomEpoch,
    deviceId: device.id,
  });
  processQueue();
  return true;
}

async function processQueue() {
  if (queueBusy) return;
  queueBusy = true;
  try {
    while (commandQueue.length) {
      const item = commandQueue.shift();
      if (item.epoch !== roomEpoch) continue;
      // eslint-disable-next-line no-await-in-loop
      await executeCommandItem(item);
    }
  } finally {
    queueBusy = false;
  }
}

function fieldItemStillValid(item) {
  if (item.kind !== 'field') return true;
  if (item.epoch !== roomEpoch || item.fieldEpoch !== localFieldEpoch || state.gate !== 'session') return false;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant || device.id !== item.deviceId) return false;
  if (!canTypeInLocalField(grant, device)) return false;
  const focus = device.state?.localField;
  return Boolean(focus && focus.focusId === item.focusId && focus.token === item.params.fieldToken);
}

async function executeCommandItem(item) {
  const { kind, action, params, deviceId, epoch } = item;
  if (!fieldItemStillValid(item)) return;
  const requestId = newRequestId(kind === 'link' ? 'lnk' : kind === 'app' ? 'app' : kind === 'field' ? 'fld' : 'cmd');
  let receipt;
  try {
    receipt = kind === 'field'
      ? await api.typeLocalField(deviceId, {
        requestId, fieldToken: params.fieldToken, focusId: params.focusId, text: params.text,
      })
      : await api.submitCommand(deviceId, { requestId, action, params });
  } catch (err) {
    if (isUnauthorized(err) || isStale(err) || epoch !== roomEpoch) return;
    if (kind === 'field' && !fieldItemStillValid(item)) return;
    handleCommandFailure(item, err);
    return;
  }
  if (epoch !== roomEpoch || state.gate !== 'session') return;
  if (kind === 'field' && !fieldItemStillValid(item)) return;
  if (kind === 'link') {
    const device = activeDevice();
    const grant = activeGrant(device);
    const role = grant?.role;
    state.link.status = {
      tone: 'pending',
      key: role === 'guest_share' ? 'link.pendingGuest' : 'link.pendingOwner',
    };
    patchLinkControls(device, grant);
    patchFeedbackSlots();
  }
  const status = await pollCommandStatus(
    deviceId, requestId, epoch, kind === 'link',
    kind === 'field' ? () => fieldItemStillValid(item) : null,
  );
  if (status === null || epoch !== roomEpoch || state.gate !== 'session') return;
  if (kind === 'field' && !fieldItemStillValid(item)) return;
  applyCommandTerminal(item, status);
}

async function pollCommandStatus(deviceId, requestId, epoch, isLink, guard = null) {
  const start = Date.now();
  const maxMs = isLink ? 45000 : 9000;
  let consecutiveErrors = 0;
  while (Date.now() - start < maxMs) {
    if (epoch !== roomEpoch || state.gate !== 'session' || (guard && !guard())) return null;
    let st;
    try {
      // eslint-disable-next-line no-await-in-loop
      st = await api.getCommandStatus(deviceId, requestId);
      consecutiveErrors = 0;
    } catch (err) {
      if (isUnauthorized(err) || isStale(err) || epoch !== roomEpoch) return null;
      if (err && err.code === 'network' && consecutiveErrors < 2) {
        consecutiveErrors += 1;
        // eslint-disable-next-line no-await-in-loop
        await sleep(600);
        continue;
      }
      return { pollError: err };
    }
    if (epoch !== roomEpoch || state.gate !== 'session' || (guard && !guard())) return null;
    if (st && typeof st.status === 'string' && st.status !== 'pending') return st;
    // eslint-disable-next-line no-await-in-loop
    await sleep(350);
  }
  return { timeout: true };
}

function handleCommandFailure(item, err) {
  const feedback = presentError(err);
  if (item.kind === 'field') item.errorCode = err?.code || null;
  applyFeedbackForItem(item, feedback);
  if (err && (err.code === 'device_unavailable' || err.code === 'no_live_connection' || err.code === 'conflict'
    || err.code === 'control_paused' || err.code === 'approval_modal_active')) {
    loadDevices({ silent: true });
  }
}

function applyFeedbackForItem(item, feedback) {
  if (item.kind === 'link') {
    state.link.busy = false;
    state.link.status = feedback;
    const device = activeDevice();
    const grant = activeGrant(device);
    if (device && grant) patchLinkControls(device, grant);
    patchFeedbackSlots();
    return;
  }
  if (item.kind === 'app') {
    state.appsBusy = false;
    state.appsFeedback = feedback;
    const device = activeDevice();
    const grant = activeGrant(device);
    if (device && grant) patchAppsControls(device, grant);
    patchFeedbackSlots();
    return;
  }
  if (item.kind === 'stop') {
    state.remoteStopBusy = false;
    state.remoteFeedback = feedback;
    patchRemoteLive();
    return;
  }
  if (item.kind === 'field') {
    if (item.fieldEpoch !== localFieldEpoch) return;
    const field = state.localTools.field;
    field.busy = false;
    field.feedback = feedback;
    if (item.errorCode && ['field_not_active', 'not_supported', 'control_paused', 'approval_modal_active', 'no_live_connection', 'device_unavailable'].includes(item.errorCode)) {
      localFieldEpoch += 1;
      field.draft = '';
    }
    patchLocalTools();
    return;
  }
  state.remoteFeedback = feedback;
  patchFeedbackSlots();
}

function applyCommandTerminal(item, status) {
  if (item.epoch !== roomEpoch) return;
  let feedback;
  if (status && status.pollError) {
    feedback = presentError(status.pollError);
  } else if (status && status.timeout) {
    feedback = { tone: 'warn', key: item.kind === 'field' ? 'field.timeout' : 'cmd.timeout' };
  } else {
    const outcome = commandOutcome(status, { link: item.kind === 'link' });
    feedback = { tone: outcome.tone, key: outcome.key };
  }
  if (item.kind === 'link') {
    const terminal = status && status.status;
    const clearDraft = status && !status.pollError && !status.timeout
      && ['applied', 'expired', 'cancelled', 'unknown'].includes(terminal);
    if (clearDraft) {
      state.link.draft = '';
      const input = app.querySelector('#link-input');
      if (input) input.value = '';
    }
    state.link.busy = false;
    state.link.status = feedback;
    const device = activeDevice();
    const grant = activeGrant(device);
    if (device && grant) patchLinkControls(device, grant);
    patchFeedbackSlots();
    if (terminal === 'applied' && grant && grant.role === 'guest_share') {
      refreshSessionSilent({
        guestReceiptKey: feedback?.tone === 'ok' ? feedback.key : 'rooms.guestScopeDone',
      });
    }
  } else if (item.kind === 'app') {
    state.appsBusy = false;
    state.appsFeedback = feedback;
    const device = activeDevice();
    const grant = activeGrant(device);
    if (device && grant) patchAppsControls(device, grant);
    patchFeedbackSlots();
  } else if (item.kind === 'stop') {
    state.remoteStopBusy = false;
    state.remoteFeedback = feedback;
    patchRemoteLive();
  } else if (item.kind === 'field') {
    if (item.fieldEpoch !== localFieldEpoch) return;
    const field = state.localTools.field;
    field.busy = false;
    field.feedback = feedback;
    const terminal = status && status.status;
    const rejectionCode = status?.rejection?.code;
    if (terminal === 'cancelled' || rejectionCode === 'field_not_active' || rejectionCode === 'field_not_supported' || rejectionCode === 'action_not_supported') {
      localFieldEpoch += 1;
      commandQueue = commandQueue.filter((queued) => queued.kind !== 'field');
      field.draft = '';
    }
    patchLocalTools();
  } else if (item.kind === 'tap') {
    state.remoteFeedback = feedback.tone === 'error' || feedback.tone === 'warn' ? feedback : null;
    patchFeedbackSlots();
  }
  if (status && status.status === 'unknown') {
    loadDevices({ silent: true });
  } else if (status && status.status === 'applied') {
    loadDevices({ silent: true });
  }
}

function handleDpadCommand(command) {
  if (!TAP_ACTIONS.has(command)) return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  if (!canUseRemoteControl(grant, device) || !actionSupported(device, command)) return;
  enqueueCommand({ kind: 'tap', action: command, params: {} });
}

function handleStopPlayback() {
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  if (!hasPermission(grant, 'remote.control')) return;
  const status = deriveRoomStatus(device);
  if (!status.canStopPlayback || !actionSupported(device, 'stopPlayback')) return;
  if (state.remoteStopBusy) return;
  state.remoteStopBusy = true;
  patchRemoteLive();
  enqueueCommand({ kind: 'stop', action: 'stopPlayback', params: {} });
}

async function sleepTv() {
  const device = activeDevice();
  if (!device?.pairedHome || state.homeBusy || activeGrant()?.role !== 'room_owner'
      || deriveRoomStatus(device).kind !== 'active') return;
  const epoch = roomEpoch;
  state.homeBusy = true;
  state.powerNote = null;
  patchRemoteLive();
  try {
    await api.requestHome(device.id, 'sleep');
    if (epoch !== roomEpoch) return;
    state.powerNote = 'remote.sleepSent';
    await sleep(1000);
    if (epoch === roomEpoch) await loadDevices({ silent: true });
  } catch {
    if (epoch === roomEpoch) state.powerNote = 'remote.homeFailed';
  } finally {
    if (epoch === roomEpoch) {
      state.homeBusy = false;
      if (state.screen === 'remote') patchRemoteLive();
      window.setTimeout(() => {
        if (epoch !== roomEpoch) return;
        state.powerNote = null;
        if (state.screen === 'remote') patchRemoteLive();
      }, 4500);
    }
  }
}

async function sendVolume(key) {
  const device = activeDevice();
  if (!device?.pairedHome || activeGrant()?.role !== 'room_owner'
      || !['up', 'down', 'mute'].includes(key)) return;
  const epoch = roomEpoch;
  try {
    await api.requestVolume(device.id, key);
  } catch (error) {
    if (epoch !== roomEpoch || error?.status === 429) return;
    state.powerNote = 'remote.volumeFailed';
    if (state.screen === 'remote') patchRemoteLive();
    window.setTimeout(() => {
      if (epoch !== roomEpoch || state.powerNote !== 'remote.volumeFailed') return;
      state.powerNote = null;
      if (state.screen === 'remote') patchRemoteLive();
    }, 4500);
  }
}

async function goHome(mode, packageId = null) {
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!mode || state.homeBusy || homeMode(grant, device) !== mode) return;
  const epoch = roomEpoch;
  const current = () => epoch === roomEpoch && state.screen === 'remote' &&
    state.gate === 'session' && activeDevice()?.id === device.id &&
    activeGrant()?.grantId === grant.grantId;
  state.homeBusy = true;
  state.homeError = false;
  patchRemoteLive();
  try {
    await api.requestHome(device.id, mode);
    const deadline = Date.now() + 10000;
    while (current() && Date.now() < deadline) {
      await sleep(550);
      if (!current()) return;
      await loadDevices({ silent: true });
      if (!current()) return;
      if (!deriveRoomStatus(activeDevice()).canControl) continue;
      await loadAppCatalog(device.id, { force: true, silent: true });
      if (!current()) return;
      state.homeBusy = false;
      if (packageId && deriveRoomStatus(activeDevice()).canControl) handleAppOpen(packageId);
      return;
    }
    if (current()) state.homeError = true;
  } catch {
    if (current()) state.homeError = true;
  } finally {
    if (epoch === roomEpoch) {
      state.homeBusy = false;
      if (current()) patchRemoteLive();
    }
  }
}

function handleAppOpen(packageId) {
  if (typeof packageId !== 'string' || !packageId) return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  const catalog = state.appCatalogs[device.id];
  if (state.homeBusy || state.appsBusy) return;
  if (homeMode(grant, device) === 'home' && catalog?.status === 'ready'
      && catalog.apps.some((entry) => entry.packageId === packageId)) {
    goHome('home', packageId);
    return;
  }
  if (!canRequestAppOpen(grant, device, catalog, packageId, { busy: state.appsBusy })) return;
  if (commandQueue.length >= 12) return;
  state.appsBusy = true;
  state.appsFeedback = { tone: 'pending', key: 'remote.appLaunching' };
  patchAppsControls(device, grant);
  patchFeedbackSlots();
  if (!enqueueCommand({ kind: 'app', action: 'openApp', params: { packageId } })) {
    state.appsBusy = false;
    state.appsFeedback = null;
    patchAppsControls(device, grant);
    patchFeedbackSlots();
  }
}

function handleLinkSubmit(event) {
  event.preventDefault();
  const input = app.querySelector('#link-input');
  const raw = input ? input.value : state.link.draft;
  state.link.draft = raw;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) return;
  const status = deriveRoomStatus(device);
  if (!canSendLink(grant, device, status) || state.link.busy) return;
  if (!raw) {
    state.link.status = { tone: 'error', key: 'link.empty' };
    patchFeedbackSlots();
    return;
  }
  if (raw.length > 4096) {
    state.link.status = { tone: 'error', key: 'link.tooLong' };
    patchFeedbackSlots();
    return;
  }
  const check = validateLinkUrl(raw);
  if (!check.ok) {
    state.link.status = {
      tone: 'error',
      key: check.reason === 'private_host' || check.reason === 'userinfo'
        ? 'link.invalidForbidden'
        : 'link.invalid',
    };
    patchFeedbackSlots();
    return;
  }
  const role = grant.role;
  state.link.status = {
    tone: 'pending',
    key: role === 'guest_share' ? 'link.pendingGuest' : 'link.pendingOwner',
  };
  state.link.busy = true;
  patchLinkControls(device, grant);
  patchFeedbackSlots();
  enqueueCommand({
    kind: 'link',
    action: 'openLink',
    params: { url: raw, openMode: state.link.openMode },
  });
}

function clearQueuedCommands() {
  const dropped = commandQueue;
  commandQueue = [];
  for (const item of dropped) {
    if (item.epoch !== roomEpoch) continue;
    if (item.kind === 'link') {
      state.link.busy = false;
      state.link.status = null;
      const device = activeDevice();
      const grant = activeGrant(device);
      if (device && grant) patchLinkControls(device, grant);
      patchFeedbackSlots();
    } else if (item.kind === 'app') {
      state.appsBusy = false;
      state.appsFeedback = null;
      const device = activeDevice();
      const grant = activeGrant(device);
      if (device && grant) patchAppsControls(device, grant);
      patchFeedbackSlots();
    } else if (item.kind === 'stop') {
      state.remoteStopBusy = false;
      patchRemoteLive();
    } else if (item.kind === 'field') {
      state.localTools.field.busy = false;
    }
  }
  // Losing page focus/visibility invalidates pending local field typing and any
  // transient screenshot immediately (no delayed send, no retained image).
  localFieldEpoch += 1;
  state.localTools.field = { draft: '', busy: false, feedback: null, focusId: null };
  screenshotEpoch += 1;
  state.localTools.screenshot = {
    busy: false, requestId: null, status: null, feedback: null, image: null,
  };
  if (state.gate === 'session' && state.screen === 'remote') patchLocalTools();
}

async function refreshSessionSilent(options = {}) {
  if (state.gate !== 'session') return;
  try {
    const session = await api.getSession();
    if (state.gate !== 'session') return;
    state.session = session;
    api.setSession(session);
    const rooms = buildRoomList(session, state.devices);
    const current = rooms.find((room) => room.id === state.activeDeviceId) || null;
    if (!current || !activeGrant(current)) {
      resetRoomRuntime();
      state.activeDeviceId = null;
      state.screen = 'rooms';
      render();
      return;
    }
    applyDataUpdate();
  } catch (err) {
    if (isUnauthorized(err)) {
      if (options.guestReceiptKey) {
        clearAfterGrantsLost(options.guestReceiptKey);
        return;
      }
      handleUnauthorized();
      return;
    }
    if (isStale(err)) return;
    // Keep the current session UI; the next explicit action rechecks.
  }
}

/* -------------------------------------------------------------------------- */
/* Profile editor, reorder & room copy (2.1)                                  */
/* -------------------------------------------------------------------------- */

function errorNotice(err, overrideKey = null) {
  const presented = presentError(err);
  return {
    ...presented,
    tone: 'error',
    ...(overrideKey ? { key: overrideKey } : {}),
  };
}

function profileFieldLabels(fields) {
  const list = Array.isArray(fields) ? fields : [];
  return list.map((field) => t(`profile.field.${field}`)).join(', ');
}

function patchEditPreview() {
  if (state.gate !== 'session' || state.screen !== 'edit') return;
  const device = activeDevice();
  if (!device) return;
  replaceInner('[data-slot="edit-preview"]', renderProfileEditorPreviewOnly(state, device));
}

function profileEditorCatalogMissing(deviceId, draft) {
  const catalog = state.appCatalogs?.[deviceId];
  if (!catalog || catalog.status !== 'ready' || !Array.isArray(catalog.apps)) return null;
  const hidden = new Set(draft.hidden || []);
  return draft.order.filter((pkg) => !hidden.has(pkg)
    && !catalog.apps.some((app) => app.packageId === pkg));
}

async function loadProfileEditor(deviceId, {
  preserveDraft = false,
  keepCopy = false,
  copyFeedback = undefined,
} = {}) {
  if (state.gate !== 'session') return;
  const epoch = roomEpoch;
  const device = buildRoomList(state.session, state.devices).find((d) => d.id === deviceId);
  const grant = device ? activeGrant(device) : null;
  if (!device || !grant || !canEditProfile(grant)) return;
  const prev = state.profileEditor;
  if (!preserveDraft) {
    const copy = keepCopy && prev.copy
      ? { ...prev.copy, preview: null, loading: false, busy: false, feedback: copyFeedback ?? null }
      : {
        ...initialProfileEditorState().copy,
        preview: null,
        loading: false,
        busy: false,
        feedback: copyFeedback ?? null,
      };
    state.profileEditor = {
      ...initialProfileEditorState(),
      status: 'loading',
      copy,
    };
    if (state.screen === 'edit' && state.activeDeviceId === deviceId) render();
  }
  let raw;
  try {
    raw = await api.getProfile(deviceId);
  } catch (err) {
    if (epoch !== roomEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return;
    if (isUnauthorized(err) || isStale(err)) return;
    if (preserveDraft) {
      state.profileEditor = {
        ...state.profileEditor,
        busy: false,
        conflict: null,
        feedback: errorNotice(err, 'profile.loadError'),
      };
    } else {
      state.profileEditor = {
        ...state.profileEditor,
        status: 'error',
        error: presentError(err),
        busy: false,
        feedback: null,
      };
    }
    if (state.screen === 'edit' && state.activeDeviceId === deviceId) render();
    return;
  }
  if (epoch !== roomEpoch || state.gate !== 'session' || state.activeDeviceId !== deviceId) return;
  const parsed = deriveProfileDocument(raw);
  if (parsed.status !== 'valid') {
    if (preserveDraft) {
      state.profileEditor = {
        ...state.profileEditor,
        busy: false,
        feedback: { tone: 'error', key: 'profile.loadInvalid' },
        conflict: null,
      };
    } else {
      state.profileEditor = {
        ...state.profileEditor,
        status: 'error',
        error: { key: 'profile.loadInvalid' },
        busy: false,
        feedback: null,
      };
    }
    if (state.screen === 'edit' && state.activeDeviceId === deviceId) render();
    return;
  }
  const draft = preserveDraft && prev.draft
    ? cloneProfileDraft(prev.draft)
    : profileDraftFrom(parsed.profile);
  const dirty = !profileDraftEquals(profileDraftFrom(parsed.profile), draft);
  const nextCopy = preserveDraft ? state.profileEditor.copy : state.profileEditor.copy;
  if (preserveDraft && copyFeedback !== undefined) {
    nextCopy.feedback = copyFeedback;
  }
  state.profileEditor = {
    ...(preserveDraft ? state.profileEditor : initialProfileEditorState()),
    status: 'ready',
    profile: parsed.profile,
    etag: parsed.etag,
    revision: parsed.revision,
    draft,
    dirty,
    busy: false,
    error: null,
    feedback: null,
    conflict: null,
    copy: nextCopy,
  };
  if (state.screen === 'edit' && state.activeDeviceId === deviceId) render();
  if (canLoadApps(grant) && state.appCatalogs[deviceId]?.status !== 'ready') {
    loadAppCatalog(deviceId, { silent: true }).then(() => {
      if (state.gate === 'session' && state.screen === 'edit'
        && state.activeDeviceId === deviceId && epoch === roomEpoch) {
        render();
      }
    });
  }
}

function updateProfileDraftField(field, value) {
  const pe = state.profileEditor;
  if (!pe || !pe.profile || !pe.draft || pe.busy) return;
  const draft = { ...cloneProfileDraft(pe.draft), [field]: value };
  const dirty = !profileDraftEquals(profileDraftFrom(pe.profile), draft);
  state.profileEditor = { ...pe, draft, dirty, feedback: null };
  patchEditPreview();
}

function handleEditDraftAction(action, packageId) {
  const pe = state.profileEditor;
  if (!pe || !pe.profile || !pe.draft || pe.busy) return;
  let next = null;
  let focusKey = null;
  if (action === 'edit-toggle-hidden') {
    next = toggleProfileHidden(pe.draft, packageId);
    focusKey = `edit-toggle-${packageId}`;
  } else if (action === 'edit-move-up') {
    next = moveProfilePackage(pe.draft, packageId, -1);
    focusKey = `edit-up-${packageId}`;
  } else if (action === 'edit-move-down') {
    next = moveProfilePackage(pe.draft, packageId, 1);
    focusKey = `edit-down-${packageId}`;
  }
  if (!next) return;
  const dirty = !profileDraftEquals(profileDraftFrom(pe.profile), next);
  state.profileEditor = { ...pe, draft: next, dirty, feedback: null };
  render({ focusKey });
}

function handleEditDiscard() {
  const pe = state.profileEditor;
  if (!pe || !pe.profile || pe.busy) return;
  state.profileEditor = {
    ...pe,
    draft: profileDraftFrom(pe.profile),
    dirty: false,
    conflict: null,
    feedback: { tone: 'info', key: 'profile.discarded' },
  };
  render();
}

function handleEditReload() {
  const device = activeDevice();
  const grant = activeGrant(device);
  const pe = state.profileEditor;
  if (!device || !grant || !canEditProfile(grant) || pe.busy) return;
  if (pe.dirty) {
    openConfirm({
      title: t('profile.reloadConfirmTitle'),
      body: t('profile.reloadConfirmBody'),
      confirmLabel: t('profile.reloadConfirmButton'),
      danger: true,
      onConfirm: () => loadProfileEditor(device.id, { preserveDraft: false }),
    });
    return;
  }
  loadProfileEditor(device.id, { preserveDraft: false });
}

function handleEditResolveConflict() {
  const device = activeDevice();
  const grant = activeGrant(device);
  const pe = state.profileEditor;
  if (!device || !grant || !canEditProfile(grant) || pe.busy) return;
  state.profileEditor = {
    ...pe,
    busy: true,
    feedback: { tone: 'pending', key: 'profile.loading' },
  };
  render();
  loadProfileEditor(device.id, { preserveDraft: true });
}

function handleProfileSavePreview(event) {
  if (event) event.preventDefault();
  const device = activeDevice();
  const grant = activeGrant(device);
  const pe = state.profileEditor;
  if (!device || !grant || !canEditProfile(grant) || !pe || pe.busy
    || !pe.profile || !pe.draft) return;
  const validation = validateProfileDraft(pe.draft);
  if (!validation.ok) {
    state.profileEditor = { ...pe, feedback: { tone: 'error', key: validation.key } };
    render();
    return;
  }
  if (!canSaveProfile(grant, device)) {
    const modal = Boolean(device.state?.localApproval?.active
      || device.state?.foreground === 'approval_modal'
      || device.state?.remote?.status === 'approval_modal');
    state.profileEditor = {
      ...pe,
      feedback: { tone: 'error', key: modal ? 'error.approval_modal_active' : 'error.device_unavailable' },
    };
    render();
    return;
  }
  const changes = profileChangedFields(profileDraftFrom(pe.profile), pe.draft);
  if (!changes.length) {
    state.profileEditor = { ...pe, feedback: { tone: 'info', key: 'profile.noChanges' } };
    render();
    return;
  }
  const missing = profileEditorCatalogMissing(device.id, pe.draft);
  const lines = [t('profile.saveConfirmBody', { fields: profileFieldLabels(changes) })];
  if (missing && missing.length) {
    lines.push(t('profile.saveConfirmMissing', { apps: missing.join(', ') }));
  }
  lines.push(t('profile.saveConfirmTvAck'));
  const deviceId = device.id;
  const epoch = roomEpoch;
  openConfirm({
    title: t('profile.saveConfirmTitle', { room: device.name || t('common.room') }),
    body: lines.join('\n'),
    confirmLabel: t('profile.saveConfirmButton'),
    danger: false,
    onConfirm: () => performProfileSave(deviceId, epoch),
  });
}

async function performProfileSave(deviceId, epoch) {
  if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
  const pe = state.profileEditor;
  if (!pe || !pe.profile || !pe.draft || pe.busy) return;
  const validation = validateProfileDraft(pe.draft);
  if (!validation.ok) {
    state.profileEditor = { ...pe, feedback: { tone: 'error', key: validation.key } };
    render();
    return;
  }
  const changes = profileChangedFields(profileDraftFrom(pe.profile), pe.draft);
  if (!changes.length) {
    state.profileEditor = { ...pe, feedback: { tone: 'info', key: 'profile.noChanges' } };
    render();
    return;
  }
  const profile = pe.profile;
  const draft = cloneProfileDraft(pe.draft);
  const ifMatch = pe.etag;
  state.profileEditor = {
    ...pe,
    busy: true,
    conflict: null,
    feedback: { tone: 'pending', key: 'profile.savingPending' },
  };
  render();
  let response;
  try {
    response = await api.putProfile(deviceId, ifMatch, draft);
  } catch (err) {
    if (isUnauthorized(err) || isStale(err)) return;
    if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
    const cur = state.profileEditor;
    if (err && err.code === 'profile_conflict') {
      state.profileEditor = {
        ...cur,
        busy: false,
        conflict: err.details || { conflictPaths: [] },
        feedback: { tone: 'error', key: 'profile.conflictDetected' },
      };
    } else if (err && (err.code === 'device_unavailable' || err.code === 'no_live_connection' || err.code === 'network')) {
      state.profileEditor = {
        ...cur,
        busy: false,
        feedback: errorNotice(err, 'profile.noTvAck'),
      };
    } else {
      state.profileEditor = {
        ...cur,
        busy: false,
        feedback: errorNotice(err),
      };
    }
    render();
    return;
  }
  if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
  const parsed = deriveProfileWriteResult(response);
  if (!parsed.valid || parsed.deviceId !== deviceId) {
    const cur = state.profileEditor;
    state.profileEditor = {
      ...cur,
      busy: false,
      feedback: { tone: 'error', key: 'profile.invalidResponse' },
    };
    render();
    return;
  }
  const updatedProfile = {
    ...profile,
    ...cloneProfileDraft(draft),
    revision: parsed.revision,
    etag: parsed.etag,
  };
  state.profileEditor = {
    ...state.profileEditor,
    status: 'ready',
    profile: updatedProfile,
    etag: parsed.etag,
    revision: parsed.revision,
    draft: cloneProfileDraft(draft),
    dirty: false,
    busy: false,
    conflict: null,
    feedback: { tone: 'ok', key: 'profile.savedAck' },
  };
  render();
  loadDevices({ silent: true });
}

async function handleProfileCopyPreview() {
  if (state.gate !== 'session') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  const pe = state.profileEditor;
  if (!device || !grant || !canEditProfile(grant) || !pe || !pe.copy || pe.busy) return;
  if (pe.dirty) {
    state.profileEditor = {
      ...pe,
      copy: { ...pe.copy, feedback: { tone: 'error', key: 'profile.copyDirtyBlocked' } },
    };
    render();
    return;
  }
  const copy = pe.copy;
  const fields = PROFILE_COPY_FIELDS.filter((field) => copy.fields && copy.fields[field]);
  if (!copy.sourceDeviceId) {
    state.profileEditor = {
      ...pe,
      copy: { ...copy, feedback: { tone: 'error', key: 'profile.copyNoSource' } },
    };
    render();
    return;
  }
  if (!fields.length) {
    state.profileEditor = {
      ...pe,
      copy: { ...copy, feedback: { tone: 'error', key: 'profile.copyNoFields' } },
    };
    render();
    return;
  }
  const sources = copySourceRooms(state.session, state.devices, device.id);
  const source = sources.find((item) => item.id === copy.sourceDeviceId);
  if (!source) {
    state.profileEditor = {
      ...pe,
      copy: { ...copy, feedback: { tone: 'error', key: 'profile.copyNoSource' } },
    };
    render();
    return;
  }
  const epoch = roomEpoch;
  const deviceId = device.id;
  state.profileEditor = {
    ...pe,
    copy: {
      ...copy,
      loading: true,
      preview: null,
      feedback: { tone: 'pending', key: 'profile.copyPreviewLoading' },
    },
  };
  render();
  let response;
  try {
    response = await api.previewProfileCopy(deviceId, {
      sourceDeviceId: copy.sourceDeviceId,
      fields,
    });
  } catch (err) {
    if (isUnauthorized(err) || isStale(err)) return;
    if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
    const cur = state.profileEditor;
    state.profileEditor = {
      ...cur,
      copy: {
        ...cur.copy,
        loading: false,
        preview: null,
        feedback: errorNotice(err),
      },
    };
    render();
    return;
  }
  if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
  const parsed = deriveProfileCopyPreview(response);
  const matches = parsed.status === 'valid'
    && parsed.data.sourceDeviceId === copy.sourceDeviceId
    && parsed.data.targetDeviceId === deviceId
    && JSON.stringify(parsed.data.fields) === JSON.stringify(fields);
  const cur = state.profileEditor;
  state.profileEditor = {
    ...cur,
    copy: {
      ...cur.copy,
      loading: false,
      preview: matches ? parsed : null,
      feedback: matches
        ? null
        : { tone: 'error', key: 'profile.invalidResponse' },
    },
  };
  render();
}

function handleProfileCopyConfirmClick() {
  if (state.gate !== 'session') return;
  const device = activeDevice();
  const grant = activeGrant(device);
  const pe = state.profileEditor;
  if (!device || !grant || !canEditProfile(grant) || !pe || !pe.copy || pe.busy) return;
  const copy = pe.copy;
  if (pe.dirty || copy.loading || copy.busy) return;
  const preview = copy.preview && copy.preview.status === 'valid' ? copy.preview.data : null;
  if (!preview || preview.changedFields.length === 0) {
    state.profileEditor = {
      ...pe,
      copy: { ...copy, feedback: { tone: 'error', key: 'profile.copyConfirmInvalid' } },
    };
    render();
    return;
  }
  const source = copySourceRooms(state.session, state.devices, device.id)
    .find((item) => item.id === preview.sourceDeviceId);
  if (!source) return;
  const lines = [
    t('profile.copyConfirmBody', {
      source: source.name || t('common.room'),
      target: device.name || t('common.room'),
      fields: profileFieldLabels(preview.fields),
    }),
  ];
  if (preview.missingFromTargetPackageIds.length) {
    lines.push(t('profile.copyConfirmMissing', {
      apps: preview.missingFromTargetPackageIds.join(', '),
    }));
  }
  lines.push(t('profile.copyConfirmTvAck'));
  const deviceId = device.id;
  const epoch = roomEpoch;
  openConfirm({
    title: t('profile.copyConfirmTitle', { room: device.name || t('common.room') }),
    body: lines.join('\n'),
    confirmLabel: t('profile.copyConfirmButton'),
    danger: false,
    onConfirm: () => performProfileCopy(deviceId, epoch, preview),
  });
}

async function performProfileCopy(deviceId, epoch, preview) {
  if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
  const pe = state.profileEditor;
  if (!pe || !pe.copy || pe.busy || pe.copy.busy || pe.copy.loading) return;
  state.profileEditor = {
    ...pe,
    copy: {
      ...pe.copy,
      busy: true,
      loading: false,
      feedback: { tone: 'pending', key: 'profile.copyPendingTvAck' },
    },
  };
  render();
  let response;
  try {
    response = await api.copyProfile(deviceId, {
      sourceDeviceId: preview.sourceDeviceId,
      sourceEtag: preview.sourceEtag,
      fields: preview.fields,
      acknowledgedMissingPackageIds: preview.missingFromTargetPackageIds,
      ifMatch: preview.targetEtag,
    });
  } catch (err) {
    if (isUnauthorized(err) || isStale(err)) return;
    if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
    if (err && err.code === 'profile_conflict') {
      const side = err.details?.conflictSide === 'source' ? 'source' : 'target';
      const fields = Array.isArray(err.details?.conflictPaths) ? err.details.conflictPaths : [];
      await loadProfileEditor(deviceId, {
        preserveDraft: false,
        keepCopy: true,
        copyFeedback: {
          tone: 'error',
          key: side === 'source' ? 'profile.copyConflictSource' : 'profile.copyConflictTarget',
          vars: { fields: profileFieldLabels(fields) || '—' },
        },
      });
      return;
    }
    const cur = state.profileEditor;
    const notice = errorNotice(
      err,
      (err && (err.code === 'device_unavailable' || err.code === 'no_live_connection' || err.code === 'network'))
        ? 'profile.noTvAck'
        : undefined,
    );
    state.profileEditor = {
      ...cur,
      copy: { ...cur.copy, busy: false, loading: false, feedback: notice },
    };
    render();
    return;
  }
  if (state.gate !== 'session' || deviceId !== state.activeDeviceId || epoch !== roomEpoch) return;
  const parsed = deriveProfileCopyResult(response);
  const matches = parsed.valid
    && parsed.sourceDeviceId === preview.sourceDeviceId
    && parsed.targetDeviceId === deviceId
    && JSON.stringify(parsed.fields) === JSON.stringify(preview.fields);
  if (!matches) {
    const cur = state.profileEditor;
    state.profileEditor = {
      ...cur,
      copy: {
        ...cur.copy,
        busy: false,
        loading: false,
        feedback: { tone: 'error', key: 'profile.invalidResponse' },
      },
    };
    render();
    return;
  }
  await loadProfileEditor(deviceId, {
    preserveDraft: false,
    keepCopy: true,
    copyFeedback: { tone: 'ok', key: 'profile.copySavedAck' },
  });
  loadDevices({ silent: true });
}

/* -------------------------------------------------------------------------- */
/* Updates                                                                    */
/* -------------------------------------------------------------------------- */

async function loadUpdateState(deviceId, { silent = false } = {}) {
  if (state.gate !== 'session') return;
  const device = buildRoomList(state.session, state.devices).find((d) => d.id === deviceId);
  const grant = device ? activeGrant(device) : null;
  if (!device || !grant || !canViewUpdates(grant, device)) return;
  const existing = state.updates[deviceId];
  if (!silent || !existing || existing.status === 'idle') {
    state.updates[deviceId] = {
      ...(existing || {}),
      status: 'loading',
      data: existing?.data || null,
      error: null,
      commandStatus: existing?.commandStatus || null,
      busy: existing?.busy || false,
      modePending: existing?.modePending || false,
    };
    if (state.screen === 'updates' && state.activeDeviceId === deviceId) patchUpdatesPanel();
  }
  try {
    const data = await api.getUpdateState(deviceId);
    if (state.gate !== 'session') return;
    const cur = state.updates[deviceId] || {};
    state.updates[deviceId] = { ...cur, status: 'ready', data, error: null, refreshError: null };
    if (state.screen === 'updates' && state.activeDeviceId === deviceId) patchUpdatesPanel();
  } catch (err) {
    if (isUnauthorized(err) || isStale(err) || state.gate !== 'session') return;
    const cur = state.updates[deviceId] || {};
    if (silent && (cur.status === 'ready' || cur.data)) {
      state.updates[deviceId] = { ...cur, refreshError: presentError(err) };
    } else {
      state.updates[deviceId] = { ...cur, status: 'error', error: presentError(err) };
    }
    if (state.screen === 'updates' && state.activeDeviceId === deviceId) patchUpdatesPanel();
  }
}

async function pollUpdateCommandStatus(deviceId, requestId) {
  const start = Date.now();
  while (Date.now() - start < 10000) {
    if (state.gate !== 'session') return null;
    let st;
    try {
      // eslint-disable-next-line no-await-in-loop
      st = await api.getUpdateCommandStatus(deviceId, requestId);
    } catch (err) {
      if (isUnauthorized(err) || isStale(err) || state.gate !== 'session') return null;
      if (err && err.code === 'network' && Date.now() - start < 9000) {
        // eslint-disable-next-line no-await-in-loop
        await sleep(500);
        continue;
      }
      return { pollError: err };
    }
    if (st && typeof st.status === 'string' && st.status !== 'pending') return st;
    // eslint-disable-next-line no-await-in-loop
    await sleep(350);
  }
  return { timeout: true };
}

async function handleUpdateAction(action, mode) {
  if (!['check', 'setMode', 'requestDownload'].includes(action)) return;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant || !canViewUpdates(grant, device)) return;
  const existing = state.updates[device.id] || {
    status: 'ready', data: null, error: null, commandStatus: null, busy: false, modePending: false,
  };
  if (existing.busy) return;
  if (action === 'setMode') {
    if (!['manual', 'check_notify', 'check_auto_download'].includes(mode)) return;
    const caps = device.capabilities?.updates || device.state?.capabilities?.updates;
    if (Array.isArray(caps?.modes) && !caps.modes.includes(mode)) {
      state.updates[device.id] = {
        ...existing,
        commandStatus: { tone: 'error', key: 'updates.rejection.mode_invalid' },
      };
      patchUpdatesPanel();
      return;
    }
  }
  const modalOpen = device.state?.localApproval?.active || device.state?.foreground === 'approval_modal';
  const updatesOnline = device.availability === 'online' && Boolean(device.state) && !modalOpen;
  if (!updatesOnline) {
    state.updates[device.id] = {
      ...existing,
      commandStatus: {
        tone: 'error',
        key: modalOpen ? 'error.approval_modal_active' : 'error.device_unavailable',
      },
    };
    patchUpdatesPanel();
    return;
  }
  state.updates[device.id] = {
    ...existing,
    busy: true,
    modePending: action === 'setMode',
    commandStatus: { tone: 'pending', key: 'updates.commandSending' },
  };
  patchUpdatesPanel();
  const requestId = newRequestId('upd');
  try {
    await api.submitUpdateCommand(device.id, { requestId, action, mode });
  } catch (err) {
    if (isUnauthorized(err) || isStale(err) || state.gate !== 'session') return;
    if (state.activeDeviceId !== device.id) return;
    const cur = state.updates[device.id] || {};
    state.updates[device.id] = {
      ...cur, busy: false, modePending: false, commandStatus: presentError(err),
    };
    patchUpdatesPanel();
    return;
  }
  if (state.gate !== 'session' || state.activeDeviceId !== device.id) return;
  const status = await pollUpdateCommandStatus(device.id, requestId);
  if (state.gate !== 'session' || state.activeDeviceId !== device.id) return;
  let feedback;
  if (status && status.pollError) feedback = presentError(status.pollError);
  else if (status && status.timeout) feedback = { tone: 'warn', key: 'updates.commandUnknown' };
  else if (status) feedback = updateCommandOutcome(status);
  else return;
  const cur = state.updates[device.id] || {};
  state.updates[device.id] = { ...cur, busy: false, commandStatus: feedback };
  await loadUpdateState(device.id, { silent: true });
  if (state.gate !== 'session' || state.activeDeviceId !== device.id) return;
  const after = state.updates[device.id] || {};
  let modePending = false;
  if (action === 'setMode' && status?.status === 'acknowledged') {
    const currentMode = after.data?.state?.autoUpdate?.mode;
    modePending = Boolean(currentMode && currentMode !== mode);
  }
  state.updates[device.id] = {
    ...after,
    busy: false,
    modePending,
    commandStatus: feedback,
  };
  patchUpdatesPanel();
}

async function refreshUpdateStateForActive() {
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant || !canViewUpdates(grant, device)) return;
  await loadUpdateState(device.id, { silent: false });
}

/* -------------------------------------------------------------------------- */
/* Grants, revocation & logout                                                */
/* -------------------------------------------------------------------------- */

async function loadGrants(deviceId, { silent = false } = {}) {
  if (state.gate !== 'session') return;
  const device = buildRoomList(state.session, state.devices).find((d) => d.id === deviceId);
  const grant = device ? activeGrant(device) : null;
  if (!device || !grant || !canManageGrants(grant)) return;
  const prev = state.grants[deviceId] || {};
  if (!silent || !prev.data) {
    state.grants[deviceId] = {
      ...prev,
      status: 'loading',
      data: prev.data || [],
      error: null,
      busyGrantId: prev.busyGrantId || null,
      feedback: prev.feedback || null,
    };
    if (state.screen === 'trust' && state.activeDeviceId === deviceId) patchTrustPanel();
  }
  try {
    const data = await api.getGrants(deviceId);
    if (state.gate !== 'session') return;
    const cur = state.grants[deviceId] || {};
    state.grants[deviceId] = {
      ...cur,
      status: 'ready',
      data: Array.isArray(data.grants) ? data.grants : [],
      error: null,
    };
    if (state.screen === 'trust' && state.activeDeviceId === deviceId) patchTrustPanel();
  } catch (err) {
    if (isUnauthorized(err) || isStale(err) || state.gate !== 'session') return;
    const cur = state.grants[deviceId] || {};
    if (silent && cur.status === 'ready') {
      state.grants[deviceId] = { ...cur, refreshError: presentError(err) };
    } else {
      state.grants[deviceId] = { ...cur, status: 'error', error: presentError(err) };
    }
    if (state.screen === 'trust' && state.activeDeviceId === deviceId) patchTrustPanel();
  }
}

function openConfirm({ title, body, confirmLabel, danger = true, onConfirm }) {
  if (!dialog) return;
  const titleEl = document.getElementById('confirm-title');
  const bodyEl = document.getElementById('confirm-body');
  const ok = document.getElementById('confirm-ok');
  const cancel = document.getElementById('confirm-cancel');
  titleEl.textContent = title;
  bodyEl.textContent = body;
  ok.textContent = confirmLabel;
  ok.className = `btn ${danger ? 'btn--danger' : 'btn--primary'}`;
  cancel.textContent = t('common.cancel');
  pendingConfirm = onConfirm;
  dialog.returnValue = '';
  if (typeof dialog.showModal === 'function') {
    dialog.showModal();
  } else if (window.confirm(body)) {
    const cb = pendingConfirm;
    pendingConfirm = null;
    if (cb) cb();
  }
}

if (dialog) {
  dialog.addEventListener('close', () => {
    const cb = pendingConfirm;
    pendingConfirm = null;
    if (dialog.returnValue === 'confirm' && cb) cb();
  });
}

function openRevokeDialog(deviceId, grantId) {
  openConfirm({
    title: t('trust.revokeConfirmTitle'),
    body: t('trust.revokeConfirmBody'),
    confirmLabel: t('trust.revokeConfirmButton'),
    danger: true,
    onConfirm: () => performRevoke(deviceId, grantId),
  });
}

async function performRevoke(deviceId, grantId) {
  const cur = state.grants[deviceId] || {};
  state.grants[deviceId] = { ...cur, busyGrantId: grantId, feedback: null };
  patchTrustPanel();
  suppressUnauthorized = true;
  try {
    await api.revokeGrant(deviceId, grantId);
  } catch (err) {
    suppressUnauthorized = false;
    if (isUnauthorized(err) || isStale(err)) return;
    const now = state.grants[deviceId] || {};
    state.grants[deviceId] = {
      ...now, busyGrantId: null, feedback: presentError(err),
    };
    patchTrustPanel();
    return;
  }
  const after = state.grants[deviceId] || {};
  state.grants[deviceId] = {
    ...after,
    busyGrantId: null,
    feedback: { tone: 'ok', key: 'trust.revokedSuccess' },
  };
  let sessionUpdated = false;
  try {
    const session = await api.getSession();
    state.session = session;
    api.setSession(session);
    sessionUpdated = true;
  } catch (err) {
    if (isUnauthorized(err)) {
      suppressUnauthorized = false;
      clearAfterGrantsLost('gate.revokedDone');
      return;
    }
    if (isStale(err)) {
      suppressUnauthorized = false;
      return;
    }
    if (state.session) {
      state.session = {
        ...state.session,
        grants: activeGrants(state.session.grants).filter((grant) => grant.grantId !== grantId),
      };
      sessionUpdated = true;
    }
  }
  if (!sessionUpdated) {
    suppressUnauthorized = false;
    return;
  }
  if (hasDeviceRead()) await loadDevices({ silent: true });
  suppressUnauthorized = false;
  const device = activeDevice();
  const grant = activeGrant(device);
  if (!device || !grant) {
    resetRoomRuntime();
    state.activeDeviceId = null;
    state.screen = 'rooms';
    render({ focusTitle: true });
    return;
  }
  if (state.screen === 'trust' && state.activeDeviceId === deviceId) {
    await loadGrants(deviceId, { silent: true });
    state.grants[deviceId] = {
      ...(state.grants[deviceId] || {}),
      feedback: { tone: 'ok', key: 'trust.revokedSuccess' },
    };
    patchTrustPanel();
  } else {
    render();
  }
}

function clearAfterGrantsLost(noticeKey = 'gate.revokedDone') {
  suppressUnauthorized = false;
  stopDevicePoll();
  stopPairRuntime();
  pendingPair = null;
  commandQueue = [];
  roomEpoch += 1;
  api.clearSession();
  clearSessionData();
  state.gate = 'pair-form';
  state.gateError = null;
  state.gateNotice = { tone: 'ok', key: noticeKey };
  render({ focusTitle: true });
}

function openLogoutDialog() {
  if (state.logoutBusy) return;
  openConfirm({
    title: t('logout.title'),
    body: t('logout.body'),
    confirmLabel: t('logout.confirm'),
    danger: true,
    onConfirm: () => performLogout(),
  });
}

function clearAfterLogout(noticeKey = 'logout.done') {
  suppressUnauthorized = false;
  stopDevicePoll();
  stopPairRuntime();
  pendingPair = null;
  commandQueue = [];
  roomEpoch += 1;
  api.clearSession();
  clearSessionData();
  state.logoutBusy = false;
  state.gate = 'pair-form';
  state.gateError = null;
  state.gateNotice = { tone: 'ok', key: noticeKey };
  render({ focusTitle: true });
  focusPairCode();
}

async function performLogout() {
  if (state.gate !== 'session' || state.logoutBusy) return;
  state.logoutBusy = true;
  state.refreshError = null;
  stopDevicePoll();
  stopPairRuntime();
  pendingPair = null;
  commandQueue = [];
  roomEpoch += 1;
  render();
  try {
    await api.logout();
  } catch (err) {
    state.logoutBusy = false;
    if (isStale(err) || isUnauthorized(err)) return;
    if (state.gate === 'session') {
      state.refreshError = { ...presentError(err), key: 'logout.error' };
      startDevicePoll();
      render();
    }
    return;
  }
  clearAfterLogout('logout.done');
}

function handleUnauthorized() {
  if (suppressUnauthorized) return;
  stopDevicePoll();
  stopPairRuntime();
  pendingPair = null;
  commandQueue = [];
  roomEpoch += 1;
  api.clearSession();
  clearSessionData();
  state.gate = 'pair-form';
  state.gateError = { key: 'error.session_expired' };
  state.gateNotice = null;
  render({ focusTitle: true });
  focusPairCode();
}

/* -------------------------------------------------------------------------- */
/* Events                                                                     */
/* -------------------------------------------------------------------------- */

function toggleLanguage() {
  state.lang = state.lang === 'he' ? 'en' : 'he';
  saveLanguage();
  render();
  applyDocumentLanguage();
}

app.addEventListener('click', (event) => {
  const target = event.target.closest('[data-action]');
  if (!target || target.disabled) return;
  const action = target.getAttribute('data-action');
  switch (action) {
    case 'switch-lang':
      toggleLanguage();
      break;
    case 'logout':
      openLogoutDialog();
      break;
    case 'retry-boot':
      state.gate = 'loading';
      state.gateError = null;
      render();
      bootApp();
      break;
    case 'retry-devices':
      loadDevices({ silent: false });
      break;
    case 'pair-restart':
      restartPairing();
      break;
    case 'pair-retry-session':
      finishApprovedPairing();
      break;
    case 'sleep-tv':
      sleepTv();
      break;
    case 'volume':
      sendVolume(target.getAttribute('data-volume'));
      break;
    case 'go-home':
      goHome(homeMode(activeGrant(), activeDevice()));
      break;
    case 'room-select': {
      const id = target.getAttribute('data-device-id');
      if (id) {
        selectRoom(id);
        if (target.dataset.wake === 'true') goHome('wake');
      }
      break;
    }
    case 'switch-room':
      switchToRooms();
      break;
    case 'nav-remote':
      navigateTab('remote');
      break;
    case 'nav-media':
      navigateTab('media');
      break;
    case 'nav-edit':
      navigateTab('edit');
      break;
    case 'edit-toggle-hidden':
    case 'edit-move-up':
    case 'edit-move-down': {
      const pkg = target.getAttribute('data-package-id');
      if (pkg) handleEditDraftAction(action, pkg);
      break;
    }
    case 'edit-discard':
      handleEditDiscard();
      break;
    case 'edit-reload':
      handleEditReload();
      break;
    case 'edit-save':
      handleProfileSavePreview(event);
      break;
    case 'edit-resolve-conflict':
      handleEditResolveConflict();
      break;
    case 'copy-preview':
      handleProfileCopyPreview();
      break;
    case 'copy-confirm':
      handleProfileCopyConfirmClick();
      break;
    case 'nav-updates':
      navigateTab('updates');
      break;
    case 'nav-trust':
      navigateTab('trust');
      break;
    case 'command': {
      const command = target.getAttribute('data-command');
      if (command) handleDpadCommand(command);
      break;
    }
    case 'stop-playback':
      handleStopPlayback();
      break;
    case 'request-screenshot':
      handleRequestScreenshot();
      break;
    case 'clear-screenshot':
      clearScreenshotImage();
      break;
    case 'media-resume':
      handleMediaResume();
      break;
    case 'media-cancel':
      handleMediaCancel();
      break;
    case 'media-cancel-local':
      handleMediaLocalCancel();
      break;
    case 'media-clear':
      handleMediaClear();
      break;
    case 'app-open': {
      const pkg = target.getAttribute('data-package-id');
      if (pkg) handleAppOpen(pkg);
      break;
    }
    case 'retry-apps': {
      const device = activeDevice();
      if (device) loadAppCatalog(device.id, { force: true });
      break;
    }
    case 'updates-command': {
      const updateAction = target.getAttribute('data-update-action');
      if (updateAction) handleUpdateAction(updateAction);
      break;
    }
    case 'updates-refresh':
      refreshUpdateStateForActive();
      break;
    case 'trust-refresh': {
      const device = activeDevice();
      if (device) loadGrants(device.id, { silent: false });
      break;
    }
    case 'grant-revoke': {
      const grantId = target.getAttribute('data-grant-id');
      const device = activeDevice();
      if (device && grantId) openRevokeDialog(device.id, grantId);
      break;
    }
    default:
      break;
  }
});

app.addEventListener('submit', (event) => {
  const form = event.target.closest('form[data-form]');
  if (!form) return;
  const formName = form.getAttribute('data-form');
  if (formName === 'pair') handlePairSubmit(event);
  else if (formName === 'link') handleLinkSubmit(event);
  else if (formName === 'edit') handleProfileSavePreview(event);
  else if (formName === 'field-type') handleFieldSubmit(event);
  else if (formName === 'media') handleMediaSend(event);
});

app.addEventListener('input', (event) => {
  const target = event.target;
  if (!(target instanceof HTMLInputElement)) return;
  if (target.id === 'pair-code-input') {
    state.pairCode = target.value;
  } else if (target.id === 'link-input') {
    state.link.draft = target.value;
  } else if (target.id === 'edit-room-name') {
    updateProfileDraftField('roomName', target.value);
  } else if (target.id === 'edit-nickname') {
    updateProfileDraftField('nickname', target.value);
  } else if (target.id === 'local-field-input') {
    state.localTools.field.draft = target.value;
  } else if (target.id === 'edit-wallpaper') {
    updateProfileDraftField('wallpaperId', target.value);
  }
});

app.addEventListener('change', (event) => {
  const target = event.target;
  if (!(target instanceof HTMLInputElement || target instanceof HTMLSelectElement)) return;
  if (target.id === 'media-file-input') {
    const file = target.files && target.files.length ? target.files[0] : null;
    try { target.value = ''; } catch { /* ignore */ }
    if (file) handleMediaFileSelected(file);
    return;
  }
  if (target.name === 'link-mode') {
    state.link.openMode = target.value;
  } else if (target.name === 'update-mode') {
    const mode = target.value;
    handleUpdateAction('setMode', mode);
  } else if (target.id === 'edit-motion') {
    updateProfileDraftField('motionEnabled', target.checked);
  } else if (target.name === 'edit-selection-mode') {
    updateProfileDraftField('selectionMode', target.value);
  } else if (target.name === 'copy-field') {
    const pe = state.profileEditor;
    if (!pe || !pe.copy || pe.busy || pe.copy.busy || pe.copy.loading) return;
    state.profileEditor = {
      ...pe,
      copy: {
        ...pe.copy,
        fields: { ...pe.copy.fields, [target.value]: target.checked },
        preview: null,
        feedback: null,
      },
    };
    render();
  } else if (target.name === 'copy-source') {
    const pe = state.profileEditor;
    if (!pe || !pe.copy || pe.busy || pe.copy.busy || pe.copy.loading) return;
    state.profileEditor = {
      ...pe,
      copy: {
        ...pe.copy,
        sourceDeviceId: target.value,
        preview: null,
        feedback: null,
      },
    };
    render();
  }
});

document.addEventListener('keydown', (event) => {
  if (event.repeat && event.target instanceof Element && event.target.closest('button')) {
    event.preventDefault();
  }
});

window.addEventListener('blur', () => {
  clearQueuedCommands();
});

document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'hidden') {
    clearQueuedCommands();
    return;
  }
  if (state.gate === 'session' && hasDeviceRead()) {
    loadDevices({ silent: true });
  }
});

boot();
