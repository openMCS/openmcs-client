#!/usr/bin/env python3
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

"""Browser check of the dispatcher window without a lab: the page with the service's security policy and a stand-in for
the engine, whose state each check sets. Screenshots go to the directory given, if any.
  docker run --rm -v playwright-py:/py -v $PWD/dispatcher:/check -w /check/lab \
    mcr.microsoft.com/playwright/python:v1.55.0-noble sh -c 'PYTHONPATH=/py python3 browser_window.py [<directory>]'
"""

import functools
import http.server
import re
import sys
import threading
from pathlib import Path

from playwright.sync_api import sync_playwright

results = []
shots = Path(sys.argv[1]) if len(sys.argv) > 1 else None
service = Path(__file__).resolve().parents[1] / "service"
policy = re.search(r'"Content-Security-Policy", "([^"]*)"\+images\+"([^"]*)"', (service / "main.go").read_text())
tiles_asked = []
PIXEL = (
    b"GIF89a\x01\x00\x01\x00\x80\x00\x00\xdd\xdd\xdd\x00\x00\x00!\xf9\x04\x00\x00\x00\x00\x00,"
    b"\x00\x00\x00\x00\x01\x00\x01\x00\x00\x02\x02D\x01\x00;"
)
STAND_IN = """
window.sent = []; window.heard = [];
window.id = (name) => `sip:${name}.mcptt@example.org`; const group = (name) => `sip:${name}@example.org`;
const engineState = { session: { signed_in: true, mode: 'lab' }, registered: true, affiliated: true,
  identity: { user: id('dispatch1'), group: group('operations'), mcdata_user: 'sip:dispatch1.mcdata@example.org' },
  profile_groups: ['operations', 'fire-north', 'medical'].map(group), monitored_groups: [group('medical')],
  affiliations: { [group('medical')]: 'affiliated' }, call_state: 'idle', floor_state: '', alerts: [] };
let stream;
window.engine = (change) => { Object.assign(engineState, change);
  if (stream) stream.onmessage({ data: JSON.stringify(engineState) }); };
window.EventSource = class { constructor() { stream = this; setTimeout(() => engine({}), 20); } close() {} };
window.WebSocket = class { constructor() { this.readyState = 1; } send() {} close() {} };
window.WebSocket.OPEN = 1;
window.fetch = async (url, o) => { if (o && o.body) sent.push(JSON.parse(o.body)); return new Response('{}'); };
AudioWorklet.prototype.addModule = async () => {};
window.AudioWorkletNode = class extends GainNode { constructor(context) { super(context); this.port = {}; } };
document.addEventListener('sound', (e) => heard.push(e.detail));
window.inCall = { call_state: 'active', call_type: 'prearranged', call_group: group('operations'),
  floor_state: 'NoPermission',
  floor_owner: '', conference_participants: ['dispatch1', 'bob', 'carla'].map(id) };
window.places = { received: [
  { reporting_uri: id('bob'), coordinate: { latitude: 43.6146, longitude: 7.0713 }, timestamp: '2026-12-31T14:05:12Z' },
  { reporting_uri: id('erik'), coordinate: { latitude: 43.6189, longitude: 7.0772 },
  timestamp: '2026-12-31T14:04:40Z' }] };
"""

# The talk, group call, hang-up, emergency and alert controls smaller than the limit.
SMALL = """(limit) => [...document.querySelectorAll(
  '#ptt, #start > button, #during button, .pair button, #watch-alerts button')]
  .filter((b) => b.offsetHeight && (b.offsetHeight < limit || b.offsetWidth < limit))
  .map((b) => b.textContent + ' ' + b.offsetWidth + 'x' + b.offsetHeight)"""


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("PASS " if ok else "FAIL ") + name + (f": {detail}" if detail and not ok else ""), flush=True)


class Page(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def end_headers(self):
        self.send_header(
            "Content-Security-Policy", policy[1] + f"http://127.0.0.1:{tile_server.server_port}" + policy[2]
        )
        super().end_headers()


class Tiles(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        tiles_asked.append(self.path)
        if tiles_asked.count(self.path) == 1:  # each picture fails once
            self.send_error(503)
            return
        self.send_response(200)
        self.send_header("Content-Type", "image/gif")
        self.end_headers()
        self.wfile.write(PIXEL)


def serve(handler):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


tile_server = serve(Tiles)
page_server = serve(functools.partial(Page, directory=service / "static"))

with sync_playwright() as playwright:
    browser = playwright.chromium.launch(args=["--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream"])
    errors, elsewhere = [], []

    def opened(width=1440, height=900, **options):
        context = browser.new_context(
            viewport={"width": width, "height": height}, permissions=["microphone"], **options
        )
        context.add_init_script(STAND_IN)
        page = context.new_page()
        page.set_default_timeout(5000)
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.on(
            "console",
            lambda line: errors.append(line.text) if line.type == "error" and "503" not in line.text else None,
        )
        page.on(
            "request",
            lambda asked: elsewhere.append(asked.url) if f":{page_server.server_port}/" not in asked.url else None,
        )
        page.goto(f"http://127.0.0.1:{page_server.server_port}/")
        until(page, "document.getElementById('registration').textContent.startsWith('registered')")
        return page

    def until(page, expression):
        """Waits for the expression; wait_for_function needs eval, which the page's policy refuses."""
        for _ in range(100):
            if page.evaluate(expression):
                return
            page.wait_for_timeout(50)
        raise TimeoutError(expression)

    def shot(page, name):
        if shots:
            page.screenshot(path=str(shots / f"{name}.png"))

    def words(page):
        return (
            *(page.locator(part).inner_text() for part in ("#deck-title", "#deck-line")),
            page.locator("#deck").get_attribute("data-floor"),
        )

    page = opened()
    check(
        "WN-01 no call: ready to call the selected group",
        words(page) == ("No call", "Ready to call operations", "none"),
        words(page),
    )
    check(
        "WN-33 the operator's name once, the full IDs on hover",
        page.locator("#identity").inner_text() == "Signed in as Dispatch1"
        and "sip:dispatch1.mcdata@example.org" in page.locator("#identity").get_attribute("title"),
        page.locator("#identity").inner_text(),
    )
    check("WN-02 the page says that sounds are off before the first click", page.locator("#sound-off").is_visible())
    page.click("button[data-action=call][data-kind=normal]")
    until(page, "document.getElementById('sound-off').hidden")
    page.evaluate("engine(inCall)")
    page.keyboard.down("Space")
    until(page, "sent.some((a) => a.action === 'ptt')")
    page.evaluate("engine({ floor_state: 'PendingRequest' })")
    check(
        "WN-03 the key pressed is not yet talking",
        words(page)[1:] == ("Asking for the floor", "requesting"),
        words(page),
    )
    page.evaluate("engine({ floor_state: 'Queued', queue_position: 2 })")
    check(
        "WN-04 queued, with the place in the queue", words(page)[1:] == ("Queued, number 2", "requesting"), words(page)
    )
    page.evaluate("engine({ floor_state: 'HasPermission', floor_owner: id('dispatch1'), queue_position: 0 })")
    check(
        "WN-05 talking once the floor is granted, with its sound",
        words(page)[1:] == ("You are talking", "talking") and page.evaluate("heard") == ["granted"],
        (words(page), page.evaluate("heard")),
    )
    shot(page, "talking")
    page.keyboard.up("Space")
    page.evaluate("engine({ floor_state: 'NoPermission', floor_owner: '' })")
    check(
        "WN-06 the floor given back, with its sound",
        words(page)[1:] == ("Nobody is talking", "free") and page.evaluate("heard.at(-1)") == "released",
        words(page),
    )
    check(
        "WN-07 Space after a click on a button talks and does not press it again",
        page.evaluate("sent.map((a) => a.action)") == ["call", "ptt", "release"],
        page.evaluate("sent"),
    )
    page.evaluate("engine({ floor_state: 'NoPermission', floor_owner: id('bob') })")
    check("WN-08 who is talking is named", words(page)[1:] == ("bob is talking", "taken"), words(page))
    page.keyboard.down("Space")
    until(page, "talking")
    page.evaluate("engine({ floor_state: 'PendingRequest' }); engine({ floor_state: 'NoPermission' })")
    check(
        "WN-09 a refused request is told and heard",
        words(page)[1].startswith("Not granted") and page.evaluate("heard.at(-1)") == "refused",
        words(page),
    )
    page.keyboard.up("Space")

    # The map: positions, an emergency, a call from it; nothing asked of another server without --map-tiles.
    check("WN-10 without positions the map says how to ask for them", page.locator("#map-empty").is_visible())
    page.evaluate("engine({ location: places })")
    check(
        "WN-11 the users who reported are on the map",
        sorted(page.locator(".unit").all_inner_texts()) == ["bob", "erik"],
    )
    check("WN-12 no request to another server", not elsewhere, elsewhere)
    shot(page, "grid")

    # Alarms: another user's alert sounds until silenced; a new one sounds again; the operator's own does not.
    page.evaluate("heard.length = 0; engine({ alerts: [id('dispatch1')] })")
    check("WN-13 the operator's own alert does not sound", page.evaluate("heard") == [])
    page.evaluate("""engine({ alerts: [id('carla')],
      alert_locations: { [id('carla')]: { latitude: 43.6165, longitude: 7.0655 } } })""")
    page.wait_for_timeout(2700)
    check(
        "WN-14 another user's alert sounds and repeats",
        page.evaluate("heard") == ["emergency", "emergency"],
        page.evaluate("heard"),
    )
    page.click("#silence")
    page.evaluate("heard.length = 0; engine({})")
    page.wait_for_timeout(2700)
    check(
        "WN-15 silenced it stays silent, and stays listed",
        page.evaluate("heard") == [] and page.locator("#alerts .item").count() == 1,
    )
    page.evaluate("engine({ alerts: [id('carla'), id('erik')] })")
    check("WN-16 a second alert sounds again", page.evaluate("heard") == ["emergency"], page.evaluate("heard"))
    page.click("#silence")
    check(
        "WN-17 the emergencies are marked on the map in words",
        sorted(page.locator(".unit.emergency").all_inner_texts()) == ["carla (emergency)", "erik (emergency)"],
    )
    page.locator("#alerts .item", has_text="carla").locator("button", has_text="Show on map").click()
    page.evaluate("sent.length = 0")
    page.locator(".leaflet-popup button", has_text="Call").click()
    check(
        "WN-18 a user called from the map",
        page.evaluate("sent[0].action + ' ' + sent[0].target") == "private sip:carla.mcptt@example.org",
    )
    page.locator(".leaflet-popup-close-button").click()
    page.evaluate("showAll(); engine({ priority: 'emergency', floor_owner: id('carla') })")
    check("WN-19 an emergency call is named", page.locator("#deck-priority").inner_text() == "Emergency call")
    shot(page, "emergency")

    page.evaluate(
        "(tiles) => engine({ map: { tiles, attribution: '<b>maps</b>' } })",
        f"http://127.0.0.1:{tile_server.server_port}/{{z}}/{{x}}/{{y}}.gif",
    )
    until(page, "[...document.querySelectorAll('img.leaflet-tile')].filter((t) => t.naturalWidth).length > 3")
    check(
        "WN-20 with --map-tiles the pictures are loaded, the credit shown as text",
        tiles_asked and "<b>maps</b>" in page.locator(".leaflet-control-attribution").inner_text(),
    )

    small = page.evaluate(SMALL, 39)
    check("WN-21 with a mouse the controls pressed in a hurry are at least 39 by 39", not small, small)
    hidden = []
    for tab in page.locator("[role=tab]").all():
        tab.click()
        panel = page.locator("#" + tab.get_attribute("aria-controls"))
        hidden += [] if panel.is_visible() else [tab.inner_text()]
        hidden += panel.evaluate("""(panel) => [...panel.querySelectorAll('input, select')]
          .filter((e) => !e.labels.length && !e.ariaLabel).map((e) => e.name)""")
    check("WN-22 each tab opens, and each field has a name", not hidden, hidden)
    page.click("#panel-toggle")
    folded = page.locator("#panels").is_hidden()
    page.click("#tab-files")
    check(
        "WN-26 the panel under the map folds away, and a tab opens it", folded and page.locator("#panels").is_visible()
    )
    page.evaluate("meter(new Float32Array(960).fill(0.3))")
    until(page, "document.querySelectorAll('#meter .lit').length > 10")
    until(page, "!document.querySelectorAll('#meter .lit').length")
    check("WN-27 the level follows the voice and falls to nothing", True)
    # The buttons that wait for a call or a session: enabled in it, and each sends its command.
    silent = []
    for state, buttons in {
        "call_state: 'active', call_type: 'adhoc'": ["adhoc-add", "adhoc-remove"],
        "call_state: 'active', call_type: 'private'": ["transfer-now", "transfer-announce"],
        "announced_transfer: { state: 'announcing' }": ["transfer-complete", "transfer-cancel"],
        "announced_transfer: null, call_state: 'ringing'": ["forward"],
        "mcdata_media_session: 'open', mcdata_media_result: { adhoc: true }": ["session-close", "session-close-all"],
        "mcdata_ipconn: { state: 'open' }": ["ipcon-close"],
        "msgstore: { subscription: { resourceURL: '/1' } }": ["store-unsubscribe"],
    }.items():
        page.evaluate(f"engine({{ {state} }})")
        for button in buttons:
            silent += page.evaluate(
                """(name) => { const button = document.getElementById(name);
              for (const field of (button.closest('form') ||
      button.closest('.box')).querySelectorAll('input:not([type])'))
                field.value = id('bob');
              sent.length = 0; button.click(); return sent.length === 1 ? [] : [name + ' ' + sent.length]; }""",
                button,
            )
    check("WN-31 the buttons of a call or session work in it", not silent, silent)
    page.evaluate("""engine({ ...inCall, announced_transfer: null, mcdata_media_session: null, mcdata_ipconn: null,
      msgstore: null })""")
    page.evaluate("engine({ floor_owner: id('bob') })")
    check(
        "WN-28 the last talkers are listed, the newest first",
        page.locator("#talkers li b").all_inner_texts()[:2] == ["bob", "carla"],
        page.locator("#talkers li").all_inner_texts(),
    )
    page.evaluate("engine({ conference_participants: [id('bob'), 'sip:guest.mcptt@partner.example'] })")
    check(
        "WN-29 a name alone stands for a user of the own domain only",
        page.locator("#participants").inner_text().endswith("bob, sip:guest.mcptt@partner.example"),
        page.locator("#participants").inner_text(),
    )
    page.click("#theme")
    page.reload()
    until(page, "document.getElementById('registration').textContent.startsWith('registered')")
    check("WN-30 the dark screen is kept", page.evaluate("document.documentElement.dataset.theme") == "dark")
    page.evaluate("engine({ ...inCall, location: places, floor_owner: id('bob') })")
    shot(page, "dark")
    page.context.close()

    page = opened(1280, 800, has_touch=True, is_mobile=True)
    page.evaluate("engine({ ...inCall, alerts: [id('carla')] })")
    small = page.evaluate(SMALL, 44)
    check("WN-32 on a touch screen they are at least 44 by 44", not small, small)
    shot(page, "touch")
    page.clock.set_fixed_time("2026-12-31T23:30:00Z")
    page.evaluate("engine({ time_zone: 'Europe/Berlin' })")
    page.evaluate("tick()")
    city = page.locator("#place").inner_text()
    page.evaluate("engine({ place: 'Berlin, Germany' }); tick()")
    clock = [page.locator(part).inner_text() for part in ("#clock", "#day", "#place")]
    check(
        "WN-34 the time, day and city of --time-zone, or the --place",
        clock[0].startswith("12:30")
        and clock[1].replace(",", "") == "Friday 1 January 2027"
        and (city, clock[2]) == ("Berlin", "Berlin, Germany"),
        clock,
    )
    page.context.close()

    # The height of the map, dragged by the handle under it.
    page = opened()

    def map_height():
        return page.locator("#map-box").bounding_box()["height"]

    def drag(down):
        box = page.locator("#divider").bounding_box()
        page.mouse.move(box["x"] + box["width"] / 2, box["y"] + box["height"] / 2)
        page.mouse.down()
        page.mouse.move(box["x"] + 80, box["y"] + box["height"] / 2 + down, steps=4)
        page.mouse.up()

    def awake():
        page.click("#deck-title")  # the bar about the sounds goes, and the page takes its place
        until(page, "document.getElementById('sound-off').hidden")

    awake()
    usual = map_height()
    drag(120)
    taller = map_height()
    shot(page, "taller")
    page.reload()
    until(page, "document.getElementById('registration').textContent.startsWith('registered')")
    awake()
    kept = map_height()
    drag(-2000)
    least = map_height()
    drag(2000)
    most = page.locator("#panels").bounding_box()["height"]
    page.focus("#divider")
    page.keyboard.press("ArrowUp")
    by_key = page.locator("#panels").bounding_box()["height"] > most
    page.dblclick("#divider")
    check(
        "WN-40 the map's height is dragged and kept, within limits, by keys too, and set back",
        abs(taller - usual - 120) < 3
        and abs(kept - taller) < 3
        and least > 100
        and most > 80
        and by_key
        and abs(map_height() - usual) < 3,
        (usual, taller, kept, least, most, by_key, map_height()),
    )
    page.context.close()

    # What the operator may have missed.
    page = opened()
    page.click("#tab-files")
    until(page, "tones.state === 'running'")
    page.evaluate("""heard.length = 0; engine({ mcdata_inbox: [
      { message_id: 'm1', from: 'sip:bob.mcdata@example.org', payloads: [{ text: 'Gate 4 is open' }] }] })""")
    check(
        "WN-35 a new message is heard, shown and counted",
        page.evaluate("heard") == ["message"]
        and "Message from bob: Gate 4 is open" in page.locator(".notice").inner_text()
        and page.locator("#tab-messages .count").inner_text() == "1",
        (page.evaluate("heard"), page.locator("#notices").inner_text()),
    )
    shot(page, "message")
    page.click(".notice button:text-is('Open')")
    page.evaluate("engine({})")
    check(
        "WN-36 opened from the notice it is read, and not told again",
        page.locator("#panel-messages").is_visible()
        and page.locator("#tab-messages .count").is_hidden()
        and page.locator(".notice").count() == 0,
    )
    ring = "engine({ call_state: 'ringing', call_type: 'private', private_peer: id('bob') })"
    over = "engine({ call_state: 'idle', call_type: '', private_peer: '' })"
    page.evaluate(ring)
    page.click("#reject")
    page.evaluate(over)
    page.evaluate(ring)
    page.evaluate("engine({ call_state: 'active' })")
    page.evaluate(over)
    check("WN-37 a call answered or rejected is not a missed one", page.locator("#missed .item").count() == 0)
    for _ in range(2):
        page.evaluate(ring)
        page.evaluate(over)
    listed = page.locator("#missed .item")
    check(
        "WN-38 calls that rang unanswered are listed once for the caller, with a notice",
        listed.count() == 1
        and "2 times" in listed.inner_text()
        and "Missed call from bob" in page.inner_text("#notices"),
        page.inner_text("#missed"),
    )
    shot(page, "missed")
    page.reload()
    until(page, "document.getElementById('registration').textContent.startsWith('registered')")
    kept = listed.count()
    listed.locator("button", has_text="Call back").click()
    check(
        "WN-39 kept over a reload, and called back from the list",
        kept == 1
        and page.evaluate("sent.map((a) => a.action + ' ' + a.target)") == ["private sip:bob.mcptt@example.org"]
        and listed.count() == 0,
        (kept, page.evaluate("sent")),
    )
    page.context.close()

    page = opened()
    page.evaluate("navigator.mediaDevices.getUserMedia = async () => { throw new Error('none'); }; 0")
    page.evaluate("engine(inCall)")
    page.keyboard.down("Space")
    page.wait_for_timeout(200)
    page.keyboard.up("Space")
    check(
        "WN-25 no microphone: the page says so, and the floor is not asked for",
        page.locator("#mic-off").is_visible()
        and page.evaluate("sent.length") == 0
        and page.locator("#ptt").inner_text() == "Push to Talk",
    )
    page.context.close()

    for width, height in ((1920, 1080), (1280, 800), (1024, 768), (390, 844)):
        page = opened(width, height, color_scheme="dark")
        page.evaluate("engine({ ...inCall, floor_owner: id('bob'), location: places })")
        wide = page.evaluate("document.documentElement.scrollWidth - innerWidth")
        check(
            f"WN-23 {width}x{height}: nothing wider than the screen, the talk key in view",
            wide <= 0 and page.evaluate("ptt.getBoundingClientRect().bottom <= innerHeight"),
            wide,
        )
        shot(page, f"{width}")
        page.context.close()
    check("WN-24 no script or policy errors", not errors, errors)
    browser.close()
print(f"{sum(results)}/{len(results)} passed")
sys.exit(0 if all(results) else 1)
