#!/usr/bin/env python3
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

"""Browser check of the talk key of both pages, without a lab: the pages are served as they are, with a stand-in for the
service, in Chromium with its fake microphone and no audio worklet (browser_check.py checks
the sound). Whatever ends a press, the floor asked for is given back.
  docker run --rm -v playwright-py:/py -v $PWD/dispatcher:/check -w /check/lab \
    mcr.microsoft.com/playwright/python:v1.55.0-noble sh -c 'PYTHONPATH=/py python3 browser_talk_key.py'
"""

import functools
import http.server
import sys
import threading
from pathlib import Path

from playwright.sync_api import sync_playwright

results = []
STAND_IN = """
window.sent = [];
const status = { session: { signed_in: true, mode: 'lab' }, registered: true, affiliated: true, authorized: true,
  identity: { user: 'sip:d.mcptt@example.org', group: 'sip:g@example.org' }, profile_groups: ['sip:g@example.org'],
  call_state: 'active', call_type: 'prearranged', call_group: 'sip:g@example.org', floor_state: 'NoPermission' };
window.EventSource = class { constructor() { setTimeout(() => this.onmessage({ data: JSON.stringify(status) }), 20); }
  close() {} };
window.WebSocket = class { constructor() { this.readyState = 1; window.audioSocket = this; } send() {} close() {} };
window.WebSocket.OPEN = 1;
window.fetch = async (url, o) => { if (o && o.body) sent.push(JSON.parse(o.body).action); return new Response('{}'); };
AudioWorklet.prototype.addModule = async () => {};
window.AudioWorkletNode = class extends GainNode { constructor(context) { super(context); this.port = {}; } };
const microphone = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
navigator.mediaDevices.getUserMedia = async (c) => {  // the operator takes a while to allow it
  await new Promise((r) => setTimeout(r, window.promptMs || 0));
  if (window.noMicrophone) throw new Error('none');
  return (window.stream = await microphone(c));
};
"""


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("PASS " if ok else "FAIL ") + name + (f": {detail}" if detail and not ok else ""), flush=True)


class Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


root = Path(__file__).resolve().parents[1] / "service" / "static"
server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Quiet, directory=root))
threading.Thread(target=server.serve_forever, daemon=True).start()

with sync_playwright() as playwright:
    browser = playwright.chromium.launch(args=["--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream"])
    for path in ("/", "/client/"):
        context = browser.new_context(viewport={"width": 1280, "height": 900}, permissions=["microphone"])
        context.add_init_script(STAND_IN)

        def opened(settings="", context=context, path=path):
            page = context.new_page()
            page.set_default_timeout(5000)
            page.goto(f"http://127.0.0.1:{server.server_port}{path}")
            page.wait_for_function("!document.getElementById('ptt').disabled")
            page.evaluate(settings or "0")
            box = page.locator("#ptt").bounding_box()
            page.mouse.move(box["x"] + box["width"] / 2, box["y"] + box["height"] / 2)
            return page

        def ended(name, page, want, path=path):
            page.wait_for_timeout(300)
            got = page.evaluate("[sent.filter((a) => a === 'ptt' || a === 'release').join(' '), talking]")
            check(f"{path} {name}", got == [want, False], got)
            page.close()

        def talking(page):
            page.wait_for_function("talking")

        page = opened()
        page.mouse.down()
        talking(page)
        page.mouse.up()
        ended("TK-01 a press and its release", page, "ptt release")

        page = opened("window.promptMs = 500")
        page.mouse.down()
        page.wait_for_timeout(100)
        page.mouse.up()
        page.wait_for_timeout(600)
        ended("TK-02 let go before the microphone is allowed: the floor is not asked for", page, "")

        for name, event in (
            ("TK-03 the window loses the focus", "window.dispatchEvent(new Event('blur'))"),
            ("TK-04 the page is closed or left", "window.dispatchEvent(new Event('pagehide'))"),
            ("TK-05 the microphone is unplugged", "stream.getAudioTracks()[0].dispatchEvent(new Event('ended'))"),
            ("TK-06 the audio connection closes", "audioSocket.onclose()"),
        ):
            page = opened()
            page.keyboard.down("Space")
            talking(page)
            page.evaluate(event)
            ended(name + " with the key held", page, "ptt release")

        page = opened()
        page.keyboard.down("Space")
        talking(page)
        page.evaluate("document.querySelector('input, textarea').focus()")
        page.keyboard.up("Space")
        ended("TK-07 Space let go after the focus moved", page, "ptt release")

        page = opened("window.noMicrophone = true")
        page.mouse.down()
        ended("TK-08 no microphone: the floor is not held in silence", page, "")
        context.close()
    browser.close()
print(f"{sum(results)}/{len(results)} passed")
sys.exit(0 if all(results) else 1)
