//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

'use strict';
// What the operator may have missed: calls that rang unanswered stay listed until called back or removed, and a new
// message is heard and shown for a while, whatever part of the page is open.
const SHOWN = 8000; // ms a notice stays
let ring = null; // the call ringing now: { peer, type, priority, at, refused }
let known = null; // the messages already seen by this page, by ID; null before the first state
let missedOf = '', missed = [];
const unread = new Set();

function notice(words, label, action) {
  const div = document.createElement('div'), p = document.createElement('p');
  div.className = 'notice';
  rich(p, words);
  div.append(p);
  const close = () => { clearTimeout(timer); div.remove(); };
  for (const [name, fn] of [[label, action], ['Close', () => {}]]) {
    const button = document.createElement('button');
    button.textContent = name;
    button.onclick = () => { close(); fn(); };
    div.append(button);
  }
  const timer = setTimeout(close, SHOWN);
  $('notices').append(div);
  while ($('notices').children.length > 3) $('notices').firstChild.remove();
}
// No tone while the operator talks: the open microphone would send it.
function tell() { if (!talking) sound('message'); }

const readingMessages = () => !$('panels').hidden && !$('panel-messages').hidden && document.visibilityState === 'visible';
function noticeMessages(s) {
  const all = [...(s.mcdata_inbox || []), ...(s.mcdata_media_received || [])].map((m) => [m.message_id || JSON.stringify(m), m]);
  const fresh = all.filter(([key]) => !known || !known.has(key));
  if (known && fresh.length) {
    tell();
    for (const [, m] of fresh.slice(-3)) {
      const words = (m.payloads || []).map((p) => p.text ?? 'a message of ' + p.bytes + ' bytes').join(' ');
      notice('Message from ' + (m.from || 'an unknown user') + (m.group ? ' in ' + m.group : '') + ': ' +
        (words.length > 120 ? words.slice(0, 120) + '…' : words), 'Open', () => $('tab-messages').click());
    }
  }
  for (const [key] of fresh) unread.add(key);
  known = new Set(all.map(([key]) => key));
  if (readingMessages()) unread.clear();
  for (const key of unread) if (!known.has(key)) unread.delete(key);
  count('messages', unread.size);
}

// The list is kept for this operator while the browser's tab is open, over a reload too.
function keepMissed() { try { sessionStorage.setItem('missed ' + missedOf, JSON.stringify(missed)); } catch { /* for this page only */ } }
function noticeCalls(s) {
  const user = (s.identity || {}).user || '';
  if (user !== missedOf) {
    missedOf = user;
    missed = [];
    try { missed = JSON.parse(sessionStorage.getItem('missed ' + user)) || []; } catch { /* none kept */ }
    showMissed();
  }
  const call = s.call_state || 'idle', peer = s.private_peer || s.call_group || '';
  if (ring && call === 'idle' && !ring.refused) {
    const { peer: who, type, priority, at } = ring;
    missed.unshift({ who, type, priority, at });
    missed.length = Math.min(missed.length, 20);
    keepMissed();
    showMissed();
    tell();
    notice('Missed call' + (who ? ' from ' + who : ''), who && type === 'private' ? 'Call back' : 'Open the list', () => {
      if (who && type === 'private') callBack(who); else $('missed').scrollIntoView();
    });
  }
  if (call !== 'ringing') ring = null;
  else if (!ring) ring = { peer, type: s.call_type || '', priority: s.effectivePriority || s.priority || 'normal', at: Date.now() };
}
function forget(entries) { missed = missed.filter((m) => !entries.includes(m)); keepMissed(); showMissed(); }
function callBack(who) {
  audio();
  act({ action: 'private', target: who });
  forget(missed.filter((m) => m.who === who));
}
// One line for each caller, the latest first.
function showMissed() {
  const list = $('missed'), idle = (latest.call_state || 'idle') === 'idle';
  list.replaceChildren();
  const callers = new Map();
  for (const m of missed) callers.set(m.who + m.type, [...(callers.get(m.who + m.type) || []), m]);
  for (const calls of callers.values()) {
    const { who, type, at } = calls[0];
    const urgent = calls.some((m) => m.priority === 'emergency') ? 'emergency ' : '';
    const day = new Date(at).toDateString() === new Date().toDateString() ? '' : new Date(at).toLocaleDateString('en-GB', { timeZone: zoneName(), day: 'numeric', month: 'short' }) + ', ';
    const buttons = [['Remove', '', () => forget(calls)]];
    if (who && type === 'private') buttons.unshift(['Call back', 'go', () => callBack(who)]);
    item(list, who || 'Unknown caller', urgent + (type || 'incoming') + ' call, ' + day + localTime(at, { hour: '2-digit', minute: '2-digit' }) +
      (calls.length > 1 ? ', ' + calls.length + ' times' : ''), buttons);
    if (!idle) for (const b of list.lastChild.querySelectorAll('button.go')) b.disabled = true;
  }
  $('missed-count').hidden = !missed.length;
  text($('missed-count'), missed.length || '');
}
for (const id of ['reject', 'forward']) document.getElementById(id).addEventListener('click', () => { if (ring) ring.refused = true; });
