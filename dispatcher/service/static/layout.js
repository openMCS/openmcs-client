//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

'use strict';
// The page around the forms: the talk panel's colour and words, the tabs and their counts, the clock, and what is to be
// heard (sounds.js). app.js calls layout() at the end of each render.
// The name of a user or group from its address, with a capital first letter as in the phones' app.
const nameOf = (uri) => String(uri || '').replace(/^sips?:/, '').split('@')[0].replace(/\.(mcptt|mcdata|mcvideo|alias)$/, '')
  .replace(/^./, (c) => c.toUpperCase());
const PRIORITY_WORDS = { emergency: 'Emergency', imminent: 'Imminent peril' };
const ASKING = /^(PendingRequest|Queued)$/;
const sameDomain = (uri) => uri.split('@')[1] === ((latest.identity || state.identity || {}).user || '').split('@')[1];
let latest = {};
let floorBefore = '', refused = false; // the last floor state, and whether the press in progress was refused
let raisedAt = 0, emergencyBefore = false, callAlarm = false;

function layout(s) {
  latest = s;
  const id = s.identity || {}, call = s.call_state || 'idle', active = call === 'active', idle = call === 'idle';
  const granted = s.floor_state === 'HasPermission', asking = ASKING.test(s.floor_state || '');
  // The key pressed is only a request: the operator is heard once the floor is granted, or with no floor control.
  const mine = active && (granted || (talking && s.floor_control === false));
  if (!talking || mine || asking) refused = false;
  else if (ASKING.test(floorBefore) || floorBefore === 'HasPermission') refused = true;
  if (active && granted && floorBefore !== 'HasPermission') sound('granted');
  if (floorBefore === 'HasPermission' && !granted && !refused) sound('released');
  if (refused && floorBefore !== s.floor_state) sound('refused');
  floorBefore = s.floor_state || '';

  const owner = s.floor_owner && s.floor_owner !== id.user ? s.floor_owner : '';
  const floor = idle ? 'none' : !active ? 'setup' : mine ? 'talking' : asking || (talking && !refused) ? 'requesting' : owner ? 'taken' : 'free';
  $('deck').dataset.floor = floor;
  text($('deck-title'), idle ? 'No call' : nameOf(s.private_peer || s.call_group || id.group));
  text($('deck-line'), refused ? 'Not granted' + (owner ? ': ' + nameOf(owner) + ' is talking' : '. Let go and try again') : {
    none: id.group ? 'Ready to call ' + nameOf(id.group) : 'No group selected',
    setup: call === 'ringing' ? 'Ringing' : 'Setting up the call',
    talking: 'You are talking', taken: nameOf(owner) + ' is talking',
    requesting: s.floor_state === 'Queued' ? 'Queued' + (s.queue_position ? ', number ' + s.queue_position : '') : 'Asking for the floor',
    free: s.floor_control === false ? 'Everyone can talk' : 'Nobody is talking',
  }[floor]);
  if (talking) text($('ptt'), mine ? 'Talking… release to stop' : refused ? 'Let go' : 'Keep holding…');
  else if (floor === 'taken') text($('ptt'), 'Floor busy'); // the line above names who is talking
  $('ptt').classList.toggle('talking', mine);
  callSince = active ? callSince || Date.now() : 0;
  $('deck-clock').hidden = !callSince;
  talked(mine ? id.user : active ? owner : '');
  const words = !idle && PRIORITY_WORDS[s.effectivePriority];
  $('deck-priority').hidden = !words;
  $('deck-priority').dataset.level = s.effectivePriority || '';
  text($('deck-priority'), words ? words + ' call' : '');
  $('start').hidden = !idle;
  $('during').hidden = idle;

  $('watch-alerts').classList.toggle('live', $('alerts').children.length + $('mcdata-alerts').children.length > 0);
  noticeMessages(s);
  noticeCalls(s);
  showMissed();
  count('files', (s.mcdata_files || []).filter((f) => ['offered', 'deferred'].includes(f.state)).length);

  // An emergency the operator did not start sounds: another user's alert, or the call becoming an emergency call.
  const emergency = !idle && s.effectivePriority === 'emergency';
  if (emergency && !emergencyBefore) callAlarm = Date.now() - raisedAt > 20000;
  if (!emergency) callAlarm = false;
  emergencyBefore = emergency;
  const alarms = new Set(callAlarm ? ['call'] : []);
  for (const who of s.alerts || []) if (who !== id.user) alarms.add('alert ' + who);
  for (const [group, users] of Object.entries(s.mcdata_alerts_received || {}))
    for (const who of Object.keys(users || {})) if (who !== id.mcdata_user) alarms.add('data ' + group + ' ' + who);
  for (const [group, g] of Object.entries(s.monitored || {}))
    for (const who of g.alerts || []) if (who !== id.user) alarms.add('alert ' + who);
  soundAlarms(alarms, call === 'ringing');
}
// Who talked last, and for how long: kept while the page is open.
let callSince = 0, turn = null;
const turns = [];
function talked(who) {
  if (turn && turn.who !== who) { turn.seconds = Math.max(1, Math.round((Date.now() - turn.at) / 1000)); turn = null; }
  if (who && !turn) { turn = { who, at: Date.now() }; turns.unshift(turn); turns.length = Math.min(turns.length, 4); }
  $('talkers-box').hidden = !turns.length;
  $('talkers').replaceChildren(...turns.map((t) => {
    const li = document.createElement('li'), name = document.createElement('b'), when = document.createElement('span');
    name.textContent = t.who === (latest.identity || {}).user ? 'You' : nameOf(t.who);
    when.textContent = t.seconds ? localTime(t.at, { hour: '2-digit', minute: '2-digit' }) + ', ' + t.seconds + ' s' : 'talking now';
    li.append(name, when);
    return li;
  }));
}
// The level of the voice sent or received, so that the operator sees that sound is really passing.
const BARS = 30;
let loudness = 0;
function meter(samples) {
  let sum = 0;
  for (const v of samples) sum += v * v;
  const level = Math.max(0, Math.min(1, (20 * Math.log10(Math.sqrt(sum / samples.length) + 1e-6) + 55) / 50));
  loudness = Math.max(loudness, level);
}
for (let i = 0; i < BARS; i++) document.getElementById('meter').append(document.createElement('i'));
setInterval(() => {
  const lit = Math.round(loudness * BARS);
  [...document.getElementById('meter').children].forEach((bar, i) => bar.classList.toggle('lit', i < lit));
  loudness = loudness < 0.03 ? 0 : loudness * 0.7;
}, 80);
// Signed out: nothing sounds.
function layoutSignedOut() { floorBefore = ''; ring = known = null; unread.clear(); $('notices').replaceChildren(); soundAlarms(new Set(), false); }
function count(tab, n) {
  const el = document.querySelector('#tab-' + tab + ' .count');
  el.hidden = n <= 0;
  text(el, n > 0 ? n : '');
  el.title = n + ' new';
}

document.addEventListener('click', (e) => {
  if (e.target.closest('[data-kind=emergency], [data-level=emergency]')) raisedAt = Date.now();
  // A control clicked with the mouse gives the focus back: Space is the talk key again and does not press it twice.
  const control = e.target.closest('button, input[type=checkbox]');
  if (control && e.detail > 0) control.blur();
});
document.addEventListener('submit', (e) => {
  const f = e.target.elements;
  if ((f.emergency && f.emergency.checked) || (f.kind && f.kind.value === 'emergency')) raisedAt = Date.now();
});

const tabs = [...document.querySelectorAll('[role=tab]')];
function openTab(tab, focus) {
  for (const t of tabs) {
    const on = t === tab;
    t.setAttribute('aria-selected', on);
    t.tabIndex = on ? 0 : -1;
    $(t.getAttribute('aria-controls')).hidden = !on;
  }
  if (focus) tab.focus();
  if (latest.session) layout(latest);
}
tabs.forEach((t, i) => {
  t.onclick = () => openTab(t);
  t.onkeydown = (e) => {
    const to = { ArrowRight: i + 1, ArrowLeft: i - 1, Home: 0, End: tabs.length - 1 }[e.key];
    if (to !== undefined) { e.preventDefault(); openTab(tabs[(to + tabs.length) % tabs.length], true); }
  };
});
// The zone of every time on the page: the dispatcher's --time-zone, else this computer's.
function zoneName() { return latest.time_zone || Intl.DateTimeFormat().resolvedOptions().timeZone; }
function localTime(when, format) { return new Date(when).toLocaleTimeString([], { ...format, timeZone: zoneName() }); }
function tick() {
  if (callSince) { const n = Math.floor((Date.now() - callSince) / 1000); document.getElementById('deck-clock').textContent = Math.floor(n / 60) + ':' + String(n % 60).padStart(2, '0'); }
  const now = Date.now(), zone = zoneName();
  document.getElementById('clock').textContent = localTime(now, { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  document.getElementById('day').textContent = new Date(now).toLocaleDateString('en-GB', { timeZone: zone, weekday: 'long', day: 'numeric', month: 'long', year: 'numeric' });
  document.getElementById('place').textContent = latest.place || (zone.includes('/') ? zone.split('/').pop().replace(/_/g, ' ') : zone);
}
tick();
setInterval(tick, 1000);

// Light orange by default, dark for a dark room; the operator's choice is kept in this browser.
{
  const button = document.getElementById('theme'), root = document.documentElement;
  const use = (light) => { root.dataset.theme = light ? 'light' : 'dark'; button.textContent = light ? 'Dark screen' : 'Light screen'; };
  let light = true;
  try { light = localStorage.getItem('screen') !== 'dark'; } catch { /* light */ }
  use(light);
  button.onclick = () => { light = !light; use(light); try { localStorage.setItem('screen', light ? 'light' : 'dark'); } catch { /* for this page only */ } };
  const panel = document.getElementById('panel-toggle');
  const showPanel = (open) => { document.getElementById('panels').hidden = !open; panel.setAttribute('aria-expanded', open); panel.textContent = open ? 'Hide panel' : 'Show panel'; };
  panel.onclick = () => showPanel(document.getElementById('panels').hidden);
  for (const t of tabs) t.addEventListener('click', () => showPanel(true));
}
// The height of the map: the handle under it is dragged, or moved with the arrow keys; the choice is kept in this browser.
{
  const divider = document.getElementById('divider'), work = document.getElementById('work');
  const mapBox = document.getElementById('map-box'), panels = document.getElementById('panels');
  let from = null;
  const keep = (value) => { try { if (value) localStorage.setItem('panel-share', value); else localStorage.removeItem('panel-share'); } catch { /* for this page only */ } };
  const current = () => panels.offsetHeight / work.clientHeight * 100;
  // The part of the height, in percent, for the panel under the map; the map keeps a fifth at least.
  const share = (percent) => {
    const others = (work.clientHeight - mapBox.offsetHeight - panels.offsetHeight) / work.clientHeight * 100;
    const value = Math.round(Math.min(80 - others, Math.max(12, percent)) * 10) / 10;
    work.style.setProperty('--panel-share', value + '%');
    divider.setAttribute('aria-valuenow', Math.round(100 - others - value));
    return value;
  };
  divider.addEventListener('pointerdown', (e) => {
    if (e.button) return;
    divider.setPointerCapture(e.pointerId);
    divider.classList.add('dragged');
    from = { y: e.clientY, percent: current() };
    e.preventDefault();
  });
  divider.addEventListener('pointermove', (e) => { if (from) share(from.percent + (from.y - e.clientY) / work.clientHeight * 100); });
  divider.addEventListener('lostpointercapture', () => { if (from) keep(current()); from = null; divider.classList.remove('dragged'); });
  divider.addEventListener('keydown', (e) => {
    const step = { ArrowUp: 4, ArrowDown: -4 }[e.key];
    if (step) { e.preventDefault(); keep(share(current() + step)); }
  });
  divider.addEventListener('dblclick', () => { work.style.removeProperty('--panel-share'); divider.removeAttribute('aria-valuenow'); keep(); });
  let kept = 0;
  try { kept = Number(localStorage.getItem('panel-share')); } catch { /* the usual height */ }
  if (kept) share(kept);
}
