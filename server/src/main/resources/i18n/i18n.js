// Translations for the server's own web pages (docs/i18n.md). English is the source text and the key; the catalogs
// next to this file map it to a translation, and anything missing stays English. The server uses the same catalogs.

export const LANGUAGES = { en: 'English', ko: '한국어', ja: '日本語', de: 'Deutsch' };
const KEY = 'orbits.lang';
let catalog = {};
export let lang = 'en';

/** The saved choice, else the browser's first supported language, else English. */
function preferred() {
  const wanted = [localStorage.getItem(KEY), ...(navigator.languages || [navigator.language])].filter(Boolean);
  return wanted.map(l => l.toLowerCase().split('-')[0]).find(l => l in LANGUAGES) || 'en';
}

export async function load() {
  lang = preferred();
  document.documentElement.lang = lang;
  if (lang !== 'en') catalog = await fetch(`/i18n/${lang}.json`).then(r => (r.ok ? r.json() : {})).catch(() => ({}));
}

/** [text] in the current language, with {name} placeholders filled from [vars]. */
export function t(text, vars = {}) {
  return (catalog[text] || text).replace(/\{(\w+)\}/g, (m, k) => (k in vars ? String(vars[k]) : m));
}

/** A <select> that switches the language and reloads the page. */
export function picker() {
  const select = document.createElement('select');
  select.setAttribute('aria-label', t('Language'));
  for (const [code, name] of Object.entries(LANGUAGES)) {
    const o = document.createElement('option');
    o.value = code; o.textContent = name; o.selected = code === lang;
    select.append(o);
  }
  select.addEventListener('change', () => { localStorage.setItem(KEY, select.value); location.reload(); });
  return select;
}

/** Translates the static markup: textContent of [data-i18n] elements, and [data-i18n-placeholder] placeholders. */
export function translateDocument(root = document) {
  root.querySelectorAll('[data-i18n]').forEach(el => { el.textContent = t(el.textContent.trim()); });
  root.querySelectorAll('[placeholder]').forEach(el => { el.placeholder = t(el.placeholder); });
}
