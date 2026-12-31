//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

'use strict';
// The map: the last position reported by each user (TS 24.379 clause 13.3) and the position sent with an emergency alert
// (clause 6.2.9.1), drawn with Leaflet. The map pictures come from the tile server given to the service (--map-tiles);
// without one the positions are shown on a plain grid with a scale.
const chart = { map: null, tiles: '', markers: new Map(), fitted: false, shown: '' };

function positions(s) {
  const found = new Map(), alerting = new Set(s.alerts || []);
  for (const r of (s.location || {}).received || [])
    if (r.reporting_uri && r.coordinate)
      found.set(r.reporting_uri, { lat: r.coordinate.latitude, lng: r.coordinate.longitude, when: r.timestamp || '', emergency: !!r.emergency });
  const places = [s.alert_locations, ...Object.values(s.monitored || {}).map((g) => { for (const a of g.alerts || []) alerting.add(a); return g.alert_locations; })];
  for (const place of places)
    for (const [who, c] of Object.entries(place || {}))
      if (!found.has(who)) found.set(who, { lat: c.latitude, lng: c.longitude, when: 'with the alert', emergency: true });
  for (const who of alerting) if (found.has(who)) found.get(who).emergency = true;
  return found;
}

function renderMap(s) {
  const source = s.map || {}, found = positions(s);
  if (!chart.map) {
    chart.map = L.map('map', { zoomControl: false, zoomSnap: 0.5, worldCopyJump: true }).setView([50, 10], 5);
    chart.map.attributionControl.setPrefix('Leaflet');
    L.control.zoom({ position: 'bottomright' }).addTo(chart.map);
    L.control.scale({ imperial: false }).addTo(chart.map);
    new ResizeObserver(() => chart.map.invalidateSize()).observe($('map'));
  }
  if (!chart.layer || chart.tiles !== (source.tiles || '')) {
    if (chart.layer) chart.layer.remove();
    chart.tiles = source.tiles || '';
    chart.layer = chart.tiles ? L.tileLayer(chart.tiles, { maxZoom: 19, attribution: escaped(source.attribution) }) : new Grid({ maxZoom: 19 });
    // A picture that did not come is asked for again, three times.
    chart.layer.on('tileerror', ({ tile }) => {
      const tries = Number(tile.dataset.tries || 0) + 1, source = tile.src;
      tile.dataset.tries = tries;
      if (tries <= 3) setTimeout(() => { tile.src = ''; tile.src = source; }, tries * 1000);
    });
    chart.layer.addTo(chart.map);
    $('map').dataset.pictures = chart.tiles ? 'yes' : 'no';
  }
  const key = JSON.stringify([...found]);
  if (key === chart.shown) return;
  chart.shown = key;
  $('map-empty').hidden = found.size > 0;
  for (const [who, marker] of chart.markers) if (!found.has(who)) { marker.remove(); chart.markers.delete(who); }
  for (const [who, p] of found) {
    const label = document.createElement('span');
    label.textContent = nameOf(who) + (p.emergency ? ' (emergency)' : '');
    const icon = L.divIcon({ className: 'unit' + (p.emergency ? ' emergency' : ''), html: label, iconSize: null });
    let marker = chart.markers.get(who);
    if (!marker) {
      marker = L.marker([p.lat, p.lng], { icon, title: who, alt: who }).bindPopup(() => details(who)).addTo(chart.map);
      chart.markers.set(who, marker);
    }
    marker.setLatLng([p.lat, p.lng]).setZIndexOffset(p.emergency ? 1000 : 0).setIcon(icon);
  }
  // The first positions are brought into view; after that the map stays where the operator left it.
  if (found.size && !chart.fitted) { chart.fitted = true; showAll(); }
}
// Leaflet takes the attribution as HTML.
const escaped = (words) => { const d = document.createElement('div'); d.textContent = words || ''; return d.innerHTML; };
// A user's marker opened: when the position was reported, a call to the user, a fresh report asked for.
function details(who) {
  const p = positions(state).get(who) || {}, box = document.createElement('div');
  const line = (tag, words) => { const el = document.createElement(tag); el.textContent = words; box.append(el); return el; };
  line('b', who);
  line('p', (p.emergency ? 'Emergency. ' : '') + 'Reported: ' + (p.when || 'time not given'));
  line('button', 'Call').onclick = () => { audio(); act({ action: 'private', target: who }); };
  line('button', 'Locate again').onclick = () => act({ action: 'location-request', targets: [who], refresh: true });
  return box;
}
function showAll() {
  const all = [...chart.markers.values()].map((m) => m.getLatLng());
  if (all.length) chart.map.fitBounds(L.latLngBounds(all), { padding: [50, 50], maxZoom: all.length > 1 ? 15 : 13, animate: false });
}
function showOnMap(who) {
  const marker = chart.markers.get(who);
  if (!marker) return;
  openMap(true);
  chart.map.setView(marker.getLatLng(), Math.max(chart.map.getZoom(), 15), { animate: false });
  marker.openPopup();
}
// Lines instead of map pictures.
const Grid = L.GridLayer.extend({ createTile: () => { const d = document.createElement('div'); d.className = 'grid-tile'; return d; } });

function openMap(open) {
  document.getElementById('map-box').hidden = !open;
  document.getElementById('map-all').hidden = !open;
  document.getElementById('map-toggle').setAttribute('aria-expanded', open);
  document.getElementById('map-toggle').textContent = open ? 'Hide map' : 'Show map';
  try { localStorage.setItem('map-open', open ? '1' : '0'); } catch { /* for this page only */ }
}
{
  let open = true;
  try { open = localStorage.getItem('map-open') !== '0'; } catch { /* shown */ }
  openMap(open);
  document.getElementById('map-toggle').onclick = () => openMap(document.getElementById('map-box').hidden);
  document.getElementById('map-all').onclick = showAll;
}
