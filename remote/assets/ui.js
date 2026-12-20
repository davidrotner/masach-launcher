import { translate, formatDateTime, formatRelative, formatBytes, formatCountdown } from './i18n.js?v=6';
import {
  PROFILE_COPY_FIELDS,
  activeGrants,
  appsFromProfile,
  buildRoomList,
  canEditProfile,
  canLoadApps,
  canManageGrants,
  canOpenApps,
  homeMode,
  canOpenMediaPanel,
  canRequestScreenshot,
  canRevokeGrant,
  canSendLink,
  canTypeInLocalField,
  canUseRemoteControl,
  canViewUpdates,
  commandOutcome,
  copySourceRooms,
  deriveRoomStatus,
  deriveUpdateView,
  formatVerificationNumber,
  friendlyPackageName,
  grantForDevice,
  guestScopeExhausted,
  hasPermission,
  homeScreenshotCapability,
  localFieldCapability,
  mediaSelectionPolicy,
  profileChangedFields,
  profileDraftFrom,
  roleLabelKey,
  scopeLabelKey,
  transferRejectionKey,
  updateErrorKey,
  updateRejectionKey,
} from './domain.js';

export function esc(value) {
  return String(value ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

const ICONS = {
  power: '<path d="M12 2v10M6 5.5a9 9 0 1 0 12 0"/>',
  up: '<path d="M6 14.5 12 8.5l6 6"/>',
  down: '<path d="m6 9.5 6 6 6-6"/>',
  left: '<path d="M14.5 6 8.5 12l6 6"/>',
  right: '<path d="m9.5 6 6 6-6 6"/>',
  back: '<path d="M9 7 4 12l5 5"/><path d="M4 12h9a6 6 0 0 1 6 6v1"/>',
  check: '<path d="m5 12.5 4.5 4.5L19 7"/>',
  alert: '<path d="M12 4 3.5 19h17L12 4Z"/><path d="M12 9v4.5"/><circle cx="12" cy="16.3" r=".8" fill="currentColor" stroke="none"/>',
  dot: '<circle cx="12" cy="12" r="4" fill="currentColor" stroke="none"/>',
  lock: '<rect x="5" y="10" width="14" height="10" rx="3"/><path d="M8.5 10V7.5a3.5 3.5 0 0 1 7 0V10"/>',
  logout: '<path d="M10 5H6a2 2 0 0 0-2 2v10a2 2 0 0 0 2 2h4"/><path d="M14 8l4 4-4 4"/><path d="M18 12H9"/>',
  refresh: '<path d="M19 8a7.5 7.5 0 1 0 .5 6"/><path d="M19 4v4h-4"/>',
  volDown: '<path d="M4 9v6h4l5 4V5L8 9z"/><path d="M17 12h4"/>',
  volUp: '<path d="M4 9v6h4l5 4V5L8 9z"/><path d="M17 12h4M19 10v4"/>',
  mute: '<path d="M4 9v6h4l5 4V5L8 9z"/><path d="m17 9.5 5 5M22 9.5l-5 5"/>',
  stop: '<rect x="6" y="6" width="12" height="12" rx="2" fill="currentColor" stroke="none"/>',
  link: '<path d="M10 14a4 4 0 0 0 5.7 0l2.8-2.8a4 4 0 0 0-5.7-5.7L11.4 6.9"/><path d="M14 10a4 4 0 0 0-5.7 0l-2.8 2.8a4 4 0 0 0 5.7 5.7l1.4-1.4"/>',
  tv: '<rect x="3.5" y="5" width="17" height="12.5" rx="2.5"/><path d="M8 21h8M12 17.5V21"/>',
  apps: '<rect x="4" y="4" width="6.5" height="6.5" rx="1.6"/><rect x="13.5" y="4" width="6.5" height="6.5" rx="1.6"/><rect x="4" y="13.5" width="6.5" height="6.5" rx="1.6"/><rect x="13.5" y="13.5" width="6.5" height="6.5" rx="1.6"/>',
  updates: '<path d="M12 19V5"/><path d="m6.5 10.5 5.5-5.5 5.5 5.5"/><path d="M5 19h14"/>',
  users: '<circle cx="9" cy="8" r="3.2"/><path d="M3.5 19a5.5 5.5 0 0 1 11 0"/><path d="M16 5.5a3 3 0 0 1 0 5.8"/><path d="M17 14.3a4.8 4.8 0 0 1 3.5 4.7"/>',
  warning: '<path d="M12 4 3.5 19h17L12 4Z"/><path d="M12 10v4"/>',
  clock: '<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/>',
  play: '<path d="M8 5.5v13l10-6.5-10-6.5Z"/>',
  home: '<path d="M4 11l8-7 8 7v8a1 1 0 0 1-1 1h-4v-6H9v6H5a1 1 0 0 1-1-1z"/>',
  send: '<path d="M12 5v14M5 12h14"/><circle cx="12" cy="12" r="9.5"/>',
  edit: '<path d="M4 7h10M18 7h2M4 17h4M12 17h8"/><circle cx="16" cy="7" r="2"/><circle cx="10" cy="17" r="2"/>',
  phone: '<rect x="7" y="2.5" width="10" height="19" rx="2.6"/><path d="M11 18.5h2"/>',
  chevron: '<path d="m7 10 5 5 5-5"/>',
  remote: '<rect x="7" y="2.5" width="10" height="19" rx="5"/><circle cx="12" cy="8" r="2.2"/>',
  playpause: '<path d="M5 5l9 7-9 7z"/><path d="M18 5v14"/>',
  mirror: '<rect x="3.5" y="4.5" width="17" height="12.5" rx="2.6"/><path d="M8.5 20.5h7"/><path d="M12 8.2v5.2"/><path d="m9.6 10.6 2.4-2.4 2.4 2.4"/>',
};

export function icon(name) {
  const body = ICONS[name] || ICONS.dot;
  return `<svg class="icon icon--${name}" viewBox="0 0 24 24" aria-hidden="true" focusable="false" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">${body}</svg>`;
}

export function t(lang, key, vars) {
  return translate(lang, key, vars);
}

export function actionSupported(device, action) {
  const actions = device?.capabilities?.supportedActions || device?.state?.capabilities?.supportedActions;
  if (!Array.isArray(actions)) return true;
  return actions.includes(action);
}

export function roleText(lang, role) {
  return t(lang, roleLabelKey(role));
}

export function presentNotice(lang, notice, tone = 'error', role = 'alert') {
  if (!notice) return '';
  const text = t(lang, notice.key, notice.vars || {});
  const iconName = tone === 'ok' ? 'check' : tone === 'warn' || tone === 'pending' ? 'clock' : 'alert';
  return `<p class="feedback feedback--${esc(tone)}" role="${esc(role)}">${icon(iconName)}<span>${text}</span></p>`;
}

export function presentFeedback(lang, feedback, role = 'status') {
  if (!feedback) return '';
  if (typeof feedback === 'string') return presentNotice(lang, { key: feedback }, 'error', role);
  return presentNotice(lang, feedback, feedback.tone || 'info', role);
}

function statusKindLabel(lang, kind) {
  return t(lang, {
    active: 'rooms.statusActive',
    paused: 'rooms.statusPaused',
    approval_modal: 'rooms.statusApproval',
    ended: 'rooms.statusEnded',
    unavailable: 'common.unavailable',
    unknown: 'rooms.statusUnknown',
    guest: 'rooms.statusGuest',
  }[kind] || 'rooms.statusUnknown');
}

function statusToneIcon(kind) {
  return {
    active: 'check',
    paused: 'warning',
    approval_modal: 'lock',
    ended: 'stop',
    unavailable: 'alert',
    unknown: 'clock',
    guest: 'link',
  }[kind] || 'dot';
}

function renderBadge(lang, kind, text, iconName) {
  return `<span class="badge badge--${esc(kind)}">${icon(iconName || statusToneIcon(kind))}<span>${esc(text)}</span></span>`;
}

function renderMirroringLink(state) {
  if (state.mirroringEnabled !== true) return '';
  const lang = state.lang;
  return `
    <a class="mirroring-link" href="/mirroring-trial/safari/sender.html" data-focus-key="mirroring-link">
      ${icon('mirror')}<span>${esc(t(lang, 'mirroring.link'))}</span>
    </a>`;
}

function renderLangButton(lang) {
  const label = t(lang, 'app.langToggle');
  return `<button type="button" class="btn btn--small btn--ghost" data-action="switch-lang" data-focus-key="lang-toggle" aria-label="${esc(t(lang, 'app.langToggleAria'))}">${esc(label)}</button>`;
}

function renderTopbar(state) {
  const lang = state.lang;
  const isSession = state.gate === 'session' && state.session;
  let activeRoomChip = '';
  if (isSession && state.activeDeviceId && state.screen !== 'rooms') {
    const device = buildRoomList(state.session, state.devices).find((d) => d.id === state.activeDeviceId);
    if (device) {
      activeRoomChip = `<span class="topbar__room" title="${esc(device.name)}">${icon('tv')}<span>${esc(device.name)}</span></span>`;
    }
  }
  return `
    <header class="topbar">
      <div class="brand" aria-label="${esc(t(lang, 'app.title'))}">
        <span class="brand__name">${esc(t(lang, 'app.brand'))}</span>
        <span class="brand__line" aria-hidden="true"></span>
        <span class="brand__sub">${esc(t(lang, 'app.brandSub'))}</span>
      </div>
      ${activeRoomChip}
      <div class="topbar__actions">
        ${renderLangButton(lang)}
      </div>
    </header>`;
}

function renderShell(state, mainHtml) {
  return `
    <div class="page">
      <a class="skip-link" href="#main-content">${esc(t(state.lang, 'a11y.skip'))}</a>
      ${renderTopbar(state)}
      <main id="main-content" class="main" tabindex="-1">
        ${mainHtml}
      </main>
      <footer class="footer">
        ${state.gate === 'session' && state.session ? `<details class="remote-more">
          <summary>${esc(t(state.lang, 'logout.options'))}</summary>
          <button type="button" class="btn btn--small btn--ghost" data-action="logout" data-focus-key="logout" ${state.logoutBusy ? 'disabled' : ''}>${icon('logout')}<span>${esc(t(state.lang, state.logoutBusy ? 'logout.busy' : 'nav.logout'))}</span></button>
        </details>` : ''}
        <p>${esc(t(state.lang, 'app.footer'))}</p>
        <p class="footer__credit">${esc(t(state.lang, 'app.credit'))}</p>
        ${renderMirroringLink(state)}
      </footer>
    </div>`;
}

function renderGate(state, ctx) {
  const lang = state.lang;
  if (state.gate === 'loading') {
    return `
      <section class="gate" data-gate="loading">
        <div class="card gate-card gate-card--center" aria-busy="true">
          <span class="loader" aria-hidden="true"></span>
          <p>${esc(t(lang, 'app.loading'))}</p>
        </div>
      </section>`;
  }
  if (state.gate === 'boot-error') {
    return `
      <section class="gate" data-gate="boot-error">
        <div class="card gate-card">
          <p class="eyebrow">${esc(t(lang, 'gate.eyebrow'))}</p>
          <h1 class="screen-title" data-screen-title tabindex="-1">${esc(t(lang, 'gate.serverError'))}</h1>
          <p class="lede">${esc(t(lang, 'gate.serverErrorDetail'))}</p>
          ${presentNotice(lang, state.gateError)}
          <div class="actions">
            <button type="button" class="btn btn--primary" data-action="retry-boot" data-focus-key="retry-boot">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button>
          </div>
        </div>
      </section>`;
  }
  if (state.gate === 'pair-session-retry') {
    return `
      <section class="gate" data-gate="pair-session-retry">
        <div class="card gate-card">
          <p class="eyebrow">${esc(t(lang, 'gate.eyebrow'))}</p>
          <h1 class="screen-title" data-screen-title tabindex="-1">${esc(t(lang, 'gate.approvedSessionFailed'))}</h1>
          ${presentNotice(lang, state.gateError)}
          <div class="actions">
            <button type="button" class="btn btn--primary" data-action="pair-retry-session" data-focus-key="pair-retry-session">${icon('refresh')}<span>${esc(t(lang, 'gate.retrySession'))}</span></button>
            <button type="button" class="btn btn--ghost" data-action="pair-restart" data-focus-key="pair-restart">${esc(t(lang, 'gate.pendingRestart'))}</button>
          </div>
        </div>
      </section>`;
  }
  if (state.gate === 'pair-pending' && state.pairPending) {
    const pending = state.pairPending;
    const remaining = pending.expiresAtMs - ctx.now();
    return `
      <section class="gate" data-gate="pair-pending">
        <div class="card gate-card gate-card--pending">
          <p class="eyebrow">${esc(t(lang, 'gate.pendingEyebrow'))}</p>
          <h1 class="screen-title" data-screen-title tabindex="-1">${esc(t(lang, 'gate.pendingTitle'))}</h1>
          <p class="lede">${esc(t(lang, 'gate.pendingIntro'))}</p>
          <span class="loader" aria-hidden="true"></span>
          <div class="pending-meta">
            <span class="badge badge--pending">${icon('clock')}<span data-slot="pair-countdown">${esc(t(lang, 'gate.pendingExpires', { time: formatCountdown(remaining, lang) }))}</span></span>
            <span data-slot="pair-retrying" class="pending-retry">${pending.retrying ? esc(t(lang, 'gate.pendingRetrying')) : ''}</span>
          </div>
          <div class="actions">
            <button type="button" class="btn btn--ghost" data-action="pair-restart" data-focus-key="pair-restart">${esc(t(lang, 'gate.pendingRestart'))}</button>
          </div>
        </div>
      </section>`;
  }

  // Pair form
  const submitting = Boolean(state.pairSubmitting);
  const notice = state.gateNotice ? presentNotice(lang, state.gateNotice, state.gateNotice.tone || 'ok', 'status') : '';
  return `
    <section class="gate" data-gate="pair-form">
      <div class="card gate-card gate-card--pair">
        <div class="gate-card__crest" aria-hidden="true">${icon('tv')}</div>
        <p class="eyebrow">${esc(t(lang, 'gate.eyebrow'))}</p>
        <h1 class="screen-title" data-screen-title tabindex="-1">${esc(t(lang, 'gate.title'))}</h1>
        <p class="lede"${state.pairScanned ? ' hidden' : ''}>${esc(t(lang, 'gate.intro'))}</p>
        ${notice}
        <form class="form" data-form="pair" novalidate>
          <div ${state.pairScanned ? 'hidden' : ''}>
          <label class="field-label" for="pair-code-input">${esc(t(lang, 'gate.codeLabel'))}</label>
          <input
            id="pair-code-input"
            class="input input--code"
            name="code"
            type="text"
            inputmode="numeric"
            pattern="[0-9]*"
            autocomplete="off"
            autocapitalize="none"
            autocorrect="off"
            spellcheck="false"
            maxlength="8"
            dir="ltr"
            value="${esc(state.pairCode || '')}"
            placeholder="${esc(t(lang, 'gate.codePlaceholder'))}"
            aria-describedby="pair-code-help"
            data-focus-key="pair-code"
            ${submitting ? 'disabled' : ''}
          >
          <p id="pair-code-help" class="help">${esc(t(lang, 'gate.codeHelp'))}</p>
          </div>
          ${presentNotice(lang, state.gateError)}
          <div class="actions">
            <button type="submit" class="btn btn--primary btn--wide" data-focus-key="pair-submit" ${submitting ? 'disabled' : ''}>
              ${submitting ? `<span class="loader loader--small" aria-hidden="true"></span><span>${esc(t(lang, 'gate.submitting'))}</span>` : `<span>${esc(t(lang, 'gate.submit'))}</span>`}
            </button>
          </div>
        </form>
        <p class="fine-print">${icon('lock')}<span>${esc(t(lang, 'gate.securityNote'))}</span></p>
      </div>
    </section>`;
}

function visibleRoomList(state) {
  return buildRoomList(state.session, state.devices);
}

function renderRooms(state) {
  const lang = state.lang;
  const loading = state.devicesStatus === 'loading';
  const failed = state.devicesStatus === 'error';
  const rooms = visibleRoomList(state);
  const cards = rooms.map((device) => {
    const grant = grantForDevice(state.session, device);
    const role = grant?.role || device.access?.role || 'family_remote';
    const isActive = state.activeDeviceId === device.id;
    const isGuest = role === 'guest_share';
    const kind = isGuest
      ? (guestScopeExhausted(grant) ? 'guest_done' : 'guest')
      : deriveRoomStatus(device).kind;
    const statusLabel = isGuest
      ? t(lang, kind === 'guest_done' ? 'rooms.guestScopeDone' : 'rooms.statusGuest')
      : statusKindLabel(lang, kind === 'unavailable' ? 'unavailable' : kind);
    const badge = renderBadge(lang, isGuest ? (kind === 'guest_done' ? 'paused' : 'guest') : kind,
      statusLabel, isGuest ? 'link' : statusToneIcon(kind === 'unavailable' ? 'unavailable' : kind));
    const wake = homeMode(grant, device) === 'wake';
    const version = device.versions
      ? t(lang, 'common.version', { version: device.versions.versionName, code: device.versions.versionCode })
      : t(lang, 'common.versionUnknown');
    const lastSeen = device.lastSeen
      ? t(lang, 'rooms.liveNote', { time: formatRelative(device.lastSeen, lang, state.nowMs) })
      : t(lang, 'common.noReport');
    return `
      <button
        type="button"
        class="room-card${isActive ? ' is-active' : ''}"
        data-action="room-select" data-wake="${wake}"
        data-device-id="${esc(device.id)}"
        data-role="${esc(role)}"
        data-active="${isActive ? 'true' : 'false'}"
        data-focus-key="room-${esc(device.id)}"
        ${isActive ? 'aria-current="true"' : ''}
      >
        <span class="room-card__top">
          ${badge}
          ${isActive ? `<span class="active-flag">${icon('check')}<span>${esc(t(lang, 'rooms.active'))}</span></span>` : ''}
        </span>
        <span class="room-card__name">${esc(device.name || t(lang, 'common.room'))}</span>
        <span class="room-card__meta">
          <span class="chip chip--role">${esc(roleText(lang, role))}</span>
          ${isGuest || device.versions ? `<span class="chip">${esc(isGuest ? t(lang, 'rooms.guestMeta') : version)}</span>` : ''}
        </span>
        <span class="room-card__foot">
          <span>${esc(isGuest ? t(lang, 'rooms.guestNotice') : lastSeen)}</span>
          <span class="room-card__cta">${esc(t(lang, wake ? 'rooms.wake' : 'rooms.open'))}${isActive ? '' : ` ${icon('left')}`}</span>
        </span>
      </button>`;
  }).join('');

  let body;
  if (loading) {
    body = `<div class="card placeholder" aria-busy="true"><span class="loader" aria-hidden="true"></span><p>${esc(t(lang, 'rooms.loading'))}</p></div>`;
  } else if (failed) {
    body = `<div class="card placeholder">${presentNotice(lang, state.devicesError)}<button type="button" class="btn btn--primary" data-action="retry-devices">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button></div>`;
  } else if (rooms.length === 0) {
    body = `<div class="card placeholder"><h2>${esc(t(lang, 'rooms.emptyTitle'))}</h2><p class="lede">${esc(t(lang, 'rooms.emptyBody'))}</p></div>`;
  } else {
    body = `<div class="room-grid">${cards}</div>`;
  }

  return `
    <section class="screen" data-screen="rooms" aria-labelledby="rooms-title">
      <header class="screen-head">
        <p class="eyebrow">${esc(t(lang, 'rooms.eyebrow'))}</p>
        <h1 id="rooms-title" class="screen-title" data-screen-title tabindex="-1">${esc(t(lang, 'rooms.title'))}</h1>

      </header>
      ${state.refreshError ? presentNotice(lang, state.refreshError, 'warn', 'status') : ''}
      ${body}
      <p class="fine-print">${icon('lock')}<span>${esc(t(lang, 'trust.roomDevicesNote'))}</span></p>
    </section>`;
}

function renderRoomBanner(state, device, grant) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role || 'family_remote';
  const mode = homeMode(grant, device);
  const off = mode === 'wake';
  const canSleep = role === 'room_owner' && device.pairedHome && hasPermission(grant, 'remote.control')
    && !device.state?.localField && !off && !state.homeBusy;
  const powerBtn = off
    ? `<button type="button" class="power-btn" data-action="go-home" aria-label="${esc(t(lang, 'remote.wake'))}" ${state.homeBusy ? 'disabled' : ''}>${icon('power')}</button>`
    : canSleep
      ? `<button type="button" class="power-btn power-btn--on" data-action="sleep-tv" aria-label="${esc(t(lang, 'remote.sleep'))}">${icon('power')}</button>`
      : '';
  return `
    <div class="room-heading">
      <button type="button" class="room-switch" data-action="switch-room" data-focus-key="switch-room" aria-label="${esc(t(lang, 'nav.switchRoom'))}">
        <span class="room-dot room-dot--${off ? 'off' : 'on'}" aria-hidden="true"></span>
        <h1 class="screen-title room-title" data-screen-title tabindex="-1">${esc(device.name || t(lang, 'common.room'))}</h1>
        ${icon('chevron')}
        <span class="sr-only">${esc(roleText(lang, role))}</span>
      </button>
      ${powerBtn}
    </div>
    ${state.powerNote ? `<p class="power-note" role="status">${esc(t(lang, state.powerNote))}</p>` : ''}`;
}

function renderTabs(state, device, grant, activeScreen) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role;
  const canUpdatesTab = role === 'room_owner' && hasPermission(grant, 'update.read');
  const isGuest = role === 'guest_share';
  const tabs = [];
  if (!isGuest) {
    tabs.push({ id: 'remote', key: 'nav.remote', icon: 'remote' });
    if (canOpenMediaPanel(grant, device, state.media)) tabs.push({ id: 'media', key: 'nav.media', icon: 'send' });
    if (canEditProfile(grant)) tabs.push({ id: 'edit', key: 'nav.edit', icon: 'edit' });
    if (canUpdatesTab) tabs.push({ id: 'updates', key: 'nav.updates', icon: 'updates' });
    tabs.push({ id: 'trust', key: 'nav.trust', icon: 'phone' });
  }
  return `
    <nav class="tabs dock-tabs" aria-label="${esc(t(lang, 'nav.main'))}">
      ${tabs.map((tab) => `
        <button
          type="button"
          class="tab${activeScreen === tab.id ? ' is-active' : ''}"
          data-action="nav-${tab.id}"
          data-focus-key="tab-${tab.id}"
          ${activeScreen === tab.id ? 'aria-current="page"' : ''}
        >${icon(tab.icon)}<span>${esc(t(lang, tab.key))}</span></button>`).join('')}
    </nav>`;
}

function roomStatusDetails(lang, device, grant, isGuest) {
  if (isGuest) {
    const exhausted = guestScopeExhausted(grant);
    return {
      kind: 'guest',
      tone: 'neutral',
      icon: 'link',
      label: t(lang, 'rooms.guestMeta'),
      title: exhausted ? t(lang, 'rooms.guestScopeDone') : t(lang, 'remote.guestOnlyTitle'),
      detail: exhausted ? t(lang, 'link.scopeExhausted') : t(lang, 'status.guestNote'),
      canStop: false,
    };
  }
  const rs = deriveRoomStatus(device);
  const map = {
    active: rs.navigationOnly ? ['status.externalTitle', 'status.externalDetail']
      : ['status.activeTitle', 'status.activeDetail'],
    paused: ['status.pausedTitle', 'status.pausedDetail'],
    approval_modal: ['status.approvalTitle', 'status.approvalDetail'],
    ended: ['status.endedTitle', 'status.endedDetail'],
    unavailable: ['status.unavailableTitle', 'status.unavailableDetail'],
    unknown: ['status.unknownTitle', 'status.unknownDetail'],
  };
  const [titleKey, detailKey] = map[rs.kind] || map.unknown;
  const kind = rs.kind === 'unavailable' ? 'unavailable' : rs.kind;
  return {
    kind,
    tone: rs.kind,
    icon: statusToneIcon(kind),
    label: statusKindLabel(lang, kind),
    title: t(lang, titleKey),
    detail: t(lang, detailKey),
    canStop: rs.canStopPlayback && hasPermission(grant, 'remote.control') && actionSupported(device, 'stopPlayback'),
    rs,
  };
}

function renderStatusCard(state, device, grant) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role;
  const isGuest = role === 'guest_share';
  const info = roomStatusDetails(lang, device, grant, isGuest);
  const mode = homeMode(grant, device);
  // Power and edit live in the top bar and the bottom tabs now.
  const controls = '';
  const powerNote = '';
  if (state.homeBusy || (mode && !info.canStop)) {
    return `<div data-slot="room-status" class="home-action" role="status">
      <button type="button" class="btn btn--secondary" data-action="go-home" ${state.homeBusy ? 'disabled' : ''}>
        ${icon('tv')}${esc(t(lang, state.homeBusy ? 'remote.connecting' : mode === 'wake' ? 'remote.wake' : 'remote.home'))}
      </button>
      ${controls}${powerNote}
      ${state.homeError ? esc(t(lang, 'remote.homeFailed')) : ''}
    </div>`;
  }
  if (info.kind === 'active' && !info.canStop && canUseRemoteControl(grant, device, info.rs)) {
    return `<div class="remote-ready" data-slot="room-status" data-status-kind="active" role="status">
      ${controls || `${icon('check')}${esc(info.title)}`}${powerNote}</div>`;
  }
  const st = device.state;
  const fg = st?.foreground ? t(lang, `foreground.${st.foreground}`) : null;
  const reported = st?.reportedAt ? t(lang, 'status.lastReported', { time: formatRelative(st.reportedAt, lang, state.nowMs) }) : '';
  const playback = st?.playback?.status;
  const playbackKey = {
    playing: 'playback.playing',
    opening_link: 'playback.opening',
    handed_off_to_app: 'playback.handedOff',
    idle: 'playback.idle',
    failed: 'playback.failed',
    ended: 'playback.ended',
  }[playback];
  const playbackNote = playback && playback !== 'idle' && playbackKey
    ? `<p class="status-playback">${icon(playback === 'playing' ? 'play' : 'tv')}<span>${esc(t(lang, playbackKey))}</span></p>`
    : '';
  const lastSeen = device.lastSeen
    ? `<p class="meta">${esc(t(lang, 'common.lastSeen', { time: formatRelative(device.lastSeen, lang, state.nowMs) }))}</p>`
    : '';
  let stopButton = '';
  if (info.canStop) {
    stopButton = `
      <button type="button" class="btn btn--secondary" data-action="stop-playback" data-focus-key="stop-playback" ${state.remoteStopBusy ? 'disabled' : ''}>
        ${icon('stop')}<span>${esc(t(lang, state.remoteStopBusy ? 'remote.stopping' : 'remote.stopPlayback'))}</span>
      </button>`;
  }
  return `
    <section class="card status-card status-card--${esc(info.tone)}" data-slot="room-status" data-status-kind="${esc(info.kind)}" aria-labelledby="room-status-title">
      <div class="status-card__top">
        ${renderBadge(lang, info.kind, info.label, info.icon)}
        ${lastSeen}
      </div>
      <h2 id="room-status-title">${esc(info.title)}</h2>
      <p>${esc(info.detail)}</p>
      ${fg && !isGuest ? `<p class="meta">${esc(t(lang, 'status.foreground', { value: fg }))}${reported ? ` · ${esc(reported)}` : ''}</p>` : ''}
      ${playbackNote}
      ${stopButton}
    </section>`;
}

function renderDpad(state, device, grant, roomStatus) {
  const lang = state.lang;
  const enabled = canUseRemoteControl(grant, device, roomStatus);
  const actionsSupported = ['nav.up', 'nav.down', 'nav.left', 'nav.right', 'select', 'back']
    .every((action) => actionSupported(device, action));
  const controlsEnabled = enabled && actionsSupported;
  const dis = controlsEnabled ? '' : 'disabled';
  const btn = (command, iconName, labelKey, className) => `
    <button type="button" class="dpad-btn ${className}" data-action="command" data-command="${command}" aria-label="${esc(t(lang, labelKey))}" ${dis}>
      ${icon(iconName)}<span class="sr-only">${esc(t(lang, labelKey))}</span>
    </button>`;
  const mode = homeMode(grant, device);
  const rs = roomStatus;
  const canStop = rs?.canStopPlayback && hasPermission(grant, 'remote.control') && actionSupported(device, 'stopPlayback');
  const isOwner = grant?.role === 'room_owner' && hasPermission(grant, 'remote.control');
  const canVolume = isOwner && device?.pairedHome;
  const volBtn = (key, iconName, labelKey) => `
        <button type="button" class="key-btn" data-action="volume" data-volume="${key}" aria-label="${esc(t(lang, labelKey))}" ${canVolume && rs?.kind === 'active' ? '' : 'disabled'}>
          ${icon(iconName)}<span class="sr-only">${esc(t(lang, labelKey))}</span>
        </button>`;
  return `
    <section class="remote-card wheel-card${controlsEnabled ? '' : ' is-disabled'}" aria-labelledby="dpad-title">
      <h2 id="dpad-title" class="sr-only">${esc(t(lang, 'remote.dpadTitle'))}</h2>
      <p class="notice notice--soft" data-slot="dpad-disabled" ${controlsEnabled ? 'hidden' : ''}>${esc(t(lang, 'remote.dpadDisabled'))}</p>
      <div class="dpad wheel" dir="ltr" role="group" aria-label="${esc(t(lang, 'remote.dpadTitle'))}">
        ${btn('nav.up', 'up', 'remote.up', 'dpad-up')}
        ${btn('nav.left', 'left', 'remote.left', 'dpad-left')}
        <button type="button" class="dpad-btn dpad-ok" data-action="command" data-command="select" aria-label="${esc(t(lang, 'remote.select'))}" ${dis}>
          <span>${esc(t(lang, 'remote.select'))}</span>
        </button>
        ${btn('nav.right', 'right', 'remote.right', 'dpad-right')}
        ${btn('nav.down', 'down', 'remote.down', 'dpad-down')}
      </div>
      <div class="key-row">
        <button type="button" class="key-btn" data-action="command" data-command="back" data-focus-key="remote-back" aria-label="${esc(t(lang, 'remote.back'))}" ${dis}>
          ${icon('back')}<span class="sr-only">${esc(t(lang, 'remote.back'))}</span>
        </button>
        <button type="button" class="key-btn" data-action="go-home" aria-label="${esc(t(lang, 'remote.home'))}" ${state.homeBusy || !mode ? 'disabled' : ''}>
          ${icon('home')}<span class="sr-only">${esc(t(lang, 'remote.home'))}</span>
        </button>
        <button type="button" class="key-btn key-btn--accent" data-action="stop-playback" aria-label="${esc(t(lang, 'remote.stopPlayback'))}" ${canStop && !state.remoteStopBusy ? '' : 'disabled'}>
          ${icon('stop')}<span class="sr-only">${esc(t(lang, 'remote.stopPlayback'))}</span>
        </button>
      </div>
      ${isOwner ? `<div class="key-row volume-row" dir="ltr" role="group" aria-label="${esc(t(lang, 'remote.volume'))}" ${canVolume ? '' : 'hidden'}>
        ${volBtn('down', 'volDown', 'remote.volumeDown')}
        ${volBtn('mute', 'mute', 'remote.mute')}
        ${volBtn('up', 'volUp', 'remote.volumeUp')}
      </div>` : ''}
      <div data-slot="remote-feedback">${presentFeedback(lang, state.remoteFeedback, 'status')}</div>
    </section>`;
}

/** Stable warm tile colour per package, used until the TV sends real icons. */
function appTileStyle(packageId) {
  let h = 0;
  for (const ch of String(packageId)) h = (h * 31 + ch.codePointAt(0)) >>> 0;
  return `app-tile-${h % 8}`;
}

function appGlyph(app) {
  if (app.icon && /^data:image\/(png|webp);base64,[A-Za-z0-9+/=]+$/.test(app.icon)) {
    return `<img class="app-btn__icon" src="${esc(app.icon)}" alt="" />`;
  }
  return `<span class="app-btn__glyph" aria-hidden="true">${esc(Array.from(app.label)[0] || '')}</span>`;
}

function renderAppsCard(state, device, grant, roomStatus) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role;
  const catalog = state.appCatalogs[device.id] || { status: 'idle', apps: [], error: null };
  const canOpen = (canOpenApps(grant, device, roomStatus) || homeMode(grant, device) === 'home') && role !== 'guest_share';
  const disabled = canOpen && !state.homeBusy && !state.appsBusy ? '' : 'disabled';
  let content = '';
  if (!canLoadApps(grant)) {
    content = `<p class="notice notice--soft">${esc(t(lang, 'trust.noAccess'))}</p>`;
  } else if (catalog.status === 'loading' || catalog.status === 'idle') {
    content = `<div class="inline-loading" aria-busy="true"><span class="loader loader--small" aria-hidden="true"></span><span>${esc(t(lang, 'remote.appsLoading'))}</span></div>`;
  } else if (catalog.status === 'error') {
    content = `${presentNotice(lang, catalog.error)}<button type="button" class="btn btn--ghost" data-action="retry-apps" data-focus-key="retry-apps">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button>`;
  } else if (catalog.status === 'unknown') {
    content = `<p class="notice notice--soft" data-catalog-status="unknown">${esc(t(lang, 'remote.appsUnknown'))}</p><button type="button" class="btn btn--ghost" data-action="retry-apps" data-focus-key="retry-apps">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button>`;
  } else if (!catalog.apps.length) {
    content = `<p class="notice notice--soft" data-catalog-status="empty">${esc(t(lang, 'remote.appsEmpty'))}</p>`;
  } else {
    const appBtn = (app, extra = '') => `
          <button type="button" class="app-btn${extra} ${appTileStyle(app.packageId)}" data-action="app-open" data-package-id="${esc(app.packageId)}" data-focus-key="app-${esc(app.packageId)}${extra ? '-chip' : ''}" aria-label="${esc(t(lang, 'remote.appOpen', { app: app.label }))}" title="${esc(app.label)}" ${disabled}>
            ${appGlyph(app)}
            <span class="app-btn__label">${esc(app.label)}</span>
          </button>`;
    content = `
      <div class="app-chips" data-catalog-status="available">
        ${catalog.apps.slice(0, 3).map((app) => appBtn(app, ' app-btn--chip')).join('')}
        <details class="app-sheet">
          <summary class="app-btn app-btn--chip app-btn--all" aria-label="${esc(t(lang, 'remote.appsTitle'))}">${icon('apps')}</summary>
          <div class="sheet">
            <p class="sheet__title">${esc(t(lang, 'remote.appsTitle'))}</p>
            <div class="app-grid">${catalog.apps.map((app) => appBtn(app)).join('')}</div>
          </div>
        </details>
      </div>`;
  }
  return `
    <section class="apps-card" data-slot="apps-card" aria-labelledby="apps-title">
      <h2 id="apps-title" class="sr-only">${esc(t(lang, 'remote.appsTitle'))}</h2>
      <p class="notice notice--soft" data-slot="apps-disabled" ${canOpen ? 'hidden' : ''}>${esc(t(lang, 'remote.appsDisabled'))}</p>
      ${content}
      <div data-slot="apps-feedback">${presentFeedback(lang, state.appsFeedback, 'status')}</div>
    </section>`;
}

function renderLinkCard(state, device, grant, roomStatus) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role;
  const canShare = hasPermission(grant, 'link.share') && role !== 'family_remote';
  const sendEnabled = canSendLink(grant, device, roomStatus) && !state.link.busy;
  const disabled = sendEnabled ? '' : 'disabled';
  const introKey = role === 'guest_share' ? 'link.introGuest' : role === 'family_remote' ? 'link.introFamily' : 'link.introOwner';
  const sendLabel = state.link.busy
    ? t(lang, 'link.sending')
    : role === 'guest_share'
      ? t(lang, 'link.sendGuest')
      : t(lang, 'link.sendTo', { room: device.name || t(lang, 'common.room') });
  const whyDisabled = !sendEnabled && !state.link.busy && canShare
    ? role === 'guest_share' && guestScopeExhausted(grant)
      ? t(lang, 'link.scopeExhausted')
      : t(lang, 'link.sendDisabled')
    : '';
  return `
    <section class="card link-card" aria-labelledby="link-title">
      <div class="card-head">
        <h2 id="link-title">${esc(t(lang, 'link.title'))}</h2>
        <span class="card-kicker">${icon('link')}</span>
      </div>
      <p class="card-intro">${esc(t(lang, introKey))}</p>
      <form class="form" data-form="link" novalidate>
        <label class="field-label" for="link-input">${esc(t(lang, 'link.label'))}</label>
        <input
          id="link-input"
          class="input input--url"
          name="url"
          type="url"
          inputmode="url"
          autocomplete="off"
          autocapitalize="none"
          autocorrect="off"
          spellcheck="false"
          dir="ltr"
          value="${esc(state.link.draft)}"
          placeholder="${esc(t(lang, 'link.placeholder'))}"
          aria-describedby="link-help"
          data-focus-key="link-input"
          ${canShare ? '' : 'disabled'}
        >
        <p id="link-help" class="help">${esc(t(lang, 'link.help'))}</p>
        <fieldset class="fieldset" ${canShare ? '' : 'disabled'}>
          <legend class="field-label">${esc(t(lang, 'link.modeLabel'))}</legend>
          <div class="segmented segmented--wrap" role="radiogroup" aria-label="${esc(t(lang, 'link.modeLabel'))}">
            ${['auto', 'player', 'browser'].map((mode) => `
              <label class="segment">
                <input type="radio" name="link-mode" value="${mode}" data-focus-key="link-mode-${mode}" ${state.link.openMode === mode ? 'checked' : ''}>
                <span>${esc(t(lang, `link.mode.${mode}`))}</span>
              </label>`).join('')}
          </div>
        </fieldset>
        <div class="actions">
          <button type="submit" id="link-send-btn" class="btn ${role === 'guest_share' ? 'btn--primary' : 'btn--secondary'} btn--wide" data-focus-key="link-send" ${disabled}>
            <span>${esc(sendLabel)}</span>
          </button>
        </div>
        ${whyDisabled ? `<p class="notice notice--soft" data-slot="link-disabled-reason">${esc(whyDisabled)}</p>` : '<p class="notice notice--soft" data-slot="link-disabled-reason" hidden></p>'}
      </form>
      <div data-slot="link-feedback">${presentFeedback(lang, state.link.status, 'status')}</div>
    </section>`;
}

export function renderFieldTypingCard(state, device, grant, roomStatus = deriveRoomStatus(device)) {
  const lang = state.lang;
  if (!grant || grant.role !== 'room_owner' || !hasPermission(grant, 'remote.control')) return '';
  const cap = localFieldCapability(device);
  const field = state.localTools?.field || { draft: '', busy: false, feedback: null };
  const supported = cap.supported;
  const canType = supported && canTypeInLocalField(grant, device, roomStatus);
  const disabled = canType && !field.busy ? '' : 'disabled';
  const maxLen = cap.supported ? cap.maxTextLength : 32;
  let reason = '';
  if (!supported) reason = t(lang, 'field.unsupported');
  else if (!canType) reason = roomStatus?.kind !== 'active' ? t(lang, 'field.notHome') : t(lang, 'field.inactive');
  return `
    <section class="card field-card" data-slot="field-card" aria-labelledby="field-title">
      <div class="card-head">
        <h2 id="field-title">${esc(t(lang, 'field.title'))}</h2>
        <span class="card-kicker">${icon('apps')}</span>
      </div>
      <p class="card-intro">${esc(t(lang, 'field.intro'))}</p>
      <form class="form" data-form="field-type" novalidate>
        <label class="field-label" for="local-field-input">${esc(t(lang, 'field.label'))}</label>
        <input
          id="local-field-input"
          class="input"
          name="fieldText"
          type="text"
          autocomplete="off"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
          maxlength="${maxLen}"
          value="${esc(field.draft || '')}"
          placeholder="${esc(t(lang, 'field.placeholder'))}"
          aria-describedby="field-help"
          data-focus-key="local-field-input"
          ${disabled}
        >
        <p id="field-help" class="help">${esc(t(lang, 'field.help', { max: maxLen }))}</p>
        <div class="actions">
          <button type="submit" id="field-send-btn" class="btn btn--secondary btn--wide" data-focus-key="field-send" ${disabled}>
            ${icon('check')}<span>${esc(t(lang, field.busy ? 'field.sending' : 'field.send'))}</span>
          </button>
        </div>
      </form>
      <p class="notice notice--soft" data-slot="field-disabled-reason" ${reason ? '' : 'hidden'}>${esc(reason)}</p>
      <div data-slot="field-feedback">${presentFeedback(lang, field.feedback, 'status')}</div>
    </section>`;
}

export function renderScreenshotCard(state, device, grant, roomStatus = deriveRoomStatus(device)) {
  const lang = state.lang;
  if (!grant || grant.role !== 'room_owner' || !hasPermission(grant, 'remote.control')) return '';
  const cap = homeScreenshotCapability(device);
  const canRequest = cap.supported && canRequestScreenshot(grant, device, roomStatus);
  const shot = state.localTools?.screenshot || { busy: false, requestId: null, status: null, feedback: null, image: null };
  const disabled = canRequest && !shot.busy ? '' : 'disabled';
  let reason = '';
  if (!cap.supported) reason = t(lang, 'screenshot.unsupported');
  else if (!canRequest) reason = t(lang, 'screenshot.disabled');
  const image = shot.image;
  const pendingNote = cap.requiresPhysicalApprovalPerCapture && shot.busy && shot.requestId
    ? `<p class="notice notice--soft" data-slot="screenshot-pending">${esc(t(lang, 'screenshot.pendingApproval'))}</p>`
    : '';
  const imageHtml = image
    ? `
      <figure class="screenshot-preview" data-slot="screenshot-image">
        <img src="${esc(image.dataUrl)}" alt="${esc(t(lang, 'screenshot.alt'))}" width="${esc(image.width)}" height="${esc(image.height)}">
        <figcaption>${esc(t(lang, 'screenshot.delivered'))}</figcaption>
      </figure>
      <div class="actions">
        <button type="button" class="btn btn--ghost" data-action="clear-screenshot" data-focus-key="clear-screenshot">
          ${icon('stop')}<span>${esc(t(lang, 'screenshot.clear'))}</span>
        </button>
      </div>`
    : '';
  return `
    <section class="card screenshot-card" ${!canRequest && !shot.busy && !image && !shot.feedback ? 'hidden' : ''} data-slot="screenshot-card" aria-labelledby="screenshot-title">
      <div class="card-head">
        <h2 id="screenshot-title">${esc(t(lang, 'screenshot.title'))}</h2>
        <span class="card-kicker">${icon('tv')}</span>
      </div>
      ${cap.requiresPhysicalApprovalPerCapture ? `<p class="card-intro">${esc(t(lang, 'screenshot.intro'))}</p>` : ''}
      <div class="actions">
        <button type="button" class="btn btn--secondary btn--wide" id="screenshot-request-btn" data-action="request-screenshot" data-focus-key="screenshot-request" ${disabled}>
          ${icon('tv')}<span>${esc(t(lang, cap.requiresPhysicalApprovalPerCapture === false ? (shot.busy ? 'screenshot.fetching' : 'screenshot.direct') : (shot.busy ? 'screenshot.requesting' : 'screenshot.request')))}</span>
        </button>
      </div>
      <p class="notice notice--soft" data-slot="screenshot-disabled-reason" ${reason ? '' : 'hidden'}>${esc(reason)}</p>
      ${pendingNote}
      ${imageHtml}
      <div data-slot="screenshot-feedback">${presentFeedback(lang, shot.feedback, 'status')}</div>
    </section>`;
}

function renderLocalToolsCards(state, device, grant, roomStatus = deriveRoomStatus(device)) {
  return `${renderFieldTypingCard(state, device, grant, roomStatus)}${renderScreenshotCard(state, device, grant, roomStatus)}`;
}

const MEDIA_STATUS_KEYS = Object.freeze({
  inspecting: 'media.status.inspecting',
  hashing: 'media.status.hashing',
  ready: 'media.status.selected',
  creating: 'media.status.creating',
  uploading: 'media.status.uploading',
  paused: 'media.status.paused',
  resuming: 'media.status.resuming',
  completing: 'media.status.completing',
  verifying: 'media.status.verifying',
  ready_for_target: 'media.status.ready',
  rejected: 'media.status.rejected',
  expired: 'media.status.expired',
  cancelled: 'media.status.cancelled',
  pending_approval: 'media.status.pendingApproval',
});

function renderMediaCard(state, device, grant) {
  const lang = state.lang;
  if (!canOpenMediaPanel(grant, device, state.media)) return '';
  const media = state.media || {};
  const role = grant?.role || device?.access?.role;
  const isGuest = role === 'guest_share';
  const status = typeof media.status === 'string' ? media.status : 'idle';
  const busy = Boolean(media.busy);
  const transferId = typeof media.transferId === 'string' && media.transferId ? media.transferId : null;
  const terminal = ['ready_for_target', 'rejected', 'expired', 'cancelled'].includes(status);
  const lockedStatus = ['inspecting', 'hashing', 'creating', 'pending_approval', 'uploading', 'resuming', 'completing', 'verifying', 'cancelling', 'paused'].includes(status);
  const policy = mediaSelectionPolicy(grant, device);
  const startAllowed = policy.allowImages || policy.allowVideo;
  const mediaKind = media.mediaType === 'video/mp4' || media.kind === 'video' ? 'video' : 'image';
  const isVideo = mediaKind === 'video';
  const hasSelection = Boolean(media.file && media.digest && media.mediaType);
  const selectedAllowed = hasSelection
    ? (isVideo ? policy.allowVideo : policy.allowImages)
    : false;
  const canChoose = startAllowed && !busy && !lockedStatus && (!transferId || terminal);
  const canSend = selectedAllowed && hasSelection && !busy && ['ready', 'pending_approval'].includes(status);
  const showResume = status === 'paused' && Boolean(transferId) && hasSelection && !busy;
  const showCancel = Boolean(transferId) && !terminal && status !== 'creating';
  const showLocalCancel = busy && !transferId && ['inspecting', 'hashing'].includes(status);
  const showClear = !busy && !transferId && (hasSelection || status !== 'idle' || Boolean(media.feedback));
  const clearTerminal = !busy && terminal && !showClear;
  const guestExhausted = isGuest && !startAllowed && !transferId;
  const targetName = device?.name || t(lang, 'common.room');
  const sendLabel = status === 'pending_approval'
    ? t(lang, 'media.retryApproval')
    : isGuest
      ? t(lang, 'media.sendGuest')
      : isVideo
        ? t(lang, 'media.sendVideoTo', { room: targetName })
        : t(lang, 'media.sendTo', { room: targetName });
  const inputDisabled = canChoose ? '' : 'disabled';
  const titleKey = policy.allowVideo
    ? (policy.allowImages ? 'media.titleBoth' : 'media.titleVideo')
    : 'media.title';
  const introKey = isGuest
    ? 'media.introGuest'
    : policy.allowVideo
      ? (policy.allowImages ? 'media.introOwnerBoth' : 'media.introOwnerVideo')
      : 'media.introOwner';
  const acceptParts = [];
  if (policy.allowImages) acceptParts.push('image/jpeg', 'image/png');
  if (policy.allowVideo) acceptParts.push('video/mp4');
  const acceptValue = acceptParts.length ? acceptParts.join(',') : 'image/jpeg,image/png';
  const pickLabelKey = policy.allowVideo
    ? (policy.allowImages ? 'media.pickLabelBoth' : 'media.pickLabelVideo')
    : 'media.pickLabel';
  const pickHelpKey = policy.allowVideo
    ? (policy.allowImages ? 'media.pickHelpBoth' : 'media.pickHelpVideo')
    : 'media.pickHelp';

  let previewHtml = '';
  const digestValid = typeof media.digest === 'string' && /^[0-9a-f]{64}$/.test(media.digest);
  const previewAllowed = typeof media.previewUrl === 'string'
    && (media.previewUrl.startsWith('blob:')
      || (['image/jpeg', 'image/png'].includes(media.mediaType)
        && media.previewUrl.startsWith(`data:${media.mediaType};base64,`)));
  if (hasSelection && isVideo) {
    const meta = t(lang, 'media.videoFileMeta', {
      name: media.fileName || t(lang, 'common.unknown'),
      size: formatBytes(media.sizeBytes, lang),
    });
    previewHtml = `
      <figure class="media-preview media-video-meta" data-slot="media-video-meta">
        <figcaption>
          <span data-slot="media-meta">${esc(meta)}</span>
          <span class="help">${esc(t(lang, 'media.videoNoPreview'))}</span>
          ${digestValid
            ? `<span class="media-digest-row"><span>${esc(t(lang, 'media.digestLabel'))}</span> <code class="media-digest" data-slot="media-digest" dir="ltr">${esc(media.digest)}</code></span>`
            : ''}
        </figcaption>
      </figure>`;
  } else if (hasSelection && previewAllowed) {
    const meta = t(lang, 'media.fileMeta', {
      name: media.fileName || t(lang, 'common.unknown'),
      type: media.mediaType === 'image/jpeg' ? 'JPEG' : 'PNG',
      size: formatBytes(media.sizeBytes, lang),
      width: media.width ?? '—',
      height: media.height ?? '—',
    });
    previewHtml = `
      <figure class="media-preview" data-slot="media-preview">
        <img src="${esc(media.previewUrl)}" alt="${esc(t(lang, 'media.previewAlt'))}" width="${esc(media.width)}" height="${esc(media.height)}">
        <figcaption>
          <span data-slot="media-meta">${esc(meta)}</span>
          ${digestValid
            ? `<span class="media-digest-row"><span>${esc(t(lang, 'media.digestLabel'))}</span> <code class="media-digest" data-slot="media-digest" dir="ltr">${esc(media.digest)}</code></span>`
            : ''}
        </figcaption>
      </figure>`;
  } else if (hasSelection && digestValid) {
    previewHtml = `<p class="meta media-digest-row"><span>${esc(t(lang, 'media.digestLabel'))}</span> <code class="media-digest" data-slot="media-digest" dir="ltr">${esc(media.digest)}</code></p>`;
  }

  let statusKey = MEDIA_STATUS_KEYS[status];
  if (isVideo) {
    if (status === 'ready') statusKey = 'media.status.selectedVideo';
    else if (status === 'verifying') statusKey = 'media.status.verifyingVideo';
    else if (status === 'ready_for_target') statusKey = 'media.status.readyVideo';
    else if (status === 'rejected') statusKey = 'media.status.rejectedVideo';
  }
  let statusHtml = statusKey
    ? `<p class="meta media-status" data-slot="media-status">${esc(t(lang, statusKey))}</p>`
    : '';
  if (status === 'pending_approval') {
    const expiry = media.approval?.expiresAt
      ? formatDateTime(media.approval.expiresAt, lang)
      : t(lang, 'common.unknown');
    statusHtml += `<p class="notice notice--warn" data-slot="media-approval">${icon('lock')}<span>${esc(t(lang, 'media.pendingApprovalDetail', { time: expiry }))}</span></p>`;
  }
  if (status === 'ready_for_target' && media.receipt && typeof media.receipt.expiresAt === 'string') {
    statusHtml += `<p class="meta" data-slot="media-receipt">${esc(t(lang, 'media.receiptMeta', {
      room: targetName,
      time: formatDateTime(media.receipt.expiresAt, lang),
    }))}</p>`;
  }
  if (status === 'rejected' && media.rejectionReason) {
    statusHtml += `<p class="meta" data-slot="media-rejection">${esc(t(lang, transferRejectionKey(media.rejectionReason, media.mediaType)))}</p>`;
  }

  let progressHtml = '';
  if (Number.isInteger(media.sizeBytes) && media.sizeBytes > 0
    && (transferId || ['hashing', 'uploading', 'paused', 'resuming', 'completing', 'verifying', 'ready_for_target', 'rejected', 'expired', 'cancelled'].includes(status))) {
    const total = media.sizeBytes;
    const received = Math.min(Math.max(Number.isInteger(media.receivedBytes) ? media.receivedBytes : 0, 0), total);
    const isHashing = status === 'hashing';
    const progressKey = isHashing ? 'media.hashProgress' : 'media.progress';
    const progressAriaKey = isHashing
      ? 'media.hashProgressAria'
      : isVideo ? 'media.progressAriaVideo' : 'media.progressAria';
    progressHtml = `
      <div class="media-progress" data-slot="media-progress">
        <progress class="progress" max="${total}" value="${received}" aria-label="${esc(t(lang, progressAriaKey))}"></progress>
        <p class="meta">${esc(t(lang, progressKey, {
          done: formatBytes(received, lang),
          total: formatBytes(total, lang),
        }))}</p>
      </div>`;
  }

  let disabledReasonKey = null;
  if (guestExhausted || (!startAllowed && !transferId && !hasSelection && isGuest)) {
    disabledReasonKey = 'media.scopeExhausted';
  } else if (hasSelection && !selectedAllowed && !transferId) {
    disabledReasonKey = isVideo ? 'media.error.video' : 'media.unsupported';
  } else if (!startAllowed && !transferId && !hasSelection) {
    disabledReasonKey = 'media.unsupported';
  }
  const reasonText = `<p class="notice notice--soft" data-slot="media-disabled-reason" ${disabledReasonKey ? '' : 'hidden'}>${disabledReasonKey ? esc(t(lang, disabledReasonKey)) : ''}</p>`;
  const feedbackDuplicate = Boolean(statusKey) && media.feedback && media.feedback.key === statusKey;
  const feedbackHtml = media.feedback && !feedbackDuplicate ? presentFeedback(lang, media.feedback, 'status') : '';

  return `
    <section class="card media-card" data-slot="media-card" data-media-status="${esc(status)}" aria-labelledby="media-title">
      <div class="card-head">
        <h2 id="media-title">${esc(t(lang, titleKey))}</h2>
        <span class="card-kicker">${icon('tv')}</span>
      </div>
      <p class="card-intro">${esc(t(lang, introKey))}</p>
      <p class="media-target" data-slot="media-target">${icon('tv')}<span>${esc(t(lang, 'media.targetRoom', { room: targetName }))}</span></p>
      ${policy.allowImages ? `<p class="help">${esc(t(lang, 'media.acceptHelp'))}</p>` : ''}
      ${policy.allowVideo ? `<p class="help" data-slot="media-video-limits">${esc(t(lang, 'media.videoLimits'))}</p>` : ''}
      <p class="help">${esc(t(lang, 'media.heicNote'))} ${policy.allowVideo ? '' : esc(t(lang, 'media.videoNote'))}</p>
      <form class="form" data-form="media" novalidate>
        <span class="field-label" id="media-file-label">${esc(t(lang, pickLabelKey))}</span>
        <label class="file-pick${canChoose ? '' : ' is-disabled'}" for="media-file-input">
          <span class="file-pick__btn">${esc(t(lang, 'media.choose'))}</span>
          <span class="file-pick__name">${esc(media.fileName || t(lang, 'media.noFile'))}</span>
        <input
          aria-labelledby="media-file-label"
          id="media-file-input"
          class="input--file file-pick__input"
          name="media"
          type="file"
          accept="${esc(acceptValue)}"
          autocomplete="off"
          autocapitalize="none"
          autocorrect="off"
          spellcheck="false"
          aria-describedby="media-file-help"
          data-focus-key="media-file-input"
          ${inputDisabled}
        >
        </label>
        <p id="media-file-help" class="help">${esc(t(lang, pickHelpKey))}</p>
        <div class="actions">
          <button type="submit" id="media-send-btn" class="btn btn--primary btn--wide" data-focus-key="media-send" ${canSend ? '' : 'disabled'}>
            ${icon('tv')}<span>${esc(sendLabel)}</span>
          </button>
        </div>
      </form>
      ${reasonText}
      <div data-slot="media-feedback" class="media-feedback">${feedbackHtml}</div>
      ${previewHtml}
      ${statusHtml}
      ${progressHtml}
      <div class="actions media-actions">
        ${showLocalCancel ? `<button type="button" class="btn btn--secondary" data-action="media-cancel-local" data-focus-key="media-cancel-local">${icon('stop')}<span>${esc(t(lang, 'media.cancelChecking'))}</span></button>` : ''}
        ${showResume ? `<button type="button" class="btn btn--secondary" data-action="media-resume" data-focus-key="media-resume">${icon('refresh')}<span>${esc(t(lang, 'media.resume'))}</span></button>` : ''}
        ${showCancel ? `<button type="button" class="btn btn--danger" data-action="media-cancel" data-focus-key="media-cancel" ${status === 'cancelling' ? 'disabled' : ''}>${icon('stop')}<span>${esc(t(lang, status === 'cancelling' ? 'media.cancelling' : 'media.cancelUpload'))}</span></button>` : ''}
        ${showClear ? `<button type="button" class="btn btn--ghost" data-action="media-clear" data-focus-key="media-clear">${icon('back')}<span>${esc(t(lang, hasSelection ? 'media.clearSelection' : 'media.clear'))}</span></button>` : ''}
        ${clearTerminal ? `<button type="button" class="btn btn--ghost" data-action="media-clear" data-focus-key="media-clear">${icon('back')}<span>${esc(t(lang, 'media.clear'))}</span></button>` : ''}
      </div>
      <p class="fine-print">${icon('lock')}<span>${esc(t(lang, 'media.noPersistence'))}</span></p>
    </section>`;
}

function renderMediaScreen(state, device, grant) {
  const lang = state.lang;
  const card = renderMediaCard(state, device, grant);
  return `
    <section class="screen room-screen" data-screen="media">
      ${renderRoomBanner(state, device, grant)}
      ${state.refreshError ? presentNotice(lang, state.refreshError, 'warn', 'status') : ''}
      <div data-slot="media-panel">${card || `<div class="card placeholder"><p>${esc(t(lang, 'media.unsupported'))}</p></div>`}</div>
      ${renderTabs(state, device, grant, 'media')}
    </section>`;
}

function renderRemoteScreen(state, device, grant) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role;
  const isGuest = role === 'guest_share';
  const rs = deriveRoomStatus(device);
  const statusCard = renderStatusCard(state, device, grant);
  if (isGuest) {
    return `
      <section class="screen room-screen" data-screen="remote" data-role="guest_share">
        ${renderRoomBanner(state, device, grant)}
        <div class="remote-grid remote-grid--guest">
          ${statusCard}
          ${renderLinkCard(state, device, grant, rs)}
        </div>
        <div data-slot="media-panel">${renderMediaCard(state, device, grant)}</div>
      </section>`;
  }
  return `
    <section class="screen room-screen remote-screen" data-screen="remote" data-role="${esc(role)}">
      ${renderRoomBanner(state, device, grant)}
      ${state.refreshError ? presentNotice(lang, state.refreshError, 'warn', 'status') : ''}
      ${statusCard}
      ${canLoadApps(grant) ? renderAppsCard(state, device, grant, rs) : ''}
      ${renderDpad(state, device, grant, rs)}
      <div class="remote-extras">
        <div data-slot="home-preview">${renderScreenshotCard(state, device, grant, rs)}</div>
        ${renderLinkCard(state, device, grant, rs)}
        <div class="local-tools" data-slot="local-tools">${renderFieldTypingCard(state, device, grant, rs)}</div>
      </div>
      ${renderTabs(state, device, grant, 'remote')}
    </section>`;
}

function renderUpdatePanel(state, device, grant) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role;
  if (role !== 'room_owner' || !hasPermission(grant, 'update.read')) {
    return `<div class="card placeholder"><p>${esc(t(lang, 'updates.notOwner'))}</p></div>`;
  }
  const caps = device.capabilities?.updates || device.state?.capabilities?.updates;
  if (caps && caps.supported === false) {
    return `<div class="card placeholder"><p>${esc(t(lang, 'updates.unsupported'))}</p></div>`;
  }
  if (caps && caps.tvOnlyInstallApproval !== true) {
    // Never expose an install action even if a non-conforming server omits the flag.
  }
  const u = state.updates[device.id] || { status: 'idle', data: null, error: null, commandStatus: null, busy: false };
  if (u.status === 'loading' || u.status === 'idle') {
    return `<div class="card placeholder" aria-busy="true"><span class="loader" aria-hidden="true"></span><p>${esc(t(lang, 'updates.loading'))}</p></div>`;
  }
  if (u.status === 'error') {
    return `
      <div class="card placeholder">
        ${presentNotice(lang, u.error)}
        <button type="button" class="btn btn--primary" data-action="updates-refresh" data-focus-key="updates-refresh">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button>
      </div>`;
  }
  const view = deriveUpdateView(u.data);
  if (!view.hasState) {
    return `
      <div class="card placeholder">
        <p class="eyebrow">${esc(t(lang, 'updates.title'))}</p>
        <h2>${esc(t(lang, 'status.unavailableTitle'))}</h2>
        <p class="lede">${esc(t(lang, 'updates.availableUnknown'))}</p>
        <p class="meta">${esc(t(lang, 'updates.lastSeen', { time: formatRelative(view.lastSeen, lang, state.nowMs) }))}</p>
        ${u.commandStatus ? `<div data-slot="updates-feedback">${presentFeedback(lang, u.commandStatus, 'status')}</div>` : ''}
        <div class="actions">
          <button type="button" class="btn btn--primary" data-action="updates-command" data-update-action="check" ${u.busy || view.availability !== 'online' ? 'disabled' : ''}>${esc(t(lang, 'updates.checkNow'))}</button>
          <button type="button" class="btn btn--ghost" data-action="updates-refresh" data-focus-key="updates-refresh">${icon('refresh')}<span>${esc(t(lang, 'common.refresh'))}</span></button>
        </div>
      </div>`;
  }

  const st = view.state;
  const availabilityLabelKey = view.live ? 'updates.availability.online' : view.availability === 'unavailable' ? 'updates.availability.unavailable' : 'updates.availability.stale';
  const staleBadge = view.live
    ? renderBadge(lang, 'active', t(lang, availabilityLabelKey), 'check')
    : renderBadge(lang, 'paused', t(lang, 'updates.availability.stale'), 'warning');
  const lastCheck = st.lastCheck || {};
  const lastCheckKey = lastCheck.status === 'succeeded' ? 'updates.lastCheck.succeeded'
    : lastCheck.status === 'failed' ? 'updates.lastCheck.failed'
      : lastCheck.status === 'in_progress' ? 'updates.lastCheck.in_progress'
        : 'updates.lastCheck.never';
  const lastCheckVars = lastCheck.checkedAt ? { time: formatRelative(lastCheck.checkedAt, lang, state.nowMs) } : {};
  const lastCheckError = lastCheck.status === 'failed' && lastCheck.errorCode
    ? `<p class="meta">${esc(t(lang, updateErrorKey(lastCheck.errorCode)))}</p>` : '';
  const updatesOnline = view.live && !device.state?.localApproval?.active && device.state?.foreground !== 'approval_modal';
  const modes = Array.isArray(caps?.modes) ? caps.modes : ['manual', 'check_notify', 'check_auto_download'];
  const currentMode = st.autoUpdate?.mode;
  const updateDisabled = u.busy || !updatesOnline ? 'disabled' : '';
  const downloadStatus = st.download || {};
  const downloadCanRequest = updatesOnline && Boolean(st.availableUpdate)
    && !['downloading', 'verifying', 'ready'].includes(downloadStatus.status);
  const downloadButtonDisabled = u.busy || !downloadCanRequest ? 'disabled' : '';
  const progressHtml = downloadStatus.status === 'downloading' && downloadStatus.bytesDownloaded != null
    ? `<progress class="progress" max="${Number(downloadStatus.totalBytes) || 100}" value="${Number(downloadStatus.bytesDownloaded) || 0}"></progress>
       <p class="meta">${esc(t(lang, 'updates.downloadProgress', {
         done: formatBytes(downloadStatus.bytesDownloaded, lang),
         total: formatBytes(downloadStatus.totalBytes, lang),
       }))}</p>`
    : '';
  const downloadError = downloadStatus.errorCode
    ? `<p class="meta">${esc(t(lang, updateErrorKey(downloadStatus.errorCode)))}</p>` : '';
  const installError = st.install?.errorCode
    ? `<p class="meta">${esc(t(lang, updateErrorKey(st.install.errorCode)))}</p>` : '';
  const updateAnswer = st.availableUpdate
    ? `<div class="update-answer update-answer--available">
         <span class="badge badge--active">${icon('updates')}<span>${esc(t(lang, 'updates.available'))}</span></span>
         <p class="update-title">${esc(t(lang, 'updates.availableMeta', {
           version: st.availableUpdate.versionName,
           tag: st.availableUpdate.releaseTag,
           size: formatBytes(st.availableUpdate.sizeBytes, lang),
         }))}</p>
       </div>`
    : view.live && lastCheck.status === 'succeeded'
      ? `<div class="update-answer"><span class="badge badge--idle">${icon('check')}<span>${esc(t(lang, 'updates.noAvailable'))}</span></span></div>`
      : `<div class="update-answer"><p class="meta">${esc(t(lang, 'updates.availableUnknown'))}</p></div>`;
  const verificationDetail = st.verification?.expectedVersionCode != null
    ? `<p class="meta">${esc(t(lang, 'updates.verification.detail', {
      expected: st.verification.expectedVersionCode,
      reported: st.verification.reportedVersionCode ?? '—',
    }))}</p>` : '';
  const modePendingNote = u.modePending && currentMode
    ? `<p class="notice notice--soft">${esc(t(lang, 'updates.modePending'))}</p>` : '';
  const staleWarning = !view.live
    ? `<p class="notice notice--warn">${icon('warning')}<span>${esc(t(lang, 'updates.availableUnknown'))}</span></p>` : '';

  return `
    <div class="updates-panel" data-testid="updates-panel">
      ${u.refreshError ? presentNotice(lang, u.refreshError, 'warn', 'status') : ''}
      <div class="updates-summary">
        <section class="card update-card">
          <div class="card-head">
            <h2>${esc(t(lang, 'updates.installed'))}</h2>
            ${staleBadge}
          </div>
          <p class="update-title">${esc(t(lang, 'common.version', {
            version: st.installed?.versionName || '—',
          }))}</p>
          <p class="meta">${esc(t(lang, 'updates.availability'))}: ${esc(t(lang, availabilityLabelKey))} · ${esc(t(lang, 'updates.lastSeen', { time: formatRelative(view.lastSeen, lang, state.nowMs) }))}</p>
          ${staleWarning}
        </section>
        <section class="card update-card">
          <h2>${esc(t(lang, 'updates.available'))}</h2>
          ${updateAnswer}
          <p class="meta">${esc(t(lang, 'updates.lastCheck'))}: ${esc(t(lang, lastCheckKey, lastCheckVars))}</p>
          ${lastCheckError}
          <p class="meta">${esc(t(lang, 'updates.verification'))}: ${esc(t(lang, view.verificationKey))}</p>
          ${verificationDetail}
        </section>
      </div>

      <section class="card update-card">
        <div class="card-head">
          <h2>${esc(t(lang, 'updates.download'))}</h2>
          <span class="badge badge--${downloadStatus.status === 'ready' ? 'active' : downloadStatus.status === 'failed' ? 'error' : 'idle'}">${icon(downloadStatus.status === 'ready' ? 'check' : 'updates')}<span>${esc(t(lang, view.downloadStatusKey))}</span></span>
        </div>
        ${progressHtml}
        ${downloadError}
        ${view.downloadReady ? `<p class="notice notice--warn">${icon('lock')}<span>${esc(t(lang, 'updates.downloadReady'))}</span></p>` : ''}
        <p class="meta">${esc(t(lang, 'updates.installPolicy'))}</p>
        <div class="updates-actions">
          <button type="button" class="btn btn--primary" data-action="updates-command" data-update-action="check" data-focus-key="updates-check" ${updateDisabled}>${icon('refresh')}<span>${esc(t(lang, 'updates.checkNow'))}</span></button>
          <button type="button" class="btn btn--secondary" data-action="updates-command" data-update-action="requestDownload" data-focus-key="updates-download" ${downloadButtonDisabled}>${icon('updates')}<span>${esc(t(lang, 'updates.downloadButton'))}</span></button>
        </div>
        ${!downloadCanRequest && !view.downloadReady ? `<p class="help">${esc(t(lang, 'updates.downloadDisabledUnavailable'))}</p>` : ''}
        ${u.busy ? `<p class="help">${esc(t(lang, 'updates.disabledBusy'))}</p>` : ''}
        ${!updatesOnline && !u.busy ? `<p class="help">${esc(t(lang, 'updates.roomPolicyNote'))}</p>` : ''}
      </section>

      <section class="card update-card">
        <h2>${esc(t(lang, 'updates.autoTitle'))}</h2>
        <fieldset class="fieldset" ${updateDisabled}>
          <legend class="field-label">${esc(t(lang, 'updates.modeLabel'))}</legend>
          <div class="mode-list" role="radiogroup" aria-label="${esc(t(lang, 'updates.modeLabel'))}">
            ${modes.map((mode) => `
              <label class="mode-option">
                <input type="radio" name="update-mode" value="${esc(mode)}" data-focus-key="update-mode-${esc(mode)}" ${currentMode === mode ? 'checked' : ''} ${updateDisabled}>
                <span class="mode-option__body">
                  <span class="mode-option__title">${esc(t(lang, `updates.mode.${mode}`))}</span>
                  <span class="mode-option__help">${esc(t(lang, `updates.mode.help.${mode}`))}</span>
                </span>
              </label>`).join('')}
          </div>
        </fieldset>
        ${modePendingNote}
        <p class="meta">${esc(t(lang, 'updates.roomPolicyNote'))}</p>
      </section>

      <section class="card update-card">
        <div class="card-head">
          <h2>${esc(t(lang, 'updates.installTitle'))}</h2>
          <span class="badge badge--${view.installVerified ? 'active' : st.install?.status === 'failed' ? 'error' : 'idle'}">${icon(view.installVerified ? 'check' : 'lock')}<span>${esc(t(lang, view.installStatusKey))}</span></span>
        </div>
        <p class="meta">${esc(t(lang, 'updates.installPolicy'))}</p>
        ${installError}
        ${st.install?.requestedVersionCode != null ? `<p class="meta">${esc(t(lang, 'common.version', { version: st.availableUpdate?.versionName || '—', code: st.install.requestedVersionCode }))}</p>` : ''}
      </section>

      <div data-slot="updates-feedback">${presentFeedback(lang, u.commandStatus, 'status')}</div>
    </div>`;
}

function renderUpdatesScreen(state, device, grant) {
  const lang = state.lang;
  return `
    <section class="screen room-screen" data-screen="updates">
      ${renderRoomBanner(state, device, grant)}
      ${state.refreshError ? presentNotice(lang, state.refreshError, 'warn', 'status') : ''}
      <div data-slot="updates-panel">${renderUpdatePanel(state, device, grant)}</div>
      ${renderTabs(state, device, grant, 'updates')}
    </section>`;
}

function renderGrantCard(state, grant, viewerGrant, deviceId) {
  const lang = state.lang;
  const gstate = state.grants[deviceId] || {};
  const active = grant.status === 'active' && !grant.revokedAt;
  const isSelf = grant.grantId === viewerGrant?.grantId;
  const canRevoke = active && canRevokeGrant(viewerGrant);
  const role = grant.role;
  const scope = grant.scope || {};
  const permissions = Array.isArray(grant.permissions) ? grant.permissions : [];
  return `
    <li class="grant-card" data-grant-id="${esc(grant.grantId)}">
      <div class="grant-card__top">
        <span class="chip chip--role">${esc(roleText(lang, role))}</span>
        ${renderBadge(lang, active ? 'active' : 'paused', t(lang, active ? 'trust.grantActive' : 'trust.grantRevoked'), active ? 'check' : 'lock')}
        ${isSelf ? `<span class="badge badge--idle">${esc(t(lang, 'trust.revokeSelfNote'))}</span>` : ''}
      </div>
      <p class="meta">${esc(t(lang, 'trust.grantCreated', { time: formatDateTime(grant.createdAt, lang) }))}</p>
      <p class="meta">${esc(grant.expiresAt ? t(lang, 'trust.grantExpires', { time: formatDateTime(grant.expiresAt, lang) }) : t(lang, 'trust.grantNoExpiry'))}</p>
      ${grant.revokedAt ? `<p class="meta">${esc(t(lang, 'trust.grantRevokedAt', { time: formatDateTime(grant.revokedAt, lang) }))}</p>` : ''}
      <p class="meta">${esc(t(lang, 'trust.grantScope'))}: ${esc(t(lang, scopeLabelKey(scope)))}${scope.kind === 'single_link_item' ? ` · ${esc(t(lang, 'trust.guestApprovalNote'))}` : ''}</p>
      <ul class="perm-list" aria-label="${esc(t(lang, 'trust.permissions'))}">
        ${permissions.map((p) => `<li class="chip">${esc(t(lang, `permission.${p}`))}</li>`).join('')}
      </ul>
      ${canRevoke ? `
        <button type="button" class="btn btn--danger" data-action="grant-revoke" data-grant-id="${esc(grant.grantId)}" data-focus-key="revoke-${esc(grant.grantId)}" ${gstate.busyGrantId === grant.grantId ? 'disabled' : ''}>
          ${icon('lock')}<span>${esc(t(lang, gstate.busyGrantId === grant.grantId ? 'trust.revoking' : 'trust.revoke'))}</span>
        </button>` : ''}
    </li>`;
}

function renderTrustPanel(state, device, grant) {
  const lang = state.lang;
  const role = grant?.role || device.access?.role;
  const gstate = state.grants[device.id] || { status: 'idle', data: [], error: null, feedback: null };
  const perms = Array.isArray(grant?.permissions) ? grant.permissions : [];
  const ownerCanManage = canManageGrants(grant);
  let grantsBlock = '';
  if (ownerCanManage) {
    let list = '';
    if (gstate.status === 'loading' || gstate.status === 'idle') {
      list = `<div class="inline-loading" aria-busy="true"><span class="loader loader--small" aria-hidden="true"></span><span>${esc(t(lang, 'trust.grantsLoading'))}</span></div>`;
    } else if (gstate.status === 'error') {
      list = `${presentNotice(lang, gstate.error)}
        <button type="button" class="btn btn--primary" data-action="trust-refresh">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button>`;
    } else if (!Array.isArray(gstate.data) || gstate.data.length === 0) {
      list = `<p class="notice notice--soft">${esc(t(lang, 'trust.grantsEmpty'))}</p>`;
    } else {
      list = `<ul class="grant-list">${gstate.data.map((g) => renderGrantCard(state, g, grant, device.id)).join('')}</ul>`;
    }
    grantsBlock = `
      <section class="card grants-card" aria-labelledby="grants-title">
        <div class="card-head">
          <h2 id="grants-title">${esc(t(lang, 'trust.grantsTitle'))}</h2>
          <button type="button" class="btn btn--small btn--ghost" data-action="trust-refresh" data-focus-key="trust-refresh">${icon('refresh')}<span>${esc(t(lang, 'trust.refresh'))}</span></button>
        </div>
        ${list}
        <div data-slot="trust-feedback">${presentFeedback(lang, gstate.feedback, 'status')}</div>
      </section>`;
  } else {
    grantsBlock = `
      <section class="card">
        <p class="notice notice--soft">${esc(t(lang, 'trust.grantsOwnerOnly'))}</p>
      </section>`;
  }
  const version = device.versions
    ? t(lang, 'common.version', { version: device.versions.versionName, code: device.versions.versionCode })
    : t(lang, 'common.versionUnknown');
  return `
    <div class="trust-panel" data-testid="trust-panel">
      ${state.refreshError ? presentNotice(lang, state.refreshError, 'warn', 'status') : ''}
      ${gstate.refreshError ? presentNotice(lang, gstate.refreshError, 'warn', 'status') : ''}
      <section class="card trust-card">
        <div class="card-head">
          <h2>${esc(t(lang, 'trust.deviceTitle'))}</h2>
          ${renderBadge(lang, device.availability === 'online' ? 'active' : 'paused', t(lang, device.availability === 'online' ? 'common.online' : 'common.unavailable'), device.availability === 'online' ? 'check' : 'warning')}
        </div>
        <p class="update-title">${esc(device.name || t(lang, 'common.room'))}</p>
        <p class="meta">${esc(version)}</p>
        <p class="meta">${esc(device.lastSeen ? t(lang, 'common.lastSeen', { time: formatDateTime(device.lastSeen, lang) }) : t(lang, 'common.noReport'))}</p>
      </section>
      <section class="card trust-card">
        <div class="card-head">
          <h2>${esc(t(lang, 'trust.accessTitle'))}</h2>
          <span class="chip chip--role">${esc(roleText(lang, role))}</span>
        </div>
        ${grant ? `<p class="meta">${esc(t(lang, 'trust.grantScope'))}: ${esc(t(lang, scopeLabelKey(grant.scope)))}</p>
        ${grant.scope?.kind === 'single_link_item' ? `<p class="meta">${esc(t(lang, 'trust.guestApprovalNote'))} · ${esc(t(lang, 'link.introGuest'))}</p>` : ''}
        <p class="meta">${esc(t(lang, 'trust.grantCreated', { time: formatDateTime(grant.createdAt, lang) }))}</p>
        <p class="meta">${esc(grant.expiresAt ? t(lang, 'trust.grantExpires', { time: formatDateTime(grant.expiresAt, lang) }) : t(lang, 'trust.grantNoExpiry'))}</p>
        <ul class="perm-list" aria-label="${esc(t(lang, 'trust.permissions'))}">
          ${perms.map((p) => `<li class="chip">${esc(t(lang, `permission.${p}`))}</li>`).join('')}
        </ul>` : `<p class="notice notice--soft">${esc(t(lang, 'trust.noAccess'))}</p>`}
      </section>
      ${grantsBlock}
      <p class="fine-print">${icon('users')}<span>${esc(t(lang, 'trust.roomDevicesNote'))}</span></p>
    </div>`;
}

function renderTrustScreen(state, device, grant) {
  const lang = state.lang;
  return `
    <section class="screen room-screen" data-screen="trust">
      ${renderRoomBanner(state, device, grant)}
      <div data-slot="trust-panel">${renderTrustPanel(state, device, grant)}</div>
      ${renderTabs(state, device, grant, 'trust')}
    </section>`;
}

function profileAppLabel(state, deviceId, packageId) {
  const catalog = state.appCatalogs?.[deviceId];
  if (catalog && catalog.status === 'ready' && Array.isArray(catalog.apps)) {
    const found = catalog.apps.find((app) => app.packageId === packageId);
    if (found && typeof found.label === 'string' && found.label.trim()) return found.label;
  }
  return friendlyPackageName(packageId);
}

function packageChips(state, deviceId, ids) {
  if (!Array.isArray(ids) || ids.length === 0) return '';
  return ids.map((pkg) => `<span class="chip" dir="auto">${esc(profileAppLabel(state, deviceId, pkg))}</span>`).join(' ');
}

function fieldLabels(lang, fields) {
  return (Array.isArray(fields) ? fields : [])
    .map((field) => t(lang, `profile.field.${field}`))
    .join(', ');
}

function profileDiffList(state, deviceId, current, proposed, fields) {
  const lang = state.lang;
  if (!current || !proposed || !Array.isArray(fields)) return '';
  const valueHtml = (field, value) => {
    if (field === 'order' || field === 'hidden') {
      const list = Array.isArray(value) ? value : [];
      return list.length ? packageChips(state, deviceId, list) : '<span class="meta">—</span>';
    }
    if (typeof value === 'boolean') {
      return `<span class="chip">${esc(t(lang, value ? 'profile.boolTrue' : 'profile.boolFalse'))}</span>`;
    }
    const text = String(value ?? '').trim();
    return `<span class="chip" dir="auto">${esc(text || '—')}</span>`;
  };
  const changed = fields.filter((field) => {
    if (field === 'order' || field === 'hidden') {
      return JSON.stringify(current[field] || []) !== JSON.stringify(proposed[field] || []);
    }
    return current[field] !== proposed[field];
  });
  if (!changed.length) return '';
  return `
    <ul class="profile-diff" data-testid="profile-diff">
      ${changed.map((field) => `
        <li class="profile-diff__row">
          <span class="profile-diff__field">${esc(t(lang, `profile.field.${field}`))}</span>
          <span class="profile-diff__values">
            <span class="profile-diff__before">${valueHtml(field, current[field])}</span>
            <span class="profile-diff__arrow" aria-hidden="true">→</span>
            <span class="profile-diff__after">${valueHtml(field, proposed[field])}</span>
          </span>
        </li>`).join('')}
    </ul>`;
}

function renderProfileEditorPreview(state, device) {
  const lang = state.lang;
  const pe = state.profileEditor;
  if (!pe || pe.status === 'idle' || pe.status === 'loading') {
    return `<div class="inline-loading" aria-busy="true"><span class="loader loader--small" aria-hidden="true"></span><span>${esc(t(lang, 'profile.loading'))}</span></div>`;
  }
  if (pe.status === 'error') {
    return `${presentNotice(lang, pe.error || { key: 'profile.loadError' })}
      <button type="button" class="btn btn--ghost" data-action="edit-reload" data-focus-key="edit-reload">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button>`;
  }
  if (!pe.profile || !pe.draft) return '';
  const current = profileDraftFrom(pe.profile);
  const changed = profileChangedFields(current, pe.draft);
  const dirtyBadge = pe.dirty
    ? renderBadge(lang, 'paused', t(lang, 'profile.draftDirty'), 'warning')
    : renderBadge(lang, 'idle', t(lang, 'profile.draftClean'), 'check');
  const changedLine = changed.length
    ? `<p class="meta">${esc(t(lang, 'profile.previewChangedFields', { fields: fieldLabels(lang, changed) }))}</p>`
    : `<p class="meta">${esc(t(lang, 'profile.previewNoChanges'))}</p>`;
  const hiddenLine = `<p class="meta">${esc(t(lang, 'profile.previewHiddenCount', { count: pe.draft.hidden.length }))}</p>`;
  const catalog = state.appCatalogs?.[device.id];
  let missingHtml = '';
  if (!catalog || catalog.status !== 'ready') {
    missingHtml = `<p class="meta">${esc(t(lang, 'profile.previewMissingUnknown'))}</p>`;
  } else {
    const missing = pe.draft.order.filter((pkg) => !pe.draft.hidden.includes(pkg)
      && !catalog.apps.some((app) => app.packageId === pkg));
    if (!missing.length) {
      missingHtml = `<p class="meta">${esc(t(lang, 'profile.previewMissingNone'))}</p>`;
    } else {
      missingHtml = `<p class="meta">${esc(t(lang, 'profile.previewMissingTitle'))}: ${packageChips(state, device.id, missing)}</p>
        <p class="help">${esc(t(lang, 'profile.previewMissingNote'))}</p>`;
    }
  }
  return `
    <div class="edit-preview" data-testid="edit-preview">
      <div class="edit-preview__status" data-slot="edit-dirty">${dirtyBadge}</div>
      ${changedLine}
      ${profileDiffList(state, device.id, current, pe.draft, changed)}
      ${hiddenLine}
      ${missingHtml}
    </div>`;
}

function renderProfileCopyCard(state, device) {
  const lang = state.lang;
  const pe = state.profileEditor;
  const copy = pe.copy || { sourceDeviceId: '', fields: {}, preview: null, loading: false, busy: false, feedback: null };
  const sources = copySourceRooms(state.session, state.devices, device.id);
  if (!sources.length) {
    return `
      <section class="card copy-card" data-testid="profile-copy-card">
        <div class="card-head"><h2>${esc(t(lang, 'profile.copyTitle'))}</h2></div>
        <p class="card-intro">${esc(t(lang, 'profile.copyNoSources'))}</p>
      </section>`;
  }
  const blockedDirty = Boolean(pe.dirty);
  const busy = Boolean(copy.loading || copy.busy || pe.busy);
  const selectedFields = PROFILE_COPY_FIELDS.filter((field) => copy.fields && copy.fields[field]);
  const fieldChecks = PROFILE_COPY_FIELDS.map((field) => `
    <label class="copy-field">
      <input type="checkbox" name="copy-field" value="${esc(field)}" data-focus-key="copy-field-${esc(field)}" ${copy.fields?.[field] ? 'checked' : ''} ${busy ? 'disabled' : ''}>
      <span>${esc(t(lang, `profile.field.${field}`))}</span>
    </label>`).join('');
  const sourceOptions = sources.map((source) => {
    const selected = copy.sourceDeviceId === source.id ? ' selected' : '';
    return `<option value="${esc(source.id)}"${selected}>${esc(source.name || t(lang, 'common.room'))}</option>`;
  }).join('');
  const preview = copy.preview && copy.preview.status === 'valid' ? copy.preview.data : null;
  let previewHtml = '';
  if (preview) {
    const sourceName = sources.find((s) => s.id === preview.sourceDeviceId)?.name || t(lang, 'common.room');
    const changed = preview.changedFields.length
      ? `<p class="meta">${esc(t(lang, 'profile.previewChangedFields', { fields: fieldLabels(lang, preview.fields.filter((f) => preview.changedFields.includes(f))) }))}</p>`
      : `<p class="notice notice--soft">${esc(t(lang, 'profile.copyPreviewNoChanges'))}</p>`;
    const missingLine = preview.missingFromTargetPackageIds.length
      ? `<p class="meta">${esc(t(lang, 'profile.copyPreviewMissing', {
        apps: preview.missingFromTargetPackageIds.map((pkg) => profileAppLabel(state, device.id, pkg)).join(', '),
      }))}</p>`
      : `<p class="meta">${esc(t(lang, 'profile.copyPreviewMissingNone'))}</p>`;
    const sharedLine = preview.sharedPackageIds.length
      ? `<p class="meta">${esc(t(lang, 'profile.copyPreviewShared', {
        apps: preview.sharedPackageIds.map((pkg) => profileAppLabel(state, device.id, pkg)).join(', '),
      }))}</p>` : '';
    const preservedLine = preview.preservedTargetOnlyPackageIds.length
      ? `<p class="meta">${esc(t(lang, 'profile.copyPreviewPreserved', {
        apps: preview.preservedTargetOnlyPackageIds.map((pkg) => profileAppLabel(state, device.id, pkg)).join(', '),
      }))}</p>` : '';
    const canConfirm = preview.changedFields.length > 0 && !blockedDirty && !busy;
    previewHtml = `
      <div class="copy-preview" data-testid="copy-preview">
        <h3>${esc(t(lang, 'profile.copyPreviewTitle'))}</h3>
        <p class="meta">${esc(t(lang, 'profile.copySourceLabel'))}: ${esc(sourceName)} · ${esc(t(lang, 'profile.copyPreviewFields', { fields: fieldLabels(lang, preview.fields) }))}</p>
        ${changed}
        ${profileDiffList(state, device.id, preview.current, preview.proposed, preview.changedFields)}
        ${sharedLine}
        ${missingLine}
        ${preservedLine}
        <p class="notice notice--warn">${icon('warning')}<span>${esc(t(lang, 'profile.copyPreviewRequired'))}</span></p>
        <div class="actions">
          <button type="button" class="btn btn--primary" data-action="copy-confirm" data-focus-key="copy-confirm" ${canConfirm ? '' : 'disabled'}>${icon('tv')}<span>${esc(t(lang, 'profile.copyConfirmButton'))}</span></button>
        </div>
      </div>`;
  }
  return `
    <section class="card copy-card" data-testid="profile-copy-card">
      <div class="card-head">
        <h2>${esc(t(lang, 'profile.copyTitle'))}</h2>
        <span class="card-kicker">${icon('tv')}</span>
      </div>
      <p class="card-intro">${esc(t(lang, 'profile.copyIntro'))}</p>
      <p class="help">${esc(t(lang, 'profile.copyDefaultExcludedNote'))}</p>
      ${blockedDirty ? `<p class="notice notice--warn">${icon('warning')}<span>${esc(t(lang, 'profile.copyDirtyBlocked'))}</span></p>` : ''}
      <div class="form">
        <label class="field-label" for="copy-source">${esc(t(lang, 'profile.copySourceLabel'))}</label>
        <select id="copy-source" class="input" name="copy-source" data-focus-key="copy-source" ${busy ? 'disabled' : ''}>
          <option value="">${esc(t(lang, 'profile.copySourcePlaceholder'))}</option>
          ${sourceOptions}
        </select>
        <fieldset class="fieldset" ${busy ? 'disabled' : ''}>
          <legend class="field-label">${esc(t(lang, 'profile.copyFieldsLabel'))}</legend>
          <div class="copy-fields">${fieldChecks}</div>
          <p class="help">${esc(t(lang, 'profile.copyFieldsNote'))}</p>
        </fieldset>
        <div class="actions">
          <button type="button" class="btn btn--secondary" data-action="copy-preview" data-focus-key="copy-preview" ${busy || blockedDirty ? 'disabled' : ''}>${icon('apps')}<span>${esc(t(lang, copy.loading ? 'profile.copyPreviewLoading' : 'profile.copyPreviewButton'))}</span></button>
        </div>
      </div>
      ${copy.loading ? `<div class="inline-loading" aria-busy="true"><span class="loader loader--small" aria-hidden="true"></span><span>${esc(t(lang, 'profile.copyPreviewLoading'))}</span></div>` : ''}
      ${previewHtml}
      <div data-slot="copy-feedback">${presentFeedback(lang, copy.feedback, 'status')}</div>
    </section>`;
}

function renderProfileEditorPanel(state, device, grant) {
  const lang = state.lang;
  if (!canEditProfile(grant)) {
    return `<div class="card placeholder"><p>${esc(t(lang, 'profile.notOwner'))}</p></div>`;
  }
  const pe = state.profileEditor;
  if (!pe || pe.status === 'idle' || pe.status === 'loading') {
    return `<div class="card placeholder" aria-busy="true"><span class="loader" aria-hidden="true"></span><p>${esc(t(lang, 'profile.loading'))}</p></div>`;
  }
  if (pe.status === 'error') {
    return `
      <div class="card placeholder">
        ${presentNotice(lang, pe.error || { key: 'profile.loadError' })}
        <button type="button" class="btn btn--primary" data-action="edit-reload" data-focus-key="edit-reload">${icon('refresh')}<span>${esc(t(lang, 'common.retry'))}</span></button>
      </div>`;
  }
  if (!pe.profile || !pe.draft) return `<div class="card placeholder"><p>${esc(t(lang, 'profile.loadError'))}</p></div>`;
  const draft = pe.draft;
  const hiddenSet = new Set(draft.hidden || []);
  const rows = draft.order.map((pkg, index) => {
    const hidden = hiddenSet.has(pkg);
    const label = profileAppLabel(state, device.id, pkg);
    const isFirst = index === 0;
    const isLast = index === draft.order.length - 1;
    return `
      <li class="profile-row" data-package-id="${esc(pkg)}" data-hidden="${hidden ? 'true' : 'false'}">
        <span class="profile-row__index" aria-hidden="true">${index + 1}</span>
        <span class="profile-row__body">
          <span class="profile-row__name">${esc(label)}</span>
          ${renderBadge(lang, hidden ? 'paused' : 'active', t(lang, hidden ? 'profile.hiddenBadge' : 'profile.visibleBadge'), hidden ? 'lock' : 'check')}
        </span>
        <span class="profile-row__actions">
          <button type="button" class="btn btn--small btn--ghost btn--icon" data-action="edit-move-up" data-package-id="${esc(pkg)}" data-focus-key="edit-up-${esc(pkg)}" aria-label="${esc(t(lang, 'profile.moveUpAria', { app: label }))}" title="${esc(t(lang, 'profile.moveUpAria', { app: label }))}" ${isFirst || pe.busy ? 'disabled' : ''}>${icon('up')}</button>
          <button type="button" class="btn btn--small btn--ghost btn--icon" data-action="edit-move-down" data-package-id="${esc(pkg)}" data-focus-key="edit-down-${esc(pkg)}" aria-label="${esc(t(lang, 'profile.moveDownAria', { app: label }))}" title="${esc(t(lang, 'profile.moveDownAria', { app: label }))}" ${isLast || pe.busy ? 'disabled' : ''}>${icon('down')}</button>
          <button type="button" class="btn btn--small ${hidden ? 'btn--secondary' : 'btn--ghost'}" data-action="edit-toggle-hidden" data-package-id="${esc(pkg)}" data-focus-key="edit-toggle-${esc(pkg)}" aria-label="${esc(t(lang, hidden ? 'profile.showAria' : 'profile.hideAria', { app: label }))}" ${pe.busy ? 'disabled' : ''}>${icon(hidden ? 'check' : 'lock')}<span>${esc(t(lang, hidden ? 'profile.showApp' : 'profile.hideApp'))}</span></button>
        </span>
      </li>`;
  }).join('');
  const conflict = pe.conflict && typeof pe.conflict === 'object';
  const conflictPaths = conflict && Array.isArray(pe.conflict.conflictPaths)
    ? pe.conflict.conflictPaths.map((field) => t(lang, `profile.field.${field}`)).join(', ')
    : '';
  const conflictHtml = conflict ? `
    <section class="card conflict-card" data-testid="profile-conflict">
      <div class="card-head">
        <h2>${esc(t(lang, 'profile.conflictTitle'))}</h2>
        ${icon('warning')}
      </div>
      <p>${esc(t(lang, 'profile.conflictBody', {
        revision: pe.conflict.currentRevision ?? pe.revision ?? '—',
        fields: conflictPaths || '—',
      }))}</p>
      <div class="actions">
        <button type="button" class="btn btn--primary" data-action="edit-resolve-conflict" data-focus-key="edit-resolve-conflict">${icon('refresh')}<span>${esc(t(lang, 'profile.conflictRefresh'))}</span></button>
      </div>
    </section>` : '';
  return `
    <div class="profile-editor" data-testid="profile-editor">
      ${conflictHtml}
      <section class="card edit-card">
        <div class="card-head">
          <h2>${esc(t(lang, 'profile.editTitle'))}</h2>
          ${icon('apps')}
        </div>
        <p class="card-intro">${esc(t(lang, 'profile.editIntro'))}</p>
        <p class="help">${esc(t(lang, 'profile.draftLocalOnly'))}</p>
        <form class="form" data-form="edit" novalidate>
          <label class="field-label" for="edit-room-name">${esc(t(lang, 'profile.roomNameLabel'))}</label>
          <input id="edit-room-name" class="input" name="roomName" type="text" maxlength="64" autocomplete="off" value="${esc(draft.roomName)}" aria-describedby="edit-room-name-help" data-focus-key="edit-room-name" ${pe.busy ? 'disabled' : ''}>
          <p id="edit-room-name-help" class="help">${esc(t(lang, 'profile.roomNameHelp'))}</p>

          <label class="field-label" for="edit-nickname">${esc(t(lang, 'profile.nicknameLabel'))}</label>
          <input id="edit-nickname" class="input" name="nickname" type="text" maxlength="32" autocomplete="off" value="${esc(draft.nickname)}" aria-describedby="edit-nickname-help" data-focus-key="edit-nickname" ${pe.busy ? 'disabled' : ''}>
          <p id="edit-nickname-help" class="help">${esc(t(lang, 'profile.nicknameHelp'))}</p>

          <label class="field-label" for="edit-wallpaper">${esc(t(lang, 'profile.wallpaperLabel'))}</label>
          <input id="edit-wallpaper" class="input input--url" name="wallpaperId" type="text" maxlength="64" autocomplete="off" autocapitalize="none" spellcheck="false" value="${esc(draft.wallpaperId)}" aria-describedby="edit-wallpaper-help" data-focus-key="edit-wallpaper" ${pe.busy ? 'disabled' : ''}>
          <p id="edit-wallpaper-help" class="help">${esc(t(lang, 'profile.wallpaperHelp'))}</p>

          <fieldset class="fieldset" ${pe.busy ? 'disabled' : ''}>
            <legend class="field-label">${esc(t(lang, 'profile.selectionLabel'))}</legend>
            <div class="segmented segmented--wrap" role="radiogroup" aria-label="${esc(t(lang, 'profile.selectionLabel'))}">
              ${['all', 'selected'].map((mode) => `
                <label class="segment">
                  <input type="radio" name="edit-selection-mode" value="${mode}" data-focus-key="edit-selection-${mode}" ${draft.selectionMode === mode ? 'checked' : ''}>
                  <span>${esc(t(lang, `profile.selection.${mode}`))}</span>
                </label>`).join('')}
            </div>
          </fieldset>

          <label class="mode-option">
            <input type="checkbox" id="edit-motion" name="edit-motion" data-focus-key="edit-motion" ${draft.motionEnabled ? 'checked' : ''} ${pe.busy ? 'disabled' : ''}>
            <span class="mode-option__body">
              <span class="mode-option__title">${esc(t(lang, 'profile.motionLabel'))}</span>
              <span class="mode-option__help">${esc(t(lang, 'profile.motionHelp'))}</span>
            </span>
          </label>

          <div class="actions">
            <button type="button" class="btn btn--primary" data-action="edit-save" data-focus-key="edit-save" ${pe.busy ? 'disabled' : ''}>${icon('check')}<span>${esc(t(lang, pe.busy ? 'profile.savingPending' : 'profile.save'))}</span></button>
            <button type="button" class="btn btn--ghost" data-action="edit-discard" data-focus-key="edit-discard" ${pe.busy ? 'disabled' : ''}>${icon('back')}<span>${esc(t(lang, 'profile.discard'))}</span></button>
            <button type="button" class="btn btn--ghost" data-action="edit-reload" data-focus-key="edit-reload" ${pe.busy ? 'disabled' : ''}>${icon('refresh')}<span>${esc(t(lang, 'profile.reload'))}</span></button>
          </div>
        </form>
        <div data-slot="edit-feedback">${presentFeedback(lang, pe.feedback, 'status')}</div>
      </section>

      <section class="card edit-card">
        <div class="card-head"><h2>${esc(t(lang, 'profile.orderTitle'))}</h2></div>
        <p class="card-intro">${esc(t(lang, 'profile.orderIntro'))}</p>
        ${rows ? `<ol class="profile-list" data-testid="profile-order-list">${rows}</ol>` : `<p class="notice notice--soft">${esc(t(lang, 'profile.orderEmpty'))}</p>`}
      </section>

      <section class="card edit-card">
        <div class="card-head"><h2>${esc(t(lang, 'profile.previewTitle'))}</h2></div>
        <div data-slot="edit-preview">${renderProfileEditorPreview(state, device)}</div>
      </section>

      ${renderProfileCopyCard(state, device)}
    </div>`;
}

function renderEditScreen(state, device, grant) {
  const lang = state.lang;
  return `
    <section class="screen room-screen" data-screen="edit">
      ${renderRoomBanner(state, device, grant)}
      ${state.refreshError ? presentNotice(lang, state.refreshError, 'warn', 'status') : ''}
      <div data-slot="edit-panel">${renderProfileEditorPanel(state, device, grant)}</div>
      ${renderTabs(state, device, grant, 'edit')}
    </section>`;
}

export function renderApp(state, ctx = {}) {
  const lang = state.lang;
  let mainHtml;
  if (state.gate !== 'session' || !state.session) {
    mainHtml = renderGate(state, { now: ctx.now || (() => Date.now()) });
  } else if (state.screen === 'rooms' || !state.activeDeviceId) {
    mainHtml = renderRooms(state);
  } else {
    const rooms = visibleRoomList(state);
    const device = rooms.find((d) => d.id === state.activeDeviceId);
    const grant = device ? grantForDevice(state.session, device) : null;
    if (!device || !grant) {
      mainHtml = renderRooms(state);
    } else if (state.screen === 'media') {
      mainHtml = renderMediaScreen(state, device, grant);
    } else if (state.screen === 'edit') {
      mainHtml = renderEditScreen(state, device, grant);
    } else if (state.screen === 'updates') {
      mainHtml = renderUpdatesScreen(state, device, grant);
    } else if (state.screen === 'trust') {
      mainHtml = renderTrustScreen(state, device, grant);
    } else {
      mainHtml = renderRemoteScreen(state, device, grant);
    }
  }
  return renderShell(state, mainHtml);
}

export function renderStatusCardOnly(state, device, grant) {
  return renderStatusCard(state, device, grant);
}

export function renderAppsCardOnly(state, device, grant) {
  return renderAppsCard(state, device, grant, deriveRoomStatus(device));
}

export function renderUpdatePanelOnly(state, device, grant) {
  return renderUpdatePanel(state, device, grant);
}

export function renderTrustPanelOnly(state, device, grant) {
  return renderTrustPanel(state, device, grant);
}

export function renderLinkCardOnly(state, device, grant) {
  return renderLinkCard(state, device, grant, deriveRoomStatus(device));
}

export function renderLocalToolsCardsOnly(state, device, grant) {
  return renderLocalToolsCards(state, device, grant, deriveRoomStatus(device));
}

export function renderMediaPanelOnly(state, device, grant) {
  return renderMediaCard(state, device, grant);
}

export function renderMediaScreenOnly(state, device, grant) {
  return renderMediaScreen(state, device, grant);
}

export function renderProfileEditorPreviewOnly(state, device) {
  return renderProfileEditorPreview(state, device);
}

export function renderProfileEditorPanelOnly(state, device, grant) {
  return renderProfileEditorPanel(state, device, grant);
}

export function renderRoomListData(state) {
  return visibleRoomList(state);
}

export function profileApps(profile) {
  return appsFromProfile(profile);
}
