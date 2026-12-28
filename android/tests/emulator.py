#!/usr/bin/env python3
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

"""The MCVideo scenarios of interconnect.py with the app on the Android emulator, which encodes and decodes H.264
where redroid cannot: the pictures alice sends and receives between two systems are compared with those of the others.

  python3 ../openmcs-server/tools/interconnect-lab.py prepare --directory DIR --project NAME --private-call --mcvideo ...
  tests/emulator.py install --directory DIR     alice's client becomes a helper that serves the emulator's network
  python3 ../openmcs-server/tools/interconnect-lab.py up --directory DIR
  tests/emulator.py start --directory DIR       the emulator, its Wi-Fi on system a's network (a TAP: needs sudo)
  tests/emulator.py run --directory DIR --scenario video_private|video_group|...
  tests/emulator.py stop --directory DIR

The Wi-Fi is needed because the app does not register by SIP digest on mobile data. The guest gets a fixed address,
which the servers' configuration names as alice's. MCX_ANDROID_AVD names the virtual device (mcx36), MCX_ANDROID_APK
the APK: the emulator's encoder refuses KEY_PREPEND_HEADER_TO_SYNC_FRAMES, so an app that sets it sends no pictures.
"""

import argparse
import importlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time

import interconnect
import migration

import androidlab

IMAGE = 'mcx-emulator-net:1'
SUBNET, GUEST = '10.254.77.0/24', '10.254.77.200'
PORT, TAP = 5560, 'mcxemu0'
SERIAL = f'emulator-{PORT}'
SDK = Path(os.environ.get('ANDROID_HOME', Path.home() / 'Android/Sdk'))
# The SDK's adb with a server of its own: an older adb server that runs already may show the emulator as offline.
androidlab.ADB = SDK / 'platform-tools/adb'
os.environ.setdefault('ANDROID_ADB_SERVER_PORT', '5038')


# ------------------------------------------------------------------------------
def root(*command):
    """A command as root on this computer."""
    subprocess.run(['sudo', '-n', *command], check=True)


# ------------------------------------------------------------------------------
def install(directory):
    """alice's client becomes the helper: DHCP for the guest, and Docker's names for it."""
    migration.install(directory)
    subprocess.run(['docker', 'build', '-q', '-t', IMAGE, '-'], input='FROM alpine:latest\nRUN apk add --no-cache dnsmasq\n',
                   check=True, text=True, stdout=subprocess.DEVNULL)  # fmt: skip
    home = directory / 'a'
    compose = json.loads((home / 'compose.json').read_text())
    prefix = SUBNET.rsplit('.', 1)[0]
    compose['networks']['mcx']['ipam'] = dict(config=[dict(subnet=SUBNET, ip_range=f'{prefix}.0/25', gateway=f'{prefix}.1')])
    compose['services']['client-a'] = dict(
        image=IMAGE, cap_add=['NET_ADMIN'], networks=dict(mcx=None), depends_on=compose['services']['client-a']['depends_on'],
        command=['dnsmasq', '-k', '--log-facility=-', '--log-dhcp', f'--dhcp-range={GUEST},{GUEST},12h',
                 f'--dhcp-option=3,{prefix}.1'])  # fmt: skip
    (home / 'compose.json').write_text(json.dumps(compose, indent=2) + '\n')
    for path in (home / 'generated').glob('*-server.json'):
        text = path.read_text()
        path.write_text(text.replace('"client-a"', f'"{GUEST}"'))


# ------------------------------------------------------------------------------
def start(directory):
    """The emulator, its Wi-Fi on system a's network."""
    lab = json.loads((directory / 'interconnect.json').read_text())
    network = subprocess.run(['docker', 'network', 'inspect', '-f', '{{.Id}}', f'{lab["project"]}-a_mcx'], check=True,
                             capture_output=True, text=True).stdout.strip()  # fmt: skip
    if not Path(f'/sys/class/net/{TAP}').exists():
        root('ip', 'tuntap', 'add', TAP, 'mode', 'tap', 'user', str(os.getuid()))
    root('ip', 'link', 'set', TAP, 'master', f'br-{network[:12]}', 'up')
    with open(directory / 'emulator.log', 'w', encoding='utf-8') as log:
        process = subprocess.Popen(  # noqa: S603
            [SDK / 'emulator/emulator', '-avd', os.environ.get('MCX_ANDROID_AVD', 'mcx36'), '-read-only', '-port', str(PORT),
             '-wifi-tap', TAP, '-feature', '-WiFiPacketStream', '-no-snapshot', '-no-window', '-no-audio', '-no-boot-anim',
             '-gpu', 'swiftshader_indirect', '-camera-back', 'emulated'],
            stdout=log, stderr=log, start_new_session=True)  # fmt: skip
    (directory / 'emulator.pid').write_text(str(process.pid))
    device = Device(None)
    device.connect(240)
    device.adb('shell', 'svc', 'wifi', 'enable')
    device.adb('shell', 'svc', 'data', 'disable')
    deadline = time.monotonic() + 90
    while f'inet {GUEST}/' not in device.adb('shell', 'ip', '-4', 'addr', 'show', 'wlan0', check=False):
        if time.monotonic() > deadline:
            raise RuntimeError('the emulator got no address on the lab\'s network')
        time.sleep(2)
    device.adb('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
    device.adb('shell', 'wm', 'dismiss-keyguard')
    device.adb('shell', 'svc', 'power', 'stayon', 'true')


# ------------------------------------------------------------------------------
def stop(directory):
    """End the emulator this lab started, and its TAP."""
    pid = directory / 'emulator.pid'
    if pid.exists():
        subprocess.run([str(androidlab.ADB), '-s', SERIAL, 'emu', 'kill'], capture_output=True)
        time.sleep(5)
        try:
            os.killpg(int(pid.read_text()), signal.SIGTERM)
        except ProcessLookupError:
            pass
        pid.unlink()
    if Path(f'/sys/class/net/{TAP}').exists():
        root('ip', 'link', 'delete', TAP)


# ------------------------------------------------------------------------------
class Device(androidlab.Device):
    """The emulator; its container is the helper."""

    def __init__(self, lab):
        self.container = f'{lab.lab["project"]}-a-client-a-1' if lab else ''
        self.client, self.redroid, self.serial = 'alice', False, SERIAL


# ------------------------------------------------------------------------------
class EmulatorLab(interconnect.AndroidVideoLab):
    """The MCVideo lab, with the app's pictures compared as a Linux client's are."""

    without_camera = ()

    # ------------------------------------------------------------------------------
    def equal_pictures(self, sender, receiver):
        """As InterconnectVideoLab.equal_pictures; the app's fingerprints are of the coded pictures, which the Linux client
        gives beside those of the decoded ones, and what the app received it must have decoded too."""
        if 'alice' not in (sender, receiver):
            return migration.InterconnectVideoLab.equal_pictures(self, sender, receiver)
        sent, received = ((self.video(user, f'{side}_{"frames" if user == "alice" else "units"}') or {})
                          for user, side in ((sender, 'sent'), (receiver, 'received')))  # fmt: skip
        common = received.keys() & sent.keys()
        if any(sent[stamp] != received[stamp] for stamp in common):
            return -1
        return min(len(common), self.app('video-status').get('decoded') or 0) if receiver == 'alice' else len(common)

    # ------------------------------------------------------------------------------
    def pictures(self, label, sender, viewers, others=(), ask=True, end=True):
        """As InterconnectVideoLab.pictures."""
        migration.InterconnectVideoLab.pictures(self, label, sender, viewers, others, ask, end)

    # ------------------------------------------------------------------------------
    def sound(self, label, sender, viewers):
        """As InterconnectVideoLab.sound among the Linux clients; to or from the app, whose sound is the microphone's
        and not known here, that it arrives."""
        linux = [user for user in viewers if user != 'alice']
        if sender != 'alice':
            before = self.heard()
            super().sound(label, sender, linux)
            if 'alice' in viewers:
                self.wait(f'{label} the sound of {sender} arrives at alice', lambda: self.heard() >= before + 50)
            return
        counts = {user: len(self.video(user, 'received_sound') or {}) for user in linux}
        self.command('alice', 'mcvideo-transmit')
        self.wait(f'{label} the sound of alice arrives at {", ".join(linux)}',
                  lambda: all(len(self.video(user, 'received_sound') or {}) >= counts[user] + 50 for user in linux))
        self.command('alice', 'mcvideo-end')
        self.wait(f'{label} alice ends the transmission',
                  lambda: not any(self.video(user, 'transmitting') or self.video(user, 'transmitter')
                                  for user in ('alice', *linux)))  # fmt: skip

    # ------------------------------------------------------------------------------
    def heard(self):
        """The sound packets the app received in its call."""
        return (self.app('video-status').get('active') or {}).get('audio_received') or 0


# ------------------------------------------------------------------------------
def main():
    """Run one command."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('command', choices=['install', 'start', 'run', 'stop'])
    parser.add_argument('--directory', type=Path, required=True)
    parser.add_argument('--scenario', choices=sorted(name for name in interconnect.SCENARIOS if name.startswith('video_')))
    args = parser.parse_args()
    directory = args.directory.resolve()
    if args.command != 'run':
        dict(install=install, start=start, stop=stop)[args.command](directory)
        return
    if not args.scenario:
        parser.error('run needs --scenario')
    scenario = importlib.import_module(interconnect.SCENARIOS[args.scenario])
    migration.Device = Device

    # ------------------------------------------------------------------------------
    def body(lab):
        """The app on the emulator, then the scenario."""
        lab.device.install(lab.directory / 'android/client-a', lab.directory / 'a/artifacts/speech')
        lab.device.adb('shell', 'pm', 'grant', androidlab.PACKAGE, 'android.permission.CAMERA')
        scenario.body(lab)

    sys.argv = [sys.argv[0], '--directory', str(directory)]
    EmulatorLab(f'emulator-{args.scenario}', __doc__).run(body)


if __name__ == '__main__':
    main()
