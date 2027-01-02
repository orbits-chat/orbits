import { load as loadI18n, t, picker, lang, translateDocument } from '/i18n/i18n.js';

// Admin console (docs/admin-console.md). Uses only the public REST API with JSON bodies; the server checks every
// scope, the console only hides what the signed-in account cannot do. All server data is rendered as text nodes.

const $ = s => document.querySelector(s);
// The session of this browser on this origin, shared with the web client and the consent screen: one browser is one
// device, so opening the console again does not sign in (and announce) a new device every time.
const TOKEN_KEY = 'token';
let token = localStorage.getItem(TOKEN_KEY);
let me = null;          // Me
let myWorkspaces = [];  // the caller's Workspace list, with their scopes
const workspaceNames = new Map();

const WORKSPACE_SCOPES = ['workspace:admin', 'members:invite', 'members:remove', 'channels:create', 'channels:manage', 'messages:moderate'];
const MANAGING_SCOPES = ['workspace:admin', 'members:invite', 'members:remove'];

// ---- elements

function h(tag, props = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v == null || v === false) continue;
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.className = v;
    else if (k in el) el[k] = v;
    else el.setAttribute(k, v);
  }
  for (const c of children.flat(Infinity)) if (c != null && c !== false) el.append(c instanceof Node ? c : String(c));
  return el;
}

const ICONS = {
  overview: '<rect x="3" y="3" width="7" height="9" rx="1.5"/><rect x="14" y="3" width="7" height="5" rx="1.5"/><rect x="14" y="12" width="7" height="9" rx="1.5"/><rect x="3" y="16" width="7" height="5" rx="1.5"/>',
  users: '<circle cx="9" cy="8" r="3.5"/><path d="M2.5 20c.8-3.6 3.4-5.5 6.5-5.5s5.7 1.9 6.5 5.5M16 4.6a3.5 3.5 0 0 1 0 6.8M18.5 14.8c1.6.8 2.6 2.5 3 5.2"/>',
  building: '<rect x="4" y="3" width="16" height="18" rx="2"/><path d="M9 7h1M14 7h1M9 11h1M14 11h1M9 15h1M14 15h1M10 21v-3h4v3"/>',
  apps: '<rect x="3" y="3" width="7" height="7" rx="2"/><rect x="14" y="3" width="7" height="7" rx="2"/><rect x="3" y="14" width="7" height="7" rx="2"/><path d="M17.5 14v7M14 17.5h7"/>',
  code: '<path d="m8 7-5 5 5 5M16 7l5 5-5 5M13.5 4l-3 16"/>',
  book: '<path d="M4 18.5V5.5A2.5 2.5 0 0 1 6.5 3H20v14H6.5A2.5 2.5 0 0 0 4 19.5 2.5 2.5 0 0 0 6.5 22H20v-5"/>',
  chevron: '<path d="m9 6 6 6-6 6"/>',
  more: '<circle cx="5" cy="12" r="1.3" fill="currentColor"/><circle cx="12" cy="12" r="1.3" fill="currentColor"/><circle cx="19" cy="12" r="1.3" fill="currentColor"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  copy: '<rect x="8" y="8" width="12" height="12" rx="2"/><path d="M16 8V6a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h2"/>',
  check: '<path d="m5 12.5 4.5 4.5L19 7.5"/>',
  alert: '<circle cx="12" cy="12" r="9"/><path d="M12 7.5v5.5M12 16.5v.01"/>',
  globe: '<circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3c2.5 2.6 3.7 5.6 3.7 9s-1.2 6.4-3.7 9c-2.5-2.6-3.7-5.6-3.7-9S9.5 5.6 12 3z"/>',
  logout: '<path d="M15 4h3a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-3M10 17l5-5-5-5M15 12H4"/>',
  menu: '<path d="M4 6h16M4 12h16M4 18h16"/>',
  bot: '<rect x="4" y="8" width="16" height="12" rx="3"/><path d="M12 4v4M9 13v1M15 13v1M9.5 17h5"/>',
  key: '<circle cx="8" cy="15" r="4"/><path d="m11 12 9-9M17 6l3 3M14.5 8.5l2 2"/>',
  mail: '<rect x="3" y="5" width="18" height="14" rx="2"/><path d="m3.5 6.5 8.5 6.5 8.5-6.5"/>',
  chat: '<path d="M4 5h16v11H9l-5 4z"/>',
  events: '<ellipse cx="12" cy="6" rx="8" ry="3"/><path d="M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
  plug: '<path d="M9 3v5M15 3v5M6 8h12v3a6 6 0 0 1-12 0zM12 17v4"/>',
  file: '<path d="M14 3H6v18h12V7zM14 3v4h4"/>',
  bell: '<path d="M6 16v-5a6 6 0 0 1 12 0v5l2 2H4zM10 21h4"/>',
  ban: '<circle cx="12" cy="12" r="9"/><path d="m5.6 5.6 12.8 12.8"/>',
  external: '<path d="M14 4h6v6M20 4l-9 9M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5"/>',
  trash: '<path d="M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3"/>',
  store: '<path d="M4 9 5.5 4h13L20 9M5 12v8h14v-8M4 9a2.7 2.7 0 0 0 5.3 0 2.7 2.7 0 0 0 5.4 0 2.7 2.7 0 0 0 5.3 0"/>',
  shield: '<path d="M12 3 4 6v6c0 4.5 3.4 8 8 9 4.6-1 8-4.5 8-9V6z"/>',
  activity: '<path d="M3 12h4l3-8 4 16 3-8h4"/>',
  link: '<path d="M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1"/>',
};

function icon(name, extra = '') {
  const s = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  s.setAttribute('viewBox', '0 0 24 24'); s.setAttribute('fill', 'none'); s.setAttribute('stroke', 'currentColor');
  s.setAttribute('stroke-width', '1.75'); s.setAttribute('stroke-linecap', 'round'); s.setAttribute('stroke-linejoin', 'round');
  s.setAttribute('aria-hidden', 'true'); if (extra) s.setAttribute('class', extra);
  s.innerHTML = ICONS[name]; // our own constants, never server data
  return s;
}

/** The big orbit behind the sign-in form: the only decoration in the console. */
function orbitArt() {
  const s = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  s.setAttribute('viewBox', '0 0 560 560'); s.setAttribute('class', 'orbit'); s.setAttribute('aria-hidden', 'true');
  s.innerHTML = `<g fill="none" stroke="currentColor" stroke-width="1.2">
      <circle cx="280" cy="280" r="90"/><circle cx="280" cy="280" r="170"/><circle cx="280" cy="280" r="250" stroke-dasharray="2 7"/></g>
    <circle cx="280" cy="280" r="34" fill="#3b5fd6"/>
    <g class="sat"><circle cx="280" cy="110" r="10" fill="#8fb0ff"/><circle cx="450" cy="280" r="6" fill="#5c7fe6"/></g>
    <g class="sat b"><circle cx="370" cy="280" r="7" fill="#c3d3ff"/><circle cx="103" cy="190" r="8" fill="#5c7fe6"/><circle cx="280" cy="530" r="5" fill="#8fb0ff"/></g>`;
  return s;
}

async function api(method, path, body) {
  const headers = { Accept: 'application/json' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (token) headers.Authorization = 'Bearer ' + token;
  const r = await fetch(path, { method, headers, body: JSON.stringify(body) });
  const data = await r.json().catch(() => ({}));
  if (r.status === 401 && token) { forget(); throw new Error(t('Signed out: {reason}', { reason: data.message || t('session ended') })); }
  if (!r.ok) throw new Error(data.message || `${r.status} ${r.statusText}`);
  return data;
}

// ---- formatting

const date = ms => ms && ms !== '0' ? new Date(Number(ms)) : null;
const when = ms => date(ms)?.toLocaleString(lang) ?? '—';
const day = ms => date(ms) ? h('span', { title: when(ms) }, date(ms).toLocaleDateString(lang, { year: 'numeric', month: 'short', day: 'numeric' })) : '—';
function ago(ms) {
  const d = date(ms);
  if (!d) return h('span', { class: 'muted' }, t('never'));
  const s = (d.getTime() - Date.now()) / 1000, rtf = new Intl.RelativeTimeFormat(lang, { numeric: 'auto' });
  const [n, unit] = Math.abs(s) < 60 ? [s, 'second'] : Math.abs(s) < 3600 ? [s / 60, 'minute'] : Math.abs(s) < 86400 ? [s / 3600, 'hour']
    : Math.abs(s) < 2592000 ? [s / 86400, 'day'] : Math.abs(s) < 31536000 ? [s / 2592000, 'month'] : [s / 31536000, 'year'];
  return h('span', { title: when(ms) }, rtf.format(Math.round(n), unit));
}
const bytes = n => { n = Number(n || 0); const u = ['B', 'KB', 'MB', 'GB', 'TB']; let i = 0; while (n >= 1024 && i < 4) { n /= 1024; i++; } return `${n.toFixed(i ? 1 : 0)} ${u[i]}`; };
const count = n => Number(n || 0).toLocaleString(lang);
const hue = s => [...String(s)].reduce((a, c) => (a * 31 + c.charCodeAt(0)) >>> 0, 7) % 8;
const initial = s => ([...String(s || '?').trim()][0] || '?').toUpperCase();
const avatar = (name, key, cls = '') => h('span', { class: `avatar av-${hue(key ?? name)} ${cls}`, 'aria-hidden': 'true' }, initial(name));
const badge = (text, kind = '') => h('span', { class: 'badge ' + kind }, text);
const scopeBadges = list => (list || []).length ? h('span', { class: 'badges' }, list.map(s => badge(s, 'mono'))) : h('span', { class: 'muted' }, '—');
const isServerAdmin = () => (me?.scopes || []).includes('server:admin');
const myScopes = wsId => myWorkspaces.find(w => w.id === wsId)?.scopes || [];
const can = (wsId, scope) => isServerAdmin() || myScopes(wsId).includes('workspace:admin') || myScopes(wsId).includes(scope);
/** Text with `code` spans: translations keep the backticks. */
const rich = text => text.split(/`([^`]+)`/).map((part, i) => (i % 2 ? h('code', {}, part) : part));
const p = text => h('p', {}, rich(text));

function who(u, extra) {
  const name = u.displayName || u.handle;
  return h('div', { class: 'who' }, avatar(name, u.id),
    h('div', { class: 'names' }, h('b', {}, name, u.isBot ? ' ' : '', u.isAgent ? badge('AGENT', 'accent') : u.isBot ? badge(t('bot')) : null), h('span', {}, '@' + u.handle, extra ? ' · ' : '', extra || '')));
}

// ---- feedback: toasts, dialogs, menus

function toast(text, kind = 'ok') {
  const el = h('div', { class: 'toast ' + kind, role: kind === 'error' ? 'alert' : 'status' }, icon(kind === 'error' ? 'alert' : 'check'), h('div', {}, text),
    h('button', { 'aria-label': t('Dismiss'), onclick: () => el.remove() }, '×'));
  $('#toasts').append(el);
  setTimeout(() => el.remove(), kind === 'error' ? 9000 : 3500);
}
const fail = e => toast(e?.message || String(e), 'error');

/** Runs a user action, shows its error, and redraws the current view. */
const act = (fn, done) => async ev => {
  ev?.preventDefault?.();
  try { const r = await fn(ev); if (r === false) return; if (done) toast(done); await route(); } catch (e) { fail(e); }
};

async function dialogError(message, input) {
  const label = input?.getAttribute('aria-label') || input?.closest('.field')?.querySelector('label')?.textContent;
  await openDialog({ title: t('Error'), alert: true, body: [label && h('b', {}, label + ': '), message] });
  input?.closest('details')?.setAttribute('open', '');
  input?.focus();
}

/** Submit errors open above the form. Only success or cancellation resolves the original dialog. */
function openDialog({ title, text, body = [], submit, danger, wide, onSubmit, ready, alert }) {
  return new Promise(resolve => {
    const ok = submit ? h('button', { class: 'btn ' + (danger ? 'danger solid' : 'primary'), type: 'submit' }, submit) : null;
    const dialog = h('dialog', { class: wide ? 'wide' : '', 'aria-label': title,
      role: alert ? 'alertdialog' : null, 'aria-describedby': alert ? 'dialog-error' : null });
    const close = value => { dialog.close(); dialog.remove(); resolve(value); };
    const form = h('form', {},
      h('div', { class: 'dialog-head' }, h('h2', {}, alert && icon('alert'), title), text && h('p', {}, text)),
      h('div', { class: 'dialog-main', id: alert ? 'dialog-error' : null }, body),
      h('div', { class: 'dialog-foot' }, h('button', { class: 'btn', type: 'button', onclick: () => close(null) },
        submit ? t('Cancel') : alert ? t('Dismiss') : t('Done')), ok));
    form.addEventListener('invalid', e => {
      e.preventDefault();
      const input = e.target;
      if (input !== form.querySelector(':invalid')) return; // One popup per attempt, not one per field.
      const message = input.validity.valueMissing ? t('This field is required.') :
        input.validity.patternMismatch && input.title ? input.title : input.validationMessage;
      dialogError(message, input);
    }, true);
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!onSubmit) return close(true);
      ok.disabled = true;
      try { close((await onSubmit()) ?? true); } catch (x) {
        if (!dialog.isConnected) return fail(x);
        ok.disabled = false;
        ok.focus();
        dialogError(x.message || String(x));
      }
    });
    dialog.addEventListener('cancel', e => { e.preventDefault(); close(null); });
    dialog.append(form);
    document.body.append(dialog);
    dialog.showModal();
    ready?.(ok);
  });
}

/** A destructive action confirmed by typing [name]. */
function confirmByName({ title, text, name, submit, onSubmit }) {
  const input = h('input', { autocomplete: 'off', spellcheck: false });
  return openDialog({ title, text, submit, danger: true, onSubmit,
    body: h('div', { class: 'field' }, h('label', {}, t('Type {name} to confirm', { name })), input),
    ready: ok => { ok.disabled = true; input.addEventListener('input', () => { ok.disabled = input.value !== name; }); input.focus(); } });
}
const confirmAction = ({ title, text, submit, danger = true, onSubmit }) => openDialog({ title, text, submit, danger, onSubmit });

function copyButton(text, cls = 'btn ghost icon sm') {
  const b = h('button', { class: cls, type: 'button', title: t('Copy'), 'aria-label': t('Copy') }, icon('copy'));
  b.onclick = async () => {
    await navigator.clipboard.writeText(text).catch(() => {});
    b.replaceChildren(icon('check')); setTimeout(() => b.replaceChildren(icon('copy')), 1400);
  };
  return b;
}
const copyable = text => h('div', { class: 'copyable' }, h('code', {}, text), copyButton(text));
const codeBlock = text => h('div', { class: 'code' }, h('pre', {}, text), copyButton(text, 'btn sm copy'));

function showSecret(title, entries) {
  return openDialog({ title, body: [
    h('div', { class: 'secret-note' }, icon('key'), t('Shown only once. Copy it now.')),
    entries.filter(([, v]) => v).map(([label, v]) => h('div', { class: 'field' }, h('div', { class: 'label' }, label), copyable(v))),
  ] });
}

let openMenu = null;
document.addEventListener('click', () => { openMenu?.remove(); openMenu = null; });
document.addEventListener('keydown', e => { if (e.key === 'Escape' && openMenu) { openMenu.remove(); openMenu = null; } });

/** A "more" button with a menu of [label, onclick, {danger, icon, href}] items; falsy items are skipped. */
function menu(items, { up = false, label = t('More actions') } = {}) {
  items = items.filter(Boolean);
  if (!items.length) return null;
  const wrap = h('span', { class: 'menu-wrap' });
  const button = h('button', { class: 'btn ghost icon', type: 'button', 'aria-label': label, 'aria-haspopup': 'menu', title: label }, icon('more'));
  button.onclick = e => {
    e.stopPropagation();
    const wasMine = openMenu?.parentNode === wrap;
    openMenu?.remove(); openMenu = null;
    if (wasMine) return;
    openMenu = h('div', { class: 'menu' + (up ? ' up' : ''), role: 'menu' }, items.map(item => {
      if (item === '-') return h('hr');
      const [text, fn, o = {}] = item;
      const content = [o.icon && icon(o.icon), text];
      return o.href ? h('a', { href: o.href, role: 'menuitem', target: o.target, rel: o.target ? 'noopener' : null }, content)
        : h('button', { type: 'button', role: 'menuitem', class: o.danger ? 'danger' : '', onclick: () => { openMenu?.remove(); openMenu = null; fn(); } }, content);
    }));
    wrap.append(openMenu);
    openMenu.querySelector('button, a')?.focus();
  };
  wrap.append(button);
  return wrap;
}

// ---- layout pieces

const pageHead = (title, sub, actions, lead) => h('div', { class: 'page-head' },
  h('div', { class: 'titles' }, lead, h('div', {}, h('h1', {}, title), sub && h('p', {}, sub))), actions && h('div', { class: 'actions-row' }, actions));
const section = (title, sub, actions, ...body) => h('section', { class: 'section' },
  h('div', { class: 'section-head' }, h('div', {}, h('h2', {}, title), sub && h('p', {}, sub)), actions), ...body);
const empty = (iconName, title, text, action) => h('div', { class: 'empty-state' }, icon(iconName), h('h3', {}, title), text && h('p', {}, text), action);
const thead = cols => h('thead', {}, h('tr', {}, cols.map(c => h('th', { class: c.class || '' }, c.label ?? c))));
const table = (cols, rows, emptyState) => rows.length || !emptyState
  ? h('div', { class: 'table-wrap' }, h('table', {}, thead(cols), h('tbody', {}, rows))) : h('div', { class: 'table-wrap' }, emptyState);
const field = (label, input, hint) => h('div', { class: 'field' }, h('label', {}, label), input, hint && h('div', { class: 'hint' }, hint));
const searchBox = (value, placeholder, onSearch) => {
  const input = h('input', { type: 'search', value: value || '', placeholder, 'aria-label': placeholder });
  return h('form', { class: 'search', role: 'search', onsubmit: act(() => onSearch(input.value.trim())) }, icon('search'), input);
};

/** A table that loads pages of [fetchPage](cursor) → {items, next} and appends their rows. */
async function paged(cols, fetchPage, rowOf, emptyState) {
  const body = h('tbody');
  const more = h('button', { class: 'btn sm', type: 'button' }, t('Load more'));
  const foot = h('div', { class: 'table-foot', hidden: true }, more);
  let cursor = '0', total = 0;
  const load = async () => {
    const { items, next } = await fetchPage(cursor);
    items.forEach(x => body.append(rowOf(x)));
    total += items.length; cursor = next || '0'; foot.hidden = cursor === '0';
  };
  more.onclick = () => load().catch(fail);
  await load();
  if (!total && emptyState) return h('div', { class: 'table-wrap' }, emptyState);
  return h('div', { class: 'table-wrap' }, h('table', {}, thead(cols), body), foot);
}

function scopeList(selected, only = WORKSPACE_SCOPES) {
  const box = h('div', { class: 'scope-list' }, only.map(s => h('label', {},
    h('input', { type: 'checkbox', value: s, checked: selected.includes(s) }), h('span', {}, h('code', {}, s), h('span', { class: 'desc' }, SCOPE_TEXT()[s] || '')))));
  box.value = () => [...box.querySelectorAll('input:checked')].map(i => i.value);
  return box;
}

function langPicker() {
  return h('label', { class: 'lang' }, icon('globe'), picker());
}

function brand(sub) {
  return [h('img', { src: 'logo.png', alt: '', width: 32, height: 32 }), h('div', {}, h('b', {}, 'orbits'), h('span', {}, sub))];
}

// ---- session

async function loadMe() {
  me = await api('GET', '/v1/me');
  myWorkspaces = (await api('GET', '/v1/workspaces')).workspaces || [];
  myWorkspaces.forEach(w => workspaceNames.set(w.id, w.name));
}

function forget() {
  // Nothing of the previous account may survive into the next sign-in on this tab.
  token = null; me = null; myWorkspaces = [];
  workspaceNames.clear();
  delete SERVER.query; delete SERVER.appQuery; delete WORKSPACE.query;
  localStorage.removeItem(TOKEN_KEY);
  history.replaceState(null, '', location.pathname);
  $('#view').replaceChildren();
  document.querySelectorAll('dialog').forEach(d => d.remove());
  $('#app').hidden = true; $('#login').hidden = false;
}

$('#loginForm').addEventListener('submit', async ev => {
  ev.preventDefault();
  $('#loginError').textContent = '';
  const button = ev.target.querySelector('button');
  button.disabled = true;
  try {
    const r = await api('POST', '/v1/auth/login', { handle: $('#handle').value.trim(), password: $('#password').value, deviceName: 'Admin console' });
    token = r.token; localStorage.setItem(TOKEN_KEY, token);
    $('#password').value = '';
    await start();
  } catch (e) { $('#loginError').textContent = e.message; } finally { button.disabled = false; }
});

async function signOut() {
  try { await api('POST', '/v1/auth/logout'); } catch { /* the session may be gone already */ }
  forget();
}

async function start() {
  if (!token) { forget(); return; }
  try { await loadMe(); } catch (e) { forget(); $('#loginError').textContent = e.message; return; }
  $('#login').hidden = true; $('#app').hidden = false;
  await route().catch(fail);
}

// ---- navigation

const managed = () => myWorkspaces.filter(w => isServerAdmin() || w.scopes?.some(s => MANAGING_SCOPES.includes(s)));

function defaultRoute() {
  if (isServerAdmin()) return '#/server/overview';
  const w = managed()[0];
  return w ? `#/ws/${w.id}/members` : '#/apps';
}

function renderSidebar() {
  const link = (href, iconOrNode, text, prefix = href) => h('a', { href, class: location.hash.startsWith(prefix) ? 'active' : '', 'aria-current': location.hash.startsWith(prefix) ? 'page' : null },
    typeof iconOrNode === 'string' ? icon(iconOrNode) : iconOrNode, h('span', { class: 'label' }, text));
  const name = me.user.displayName || me.user.handle;
  $('#sidebar').replaceChildren(
    h('a', { class: 'brand', href: '#' }, brand(t('Admin console'))),
    h('nav', { class: 'nav', 'aria-label': t('Main') },
      isServerAdmin() && [h('div', { class: 'nav-group' }, t('Server')),
        link('#/server/overview', 'overview', t('Overview')), link('#/server/users', 'users', t('Users')),
        link('#/server/workspaces', 'building', t('Workspaces')), link('#/server/apps', 'apps', t('Apps')),
        link('#/server/reports', 'shield', t('Reports'))],
      h('div', { class: 'nav-group' }, t('Your workspaces')),
      managed().map(w => link(`#/ws/${w.id}/members`, avatar(w.name, w.id, 'sq sm'), w.name, `#/ws/${w.id}/`)),
      managed().length === 0 && h('div', { class: 'empty' }, t('None to manage')),
      h('div', { class: 'nav-group' }, t('Developers')),
      link('#/apps', 'code', t('My apps')), link('#/docs', 'book', t('API reference'))),
    h('div', { class: 'account' }, who(me.user),
      menu([[t('Source code'), null, { href: '/source', target: '_blank', icon: 'external' }], '-', [t('Sign out'), signOut, { icon: 'logout' }]], { up: true, label: t('Account') })));
}

function crumbs(...parts) {
  $('#crumbs').replaceChildren(...parts.flatMap((p, i) => {
    const [text, href] = Array.isArray(p) ? p : [p];
    const last = i === parts.length - 1;
    return [i ? icon('chevron') : null, last ? h('b', {}, text) : href ? h('a', { href }, text) : h('span', {}, text)].filter(Boolean);
  }));
  document.title = `${parts.map(p => (Array.isArray(p) ? p[0] : p)).at(-1)} · orbits admin`;
}

async function route() {
  if (!me) return;
  const [section, id, tab] = location.hash.replace(/^#\/?/, '').split('/');
  document.body.classList.remove('nav-open');
  renderSidebar();
  $('#main').classList.add('loading');
  try {
    let view;
    if (section === 'server' && isServerAdmin()) view = await (SERVER[id] || SERVER.overview)();
    else if (section === 'ws' && id) view = await workspaceView(id, tab || 'members');
    else if (section === 'apps') view = id === 'new' ? newAppView() : id ? await appView(id, tab || 'settings') : await appsView();
    else if (section === 'docs') view = await docsView(id);
    else { location.hash = defaultRoute(); return; }
    $('#view').replaceChildren(view);
  } finally { $('#main').classList.remove('loading'); }
}

window.addEventListener('hashchange', () => route().catch(fail));
// Install links open in another tab. Update the catalog when the admin returns.
window.addEventListener('focus', () => {
  if (/^#\/ws\/\d+\/apps$/.test(location.hash) && !document.querySelector('dialog[open]') && !$('#main').classList.contains('loading')) route().catch(fail);
});

// ---- server (server:admin)

async function reportNotifications(wsId) {
  const url = (wsId ? `/v1/workspaces/${wsId}` : '/v1/admin') + '/report-notifications';
  const { channelId, channels = [], receipts = [] } = await api('GET', url);
  const title = t('Report notifications');
  const select = h('select', { 'aria-label': title }, h('option', { value: '' }, t('Off')),
    channels.map(c => h('option', { value: c.id }, `${wsId ? '' : (workspaceNames.get(c.workspaceId) || c.workspaceId) + ' / '}#${c.name} (${c.id})`)));
  if (channelId && !channels.some(c => c.id === channelId)) select.append(h('option', { value: channelId, disabled: true }, `#${channelId}`));
  select.value = channelId || '';
  const token = h('input', { type: 'password', autocomplete: 'new-password', 'aria-label': t('Bot token'), disabled: !channelId, required: true });
  select.onchange = () => { token.disabled = !select.value; token.value = ''; };
  const states = { open: t('Received'), reviewing: t('Under review'), dismissed: t('Dismiss report'), resolved: t('Action taken') };
  return h('div', { class: 'split' }, h('div', {}, h('h3', {}, title),
    h('p', {}, t('Invite a dedicated bot to a private, unencrypted channel you belong to. Only the report number and console link are sent.'))),
    h('form', { class: 'panel', onsubmit: act(async () => {
      await api('PUT', url, select.value ? { channelId: select.value, botToken: token.value.trim() } : {});
      token.value = '';
    }, t('Saved')) }, select, field(t('Bot token'), token), h('button', { class: 'btn primary' }, t('Save')),
      wsId && h('details', {}, h('summary', {}, t('Reports')), receipts.length ? receipts.map(r => h('p', {}, `#${r.id} · ${states[r.status]} · `, ago(r.createdAt))) : t('No reports'))));
}

function serverLlm(config, workspaceAgentEnabled) {
  const base = h('input', { type: 'url', required: true, value: config.baseUrl, maxLength: 2048, 'aria-label': t('Model base URL') });
  const model = h('input', { value: config.model || '', maxLength: 256, 'aria-label': t('Model ID') });
  const key = h('input', { type: 'password', autocomplete: 'new-password', maxLength: 2048, 'aria-label': t('API key') });
  const clear = h('input', { type: 'checkbox' });
  const enabled = h('input', { type: 'checkbox', checked: config.enabled });
  const answers = h('input', { type: 'checkbox', checked: config.answersEnabled });
  const setup = !config.encryptionReady ? t('Set ORBITS_LLM_ENCRYPTION_KEY on the server before saving an API key.') :
    !window.isSecureContext ? t('Open the console over HTTPS to enter an API key.') : null;
  const validate = () => {
    if (clear.checked) { key.value = ''; enabled.checked = answers.checked = false; }
    key.disabled = clear.checked || !!setup;
    for (const box of [enabled, answers]) box.disabled = clear.checked || (!box.checked && !!setup);
    model.required = enabled.checked || answers.checked;
    key.required = model.required && (!config.keyStored || config.keyUnreadable);
  };
  enabled.onchange = answers.onchange = clear.onchange = validate;
  validate();
  const save = act(async () => {
    const baseUrl = base.value.trim().replace(/\/+$/, '');
    if (config.keyStored && baseUrl !== config.baseUrl && !clear.checked && !key.value.trim())
      throw new Error(t('Replace or clear the API key when changing providers.'));
    await api('PUT', '/v1/admin/llm', { revision: config.revision || '0', baseUrl, model: model.value.trim(),
      enabled: enabled.checked, answersEnabled: answers.checked, apiKey: key.value.trim(), clearKey: clear.checked });
    key.value = '';
  }, t('Saved'));
  const active = (config.enabled || config.answersEnabled) && !config.keyUnreadable;
  const status = !active ? badge(t('Local search and highlights')) : !workspaceAgentEnabled ? badge(t('Workspace agent is off')) :
    h('span', { class: 'badges' }, config.enabled && badge(t('External summaries enabled'), 'accent'),
      config.answersEnabled && badge(t('External answers enabled'), 'accent'));
  return section(t('Server LLM'), t('One model for workspace questions and summaries. Runner-backed agents keep their own settings.'), status,
    h('form', { class: 'panel tool-panel', onsubmit: save, autocomplete: 'off' },
      field(t('Model base URL'), base, t('OpenAI uses Responses. Other public HTTPS endpoints must support Chat Completions. Include /v1, not the method path.')),
      h('div', { class: 'row agent-endpoint' }, field(t('Model ID'), model), field(t('API key'), key,
        setup || (config.keyUnreadable ? t('Replace the unreadable API key.') : config.keyStored ? t('Key saved. Leave blank to keep it.') : null))),
      config.keyStored && h('div', { class: 'field' }, h('label', {}, clear, ' ', t('Delete saved API key and disable external answers and summaries'))),
      h('label', {}, answers, ' ', t('Send workspace questions to the external model')),
      h('p', { class: 'muted' }, t('The provider receives each question and up to two earlier questions. If the model calls the search tool, a second request can include selected public channel messages, member counts, names, handles and titles. No other DMs, groups or encrypted chats. Inform members first. Both requests may incur charges and be retained.')),
      h('label', {}, enabled, ' ', t('Use the external model for workspace summaries')),
      h('p', { class: 'muted' }, t('When the workspace agent is on, selected new public channel excerpts go to this provider automatically. No groups, DMs or encrypted chats. Charges and provider retention may apply.')),
      date(config.lastAttemptAt) && h('p', { class: 'muted' }, config.lastSucceeded ? t('Last attempt: summary generated') : t('Last attempt: no summary yet'), ' · ', ago(config.lastAttemptAt)),
      h('button', { type: 'submit', class: 'btn primary' }, t('Save model settings'))));
}

const SERVER = {
  async reports() {
    const closed = location.hash.endsWith('/closed');
    crumbs(t('Server'), t('Reports'));
    const states = { open: t('Received'), reviewing: t('Under review'), warned: t('Warn user'), dismissed: t('Dismiss report'), resolved: t('Action taken') };
    const list = await paged(['#', t('Created'), t('Workspace'), t('User'), t('Report reason'), ''], async after => {
      const r = await api('GET', `/v1/admin/reports?after_id=${after}&closed=${closed}`);
      return { items: r.reports || [], next: r.nextAfterId };
    }, r => {
      const { receipt, submission: s } = r;
      const review = () => {
        const note = h('textarea', { rows: 3, maxLength: 1000, value: r.note || '', disabled: closed });
        const decision = h('select', {}, ...['reviewing', 'dismissed', 'warned', 'resolved'].map(value => h('option', { value }, states[value])));
        return openDialog({ title: `${t('Reports')} #${receipt.id}`, wide: true,
          body: [h('p', {}, `${t('Reporter')} #${r.reporterId} → ${t('User')} #${s.userId} · ${s.reason}`),
            s.seq && h('p', {}, `${t('Message reference')}: ${s.conversationId}/${s.seq}`),
            h('p', {}, s.details || '—'), s.includeText && h('blockquote', {}, r.evidence || '—'),
            closed ? h('p', {}, `${states[r.decision]} · #${r.reviewerId}`) : field(t('Decision'), decision),
            field(t('Internal reason'), note),
            !closed && h('button', { type: 'button', class: 'btn danger', onclick: async () => {
              if (await openDialog({ title: `${t('Suspend')} #${s.userId}?`, danger: true, submit: t('Suspend'),
                onSubmit: () => api('PUT', `/v1/admin/users/${s.userId}/suspension`, { suspended: true }) })) toast(t('Suspended'));
            } }, `${t('Suspend')} #${s.userId}`)],
          submit: closed ? null : t('Save'),
          onSubmit: closed ? null : () => api('PUT', `/v1/admin/reports/${receipt.id}`, { decision: decision.value, note: note.value })
        }).then(ok => { if (ok && !closed) route(); });
      };
      return h('tr', {}, h('td', {}, receipt.id), h('td', {}, ago(receipt.createdAt)), h('td', {}, workspaceNames.get(r.workspaceId) || r.workspaceId || '—'), h('td', {}, `#${s.userId}`),
        h('td', {}, s.reason), h('td', {}, h('button', { class: 'btn sm', onclick: review }, states[r.decision])));
    }, empty('shield', t('No reports')));
    return h('div', {}, pageHead(t('Reports'), t('Review new reports within 24 hours.'),
      h('a', { class: 'btn', href: closed ? '#/server/reports' : '#/server/reports/closed' }, closed ? t('Pending reports') : t('Closed reports'))), list, await reportNotifications());
  },

  async overview() {
    crumbs(t('Server'), t('Overview'));
    const [s, policy, notice, llm] = await Promise.all([api('GET', '/v1/admin/stats'), api('GET', '/v1/admin/server-policy'),
      api('GET', '/v1/server-notice'), api('GET', '/v1/admin/llm')]);
    const noticeUrl = h('input', { type: 'url', value: notice, maxlength: 2048, placeholder: 'https://…' });
    const publicServer = h('input', { type: 'checkbox', checked: !!policy.publicServer });
    const agents = h('input', { type: 'checkbox', checked: !policy.agentsDisabled });
    const workspaceAgent = h('input', { type: 'checkbox', checked: policy.workspaceAgentEnabled });
    const blocked = h('textarea', { rows: 6, maxLength: 20000, value: policy.blockedWords || '' });
    const stat = (iconName, value, label) => h('div', { class: 'stat' }, icon(iconName), h('div', {}, h('b', {}, value), h('span', {}, label)));
    return h('div', {},
      pageHead(t('Overview'), t('How this server is used right now.'), s.version && badge(/^\d/.test(s.version) ? 'v' + s.version : s.version, 'mono')),
      h('div', { class: 'stats' },
        stat('users', count(s.users), t('people')), stat('bot', count(s.bots), t('bots')), stat('ban', count(s.suspended), t('suspended')),
        stat('building', count(s.workspaces), t('workspaces')), stat('chat', count(s.conversations), t('conversations')), stat('events', count(s.events), t('events')),
        stat('plug', count(s.connections), t('connections (this node)')), stat('file', bytes(s.uploadBytes), t('stored files')), stat('bell', count(s.pushRegistrations), t('push registrations'))),
      section(t('Public server'), null, null,
        h('form', { onsubmit: act(() => api('PUT', '/v1/admin/server-policy', { publicServer: publicServer.checked,
          agentsDisabled: !agents.checked, workspaceAgentEnabled: workspaceAgent.checked, blockedWords: blocked.value }), t('Saved')) },
          h('label', {}, publicServer, ' ', t('Public server')),
          h('p', { class: 'muted' }, t('Allows personal blocking. Existing blocks stay in effect when this is off. This does not change who can sign up.')),
          h('label', {}, agents, ' ', t('Allow external agent runners')),
          h('p', { class: 'muted' }, t('Turning this off disconnects runner-backed agents, including personal agents.')),
          h('label', {}, workspaceAgent, ' ', t('Workspace agent')),
          h('p', { class: 'muted' }, t('Lets each workspace turn on an agent that answers from public channels and member profiles and picks highlights. Off in every workspace until its administrator turns it on. Needs no runner.'),
            llm.answersEnabled && [' ', t('External answers enabled')], llm.enabled && [' ', t('External summaries enabled')]),
          field(t('Blocked words'), blocked, t('One per line. Refuses new messages, names, channel and workspace descriptions that contain them. Words in the Latin alphabet match whole words; others match anywhere. Encrypted messages and files cannot be checked. Existing messages stay.')),
          h('button', { type: 'submit', class: 'btn primary' }, t('Save')))),
      serverLlm(llm, policy.workspaceAgentEnabled),
      section(t('Server notices'), null, null,
        h('form', { onsubmit: act(() => api('PUT', '/v1/admin/server-notice', noticeUrl.value.trim()), t('Saved')) },
          h('label', {}, t('Notice URL (HTTPS; leave empty to hide)'), noticeUrl),
          h('button', { type: 'submit', class: 'btn primary' }, t('Save')))),
      section(t('Monitoring'), null, null,
        h('p', { class: 'muted' }, t('Detailed metrics: /metrics for Prometheus (ORBITS_METRICS_TOKEN). See docs/operations.md.'))));
  },

  async users() {
    crumbs(t('Server'), t('Users'));
    const list = await paged([t('User'), t('Email'), t('Role'), { label: t('Workspaces'), class: 'right' }, t('Last seen'), t('Created'), ''],
      async after => {
        const r = await api('GET', `/v1/admin/users?limit=100&after_id=${after}&query=${encodeURIComponent(SERVER.query || '')}`);
        return { items: r.users || [], next: r.nextAfterId };
      }, userRow, empty('users', t('No one matches'), t('Try a handle, an email address or part of a name.')));
    return h('div', {}, pageHead(t('Users'), t('Everyone with an account on this server.')),
      h('div', { class: 'toolbar' }, searchBox(SERVER.query, t('handle, email or name'), q => { SERVER.query = q; })), list);
  },

  async workspaces() {
    crumbs(t('Server'), t('Workspaces'));
    const create = () => {
      const f = workspaceFields();
      const channels = h('textarea', { rows: 3, maxLength: 1000, placeholder: '#general\n#announcements' });
      f.body.push(field(t('Default channels'), channels, t('Enter up to 10 public channel names, one per line. New members automatically join and can read earlier messages.')));
      return openDialog({ title: t('Create workspace'), text: t('You become the admin of workspaces you create. Open any workspace to manage it as server admin.'),
        body: f.body, submit: t('Create'), wide: true,
        ready: () => f.name.focus(),
        onSubmit: async () => {
          const initialChannels = channels.value.split('\n').map(line => line.trim()).filter(Boolean);
          await api('POST', '/v1/workspaces', { ...await f.value(), initialChannels }); await loadMe();
        } })
        .then(ok => ok && (toast(t('Workspace created')), route()));
    };
    const list = await paged([t('Workspace'), t('Who can join?'), { label: t('Members'), class: 'right' }, { label: t('Conversations'), class: 'right' }, t('Created'), ''],
      async after => {
        const r = await api('GET', `/v1/admin/workspaces?limit=100&after_id=${after}`);
        (r.workspaces || []).forEach(w => workspaceNames.set(w.id, w.name));
        return { items: r.workspaces || [], next: r.nextAfterId };
      },
      w => h('tr', {}, h('td', {}, h('a', { class: 'who', href: `#/ws/${w.id}/members` }, avatar(w.name, w.id, 'sq'), h('div', { class: 'names' }, h('b', {}, w.name)))),
        h('td', {}, h('span', { class: 'badges' }, w.listed && badge(t('listed'), 'accent'), badge(w.openJoin ? t('Anyone signed in to this server') : t('Invite only')))),
        h('td', { class: 'right num' }, count(w.memberCount)), h('td', { class: 'right num' }, count(w.conversationCount)), h('td', { class: 'nowrap' }, day(w.createdAt)),
        h('td', { class: 'actions' }, h('a', { class: 'btn sm', href: `#/ws/${w.id}/members` }, t('Manage')))),
      empty('building', t('No workspaces yet'), t('Create the first one, then invite people to it.')));
    return h('div', {}, pageHead(t('Workspaces'), t('Every workspace on this server. Server admins can manage any of them.'),
      h('button', { class: 'btn primary', onclick: create }, icon('plus'), t('Create workspace'))), list);
  },
};

SERVER.apps = async () => {
  crumbs(t('Server'), t('Apps'));
  const market = await marketplaceSection();
  const list = await paged([t('App'), t('Owner'), t('Scopes'), { label: t('Installs'), class: 'right' }, t('Created'), ''],
    async after => {
      const r = await api('GET', `/v1/admin/apps?limit=100&after_id=${after}&query=${encodeURIComponent(SERVER.appQuery || '')}`);
      return { items: r.apps || [], next: r.nextAfterId };
    },
    a => h('tr', {},
      h('td', {}, h('div', { class: 'who' }, avatar(a.app.name, a.app.id, 'sq'), h('div', { class: 'names' },
        h('b', {}, a.app.name), h('span', {}, levelName(a.app.level), a.suspendedAt ? ' · ' : '', a.suspendedAt ? t('suspended') : '')))),
      h('td', {}, a.owner ? who(a.owner) : h('span', { class: 'muted' }, a.app.manifestUrl ? new URL(a.app.manifestUrl).host : '—')),
      h('td', {}, scopeBadges(a.app.scopes)), h('td', { class: 'right num' }, count(a.installationCount)), h('td', { class: 'nowrap' }, day(a.app.createdAt)),
      h('td', { class: 'actions' }, menu([
        (a.app.level || 'DEVELOPER') === 'DEVELOPER' && [t('Offer on this server'), act(() => api('POST', '/v1/admin/catalog', { appId: a.app.id }), t('Offered on this server')), { icon: 'store' }],
        a.app.level === 'SERVER' && [t('Withdraw'), act(() => api('DELETE', `/v1/admin/catalog/${a.app.id}`), t('Withdrawn')), { icon: 'store' }],
        a.suspendedAt ? [t('Unsuspend'), act(() => api('PUT', `/v1/admin/apps/${a.app.id}/suspension`, { suspended: false }), t('Unsuspended')), { icon: 'ban' }]
          : [t('Suspend'), () => confirmAction({ title: t('Suspend {app}?', { app: a.app.name }), text: t('Its bots stop working in every workspace and nobody can install it until you lift this.'),
            submit: t('Suspend'), onSubmit: () => api('PUT', `/v1/admin/apps/${a.app.id}/suspension`, { suspended: true }) }).then(ok => ok && (toast(t('Suspended')), route())), { icon: 'ban' }],
        '-',
        [t('Delete'), () => confirmByName({ title: t('Delete {app}?', { app: a.app.name }), text: t('It is uninstalled from every workspace and its tokens stop working.'),
          name: a.app.name, submit: t('Delete'), onSubmit: () => api('DELETE', `/v1/admin/apps/${a.app.id}`) }).then(ok => ok && (toast(t('Deleted')), route())), { icon: 'trash', danger: true }],
      ]))),
    empty('apps', t('No apps registered'), t('Apps appear here when someone registers one or a marketplace app registers itself.')));
  return h('div', {}, pageHead(t('Apps'), t('What workspaces on this server can install, and every app registered here.')), market,
    section(t('Registered apps'), t('Every OAuth app registered on this server. Any account can register one; suspend or delete the ones that should not run here.'), null,
      h('div', { class: 'toolbar' }, searchBox(SERVER.appQuery, t('name or client id'), q => { SERVER.appQuery = q; })), list));
};

const levelName = l => ({ SERVER: t('server app'), WORKSPACE: t('workspace app'), GLOBAL: t('marketplace') })[l] || t('developer app');

function addByManifest(title, text, path) {
  const url = h('input', { type: 'url', required: true, placeholder: 'https://apps.example.com/app/manifest.json' });
  return openDialog({ title, text, body: field(t('Manifest URL'), url, t('The app\'s manifest, served over https by the app itself.')), submit: t('Add'),
    ready: () => url.focus(), onSubmit: () => api('POST', path, { manifestUrl: url.value.trim() }) })
    .then(ok => ok && (toast(t('Added')), route()));
}

function appCard(e, action) {
  const m = e.manifest || {};
  const name = m.name || e.app?.name;
  return h('article', { class: 'app-card' + (e.featured ? ' featured' : '') },
    h('header', {}, avatar(name, m.id || e.app?.id, 'lg'), h('div', {}, h('h3', {}, name),
      h('div', { class: 'by' }, m.publisher?.name ? t('by {publisher}', { publisher: m.publisher.name }) : levelName(e.level || e.app?.level)))),
    h('p', {}, m.description || e.app?.description || ''),
    h('footer', {}, h('span', { class: 'badges' }, e.verified && badge(t('verified'), 'ok'), e.featured && badge(t('featured'), 'accent'),
      e.offered && badge(t('offered'), 'accent'), badge(levelName(e.level || e.app?.level))), action));
}

/** Server admins: the global marketplace and what this server offers to its workspaces (docs/marketplace.md). */
async function marketplaceSection() {
  const r = await api('GET', '/v1/admin/marketplace');
  const entries = r.entries || [];
  return section(t('Marketplace'), t('Apps offered on this server can be installed by any workspace admin. Global apps come from the marketplace index; you can also offer any app by its manifest URL.'),
    h('button', { class: 'btn', onclick: () => addByManifest(t('Offer an app by its manifest URL'), t('Every workspace admin on this server will be able to install it.'), '/v1/admin/catalog') }, icon('plus'), t('Add by manifest URL')),
    entries.length ? h('div', { class: 'catalog' }, entries.map(e => appCard(e, e.offered
      ? h('button', { class: 'btn sm', onclick: act(() => api('DELETE', `/v1/admin/catalog/${e.app.id}`), t('Withdrawn')) }, t('Withdraw'))
      : h('button', { class: 'btn sm primary', onclick: act(() => api('POST', '/v1/admin/catalog', e.manifestUrl ? { manifestUrl: e.manifestUrl } : { appId: e.app.id }), t('Offered on this server')) }, t('Offer')))))
      : h('div', { class: 'table-wrap' }, empty('store', t('The marketplace is empty'), t('The marketplace index is empty or not configured (ORBITS_MARKETPLACE_URL).'))));
}

function userRow(u) {
  const self = u.user.id === me.user.id;
  const admin = (u.scopes || []).includes('server:admin');
  const setPassword = () => {
    const password = h('input', { type: 'password', minLength: 8, required: true, autocomplete: 'new-password' });
    openDialog({ title: t('Set password for @{handle}', { handle: u.user.handle }), text: t('Their devices are signed out.'),
      body: field(t('New password'), password, t('At least 8 characters.')), submit: t('Set password'), ready: () => password.focus(),
      onSubmit: () => api('PUT', `/v1/users/${u.user.id}/password`, { password: password.value }) }).then(ok => ok && toast(t('Password changed')));
  };
  return h('tr', {},
    h('td', {}, who(u.user)),
    h('td', {}, u.email ? h('div', {}, u.email, h('div', { class: 'sub' }, u.emailVerified ? t('verified') : t('unverified'))) : h('span', { class: 'muted' }, '—')),
    h('td', {}, h('span', { class: 'badges' }, admin && badge(t('server admin'), 'accent'), u.suspendedAt && badge(t('suspended'), 'danger'), !admin && !u.suspendedAt && h('span', { class: 'muted' }, t('member')))),
    h('td', { class: 'right num' }, count(u.workspaceCount)), h('td', { class: 'nowrap' }, ago(u.lastSeenAt)), h('td', { class: 'nowrap' }, day(u.createdAt)),
    h('td', { class: 'actions' }, menu([
      !u.user.isBot && [t('Set password'), setPassword, { icon: 'key' }],
      !self && !u.user.isBot && [admin ? t('Remove server admin') : t('Make server admin'),
        act(() => api('PUT', `/v1/users/${u.user.id}/scopes`, { scopes: admin ? [] : ['server:admin'] }), t('Saved')), { icon: 'shield' }],
      !self && (u.suspendedAt ? [t('Unsuspend'), act(() => api('PUT', `/v1/admin/users/${u.user.id}/suspension`, { suspended: false }), t('Unsuspended')), { icon: 'ban' }]
        : [t('Suspend'), () => confirmAction({ title: t('Suspend @{handle}?', { handle: u.user.handle }), text: t('They are signed out everywhere and cannot sign in until you lift this.'),
          submit: t('Suspend'), onSubmit: () => api('PUT', `/v1/admin/users/${u.user.id}/suspension`, { suspended: true }) }).then(ok => ok && (toast(t('Suspended')), route())), { icon: 'ban' }]),
      !self && '-',
      !self && !u.user.isAgent && [t('Delete'), () => confirmByName({ title: t('Delete @{handle}?', { handle: u.user.handle }), text: t('Their messages stay as "Deleted user". This cannot be undone.'),
        name: u.user.handle, submit: t('Delete'), onSubmit: () => api('DELETE', `/v1/admin/users/${u.user.id}`) }).then(ok => ok && (toast(t('Deleted')), route())), { icon: 'trash', danger: true }],
    ])));
}

// ---- workspace (workspace scopes, or server:admin)

async function workspaceView(wsId, tab) {
  if (!workspaceNames.has(wsId) && isServerAdmin()) {
    for (let after = '0'; ;) { // a deep link: find the name
      const r = await api('GET', `/v1/admin/workspaces?limit=500&after_id=${after}`);
      (r.workspaces || []).forEach(w => workspaceNames.set(w.id, w.name));
      after = r.nextAfterId || '0';
      if (after === '0' || workspaceNames.has(wsId)) break;
    }
  }
  const tabs = [['members', t('Members'), true], ['invites', t('Invites'), can(wsId, 'members:invite')], ['bots', t('Bots'), true],
    ['agents', t('Agents'), can(wsId, 'workspace:admin')], ['apps', t('Apps'), true], ['settings', t('Settings'), can(wsId, 'workspace:admin')]].filter(x => x[2]);
  if (!tabs.some(x => x[0] === tab)) tab = 'members';
  const name = workspaceNames.get(wsId) || t('Workspace {id}', { id: wsId });
  const label = tabs.find(x => x[0] === tab)[1];
  crumbs(isServerAdmin() ? [t('Workspaces'), '#/server/workspaces'] : t('Your workspaces'), [name, `#/ws/${wsId}/members`], label);
  const { head, body } = await WORKSPACE[tab](wsId, name);
  return h('div', {},
    pageHead(name, t('Workspace'), head, avatar(name, wsId, 'lg')),
    h('div', { class: 'tabs', role: 'tablist' }, tabs.map(([id, text]) => h('a', { href: `#/ws/${wsId}/${id}`, class: id === tab ? 'active' : '', role: 'tab', 'aria-selected': String(id === tab) }, text))),
    body);
}

// Keys are sealed for one runner, agent and endpoint. The API never receives the cleartext.
async function sealCredential(runner, purpose, handle, url, value) {
  if (!crypto.subtle || !url) throw new Error(t('Use HTTPS and enter an endpoint before saving a token.'));
  const key = await crypto.subtle.importKey('spki', Uint8Array.from(atob(runner.publicKey), c => c.charCodeAt(0)), { name: 'RSA-OAEP', hash: 'SHA-256' }, false, ['encrypt']);
  const utf8 = s => new TextEncoder().encode(s);
  const label = utf8(`orbits-agent-v1:${purpose}:${handle}:${url}`);
  const sealed = await crypto.subtle.encrypt({ name: 'RSA-OAEP', label }, key, utf8(value));
  return btoa(String.fromCharCode(...new Uint8Array(sealed)));
}

function agentAutomation(s, channels, input) {
  const check = checked => h('input', { type: 'checkbox', checked });
  const number = (value, min, max) => h('input', { type: 'number', required: true, value, min, max });
  const toggle = (label, box, fields, control) => {
    const update = () => { fields.hidden = control.disabled = !box.checked; };
    box.onchange = update;
    update();
    return h('div', {}, h('label', { class: 'check' }, box, label), fields);
  };
  const main = check(s.replyInChannel);
  const gap = number(s.replyIntervalSeconds || 0, 0, 86400);
  const proactive = check(s.proactiveIntervalMinutes > 0);
  const interval = number(s.proactiveIntervalMinutes || 30, 1, 1440);
  const selected = h('div', { class: 'scope-list agent-channels' }, channels.map(c => h('label', {},
    h('input', { type: 'checkbox', value: c.id, checked: s.proactiveChannelIds?.includes(c.id) }), ` #${c.name}`)));
  const behavior = h('details', { class: 'agent-options', open: main.checked || proactive.checked },
    h('summary', {}, t('Channel replies and participation')),
    toggle(t('Reply in the main timeline instead of starting a thread'), main,
      input(t('Minimum gap between mention replies (seconds)'), gap, t('0 answers every mention. Existing threads stay in their thread.')), gap),
    toggle(t('Participate without a mention'), proactive, h('div', { class: 'field' },
      input(t('Minimum interval per channel (minutes)'), interval,
        t('The agent joins these channels and may send recent messages to the model even when it stays silent. Provider charges may apply.')), selected), interval));

  const rows = h('div', {});
  function addSchedule(rule = {}, follow = !!rule.afterSilenceMinutes) {
    const enabled = check(!rule.paused);
    const target = h('select', { required: true }, h('option', { value: '' }, '—'),
      h('option', { value: 'dm', selected: !!rule.dmHandle }, t('Direct message')),
      channels.map(c => h('option', { value: c.id, selected: c.id === rule.channelId }, `#${c.name}`)));
    const recipient = h('input', { required: true, value: rule.dmHandle || '', pattern: '[a-z0-9_.\\-]{2,32}',
      title: t('Use 2–32 characters: a–z, 0–9, dot, underscore or hyphen. Omit @.') });
    const recipientField = input(t('Member handle without @'), recipient);
    target.onchange = () => { recipientField.hidden = recipient.disabled = target.value !== 'dm'; };
    target.onchange();
    const first = h('input', { type: 'datetime-local', required: true });
    const original = Number(rule.startAt);
    if (original) first.value = new Date(original - new Date(original).getTimezoneOffset() * 60000).toISOString().slice(0, 16);
    const initial = first.value;
    const minutes = follow ? number(rule.afterSilenceMinutes || 60, 1, 10080) : number(rule.repeatMinutes || 0, 0, 10080);
    const prompt = h('textarea', { rows: 2, required: true, maxLength: 2048, value: rule.prompt || '' });
    const row = h('div', { class: 'agent-schedule' },
      h('div', { class: 'row' }, h('label', { class: 'check' }, enabled, follow ? t('Follow-up enabled') : t('Schedule enabled')),
        h('button', { type: 'button', class: 'btn sm danger', onclick: () => row.remove() }, t('Delete'))),
      h('div', { class: 'row' }, input(t('Destination'), target), recipientField),
      follow ? input(t('Minutes of silence'), minutes, t('Once after a reply. Any new activity cancels it.')) :
        h('div', { class: 'row' }, input(t('First send'), first, Intl.DateTimeFormat().resolvedOptions().timeZone),
          input(t('Repeat every (minutes)'), minutes, t('0 for once, 15–10080 to repeat.'))),
      input(t('Message instructions'), prompt));
    row.read = () => {
      const n = minutes.valueAsNumber;
      if (!follow && n > 0 && n < 15) throw new Error(t('0 for once, 15–10080 to repeat.'));
      const time = follow ? { afterSilenceMinutes: n } : {
        startAt: first.value === initial ? rule.startAt : String(new Date(first.value).getTime()), repeatMinutes: n };
      const destination = target.value === 'dm' ? { dmHandle: recipient.value,
        dmUserId: recipient.value === rule.dmHandle ? rule.dmUserId : undefined } : { channelId: target.value };
      return { ...time, ...destination, prompt: prompt.value, paused: !enabled.checked };
    };
    rows.append(row);
  }
  for (const rule of s.schedules || []) addSchedule(rule);
  const schedules = h('details', { class: 'agent-options', open: !!rows.children.length },
    h('summary', {}, t('Proactive DMs, channel posts and follow-ups')),
    h('p', { class: 'muted small' }, t('Choose an allowed channel or a member. The agent joins selected channels. One schedule and one follow-up per destination, up to 10 rules.')),
    rows, h('div', { class: 'row' }, h('button', { class: 'btn sm', type: 'button', onclick: () => addSchedule() }, t('Add schedule')),
      h('button', { class: 'btn sm', type: 'button', onclick: () => addSchedule({}, true) }, t('Add follow-up'))));
  return { fields: [behavior, schedules], read(allowed, allowDms) {
    const proactiveChannelIds = proactive.checked ? [...selected.querySelectorAll('input:checked')].map(c => c.value) : [];
    if (proactive.checked && !proactiveChannelIds.length) throw new Error(t('Select a channel for participation.'));
    const schedules = [...rows.children].map(row => row.read());
    const ids = [...proactiveChannelIds, ...schedules.filter(r => !r.paused && r.channelId).map(r => r.channelId)];
    if ((allowed && ids.some(id => !allowed.includes(id))) || (!allowDms && schedules.some(r => r.dmHandle)))
      throw new Error(t('Allow the selected channels or direct messages first.'));
    return { replyInChannel: main.checked, replyIntervalSeconds: main.checked ? gap.valueAsNumber : 0,
      proactiveChannelIds, proactiveIntervalMinutes: proactive.checked ? interval.valueAsNumber : 0, schedules };
  } };
}

function builtinLabels() {
  return new Map([
    ['calculator', t('Arithmetic and percentages')], ['datetime', t('Dates and time zones')],
    ['unit_convert', t('Unit conversion')], ['data_analysis', t('CSV and JSON statistics')],
    ['python', t('Isolated Python without network or files')], ['read_url', t('Read public HTTPS links in the current question')],
    ['web_search', t('Web search via SearXNG')],
  ]);
}

function hostedSearch(catalog, spec) {
  if (!spec.modelUrl) return catalog?.hostedDefault;
  return catalog?.hostedOpenai && URL.canParse(spec.modelUrl) && new URL(spec.modelUrl).href.replace(/\/$/, '') === 'https://api.openai.com/v1';
}

function localTools(catalog, agent) {
  const defaults = catalog?.grants?.[agent?.user.id]?.enabled || [];
  const allowed = new Set([...defaults, ...(catalog?.managed || [])]);
  const chosen = agent?.spec.builtins;
  const enabled = chosen ? chosen.enabled || [] : defaults;
  return { defaults, allowed, enabled };
}

function builtinControls(runner, agent, modelUrl) {
  const catalog = runner.catalog;
  const { defaults, allowed, enabled } = localTools(catalog, agent);
  const labels = builtinLabels();
  const installed = catalog ? catalog.installed || [] : [...labels.keys()].filter(n => n !== 'web_search');
  const inherit = h('input', { type: 'checkbox', checked: !agent?.spec.builtins });
  const list = h('div', { class: 'scope-list tool-list' });
  for (const name of new Set([...installed, ...enabled])) {
    const blocked = catalog && !allowed.has(name);
    const box = h('input', { type: 'checkbox', value: name, checked: enabled.includes(name), 'aria-label': name });
    let chosen = box.checked;
    box.onchange = () => { chosen = box.checked; };
    const update = () => {
      box.checked = inherit.checked ? defaults.includes(name) : chosen;
      box.disabled = inherit.checked || (blocked && !box.checked);
    };
    inherit.addEventListener('change', update);
    update();
    list.append(h('label', {}, box, h('span', {}, h('code', {}, name),
      h('span', { class: 'desc' }, labels.get(name) || t('Custom tool')),
      name === 'web_search' && h('span', { class: 'desc' }, t('Search terms may be sent to external search engines.'))),
      blocked ? badge(t('Not granted')) : catalog && !catalog.ready?.includes(name) && badge(t('Setup required'), 'warn')));
  }
  const search = list.querySelector('[value="web_search"]')?.closest('label');
  const hostedHint = h('p', { class: 'muted small' }, t('For this model, manage OpenAI search in Tool management.'));
  const updateSearch = () => {
    const hosted = hostedSearch(catalog, modelUrl ? { modelUrl: modelUrl.value.trim() } : agent.spec);
    if (search) search.hidden = !!hosted;
    hostedHint.hidden = !modelUrl || !hosted;
  };
  if (modelUrl) modelUrl.oninput = updateSearch;
  updateSearch();
  const fields = h('div', {}, agent && h('code', {}, t('Agent ID: {id}', { id: agent.user.id })),
    h('p', { class: 'muted small' }, t('Only tools granted locally for this agent can run. No grants by default. Direct questions only. Results go to the model.')),
    hostedHint, h('label', { class: 'check' }, inherit, ' ', t('Use runner defaults')), list);
  return { fields, read: () => inherit.checked ? undefined : { enabled: [...list.querySelectorAll('input:checked')].map(c => c.value) } };
}

function externalTools(catalog, spec) {
  const tools = new Map();
  if (hostedSearch(catalog, spec)) tools.set('web_search', 'OpenAI');
  if (Object.keys(spec.skills || {}).length) tools.set('load_skill', t('Markdown skills'));
  for (const name of spec.tools || []) tools.set(name, 'MCP');
  for (const tool of spec.restTools || []) tools.set(tool.name, 'REST');
  return tools;
}

function toolAccess(url, runner, agent) {
  const { user, spec, revision } = agent;
  const local = builtinControls(runner, agent);
  const disabled = new Set(spec.disabledTools);
  const external = externalTools(runner.catalog, spec);
  const switches = h('div', { class: 'scope-list tool-list' }, [...external].map(([name, source]) =>
    h('label', {}, h('input', { type: 'checkbox', 'aria-label': `${source}: ${name}`, checked: !disabled.has(name),
      onchange: e => e.target.checked ? disabled.delete(name) : disabled.add(name) }), h('code', {}, name), badge(source))));
  return openDialog({ title: `${t('Tool access')} · @${user.handle}`, text: runner.name, submit: t('Save'), wide: true,
    body: [h('h3', {}, t('Built-in tools')), local.fields,
      external.size > 0 && h('div', { class: 'field' }, h('h3', {}, t('Configured tools')),
        h('p', { class: 'muted small' }, t('Turn off access without deleting settings or tokens. On hosted search models, only the OpenAI switch controls search.')), switches)],
    onSubmit: () => api('PUT', `${url}/${user.id}/tools`, { revision, builtins: local.read(), disabledTools: [...disabled] }) });
}

function toolPanel(url, runner, agents, disabled) {
  const c = runner.catalog;
  const summary = h('summary', {}, runner.name, ' ', Date.now() - Number(runner.lastSeen) < 60000 ? badge(t('Online'), 'ok') : badge(t('Offline')));
  const panel = h('details', { class: 'panel tool-panel', open: true }, summary);
  if (!c) {
    panel.append(p(t('No inventory reported. Update the runner, wait for sync and refresh.')));
    return panel;
  }
  const labels = builtinLabels();
  const rows = [];
  const row = (name, source, assigned, ready = true) => rows.push(h('li', {},
    h('div', {}, h('code', {}, name), h('span', { class: 'desc' }, source)),
    h('div', { class: 'badges' }, !ready && badge(t('Setup required'), 'warn'),
      assigned.length ? assigned.map(a => badge('@' + a.user.handle + (a.spec.paused ? ' · ' + t('Paused') : ''), a.spec.paused ? '' : 'accent')) : '—')));
  for (const name of c.installed || []) {
    const assigned = agents.filter(a => {
      const local = localTools(c, a);
      return local.allowed.has(name) && local.enabled.includes(name) && !(name === 'web_search' && hostedSearch(c, a.spec));
    });
    row(name, labels.get(name) || t('Custom tool'), assigned, !!c.ready?.includes(name));
  }
  const sources = new Map([['MCP', new Set(c.mcp)], ['REST', new Set()], [t('Markdown skills'), new Set(['load_skill'])], ['OpenAI', new Set()]]);
  if (c.hostedOpenai || c.hostedDefault) sources.get('OpenAI').add('web_search');
  const configured = agents.map(a => externalTools(c, a.spec));
  for (const tools of configured) for (const [name, source] of tools) sources.get(source).add(name);
  for (const [source, names] of sources) for (const name of names) {
    const assigned = agents.filter((a, i) => configured[i].get(name) === source && !a.spec.disabledTools?.includes(name));
    row(name, source, assigned, source !== 'MCP' || !!c.mcp?.includes(name));
  }
  if (agents.length) panel.append(h('div', { class: 'tool-actions' }, h('b', {}, t('Tool access')),
    agents.map(a => h('button', { class: 'btn sm', disabled, onclick: act(async () => !!await toolAccess(url, runner, a), t('Saved')) }, '@' + a.user.handle))));
  panel.append(h('ul', { class: 'tool-inventory scope-list' }, rows), h('p', { class: 'muted small' },
    t('Last reported settings, not a connection test. MCP names are allowlisted. REST destinations: {n}. Add named tools in Manage.', { n: c.restEndpoints || 0 })));
  return panel;
}

function personalAgents(base, runners, grants, agents, full) {
  const url = `${base}/personal-agent-grants`;
  const available = runners.filter(r => r.catalog?.personalAgents);
  const grant = act(async () => {
    const handle = h('input', { required: true, pattern: '[a-z0-9_.\\-]{2,32}', autocomplete: 'off' });
    const runner = h('select', { required: true }, available.map(r => h('option', { value: r.id }, r.name)));
    const model = h('input', { required: true, maxLength: 256 });
    const address = h('input', { type: 'url', maxLength: 2048, placeholder: 'https://…' });
    const input = (label, control, hint) => { control.setAttribute('aria-label', label); return field(label, control, hint); };
    return !!await openDialog({ title: t('Approve personal agent'), submit: t('Approve'), body: [
      input(t('Member handle without @'), handle), input(t('Runner'), runner), input(t('Model ID'), model),
      input(t('Model base URL'), address, t('Leave blank for the runner default or enter an approved URL without /chat/completions.')),
      h('p', { class: 'muted' }, t('Uses the runner’s local credentials. Scheduled and background tasks may incur model charges. No tools or channel access.'))],
      onSubmit: () => api('POST', url, { handle: handle.value, runnerId: runner.value, model: model.value.trim(), modelUrl: address.value.trim() }) });
  });
  return section(t('Personal agents'), t('Reserve one of ten seats per member. Only the owner can chat with their agent. Removal also revokes permission to create another.'),
    h('button', { class: 'btn', disabled: full || !available.length, onclick: grant }, t('Approve personal agent')),
    !available.length && h('p', { class: 'muted' }, t('Pair or update a runner to approve personal agents.')),
    grants.length > 0 && table([t('Owner'), t('Personal agent'), t('Runner'), t('Model ID'), ''], grants.map(g => {
      const agent = agents.find(a => a.ownerId === g.ownerId);
      const remove = act(() => confirmByName({ title: t('Revoke access for @{handle}?', { handle: g.handle }), name: g.handle,
        text: t('The personal agent and its tasks will be removed. Previous messages stay.'), submit: t('Remove'),
        onSubmit: () => api('DELETE', `${url}/${g.ownerId}`) }));
      return h('tr', {}, h('td', {}, `@${g.handle}`), h('td', {}, agent ? who(agent.user, agent.spec.paused ? t('Paused') : '') : badge(t('Not created'))),
        h('td', {}, runners.find(r => r.id === g.runnerId)?.name || '—'), h('td', {}, g.model),
        h('td', { class: 'actions' }, h('button', { class: 'btn sm danger', onclick: remove }, t('Remove'))));
    })));
}

function editAgent(url, runners, channels, agent) {
  const s = agent?.spec || { allowDms: true };
  const handle = h('input', { required: true, pattern: '[a-z0-9_.\\-]{2,32}', value: s.handle || '', disabled: !!agent,
    title: t('Use 2–32 characters: a–z, 0–9, dot, underscore or hyphen. Omit @.') });
  const display = h('input', { value: s.displayName || '', maxLength: 80 });
  const runner = h('select', { required: true }, runners.map(r => h('option', { value: r.id, selected: r.id === s.runnerId }, r.name)));
  const model = h('input', { required: true, value: s.model || '', maxLength: 256 });
  const prompt = h('textarea', { rows: 5, maxLength: 16384, value: s.systemPrompt || '' });
  const peers = h('input', { value: (s.peers || []).join(', '), placeholder: 'scout, reviewer' });
  const tools = h('input', { value: (s.tools || []).join(', '), placeholder: 'search_docs' });
  const list = input => input.value.split(',').map(v => v.trim()).filter(Boolean);
  const all = h('input', { type: 'checkbox', checked: s.allChannels });
  const dms = h('input', { type: 'checkbox', checked: s.allowDms });
  const choices = h('div', { class: 'scope-list agent-channels', hidden: all.checked }, channels.map(c => h('label', {},
    h('input', { type: 'checkbox', value: c.id, checked: s.channelIds?.includes(c.id) }), ` #${c.name}`)));
  all.onchange = () => { choices.hidden = all.checked; };
  const input = (title, control, hint) => { control.setAttribute('aria-label', title); return field(title, control, hint); };
  const restPurpose = tool => `rest:${tool.name}:${tool.apiKeyHeader ? 'key' : 'bearer'}`;
  function endpoint(kind, title, tokenLabel, tool) {
    const old = tool ? tool.key : s[kind + 'Key'];
    const original = tool ? tool.url : s[kind + 'Url'];
    const address = h('input', { type: 'url', value: original || '', required: !!tool, maxLength: 2048, placeholder: 'https://…' });
    const secret = h('input', { type: 'password', autocomplete: 'new-password', maxLength: 318 });
    const clear = h('input', { type: 'checkbox' });
    return {
      address, fields: h('div', { class: 'row agent-endpoint' },
        input(title, address, kind === 'model' && t('Leave blank for the runner default or enter an approved URL without /chat/completions.')),
        input(tokenLabel, secret, old ? h('label', {}, clear, ' ', t('Clear saved token'), ' · ', t('Leave blank to keep the saved token.')) : t('Optional. Encrypted for the runner.'))),
      async read(purpose = kind) {
        const dest = address.value.trim();
        if (dest) {
          const url = new URL(dest);
          if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || /[?#]/.test(dest))
            throw new Error(t('Enter an HTTP(S) URL without credentials, query or fragment.'));
        }
        const changed = s.runnerId !== runner.value || dest !== original || (tool && purpose !== restPurpose(tool));
        if (old && changed && !clear.checked && !secret.value) throw new Error(t('Replace or clear saved tokens after changing a runner, endpoint, tool name or header.'));
        const key = secret.value ? await sealCredential(runners.find(r => r.id === runner.value), purpose, handle.value, dest, secret.value) : clear.checked ? undefined : old;
        return tool ? { url: dest, key } : { [kind + 'Url']: dest, [kind + 'Key']: key };
      },
    };
  }
  const automation = agentAutomation(s, channels, input);
  const provider = endpoint('model', t('Model base URL'), t('Model API token'));
  const mcp = endpoint('mcp', t('MCP endpoint'), t('MCP token'));
  const rest = h('div', {});
  function addRest(tool = {}) {
    const name = h('input', { required: true, pattern: '[A-Za-z0-9_\\-]{1,64}', value: tool.name || '', placeholder: 'lookup_issue' });
    const description = h('input', { required: true, maxLength: 512, value: tool.description || '' });
    const query = h('input', { value: (tool.query || []).join(', '), placeholder: 'project, issue_id' });
    const header = h('select', {}, h('option', { value: 'bearer' }, 'Authorization: Bearer'),
      h('option', { value: 'key', selected: tool.apiKeyHeader }, 'X-API-Key'));
    const api = endpoint('rest', t('GET endpoint'), t('REST API token'), tool);
    const row = h('div', { class: 'agent-schedule' },
      h('div', { class: 'row' }, input(t('Tool name'), name), input(t('Description'), description)), api.fields,
      h('div', { class: 'row' }, input(t('Required query parameters'), query), input(t('Authentication header'), header)),
      h('button', { type: 'button', class: 'btn sm danger', onclick: () => row.remove() }, t('Delete')));
    row.read = async () => {
      const definition = { name: name.value, description: description.value.trim(), query: list(query), apiKeyHeader: header.value === 'key' };
      return { ...definition, ...await api.read(restPurpose(definition)) };
    };
    rest.append(row);
  }
  for (const tool of s.restTools || []) addRest(tool);
  const builtinPanel = h('details', { class: 'agent-options', open: !!s.builtins }, h('summary', {}, t('Built-in tools')));
  let local;
  runner.onchange = () => {
    local?.fields.remove();
    local = builtinControls(runners.find(r => r.id === runner.value), agent, provider.address);
    builtinPanel.append(local.fields);
  };
  runner.onchange();
  const skills = h('div', {});
  function addSkill(name = '', text = '') {
    const title = h('input', { value: name, required: true, pattern: '[A-Za-z0-9_\\-]{1,64}', placeholder: 'code-review', 'aria-label': t('Skill name') });
    const body = h('textarea', { value: text, required: true, rows: 5, 'aria-label': 'SKILL.md' });
    const file = h('input', { type: 'file', accept: '.md,text/markdown', 'aria-label': 'SKILL.md' });
    file.onchange = async () => {
      const selected = file.files[0];
      if (!selected) return;
      try {
        if (selected.size > 48 * 1024) throw new Error(t('Agent settings must fit in 48 KiB.'));
        body.value = await selected.text();
      } catch (e) {
        file.value = '';
        if (file.isConnected) dialogError(e.message, file);
      }
    };
    const row = h('div', { class: 'field' }, h('div', { class: 'row agent-skill' }, title, file,
      h('button', { type: 'button', class: 'btn sm danger', onclick: () => row.remove() }, t('Delete'))), body);
    row.read = () => [title.value, body.value];
    skills.append(row);
  }
  Object.entries(s.skills || {}).forEach(([name, text]) => addSkill(name, text));
  return openDialog({ title: agent ? '@' + s.handle : t('New agent'), wide: true, submit: t('Save'),
    body: [h('div', { class: 'row' }, input(t('Handle'), handle), input(t('Display name'), display)),
      h('div', { class: 'row' }, input(t('Runner'), runner), input(t('Model ID'), model)), provider.fields,
      input(t('System prompt'), prompt), h('div', { class: 'field' }, h('div', { class: 'row' },
        h('label', {}, dms, ' ', t('Allow direct messages')), h('label', {}, all, ' ', t('Allow all unencrypted channels and groups'))), choices),
      automation.fields, input(t('Peer agents'), peers, t('Comma-separated handles without @. Both agents must allow each other.')),
      h('details', { class: 'agent-options', open: !!s.skills }, h('summary', {}, t('Markdown skills')), skills,
        h('button', { type: 'button', class: 'btn sm', onclick: () => addSkill() }, t('Add skill'))),
      builtinPanel,
      h('details', { class: 'agent-options', open: !!s.mcpUrl }, h('summary', {}, t('MCP tools')), mcp.fields, input(t('Allowed read-only tools'), tools)),
      h('details', { class: 'agent-options', open: !!rest.children.length }, h('summary', {}, t('REST API tools')),
        h('p', { class: 'muted small' }, t('Up to 8 read-only JSON tools. Match the URL and comma-separated query names approved by the runner. Keep secrets out of URLs. Results go to the model.')),
        rest, h('button', { type: 'button', class: 'btn sm', onclick: () => addRest() }, t('Add REST tool')))],
    onSubmit: async () => {
      const entries = [...skills.children].map(row => row.read());
      const files = Object.fromEntries(entries);
      if (Object.keys(files).length !== entries.length) throw new Error(t('Skill names must be unique.'));
      const channelIds = all.checked ? [] : [...choices.querySelectorAll('input:checked')].map(c => c.value);
      const body = { handle: handle.value, displayName: display.value, runnerId: runner.value, model: model.value.trim(), systemPrompt: prompt.value,
        ...automation.read(all.checked ? null : channelIds, dms.checked), ...await provider.read(), ...await mcp.read(),
        builtins: local.read(),
        restTools: await Promise.all([...rest.children].map(row => row.read())), skills: files, tools: list(tools), peers: list(peers),
        allowDms: dms.checked, allChannels: all.checked, channelIds, paused: !!s.paused };
      body.disabledTools = s.disabledTools?.filter(n => ['web_search', 'load_skill', ...body.tools, ...body.restTools.map(r => r.name)].includes(n));
      return api(agent ? 'PUT' : 'POST', agent ? `${url}/${agent.user.id}` : url, body);
    } });
}

function runnerGuide(open) {
  const step = (title, ...body) => h('li', { class: 'step' }, h('div', {}, h('h3', {}, rich(title)), ...body));
  return h('details', { class: 'panel runner-guide', open }, h('summary', {}, t('Runner setup guide (Docker Compose)')),
    h('ol', { class: 'steps' },
      step(t('Build the runner on your own host'),
        p(t('Use a trusted Linux host with Git, Docker and Compose v2 or later. The runner connects out to Orbits (HTTPS/WSS) and the model (HTTPS). It needs no inbound port or GPU.')),
        codeBlock(`docker compose version &&
git clone --depth 1 https://github.com/orbits-chat/orbits-ai-runtime.git orbits-office &&
cd orbits-office &&
docker build --target runner -t orbits-ai-runtime:office . &&
(umask 077 && mkdir config && touch .env config/model.token config/runner.code)`),
        p(t('This builds locally without a GHCR login. Run the remaining commands in `orbits-office`. Use a distinct directory name and image tag for each runner.'))),
      step(t('Configure the model in `.env`'),
        p(t('Paste this into `.env` with a text editor. Check that `ORBITS_URL` is the HTTPS server address without `/admin/`. Replace `LLM_BASE_URL` with your OpenAI-compatible streaming API base, without `/chat/completions`. Inside Docker, `localhost` means the runner itself.')),
        codeBlock(`RUNTIME_IMAGE=orbits-ai-runtime:office
ORBITS_URL=${location.protocol === 'https:' ? origin : 'https://chat.example.com'}
RUNNER_MODE=paired
RUNNER_CODE_FILE=/config/runner.code
LLM_BASE_URL=https://model.example.com/v1
LLM_API_KEY_FILE=/config/model.token`),
        p(t('For OpenAI, the base URL is `https://api.openai.com/v1`. To exclude older messages, set `HISTORY_SINCE` in `.env` to the UTC start time (`YYYY-MM-DDTHH:mm:ssZ`) before connecting.')),
        p(t('Save only the provider key in `config/model.token`. Omit `LLM_API_KEY_FILE` for a keyless model or a per-agent token. Container UID 1000 needs read access to both files in `config/`. Keep secrets out of shell commands, prompts and Git.'))),
      step(t('Pair and start the runner'),
        p(t('Choose Add runner above, give it a unique name and select Create. Save the single-use code alone in `config/runner.code` and start within 10 minutes. Do not set a bot token or `AGENTS_FILE`.')),
        codeBlock('docker compose up -d --pull never runner &&\ndocker compose logs -f runner')),
      step(t('Confirm pairing and remove the code'),
        p(t('Wait for `Paired.` in the log. Press `Ctrl+C` to stop following the log, remove the `RUNNER_CODE_FILE` line from `.env` and delete `config/runner.code`. Recreate the container without the code:')),
        codeBlock('docker compose up -d --pull never --force-recreate runner'),
        p(t('Select Refresh. Online means the runner contacted Orbits recently, not that the model has answered.'))),
      step(t('Test your first agent'),
        p(t('Choose New agent, select this runner, enter a handle without `@` and the exact model ID from your provider. Leave the model URL and token blank for the default. To save a per-agent token, enter its approved base URL and token on a trusted HTTPS console.')),
        p(t('Enable direct messages and save. Settings sync every 15 seconds. Look for `connected as @…`, then send a non-sensitive DM or mention the agent from autocomplete in an allowed channel. Agents cannot use end-to-end encrypted chats. The model may receive conversation history and charge for requests.')),
        codeBlock('docker compose logs --tail 50 runner'))),
    h('details', { class: 'agent-options' }, h('summary', {}, t('Use multiple model endpoints on one runner')),
      p(t('Update the runner first. Keep `LLM_BASE_URL` and its key as the default. Add this line to `.env`:')),
      codeBlock('LLM_ENDPOINTS_FILE=/config/llm-endpoints.json'),
      p(t('List only additional base URLs in `config/llm-endpoints.json`. Replace this example:')),
      codeBlock('[{"url":"https://second.example.com/v1"}]'),
      p(t('Extra endpoints do not inherit the default key or web search. For a key, add `"tokenEnv":"OTHER_MODEL_KEY"` to the entry and set `OTHER_MODEL_KEY_FILE=/config/other-model.token` in `.env`. Never paste a key into JSON.')),
      p(t('For HTTP on a trusted private network only, add `"allowHttp":true` to that entry. Messages and tokens travel unencrypted to that model.')),
      p(t('Recreate the runner as in step 4. In New agent, select the same runner and enter the approved Model base URL and Model ID. Unlisted URLs will not connect. When agents collaborate, both providers may receive conversation history.'))),
    h('details', { class: 'agent-options' }, h('summary', {}, t('Set up tool access and web search')),
      p(t('Update the server and runner. In `.env`, list only tools that admins may grant explicitly. Keep existing entries and append `:compose.search.yaml` to `COMPOSE_FILE` for SearXNG. Example without a sandbox:')),
      codeBlock('MANAGED_BUILTINS=web_search\nCOMPOSE_FILE=compose.yaml:compose.search.yaml'),
      p(t('Run `docker compose up -d --wait`, then refresh Tool management. Select an agent, uncheck Use runner defaults, select `web_search` and save. Keep `BUILTIN_TOOLS_FILE` for per-agent defaults.')),
      p(t('Ask a non-sensitive question in a DM. Queries can reach external search engines. SearXNG does not read result pages. On models using OpenAI hosted search, use the OpenAI switch instead.'))),
    h('details', { class: 'agent-options' }, h('summary', {}, t('Advanced: add a Python tool')),
      p(t('Only the operator can add reviewed code. Define a pure function in `sandbox/worker.py` before the main block. Add `double_value` to the function tuple in `tools`.')),
      codeBlock('def double_value(value):\n    if type(value) is not int or abs(value) > 1000000:\n        raise ValueError()\n    return value * 2'),
      p(t('Add this entry to `definitions` in `src/builtins.mjs`. Match the function name and arguments. Never run Python inside the runner or accept code from the console.')),
      codeBlock("double_value: ['Double a small integer.', { value: { type: 'integer' } }],"),
      p(t('Build both images, set `RUNTIME_IMAGE` and `SANDBOX_IMAGE` to the new tags, include `compose.sandbox.yaml`, and add the name to `MANAGED_BUILTINS`. Test in isolation before granting access.')),
      codeBlock('docker build --target runner -t orbits-ai-runtime:custom . &&\ndocker build --target sandbox -t orbits-ai-runtime:sandbox-custom .'),
      h('a', { href: 'https://github.com/orbits-chat/orbits-ai-runtime#custom-python-tools', target: '_blank', rel: 'noopener noreferrer' }, t('Custom tool test guide'), ' ', icon('external'))),
    h('details', { class: 'agent-options' }, h('summary', {}, t('Restarting and troubleshooting')),
      p(t('Stop with `docker compose stop runner`. After a stop or host reboot, start again with `docker compose up -d --pull never runner`. No new code is needed. After editing local files, use the recreate command in step 4.')),
      p(t('Keep the same Compose project and its private `runner-state` volume. It contains the key and credentials in `/data/runner.json`. Never share the volume or run `docker compose down -v` to restart.')),
      p(t('Add runner unavailable? Ask a server admin to check Server → Overview → Allow external agent runners. Pending invitations count toward the three-runner limit. For an expired code, revoke only the pending invitation and repeat the pairing step.')),
      p(t('Offline? Check `docker compose ps -a`, logs, file permissions and outbound HTTPS/WSS. Online but no reply? Check the agent is not paused, the conversation is allowed and the model URL, ID and key are correct. A saved agent token overrides the local key.'))),
    h('a', { class: 'btn ghost sm', href: 'https://github.com/orbits-chat/orbits-ai-runtime#pair-with-workspace-admin', target: '_blank', rel: 'noopener noreferrer' }, 'orbits-ai-runtime', icon('external')));
}

const WORKSPACE = {
  async agents(wsId) {
    const base = `/v1/workspaces/${wsId}`;
    const url = `${base}/agents`;
    const [{ runners = [], agents: all = [], personalGrants = [], disabled, workspaceAgentEnabled, workspaceAgentAvailable }, { channels = [] }] =
      await Promise.all([api('GET', url), api('GET', `${base}/default-channels`)]);
    const paired = runners.filter(r => r.publicKey);
    const agents = all.filter(a => !a.ownerId);
    const full = disabled || agents.length + personalGrants.length >= 10;
    const add = act(async () => {
      const name = h('input', { required: true, maxLength: 80, 'aria-label': t('Runner'), placeholder: 'office-runner' });
      const invite = await openDialog({ title: t('Add runner'), body: field(t('Runner'), name,
        t('Build the image first. The pairing code expires 10 minutes after you select Create.')), submit: t('Create'),
        onSubmit: () => api('POST', `${base}/agent-runners`, { name: name.value }) });
      if (!invite) return false;
      await showSecret(invite.runner.name, [[t('Pairing code (valid for 10 minutes)') + ' → config/runner.code', invite.code]]);
    });
    const manage = a => act(async () => !!await editAgent(url, paired, channels, a));
    const runnerTable = runners.length > 0 && table([t('Runner'), t('Last seen'), ''], runners.map(r => h('tr', {},
      h('td', {}, r.name, ' ', !r.publicKey ? badge(t('Pairing')) : Date.now() - Number(r.lastSeen) < 60000 ? badge(t('Online'), 'ok') : badge(t('Offline'))),
      h('td', {}, r.publicKey ? ago(r.lastSeen) : [t('Expires'), ' ', when(r.expiresAt)]),
      h('td', { class: 'actions' }, h('button', { class: 'btn sm danger', onclick: act(() => confirmAction({ title: t('Revoke'),
        text: t('This disconnects the runner, pauses its agents and clears their saved tokens. Personal agents and their approvals are removed.'), submit: t('Revoke'),
        onSubmit: () => api('DELETE', `${base}/agent-runners/${r.id}`) })) }, t('Revoke'))))));
    const agentTable = table([t('Agents'), t('Runner'), t('Model ID'), ''], agents.map(a => h('tr', {},
      h('td', {}, who(a.user, a.spec.paused ? t('Paused') : '')), h('td', {}, runners.find(r => r.id === a.spec.runnerId)?.name || '—'), h('td', {}, a.spec.model),
      h('td', { class: 'actions' }, menu([
        !disabled && paired.length > 0 && [t('Manage'), manage(a)],
        !disabled && a.spec.runnerId && [a.spec.paused ? t('Resume') : t('Pause'), act(() => api('PUT', `${url}/${a.user.id}`, { ...a.spec, paused: !a.spec.paused }))],
        [t('Delete'), act(() => confirmByName({ title: t('Delete @{handle}?', { handle: a.user.handle }), name: a.user.handle,
          text: t('They lose access to its conversations. Their messages stay.'), submit: t('Delete'), onSubmit: () => api('DELETE', `${url}/${a.user.id}`) })), { danger: true }],
      ])))), empty('bot', t('Agents'), paired.length ? t('New agent') : t('Pair a runner on your own infrastructure first.')));
    return { head: h('button', { class: 'btn', onclick: () => route() }, t('Refresh')), body: [
      workspaceAgentAvailable && section(t('Workspace agent'), t('Answers questions in a private agent chat and picks highlights, using public channels and member profiles.'),
        h('a', { class: 'btn', href: `#/ws/${wsId}/settings` }, workspaceAgentEnabled ? t('Turned on') : t('Turned off'))),
      disabled && h('p', { class: 'secret-note' }, t('External runners are disabled on this server.')),
      section(t('Runners'), t('Models and tools run on your infrastructure.'), h('button', { class: 'btn', disabled: disabled || runners.length >= 3, onclick: add }, t('Add runner')),
        runnerTable, runnerGuide($('.runner-guide')?.open ?? !paired.length)),
      section(t('Agents'), t('Only allow conversations whose content can be sent to the configured model.'),
        h('button', { class: 'btn primary', disabled: full || !paired.length, onclick: manage() }, t('New agent')), agentTable),
      personalAgents(base, paired, personalGrants, all, full),
      paired.length > 0 && section(t('Tool management'), t('Choose an agent to change access. Each tool lists its assigned agents, including paused agents.'), null,
        paired.map(r => toolPanel(url, r, agents.filter(a => a.spec.runnerId === r.id), disabled)))] };
  },

  async members(wsId) {
    const list = await paged([t('Member'), t('Email'), t('Permissions'), t('Joined'), ''],
      async after => {
        const r = await api('GET', `/v1/workspaces/${wsId}/members?limit=100&after_id=${after}&query=${encodeURIComponent(WORKSPACE.query || '')}`);
        const items = r.members || [];
        return { items, next: items.length === 100 ? items[items.length - 1].user.id : '0' };
      }, m => memberRow(wsId, m), empty('users', t('No one matches'), t('Try a handle or part of a name.')));
    return { body: h('div', {}, h('div', { class: 'toolbar' }, searchBox(WORKSPACE.query, t('handle or name'), q => { WORKSPACE.query = q; })), list) };
  },

  async invites(wsId) {
    const r = await api('GET', `/v1/workspaces/${wsId}/invites`);
    const create = () => {
      const uses = h('input', { type: 'number', min: 0, value: 0 });
      const days = h('select', {}, [1, 7, 30].map(d => h('option', { value: d, selected: d === 7 }, d === 1 ? t('1 day') : t('{n} days', { n: d }))));
      openDialog({ title: t('Create invite'), text: t('Codes are shown once when created; only their hashes are stored.'),
        body: h('div', { class: 'row' }, field(t('Max uses'), uses, t('0 = unlimited')), field(t('Expires in'), days)), submit: t('Create invite'),
        onSubmit: () => api('POST', `/v1/workspaces/${wsId}/invites`, { maxUses: Number(uses.value) || 0, expiresInSeconds: Number(days.value) * 86400 }) })
        .then(invite => invite && showSecret(t('Invite code'), [[t('Give this code to the people you invite. They enter it at signup, or accept it when signed in.'), invite.code]]).then(route));
    };
    const rows = (r.invites || []).map(i => h('tr', {},
      h('td', { class: 'num' }, `${i.uses || 0} / ${i.maxUses ? i.maxUses : '∞'}`), h('td', { class: 'nowrap' }, when(i.expiresAt)), h('td', { class: 'nowrap' }, day(i.createdAt)),
      h('td', {}, t('user {id}', { id: i.createdBy })),
      h('td', { class: 'actions' }, h('button', { class: 'btn sm danger', onclick: () => confirmAction({ title: t('Revoke this invite?'), text: t('People who have not used the code yet can no longer join with it.'),
        submit: t('Revoke'), onSubmit: () => api('DELETE', `/v1/workspaces/${wsId}/invites/${encodeURIComponent(i.id)}`) }).then(ok => ok && (toast(t('Revoked')), route())) }, t('Revoke')))));
    return { head: h('button', { class: 'btn primary', onclick: create }, icon('plus'), t('Create invite')),
      body: table([t('Uses'), t('Expires'), t('Created'), t('By'), ''], rows,
        empty('mail', t('No active invites'), t('Create an invite code and give it to the people who should join.'), h('button', { class: 'btn', onclick: create }, t('Create invite')))) };
  },

  async bots(wsId) {
    const admin = can(wsId, 'workspace:admin');
    const create = () => {
      const handle = h('input', { required: true, pattern: '[a-z0-9_.-]{2,32}', autocomplete: 'off' });
      const display = h('input');
      const webhook = h('input', { type: 'url', placeholder: 'https://' });
      const scopes = scopeList(['channels:create']);
      openDialog({ title: t('New bot'), wide: true, submit: t('Create bot'),
        body: [h('div', { class: 'row' }, field(t('Handle'), handle), field(t('Display name'), display)), field(t('Webhook URL'), webhook, t('Optional. Events in its conversations are POSTed here.')),
          h('div', { class: 'field' }, h('div', { class: 'label' }, t('Permissions')), scopes)],
        ready: () => handle.focus(),
        onSubmit: () => api('POST', `/v1/workspaces/${wsId}/bots`, { handle: handle.value.trim(), displayName: display.value.trim(), scopes: scopes.value(), webhookUrl: webhook.value.trim() }) })
        .then(c => c && showSecret(t('@{handle} created', { handle: c.bot.user.handle }), [[t('Token (Bearer, or Auth.token on the WebSocket)'), c.token], [t('Webhook secret'), c.webhookSecret]]).then(route));
    };
    const list = await paged([t('Bot'), t('Permissions'), t('Webhook'), t('Created'), ''],
      async after => {
        const r = await api('GET', `/v1/workspaces/${wsId}/bots?limit=100&after_id=${after}`);
        return { items: r.bots || [], next: r.nextAfterId };
      },
      b => h('tr', {},
        h('td', {}, who(b.user, b.appId ? t('app') : null)), h('td', {}, scopeBadges(b.scopes)),
        h('td', {}, b.webhookUrl ? h('code', {}, b.webhookUrl) : h('span', { class: 'muted' }, '—')), h('td', { class: 'nowrap' }, day(b.createdAt)),
        h('td', { class: 'actions' }, admin && menu([
          [t('Webhook log'), () => showDeliveries(`/v1/workspaces/${wsId}/bots/${b.user.id}/webhook-deliveries`, '@' + b.user.handle).catch(fail), { icon: 'activity' }],
          !b.appId && [t('New token'), () => confirmAction({ title: t('New token for @{handle}?', { handle: b.user.handle }), text: t('The old token stops working.'), submit: t('New token'), danger: false,
            onSubmit: () => api('POST', `/v1/workspaces/${wsId}/bots/${b.user.id}/token`) })
            .then(c => c && showSecret(`@${b.user.handle}`, [[t('Token'), c.token], [t('Webhook secret'), c.webhookSecret]])), { icon: 'key' }],
          !b.appId && '-',
          !b.appId && [t('Delete'), () => confirmAction({ title: t('Delete the bot @{handle}?', { handle: b.user.handle }), text: t('Its token stops working. Its messages stay.'), submit: t('Delete'),
            onSubmit: () => api('DELETE', `/v1/workspaces/${wsId}/bots/${b.user.id}`) }).then(ok => ok && (toast(t('Deleted')), route())), { icon: 'trash', danger: true }],
        ]))),
      empty('bot', t('No bots yet'), t('Bots post messages and react to events through the API. Apps add their own bot when installed.'), admin && h('button', { class: 'btn', onclick: create }, t('New bot'))));
    return { head: admin && h('button', { class: 'btn primary', onclick: create }, icon('plus'), t('New bot')), body: list };
  },

  async apps(wsId) {
    const [r, catalog] = await Promise.all([api('GET', `/v1/workspaces/${wsId}/apps`), api('GET', `/v1/workspaces/${wsId}/catalog`)]);
    const installed = r.installations || [];
    const entries = (catalog.entries || []).filter(e => e.installed || e.installable);
    const admin = can(wsId, 'workspace:admin');
    return { body: h('div', {},
      section(t('App catalog'), t('Apps available or already installed in this workspace.'),
        admin && h('button', { class: 'btn', onclick: () => addByManifest(t('Add an app for this workspace only'), t('Only this workspace will see it. Server admins can offer apps to every workspace.'), `/v1/workspaces/${wsId}/catalog`) },
          icon('plus'), t('Add by manifest URL')),
        entries.length ? h('div', { class: 'catalog' }, entries.map(e => appCard(e, e.installed
          ? h('div', { class: 'actions-row' }, badge(t('App installed'), 'ok'), admin && e.settingsAvailable &&
            h('button', { class: 'btn sm', onclick: async ev => {
              const button = ev.currentTarget;
              button.disabled = true;
              try { location.assign((await api('POST', `/v1/workspaces/${wsId}/apps/${e.app.id}/settings`)).url); }
              catch (error) { fail(error); button.disabled = false; }
            } }, t('Open app settings'), icon('external')))
          : e.installUrl
            ? h('a', { class: 'btn sm primary', href: e.installUrl, target: '_blank', rel: 'noopener' }, t('Install'), icon('external'))
            : h('span', { class: 'muted small' }, t('Installed from the app\'s own page')))))
          : h('div', { class: 'table-wrap' }, empty('store', t('No apps to install yet'), t('No apps to install yet. Server admins offer apps under Server > Apps.')))),
      section(t('Installed apps'), t('Apps are installed through their OAuth consent screen. Each installation is a bot in this workspace.'), null,
        table([t('App'), t('Permissions'), t('Bot'), t('Installed'), ''], installed.map(i => h('tr', {},
          h('td', {}, h('div', { class: 'who' }, avatar(i.app.name, i.app.id, 'sq'), h('div', { class: 'names' }, h('b', {}, i.app.name), h('span', {}, i.app.description || '')))),
          h('td', {}, scopeBadges(i.scopes)), h('td', {}, who(i.bot)), h('td', { class: 'nowrap' }, day(i.createdAt)),
          h('td', { class: 'actions' }, admin && h('button', { class: 'btn sm danger', onclick: () => confirmAction({ title: t('Uninstall {app}?', { app: i.app.name }), text: t('Its token stops working.'),
            submit: t('Uninstall'), onSubmit: () => api('DELETE', `/v1/workspaces/${wsId}/apps/${i.app.id}`) }).then(ok => ok && (toast(t('Uninstalled')), route())) }, t('Uninstall'))))),
        empty('apps', t('No apps installed.'), t('Install one from the list above.'))))) };
  },

  async settings(wsId, name) {
    const defaultsUrl = `/v1/workspaces/${wsId}/default-channels`;
    const [policy, { channels = [] }] = await Promise.all([api('GET', `/v1/workspaces/${wsId}`), api('GET', defaultsUrl)]);
    const choices = h('div', { class: 'scope-list' }, channels.map(c => h('label', {},
      h('input', { type: 'checkbox', value: c.id, checked: !!c.autoJoin }), h('span', {}, '#' + c.name))));
    const f = workspaceFields(policy);
    const moderation = h('input', { type: 'checkbox', 'aria-label': t('Allow moderator deletion'),
      checked: !!policy.moderatorDeletionEnabled, disabled: !!policy.moderatorDeletionLocked });
    const agent = h('input', { type: 'checkbox', checked: !!policy.workspaceAgentEnabled });
    return { body: h('div', {},
      h('div', { class: 'split' }, h('div', {}, h('h3', {}, t('General')), h('p', {}, t('How the workspace appears to its members.'))),
        h('form', { class: 'panel', onsubmit: act(async () => {
          const body = await f.value();
          if (!moderation.disabled) body.moderatorDeletionEnabled = moderation.checked;
          const w = await api('PUT', `/v1/workspaces/${wsId}`, body);
          workspaceNames.set(wsId, w.name); await loadMe();
        }, t('Saved')) }, f.body,
          field(t('Allow moderator deletion'), moderation, policy.moderatorDeletionLocked
            ? t('This setting is controlled by the server.') : t('Moderators must give a reason visible to the conversation.')),
          h('div', { class: 'actions-row' }, h('button', { class: 'btn primary' }, t('Save'))))),
      h('div', { class: 'split' }, h('div', {}, h('h3', {}, t('Workspace agent')),
        h('p', {}, t('Answers questions in a private agent chat and picks highlights, using public channels and member profiles.'))),
        h('form', { class: 'panel', onsubmit: act(() => api('PUT', `/v1/workspaces/${wsId}`, { workspaceAgentEnabled: agent.checked }), t('Saved')) },
          h('label', {}, agent, ' ', t('Use the workspace agent')),
          h('p', { class: 'muted' }, t('If the server uses an external AI model, questions and excerpts from public channels are sent to it. Tell your members first. Messages from before you turn this on are never used.')),
          h('div', { class: 'actions-row' }, h('button', { class: 'btn primary' }, t('Save'))))),
      await reportNotifications(wsId),
      h('div', { class: 'split' }, h('div', {}, h('h3', {}, t('Default channels')),
        h('p', {}, t('New members automatically join the selected public channels and can read their history. Existing members are not affected.'))),
        channels.length ? h('form', { class: 'panel', onsubmit: act(() => api('PUT', defaultsUrl, {
          channelIds: [...choices.querySelectorAll('input:checked')].map(i => i.value),
        }), t('Saved')) }, choices, h('div', { class: 'actions-row' }, h('button', { class: 'btn primary' }, t('Save default channels'))))
          : h('p', { class: 'muted' }, t('No active, unencrypted public channels.'))),
      h('div', { class: 'split' }, h('div', {}, h('h3', {}, t('Danger zone')), h('p', {}, t('Actions here cannot be undone.'))),
        h('div', { class: 'panel danger-zone' }, h('h3', {}, t('Delete workspace')),
          h('p', { class: 'muted' }, t('Deletes every conversation, message, file, bot, app installation and invite in it. This cannot be undone.')),
          h('button', { class: 'btn danger', onclick: () => confirmByName({ title: t('Delete {name}?', { name }), text: t('Deletes every conversation, message, file, bot, app installation and invite in it. This cannot be undone.'),
            name, submit: t('Delete forever'), onSubmit: () => api('DELETE', `/v1/workspaces/${wsId}`, { confirmName: name }) })
            .then(async ok => { if (!ok) return; workspaceNames.delete(wsId); await loadMe(); toast(t('Workspace deleted')); location.hash = ''; }) }, t('Delete workspace'))))) };
  },
};

/** Name, description, photo, listing and joining: the fields of CreateWorkspace and UpdateWorkspace. */
function workspaceFields(ws = {}) {
  const name = h('input', { value: ws.name || '', required: true, maxLength: 80 });
  const description = h('textarea', { value: ws.description || '', rows: 3, maxLength: 500 });
  const photo = h('input', { type: 'file', accept: 'image/jpeg,image/png,image/webp' });
  const removePhoto = h('input', { type: 'checkbox' });
  const listed = h('input', { type: 'checkbox', checked: !!ws.listed });
  const openOption = h('option', { value: 'open', disabled: !ws.listed }, t('Anyone signed in to this server'));
  const join = h('select', {}, h('option', { value: 'invite' }, t('Invite only')), openOption);
  join.value = ws.openJoin ? 'open' : 'invite';
  listed.addEventListener('change', () => { openOption.disabled = !listed.checked; if (!listed.checked) join.value = 'invite'; });
  const body = [field(t('Name'), name), field(t('Description'), description),
    field(t('Workspace photo'), photo, ws.avatarJpeg && h('label', {}, removePhoto, ' ', t('Remove photo'))),
    h('div', { class: 'field' }, h('label', {}, listed, ' ', t('List on this server'))),
    field(t('Who can join?'), join, t('List the workspace to allow joining without an invite. Changing this setting does not remove existing members.'))];
  const value = async () => {
    const v = { name: name.value.trim(), description: description.value.trim(), listed: listed.checked, openJoin: listed.checked && join.value === 'open' };
    if (photo.files[0]) v.avatarJpeg = await jpegAvatar(photo.files[0]);
    else if (removePhoto.checked) v.avatarJpeg = '';
    return v;
  };
  return { body, name, value };
}

/** A square JPEG within the server's 16 KiB and 128 × 128 limits, base64 for the JSON body. */
async function jpegAvatar(file) {
  if (file.size > 10 * 1024 * 1024) throw new Error(t('Choose an image under 10 MB.'));
  const bmp = await createImageBitmap(file);
  const side = Math.min(bmp.width, bmp.height), c = new OffscreenCanvas(96, 96);
  c.getContext('2d').drawImage(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side, 0, 0, 96, 96);
  bmp.close();
  const blob = await c.convertToBlob({ type: 'image/jpeg', quality: 0.85 });
  if (blob.size > 16 * 1024) throw new Error(t('Could not prepare the workspace photo.'));
  return btoa(String.fromCharCode(...new Uint8Array(await blob.arrayBuffer())));
}

function memberRow(wsId, m) {
  const self = m.user.id === me.user.id;
  const scopes = m.scopes || [];
  const edit = () => {
    const list = scopeList(scopes);
    openDialog({ title: t('Permissions of @{handle}', { handle: m.user.handle }), text: t('What they may do in this workspace besides chatting.'), body: list, submit: t('Save'), wide: true,
      onSubmit: () => api('PUT', `/v1/workspaces/${wsId}/members/${m.user.id}/scopes`, { scopes: list.value() }) }).then(ok => ok && (toast(t('Saved')), route()));
  };
  const user = m.profile?.displayName ? { ...m.user, displayName: m.profile.displayName } : m.user;
  return h('tr', {},
    h('td', {}, who(user, m.profile?.title)), h('td', {}, m.email || h('span', { class: 'muted' }, '—')),
    h('td', {}, scopes.includes('workspace:admin') ? badge(t('admin'), 'accent') : scopeBadges(scopes)), h('td', { class: 'nowrap' }, day(m.joinedAt)),
    h('td', { class: 'actions' }, menu([
      can(wsId, 'workspace:admin') && !m.user.isBot && [t('Edit permissions'), edit, { icon: 'shield' }],
      can(wsId, 'members:remove') && !self && !m.user.isBot && [t('Remove from workspace'), () => confirmAction({ title: t('Remove @{handle} from this workspace?', { handle: m.user.handle }),
        text: t('They lose access to its conversations. Their messages stay.'), submit: t('Remove'),
        onSubmit: () => api('DELETE', `/v1/workspaces/${wsId}/members/${m.user.id}`) }).then(ok => ok && (toast(t('Removed')), route())), { icon: 'trash', danger: true }],
    ])));
}

async function showDeliveries(path, name) {
  const list = await paged([t('Time'), t('Result'), 'HTTP', { label: t('Attempts'), class: 'right' }, t('Error')],
    async before => {
      const r = await api('GET', `${path}?limit=50&before_id=${before}`);
      return { items: r.deliveries || [], next: r.nextBeforeId };
    },
    d => h('tr', {}, h('td', { class: 'nowrap' }, when(d.createdAt)), h('td', {}, badge(d.delivered ? t('delivered') : t('dropped'), d.delivered ? 'ok' : 'danger')),
      h('td', { class: 'num' }, d.httpStatus || '—'), h('td', { class: 'right num' }, d.attempts || 0), h('td', {}, d.error || '')),
    empty('activity', t('No deliveries in the last 7 days'), null));
  return openDialog({ title: t('Webhook deliveries of {name}', { name }), text: t('The last 7 days.'), body: list, wide: true });
}

// ---- developers: OAuth apps (app.proto), any account

// Built on use: translations load after this module runs.
const SCOPE_TEXT = () => ({
  'channels:create': t('create channels and groups'),
  'channels:manage': t('rename, archive and delete channels, remove members from them'),
  'members:invite': t('create invites to the workspace'),
  'members:remove': t('remove people from the workspace'),
  'messages:moderate': t('delete anyone\'s messages'),
  'workspace:admin': t('everything in the workspace, including bots and apps'),
});
const origin = location.origin;
const lines = text => text.split('\n').map(l => l.trim()).filter(Boolean);

async function myApps() { return (await api('GET', '/v1/apps')).apps || []; }

async function appsView() {
  crumbs(t('Developers'), t('My apps'));
  const apps = await myApps();
  const register = h('a', { class: 'btn primary', href: '#/apps/new' }, icon('plus'), t('Register an app'));
  return h('div', {},
    pageHead(t('My apps'), t('An app is an OAuth client. A workspace admin installs it, which creates its bot in that workspace and gives the app that bot\'s token. See the API reference for the flow.'), register),
    table([t('App'), t('Client id'), t('Scopes'), t('Created')], apps.map(a => h('tr', {},
      h('td', {}, h('a', { class: 'who', href: `#/apps/${a.id}/settings` }, avatar(a.name, a.id, 'sq'), h('div', { class: 'names' }, h('b', {}, a.name), h('span', {}, a.description || '')))),
      h('td', {}, h('span', { class: 'inline-copy' }, h('code', {}, a.clientId), copyButton(a.clientId))), h('td', {}, scopeBadges(a.scopes)), h('td', { class: 'nowrap' }, day(a.createdAt)))),
      empty('code', t('No apps yet'), t('Register an app to get a client id and secret, then build its install link.'), h('a', { class: 'btn', href: '#/apps/new' }, t('Register an app')))),
    h('p', { class: 'muted small' }, t('Building an app for many servers or the marketplace? It describes itself with a manifest instead:'), ' ',
      h('a', { href: '#/docs/guide/marketplace' }, t('Marketplace apps'))));
}

function appFields(app = {}) {
  const f = {
    name: h('input', { value: app.name || '', required: true, maxLength: 60 }),
    description: h('input', { value: app.description || '', maxLength: 500 }),
    redirects: h('textarea', { value: (app.redirectUris || []).join('\n'), rows: 3, required: true, placeholder: 'https://app.example.com/callback' }),
    webhook: h('input', { type: 'url', value: app.webhookUrl || '', placeholder: 'https://' }),
    scopes: scopeList(app.scopes || ['channels:create']),
  };
  f.body = [h('div', { class: 'row' }, field(t('Name'), f.name), field(t('Description'), f.description)),
    field(t('Redirect URIs'), f.redirects, t('One per line, matched exactly. https, or http://localhost for development.')),
    field(t('Webhook URL'), f.webhook, t('Optional. Events in its bot\'s conversations are POSTed here.')),
    h('div', { class: 'field' }, h('div', { class: 'label' }, t('Scopes')), h('div', { class: 'hint' }, t('What the app may ask for. Admins approve them at install.')), f.scopes)];
  return f;
}

function newAppView() {
  crumbs(t('Developers'), [t('My apps'), '#/apps'], t('Register an app'));
  const f = appFields();
  return h('div', {}, pageHead(t('Register an app'), t('You get a client id and secret for this server. Workspace admins install the app through its install link.')),
    h('form', { class: 'panel', onsubmit: async ev => {
      ev.preventDefault();
      try {
        const c = await api('POST', '/v1/apps', { name: f.name.value.trim(), description: f.description.value.trim(), redirectUris: lines(f.redirects.value),
          scopes: f.scopes.value(), webhookUrl: f.webhook.value.trim() });
        await showSecret(t('{app} registered', { app: c.app.name }), [[t('Client id'), c.app.clientId], [t('Client secret'), c.clientSecret], [t('Webhook secret'), c.webhookSecret]]);
        location.hash = `#/apps/${c.app.id}/install`;
      } catch (e) { fail(e); }
    } }, f.body, h('div', { class: 'actions-row' }, h('a', { class: 'btn', href: '#/apps' }, t('Cancel')), h('button', { class: 'btn primary' }, t('Register')))));
}

async function appView(appId, tab) {
  const app = (await myApps()).find(a => a.id === appId);
  if (!app) throw new Error(t('app not found'));
  const tabs = [['settings', t('Settings')], ['install', t('Install link')], ['installations', t('Installations')], ['webhook', t('Webhook')], ['keys', t('Secrets and deletion')]];
  if (!tabs.some(x => x[0] === tab)) tab = 'settings';
  crumbs(t('Developers'), [t('My apps'), '#/apps'], app.name);
  return h('div', {},
    pageHead(app.name, h('span', { class: 'inline-copy' }, t('client id') + ' ', h('code', {}, app.clientId), copyButton(app.clientId)), null, avatar(app.name, app.id, 'lg')),
    h('div', { class: 'tabs', role: 'tablist' }, tabs.map(([id, label]) => h('a', { href: `#/apps/${appId}/${id}`, class: id === tab ? 'active' : '', role: 'tab', 'aria-selected': String(id === tab) }, label))),
    await APP[tab](app));
}

const APP = {
  async settings(app) {
    const f = appFields(app);
    return h('form', { class: 'panel', onsubmit: act(async () => {
      const r = await api('PUT', `/v1/apps/${app.id}`, { name: f.name.value.trim(), description: f.description.value.trim(),
        redirectUris: { uris: lines(f.redirects.value) }, scopes: { scopes: f.scopes.value() }, webhookUrl: f.webhook.value.trim() });
      if (r.webhookSecret) await showSecret(t('Webhook added'), [[t('Webhook secret'), r.webhookSecret]]);
    }, t('Saved')) }, f.body,
      h('p', { class: 'muted small' }, t('Scopes. New scopes apply to new installs; existing installations keep what their admin approved.')),
      h('div', { class: 'actions-row' }, h('button', { class: 'btn primary' }, t('Save'))));
  },

  async install(app) {
    const redirect = h('select', {}, (app.redirectUris || []).map(u => h('option', { value: u }, u)));
    const scopes = scopeList(app.scopes || [], app.scopes || []);
    const pkce = h('input', { type: 'checkbox', checked: true });
    const out = h('div', { class: 'steps' });
    const build = async () => {
      const state = b64url(crypto.getRandomValues(new Uint8Array(16)));
      const q = new URLSearchParams({ client_id: app.clientId, redirect_uri: redirect.value, state, scope: scopes.value().join(' ') });
      let verifier = '';
      if (pkce.checked) {
        verifier = b64url(crypto.getRandomValues(new Uint8Array(32)));
        q.set('code_challenge', b64url(new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier)))));
        q.set('code_challenge_method', 'S256');
      }
      out.replaceChildren(
        h('div', { class: 'step' }, h('div', {}, h('h3', {}, t('Send a workspace admin to this link')), copyable(`${origin}/oauth/authorize?${q}`),
          h('p', { class: 'muted small' }, t('They choose a workspace and approve. Their browser then goes to '), h('code', {}, redirect.value + '?code=…&state=' + state),
            t(' (or ?error=access_denied). Check that state is the one you generated.')))),
        h('div', { class: 'step' }, h('div', {}, h('h3', {}, t('Exchange the code within 10 minutes, from your server')),
          codeBlock(`curl -s ${origin}/oauth/token \\\n  -d grant_type=authorization_code -d code=CODE \\\n  -d redirect_uri=${redirect.value} \\\n  -d client_id=${app.clientId} -d client_secret=CLIENT_SECRET` +
            (verifier ? ` \\\n  -d code_verifier=${verifier}` : '')),
          h('p', { class: 'muted small' }, 'OAuthToken: {"access_token", "token_type": "bearer", "scope", "workspace_id", "bot_user_id", "installer_user_id", "app_id"}. ' +
            t('The access token is the bot\'s token: keep it secret, it does not expire, and uninstalling revokes it.')),
          verifier && h('p', { class: 'muted small' }, t('In a real app, generate state and the PKCE verifier per install and keep them in the user\'s session; these are examples.')))));
    };
    [redirect, pkce].forEach(el => el.addEventListener('change', () => build().catch(fail)));
    scopes.addEventListener('change', () => build().catch(fail));
    await build();
    return h('div', { class: 'split' },
      h('div', {}, h('h3', {}, t('Options')), h('p', {}, t('The link updates as you change these.'))),
      h('div', {}, h('div', { class: 'panel' }, field(t('Redirect'), redirect),
        h('label', { class: 'check' }, pkce, 'PKCE (S256)'),
        h('div', { class: 'field' }, h('div', { class: 'label' }, t('Ask for (empty = everything the app may ask for):')), scopes)),
        h('div', { class: 'section' }, out)));
  },

  async installations(app) {
    const list = (await api('GET', `/v1/apps/${app.id}/installations`)).installations || [];
    return table([t('Workspace'), t('Bot'), t('Approved scopes'), t('Installed by'), t('Installed')], list.map(i => h('tr', {},
      h('td', {}, workspaceNames.get(i.workspaceId) || t('Workspace {id}', { id: i.workspaceId })), h('td', {}, who(i.bot)), h('td', {}, scopeBadges(i.scopes)),
      h('td', {}, t('user {id}', { id: i.installedBy })), h('td', { class: 'nowrap' }, day(i.createdAt)))),
    empty('link', t('Not installed anywhere yet'), t('Not installed anywhere yet. Use the install link.'), h('a', { class: 'btn', href: `#/apps/${app.id}/install` }, t('Install link'))));
  },

  async webhook(app) {
    const result = h('span');
    const test = async () => {
      const d = await api('POST', `/v1/apps/${app.id}/webhook-test`);
      result.replaceChildren(badge(d.delivered ? t('delivered') : t('failed'), d.delivered ? 'ok' : 'danger'), ' ', d.error || `HTTP ${d.httpStatus}`);
    };
    return h('div', {},
      h('div', { class: 'panel' }, app.webhookUrl
        ? [h('div', { class: 'toolbar' }, h('code', {}, app.webhookUrl), h('span', { class: 'grow' }), result, h('button', { class: 'btn', onclick: () => test().catch(fail) }, icon('activity'), t('Send test')))]
        : h('p', {}, t('No webhook. Set one in Settings, or read events over the WebSocket with the bot token instead.')),
        h('p', { class: 'muted small' }, t('The test POSTs {"pong":{}} once, signed like every delivery, and is not logged. Real deliveries are ServerFrame JSON, the same as WebSocket pushes, at least once (deduplicate by conversation and seq): up to 8 attempts over about 2 hours, then dropped.'))),
      app.webhookUrl && h('div', { class: 'section' }, h('button', { class: 'btn', onclick: () => showDeliveries(`/v1/apps/${app.id}/webhook-deliveries`, app.name).catch(fail) }, t('Webhook log'))));
  },

  async keys(app) {
    return h('div', {},
      h('div', { class: 'split' }, h('div', {}, h('h3', {}, t('New secrets')), h('p', {}, t('Rotate them if they may have leaked.'))),
        h('div', { class: 'panel' }, h('p', {}, t('Issues a new client secret and a new webhook secret. The old ones stop working at once; existing access tokens keep working.')),
          h('button', { class: 'btn', onclick: () => confirmAction({ title: t('Replace the client secret and webhook secret?'), text: t('The old ones stop working at once.'), submit: t('Issue new secrets'), danger: false,
            onSubmit: () => api('POST', `/v1/apps/${app.id}/secret`) })
            .then(c => c && showSecret(t('{app}: new secrets', { app: app.name }), [[t('Client secret'), c.clientSecret], [t('Webhook secret'), c.webhookSecret]])) }, icon('key'), t('Issue new secrets')))),
      h('div', { class: 'split' }, h('div', {}, h('h3', {}, t('Danger zone')), h('p', {}, t('Actions here cannot be undone.'))),
        h('div', { class: 'panel danger-zone' }, h('h3', {}, t('Delete app')), h('p', { class: 'muted' }, t('Uninstalls it from every workspace and revokes its tokens.')),
          h('button', { class: 'btn danger', onclick: () => confirmByName({ title: t('Delete {app}?', { app: app.name }), text: t('Uninstalls it from every workspace and revokes its tokens.'),
            name: app.name, submit: t('Delete app'), onSubmit: () => api('DELETE', `/v1/apps/${app.id}`) })
            .then(ok => { if (ok) { toast(t('Deleted')); location.hash = '#/apps'; } }) }, t('Delete app')))));
  },
};

function b64url(bytes) { return btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); }

// ---- developers: guide and API reference, from the .proto files this server was built with

let protoFiles = null;

async function docsView(file) {
  protoFiles ??= (await (await fetch('proto/index.txt')).text()).split('\n').filter(Boolean);
  const anchor = location.hash.split('/')[3] || (file ? null : 'how');
  const guideSections = GUIDE();
  const isProto = file && protoFiles.includes(file);
  crumbs(t('Developers'), [t('API reference'), '#/docs'], isProto ? file : t('Guide'));
  const nav = h('nav', { class: 'docs-nav', 'aria-label': t('API reference') },
    h('div', { class: 'nav-group' }, t('Guide')),
    guideSections.map(([id, title]) => h('a', { href: `#/docs/guide/${id}`, class: !isProto && anchor === id ? 'active' : '' }, title)),
    h('div', { class: 'nav-group' }, t('Reference')),
    protoFiles.map(f => h('a', { href: `#/docs/${f}`, class: f === file ? 'active' : '' }, f.replace('.proto', ''))));
  const content = isProto ? await protoView(file) : h('div', { class: 'prose' }, guideSections.map(([id, title, ...body]) => h('section', { id: 'g-' + id }, h('h2', {}, title), ...body)));
  const page = h('div', {}, pageHead(isProto ? file : t('API reference'), isProto ? null : t('Build bots, agents and apps on the same API orbits clients use.')), h('div', { class: 'docs' }, nav, content));
  if (anchor && !isProto) requestAnimationFrame(() => page.querySelector('#g-' + anchor)?.scrollIntoView({ block: 'start' }));
  return page;
}

async function protoView(file) {
  const text = await (await fetch(`proto/${file}`)).text();
  const anchors = new Map();
  const body = h('pre', { class: 'proto' }, text.split('\n').flatMap(line => {
    const decl = line.match(/^\s*(message|enum)\s+(\w+)/);
    const i = line.indexOf('//');
    const el = i < 0 ? h('span', {}, line) : h('span', {}, line.slice(0, i), h('span', { class: 'comment' }, line.slice(i)));
    if (decl && !anchors.has(decl[2])) anchors.set(decl[2], el);
    return [el, '\n'];
  }));
  const index = h('div', { class: 'chips' }, [...anchors].map(([name, el]) => h('button', { type: 'button', onclick: () => el.scrollIntoView({ block: 'center' }) }, name)));
  const note = file === 'gateway.proto' ? h('p', { class: 'callout' }, t('Server-to-gateway API for APNs/FCM pushes. Not for apps.')) : null;
  return h('div', { class: 'prose' }, h('p', {}, t('The header comment lists the REST routes. Bodies are these messages as JSON (lowerCamelCase, int64 as strings) or protobuf.')),
    note, index, body);
}

/** The guide: [id, title, ...content]. Paragraph texts are translated whole; `backticks` become code. */
function GUIDE() {
  const li = (...items) => h('ul', {}, items.map(x => h('li', {}, rich(x))));
  const sub = text => h('h3', {}, text);
  return [
    ['how', t('How apps work'),
      p(t('An app is an OAuth 2.0 client. A workspace admin installs it through the consent screen, which creates a bot user for the app in that workspace and hands the app that bot\'s token, limited to the scopes the admin approved. One installation is one workspace and one token.')),
      p(t('With the token the app is an ordinary client: the same REST API, `POST /v1/rpc` and WebSocket as every orbits app, and optionally a webhook that receives every event in the bot\'s conversations. Bots only see conversations they are members of: add them, or let them join public channels (`JoinChannel`).')),
      li(t('One server: register the app under My apps and copy its client id and secret.'),
        t('Many servers or a marketplace: serve a manifest and let the app register itself (see Marketplace apps).'))],
    ['install', t('Register and install'),
      p(t('Register the app, then open its Install link tab: it builds the `/oauth/authorize` URL (with PKCE) and the token exchange for you. Codes are single use and live 10 minutes. Reinstalling keeps the bot and replaces its token and scopes; uninstalling or deleting the app revokes the token.'))],
    ['api', t('Call the API'),
      p(t('REST and `/v1/rpc` take the messages from the reference as JSON. For example, post a message:')),
      codeBlock(`curl -s ${origin}/v1/rpc -H 'Authorization: Bearer ACCESS_TOKEN' -H 'Content-Type: application/json' \\\n  -d '{"send":{"conversationId":"42","clientMsgId":"${Date.now()}","plain":{"message":{"content":{"text":"hello"}}}}}'`),
      p(t('Live, over the WebSocket (JSON subprotocol; binary protobuf works the same with the generated classes):')),
      codeBlock(`const ws = new WebSocket('${origin.replace(/^http/, 'ws')}/v1/ws', 'orbits.v1.json')\nws.onopen = () => ws.send(JSON.stringify({ reqId: '1', auth: { token: ACCESS_TOKEN, protocolVersion: 1 } }))\nws.onmessage = e => console.log(JSON.parse(e.data)) // ready, then pushes: events, typing, ...`),
      p(t('Use a new random `clientMsgId` per message and reuse it when retrying: the server then answers with the first result instead of posting twice. JSON rules: lowerCamelCase names, 64-bit numbers as strings, enums as names, fields with default values left out.')),
      p(t('Agents: stream replies with `StreamStart`, `StreamDelta` and `StreamEnd`, show `Typing` kinds THINKING and TOOL_USE, and offer buttons and selects (`Content.blocks`); clicks arrive as `ActionInvoked` events. See frame.proto and timeline.proto.'))],
    ['webhooks', t('Webhooks'),
      p(t('Each event is POSTed as a ServerFrame in JSON (the same shape as a WebSocket push) with `X-Orbits-Timestamp` (unix ms) and `X-Orbits-Signature: sha256=<hex HMAC-SHA256(webhook_secret, timestamp + "." + body)>`. Verify the signature over the raw body and reject old timestamps.')),
      p(t('Delivery is at least once, so deduplicate by conversationId and seq. Failures are retried with backoff for about 2 hours (8 attempts), and the Webhook tab shows the last 7 days.')),
      codeBlock(`// Node
import crypto from 'node:crypto'
function verify(secret, headers, rawBody) {
  const ts = headers['x-orbits-timestamp'], sig = headers['x-orbits-signature'] || ''
  if (Math.abs(Date.now() - Number(ts)) > 5 * 60_000) return false
  const expected = 'sha256=' + crypto.createHmac('sha256', secret).update(\`\${ts}.\${rawBody}\`).digest('hex')
  return sig.length === expected.length && crypto.timingSafeEqual(Buffer.from(sig), Buffer.from(expected))
}`),
      codeBlock(`# Python
import hashlib, hmac, time
def verify(secret: str, ts: str, sig: str, raw_body: bytes) -> bool:
    if abs(time.time() * 1000 - int(ts)) > 5 * 60_000:
        return False
    expected = "sha256=" + hmac.new(secret.encode(), ts.encode() + b"." + raw_body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(sig, expected)`)],
    ['marketplace', t('Marketplace apps'),
      p(t('An app for many servers describes itself in a manifest and registers itself on every server it is installed on, so nobody copies credentials by hand. Server admins offer it by its manifest URL, or it is listed in a marketplace index.')),
      sub(t('1. Create the signing key')),
      p(t('The app proves who it is with an Ed25519 key pair. Make it once and keep it for the life of the app:')),
      codeBlock('openssl genpkey -algorithm ed25519 -out signing.pem                       # private key: keep it secret\nopenssl pkey -in signing.pem -pubout -outform DER | tail -c 32 | base64   # public key: registration_key'),
      li(t('The public key goes in the manifest as `registration_key`. It is meant to be public.'),
        t('Store the private key like any credential and back it up: servers know the app by this key, and a new key cannot register again on servers that already have the app.')),
      sub(t('2. Serve a manifest')),
      p(t('JSON over https on the app\'s own origin. `install_url`, `redirect_uris` and `webhook_url` must be on that origin; `id` is a reverse-DNS name.')),
      codeBlock(`{
  "manifest_version": 1,
  "id": "com.example.notes",
  "name": "Notes",
  "description": "Turns a thread into a shared note.",
  "publisher": { "name": "Example Inc.", "url": "https://example.com" },
  "install_url": "https://apps.example.com/notes/install",
  "redirect_uris": ["https://apps.example.com/notes/callback"],
  "scopes": ["channels:create"],
  "registration_key": "<base64 public key>"
}`),
      sub(t('3. Register when an admin installs')),
      p(t('Admins are sent to `install_url` with `?server=` and `?workspace_id=`. Without credentials for that server yet, sign four lines with the private key and POST them to `/oauth/register`. The answer is a client id and a new client secret for that server; keep them per server.')),
      codeBlock(`// Node 18+
import { createPrivateKey, sign } from 'node:crypto'
import { readFileSync } from 'node:fs'
const key = createPrivateKey(readFileSync('signing.pem'))

async function register(server, manifestUrl) {
  const timestamp = Date.now()
  const message = \`orbits-app-registration\\n\${manifestUrl}\\n\${server}\\n\${timestamp}\`
  const r = await fetch(\`\${server}/oauth/register\`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', accept: 'application/json' },
    body: JSON.stringify({ manifestUrl, timestamp: String(timestamp), signature: sign(null, Buffer.from(message), key).toString('base64') }),
  })
  if (!r.ok) throw new Error((await r.json()).message)
  return r.json() // { clientId, clientSecret, appId }
}`),
      codeBlock(`# Python 3, pip install cryptography
import base64, json, time, urllib.request
from cryptography.hazmat.primitives.serialization import load_pem_private_key
key = load_pem_private_key(open("signing.pem", "rb").read(), password=None)

def register(server: str, manifest_url: str) -> dict:
    timestamp = int(time.time() * 1000)
    message = f"orbits-app-registration\\n{manifest_url}\\n{server}\\n{timestamp}".encode()
    body = {"manifestUrl": manifest_url, "timestamp": str(timestamp), "signature": base64.b64encode(key.sign(message)).decode()}
    request = urllib.request.Request(f"{server}/oauth/register", json.dumps(body).encode(),
                                     {"Content-Type": "application/json", "Accept": "application/json"})
    return json.load(urllib.request.urlopen(request))  # {"clientId", "clientSecret", "appId"}`),
      li(t('The server checks the signature against the manifest it fetches itself, a timestamp within 5 minutes and its policy (the app must be offered there, verified in its index, or the server open).'),
        t('Registering again returns the same client id with a new secret, so a lost secret is recovered by registering again.'),
        t('Treat `?server=` as user input: https only, and refuse private addresses unless you mean to.')),
      sub(t('4. Install and list it')),
      p(t('Then send the admin through the ordinary OAuth install (Register and install). To be listed, give a server admin your manifest URL, or open a pull request to the orbits-marketplace repository. A complete example: the orbits-apps repository (`src/core/keys.mjs`, `src/core/web.mjs`).'))],
    ['scopes', t('Scopes'),
      h('div', { class: 'table-wrap' }, h('table', {}, h('tbody', {}, Object.entries(SCOPE_TEXT()).map(([s, text]) => h('tr', {}, h('td', {}, h('code', {}, s)), h('td', {}, text))))))],
    ['limits', t('Limits'),
      p(t('Per bot: 10 writes/s (burst 30), 50 ephemeral ops/s (typing, stream deltas; burst 200), 30 other calls/s (burst 100). Over that: RATE_LIMITED / HTTP 429; back off and retry. Text up to 16 KiB, at most 25 blocks per message.'))],
    ['examples', t('Examples'),
      p(t('In the server repository: `examples/oauth-app` (install flow with PKCE), `examples/agent` (streaming agent with buttons), `examples/llm-bridge` (any OpenAI-compatible model as an agent), `docs/client-guide.md` (everything a full client does) and `docs/building-apps.md` (marketplace apps step by step).'))],
  ];
}

// ---- start

loadI18n().then(() => {
  translateDocument();
  $('#loginBrand').replaceChildren(...brand(t('Admin console')));
  $('#loginBrand').closest('.login-art').append(orbitArt());
  $('#loginLang').replaceChildren(langPicker());
  $('#topLang').replaceChildren(langPicker());
  $('#menuButton').replaceChildren(icon('menu'));
  $('#menuButton').setAttribute('aria-label', t('Menu'));
  $('#menuButton').onclick = e => { e.stopPropagation(); document.body.classList.toggle('nav-open'); };
  document.addEventListener('click', e => { if (!e.target.closest('#sidebar')) document.body.classList.remove('nav-open'); });
  start();
});
