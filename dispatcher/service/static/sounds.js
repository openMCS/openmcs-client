//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

'use strict';
// The sounds of the position, made here: the floor granted, refused and given back, a message or a missed
// call, an incoming call, and an emergency,
// which repeats until the operator silences it. Its volume can be lowered but not turned off.
const TONES = { // [frequency in Hz, 0 for a pause, seconds]
  granted: [[880, 0.09]],
  refused: [[300, 0.16], [0, 0.07], [300, 0.16]],
  released: [[520, 0.07]],
  message: [[740, 0.08], [0, 0.03], [990, 0.12]],
  ringing: [[620, 0.35], [0, 0.15], [620, 0.35]],
  emergency: [[960, 0.18], [700, 0.18], [960, 0.18], [700, 0.18], [960, 0.18], [700, 0.18]],
};
const REPEAT = 2500; // ms between two rounds of ringing or alarm
let tones, volume = 0.7, alarming = new Set(), ringing = false, repeat;
const silenced = new Set();
try { volume = Math.min(1, Math.max(0.2, Number(localStorage.getItem('alert-volume')) || volume)); } catch { /* the default */ }

function sound(name) {
  if (!tones) tones = new AudioContext();
  showSoundState();
  if (tones.state !== 'running') return; // the browser plays nothing before the operator's first click or key
  let at = tones.currentTime + 0.01;
  for (const [frequency, seconds] of TONES[name]) {
    if (frequency) {
      const source = tones.createOscillator(), gain = tones.createGain();
      source.type = name === 'emergency' ? 'square' : 'sine';
      source.frequency.value = frequency;
      // A short rise and fall, without clicks; a square wave is louder than a sine of the same height.
      const level = volume * (name === 'emergency' ? 0.5 : name === 'ringing' ? 0.7 : 0.35);
      gain.gain.setValueAtTime(0, at);
      gain.gain.linearRampToValueAtTime(level, at + 0.01);
      gain.gain.setValueAtTime(level, at + seconds - 0.01);
      gain.gain.linearRampToValueAtTime(0, at + seconds);
      source.connect(gain).connect(tones.destination);
      source.start(at);
      source.stop(at + seconds);
    }
    at += seconds;
  }
  document.dispatchEvent(new CustomEvent('sound', { detail: name }));
}

// alarms names the emergencies now; one silenced stays silent until it is over, a new one sounds again.
function soundAlarms(alarms, rings) {
  for (const a of silenced) if (!alarms.has(a)) silenced.delete(a);
  alarming = new Set([...alarms].filter((a) => !silenced.has(a)));
  ringing = rings;
  $('silence').hidden = !alarming.size;
  if (alarming.size || ringing) {
    if (!repeat) { repeat = setInterval(again, REPEAT); again(); }
  } else {
    clearInterval(repeat);
    repeat = undefined;
  }
}
function again() { sound(alarming.size ? 'emergency' : 'ringing'); }
function showSoundState() { document.getElementById('sound-off').hidden = !tones || tones.state === 'running'; }

{
  const at = (id) => document.getElementById(id);
  at('silence').onclick = () => { const now = new Set(alarming); for (const a of now) silenced.add(a); soundAlarms(new Set(silenced), ringing); };
  at('sound-volume').value = Math.round(volume * 100);
  at('sound-volume').oninput = (e) => {
    volume = Number(e.target.value) / 100;
    try { localStorage.setItem('alert-volume', String(volume)); } catch { /* for this page only */ }
  };
  at('sound-test').onclick = () => sound('emergency');
  // A page just loaded may sound only after the operator's first click or key.
  tones = new AudioContext();
  tones.onstatechange = showSoundState;
  showSoundState();
  const wake = () => { if (tones.state !== 'running') tones.resume(); };
  document.addEventListener('pointerdown', wake, true);
  document.addEventListener('keydown', wake, true);
}
