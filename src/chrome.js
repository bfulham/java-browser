'use strict';
const $ = (id) => document.getElementById(id);
const url = $('url');
let editing = false;

$('back').onclick = () => browser.send('back');
$('forward').onclick = () => browser.send('forward');
$('reload').onclick = () => (state && state.loading ? browser.send('stop') : browser.send('reload'));
url.addEventListener('focus', () => { editing = true; url.select(); });
url.addEventListener('blur', () => { editing = false; if (state) url.value = state.url; });
url.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') { browser.send('navigate', url.value); url.blur(); }
  if (e.key === 'Escape') url.blur();
});
// forward browser shortcuts typed while the toolbar has focus
window.addEventListener('keydown', (e) => {
  if (e.target === url && !(e.ctrlKey && ['t', 'w', 'l', 'r', 'Tab'].includes(e.key)) && !e.altKey && e.key !== 'F5') return;
  browser.send('shortcut', { type: 'keyDown', key: e.key, control: e.ctrlKey, meta: e.metaKey, shift: e.shiftKey, alt: e.altKey });
});

let state = null;
browser.onState((s) => {
  state = s;
  $('back').disabled = !s.canGoBack;
  $('forward').disabled = !s.canGoForward;
  $('reload').textContent = s.loading ? '✕' : '↻';
  if (!editing) url.value = s.url || '';
  $('status').textContent = s.status || '';
  const tabs = $('tabs');
  tabs.replaceChildren();
  for (const t of s.tabs) {
    const el = document.createElement('div');
    el.className = 'tab' + (t.id === s.activeId ? ' active' : '');
    const title = document.createElement('span');
    title.className = 'title';
    title.textContent = (t.loading ? '… ' : '') + (t.title || 'New Tab');
    const x = document.createElement('button');
    x.className = 'x';
    x.textContent = '×';
    x.onclick = (e) => { e.stopPropagation(); browser.send('closetab', t.id); };
    el.append(title, x);
    el.onmousedown = () => browser.send('switchtab', t.id);
    tabs.append(el);
  }
  const plus = document.createElement('button');
  plus.id = 'newtab';
  plus.textContent = '+';
  plus.title = 'New tab (Ctrl+T)';
  plus.onclick = () => browser.send('newtab');
  tabs.append(plus);
});
browser.onFocusUrl(() => url.focus());
browser.send('ready');
