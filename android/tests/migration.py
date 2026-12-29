#!/usr/bin/env python3
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

"""The migration scenario of the server's lab of two systems (openmcs-server tools/interconnect-lab.py, TS 24.379 clause
7A), with this app as alice, the user who migrates.

  python3 ../openmcs-server/tools/interconnect-lab.py prepare --directory DIR --project NAME --migration --private-call ...
  tests/migration.py install --directory DIR     alice's client becomes a redroid container (before the lab's up)
  python3 ../openmcs-server/tools/interconnect-lab.py up --directory DIR
  tests/migration.py run --directory DIR         the app on it, then the steps of interconnect_migration_scenario.py

In a lab prepared with --mcvideo the steps are those of interconnect_video_migration_scenario.py; redroid can
neither encode nor decode H.264 (its graphics allocator has no buffers for it), so pictures are checked only from the
others to the app, as received, not as decoded (tests/video.py checks them on phones).

MCX_OPENMCS_SERVER names another checkout of the server than ../../openmcs-server. The other clients are Linux clients.
"""

import argparse
import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import time

ANDROID = Path(__file__).resolve().parents[1]
SERVER = Path(os.environ.get('MCX_OPENMCS_SERVER') or ANDROID.parents[1] / 'openmcs-server')
sys.path[:0] = [str(ANDROID / 'lab'), str(SERVER / 'tests/integration')]

import androidlab  # noqa: E402
import interconnect_migration_scenario as scenario  # noqa: E402
import interconnect_video_migration_scenario as video_scenario  # noqa: E402
from interconnect_lab import InterconnectLab, InterconnectVideoLab  # noqa: E402

THERE = 'b.test'


# ------------------------------------------------------------------------------
def own_networks(service):
    """The networks of a service of the lab, {name: settings}; a list of names has none."""
    networks = service.get('networks') or ['mcx']
    return networks if isinstance(networks, dict) else dict.fromkeys(networks)


# ------------------------------------------------------------------------------
def install(directory):
    """Replace alice's client in the prepared lab by a redroid container, and write the app's provisioning."""
    home, there = directory / 'a', directory / 'b'
    ref = json.loads((home / 'generated/client-a.json').read_text())
    site = json.loads((home / 'generated/site.json').read_text())
    compose = json.loads((home / 'compose.json').read_text())
    old = compose['services']['client-a']
    clear = '--disable-tls' in json.dumps(compose['services']['mcptt-server']['command'])
    bundle = directory / 'android/client-a'
    config = androidlab.provisioning(ref, site, 'client-a', clear)
    if ref.get('mcvideo', {}).get('pre_established'):
        config['mcvideo']['pre_established'] = True  # TS 24.281 clause 8
    # What no document gives of the partner system (README, "Partner systems").
    certificates = [(home, 'client-a', bundle)]
    if THERE in ref.get('partners', {}):
        sip = ref['partners'][THERE]['sip']
        config['partners'] = {THERE: dict(sip=dict(
            proxy=f'sip-core.{THERE}', proxy_port=5060 if clear else 5061, private_user_id=sip['username'],
            password=sip['password']))}  # fmt: skip
        if 'security' in ref['partners'][THERE]:
            # The GMS as it names itself in its key messages; the user profile gives its address behind the HTTP proxy.
            config['partners'][THERE]['security'] = dict(gms_uri=ref['partners'][THERE]['security']['gms_uri'])
        if 'endpoints' in ref['partners'][THERE]:  # the message store and the notification server of its MCData service
            config['partners'][THERE]['mcdata'] = ref['partners'][THERE]['endpoints']
        certificates.append((there, 'client-d', bundle / 'partners' / THERE))
    for _, _, target in certificates:
        target.mkdir(parents=True)
    (bundle / 'bundle.json').write_text(json.dumps(config, indent=2) + '\n')
    for system, role, target in certificates:
        for source, name in (('ca.crt', 'ca.crt'), (f'{role}.crt', 'client.crt'), (f'{role}.key', 'client.key')):
            shutil.copyfile(system / 'generated/tls' / source, target / name)
    # Redroid takes its address, gateway and DNS server from eth0; Android manages every ethN, and would take the
    # address of the other one away.
    networks = {name: dict(one or {}, interface_name='eth0' if name == 'mcx' else 'partner0', priority=int(name == 'mcx'))
                for name, one in own_networks(old).items()}  # fmt: skip
    compose['services']['client-a'] = dict(
        image=androidlab.REDROID, hostname='client-a', privileged=True, networks=networks,
        depends_on=old['depends_on'], tmpfs=['/sys/class/power_supply'],
        command=['androidboot.redroid_gpu_mode=guest', 'androidboot.redroid_net_ndns=1',
                 'androidboot.redroid_net_dns1=127.0.0.11', 'androidboot.use_memfd=true'])  # fmt: skip
    (home / 'compose.json').write_text(json.dumps(compose, indent=2) + '\n')


# ------------------------------------------------------------------------------
class Device(androidlab.Device):
    """alice's redroid container, by its address on system a's network."""

    def __init__(self, lab):
        self.container = f'{lab.lab["project"]}-a-client-a-1'
        networks = json.loads(subprocess.run(['docker', 'inspect', self.container], check=True, capture_output=True,
                                             text=True).stdout)[0]['NetworkSettings']['Networks']  # fmt: skip
        self.addresses = [f'{one["IPAddress"]}/{one["IPPrefixLen"]}' for one in networks.values()]
        self.client, self.redroid = 'alice', True
        self.serial = ''

    # ------------------------------------------------------------------------------
    def shell(self, script):
        """A script as root in the container; its output."""
        return subprocess.run(['docker', 'exec', self.container, 'sh', '-c', script], check=True, capture_output=True,
                              text=True).stdout  # fmt: skip

    # ------------------------------------------------------------------------------
    def connect(self, timeout=120):
        """As androidlab.Device.connect. Redroid sets up eth0 only: the other system's network is reached through partner0,
        as a part of Android's one network."""
        deadline = time.monotonic() + timeout
        while '1' not in self.shell('getprop sys.boot_completed') or 'inet ' not in self.shell('ip -4 addr show eth0'):
            if time.monotonic() > deadline:
                raise RuntimeError(f'alice: Android did not boot within {timeout} s')
            time.sleep(1)
        shown = self.shell('ip -4 addr show eth0')
        first = next(address for address in self.addresses if address.split('/')[0] + '/' in shown)
        for other in self.addresses:
            if other != first:
                subnet = ipaddress.ip_interface(other)
                self.shell(f'ip addr replace {other} dev partner0; ip link set partner0 up; '
                           f'ip route replace {subnet.network} dev partner0 src {subnet.ip} table eth0')  # fmt: skip
        self.serial = f'{first.split("/")[0]}:5555'
        super().connect(timeout)


# ------------------------------------------------------------------------------
class AndroidLab(InterconnectLab):
    """The lab, with alice's commands and status those of the app, in the Linux client's words."""

    all_groups = True

    def __init__(self, name, description):
        super().__init__(name, description)
        self.device, self.group, self.talk = Device(self), None, None

    # ------------------------------------------------------------------------------
    def app(self, command, *args):
        """A command of the app's debug control; its answer."""
        answer = self.device.control(command, *args)
        if not answer.get('ok'):
            raise RuntimeError(f'alice {command}: {answer.get("error")}')
        return answer['result']

    # ------------------------------------------------------------------------------
    def status(self, user):
        """As InterconnectLab.status."""
        if user != 'alice':
            return super().status(user)
        try:
            app = self.app('status')
        except (OSError, RuntimeError, ValueError):
            return {}  # between two systems
        service, calls = app.get('mcptt') or {}, app.get('calls') or []
        groups = service.get('affiliations') or {}
        group = self.group or scenario.GROUPS['b' if app.get('migrated_to') else 'a'][0]
        call = calls[-1] if calls else {}
        state = call.get('state') or 'idle'
        state = {'incoming': 'ringing', 'alerting': 'ringing', 'established': 'active'}.get(state, state)
        ever = {one['id']: one for one in [*(app.get('history') or []), *calls]}.values()
        return dict(
            {key: app.get(key) for key in ('migratable_systems', 'migrated_to', 'migration_error', 'migration_choice',
                                          'last_forwarding', 'last_error', 'pre_session')},
            logged_off=app.get('logged_off'), registered=app.get('registered'),
            authorized=service.get('authorised'), affiliated=groups.get(group) == 'affiliated', group_id=group,
            call_state='idle' if state in ('released', 'ended') else state, call_type=call.get('type'),
            private_peer=call.get('peer'), talking=call.get('floor') == 'HAS_PERMISSION',
            received_packets=sum(burst['frames'] for one in ever for burst in one.get('bursts', [])
                                 if burst['direction'] == 'received'))  # fmt: skip

    # ------------------------------------------------------------------------------
    def key_known(self, user, group):
        """As InterconnectLab.key_known."""
        return group in (self.app('keys').get('group_keys') or {}) if user == 'alice' else super().key_known(user, group)

    # ------------------------------------------------------------------------------
    def command(self, user, text):
        """As InterconnectLab.command."""
        if user != 'alice':
            super().command(user, text)
            return
        name, *args = text.split()
        if name in ('migrate', 'return'):
            self.group = None
            self.app(name, *args)
        elif name == 'network':
            self.app(name, args[0], '5000')  # ms: how long it has to stay the same, as the lab's Linux client
        elif name == 'group':
            self.group = args[0]
        elif name == 'affiliate':
            self.app('monitor', self.group)
        elif name == 'call':
            self.app('group', self.status('alice')['group_id'])
        elif name == 'ptt':
            # The app answers at the end of the burst.
            path = f'{androidlab.FILES}/speech/{Path(args[0]).name}'
            self.talk = threading.Thread(target=self.app, args=('ptt', path, '6'))
            self.talk.start()
        else:
            self.app(name, *args)


# ------------------------------------------------------------------------------
class AndroidVideoLab(InterconnectVideoLab, AndroidLab):
    """The same with --mcvideo: alice's MCVideo commands and status are the app's too."""

    # What a Linux client calls the app's debug commands of the same arguments.
    COMMANDS = {'mcvideo-call': 'video-group', 'mcvideo-chat': 'video-chat', 'mcvideo-hangup': 'video-hangup',
                'mcvideo-end': 'video-release', 'mcvideo-pre-establish': 'video-pre-establish', 'mcvideo-adhoc': 'video-adhoc',
                'mcvideo-deaffiliate': 'video-deaffiliate'}  # fmt: skip

    without_camera = ('alice',)

    def __init__(self, name, description):
        super().__init__(name, description)
        self.video_group, self.failed_call = None, None

    # ------------------------------------------------------------------------------
    def status(self, user):
        """As InterconnectLab.status."""
        status = super().status(user)
        if user != 'alice' or not status:
            return status
        try:
            app, video, hashes = self.app('status'), self.app('video-status'), self.app('video-hashes')
            keys, session = self.app('video-keys').get('group_keys') or {}, self.app('video-pre-session')
        except (OSError, RuntimeError, ValueError):
            return {}
        service, call = app.get('mcvideo') or {}, video.get('active') or {}
        affiliated = [group for group, state in (service.get('affiliations') or {}).items() if state == 'affiliated']
        state = {'incoming': 'ringing', 'alerting': 'ringing', 'established': 'active'}.get(call.get('state'), call.get('state') or 'idle')
        own = scenario.GROUPS['b' if app.get('migrated_to') else 'a'][0]
        status |= dict(
            mcvideo_authorized=service.get('authorised'), mcvideo_affiliations=affiliated, mcvideo_affiliated=bool(affiliated),
            mcvideo_selected_group=self.video_group or own, mcvideo_group_key_id=keys.get(self.video_group or own),
            mcvideo_migratable_systems=app.get('mcvideo_migratable_systems'),
            mcvideo_call_state='idle' if state in ('released', 'ended') else state,
            mcvideo_transmitting=call.get('transmission') == 'HAS_PERMISSION', mcvideo_transmitter=call.get('transmitter'),
            mcvideo_frames_received=len(hashes.get('received') or {}), mcvideo_sent_frames=hashes.get('sent') or {},
            mcvideo_received_frames=hashes.get('received') or {}, mcvideo_pre_session=session,
            mcvideo_last_call=self.failed_call,
            mcvideo_adhoc_redirections=[dict(primary_id=one.get('primary'), partner_id=one.get('partner'))
                                        for one in video.get('adhoc_redirections') or []])  # fmt: skip
        if app.get('migration_without_mcvideo'):
            status['migration_without_mcvideo'] = app['migration_without_mcvideo']
        return status

    # ------------------------------------------------------------------------------
    def equal_pictures(self, sender, receiver):
        """As InterconnectVideoLab.equal_pictures. Redroid's H.264 decoder shows nothing ("graphic view map failed"), and
        the app's fingerprints are of the coded picture: for alice, the complete pictures of the sender's stream, by
        their time stamps, received and, in a protected lab, authenticated and decrypted."""
        if receiver != 'alice':
            return super().equal_pictures(sender, receiver)
        return len((self.video(sender, 'sent_frames') or {}).keys() & (self.video('alice', 'received_frames') or {}).keys())

    # ------------------------------------------------------------------------------
    def pictures(self, label, sender, viewers, others=(), ask=True, end=True):
        """As InterconnectVideoLab.pictures; redroid encodes no video, so that the app's own transmissions carry no
        picture: the others see that alice transmits."""
        if sender != 'alice':
            super().pictures(label, sender, viewers, others, ask, end)
            return
        if ask:
            self.command(sender, 'mcvideo-transmit')
        self.wait(f'{label} alice may transmit', lambda: self.video('alice', 'transmitting'))
        self.wait(f'{label} {", ".join(viewers)} see that alice transmits',
                  lambda: all(self.video(user, 'transmitter') for user in viewers))  # fmt: skip
        if end:
            self.command(sender, 'mcvideo-end')
            self.wait(f'{label} alice ends the transmission',
                      lambda: not any(self.video(user, 'transmitting') or self.video(user, 'transmitter')
                                      for user in (sender, *viewers)))  # fmt: skip

    # ------------------------------------------------------------------------------
    def place(self, name, args):
        """A call or a transmission, which the app answers for once it is over or has failed."""
        try:
            self.app(name, *args)
        except RuntimeError as error:
            code = re.search(r'\b[3-6]\d\d\b', str(error))
            self.failed_call = dict(status=int(code[0]) if code else 0, warning=str(error))

    # ------------------------------------------------------------------------------
    def command(self, user, text):
        """As InterconnectLab.command."""
        name, *args = text.split()
        if user != 'alice' or not name.startswith('mcvideo-'):
            if user == 'alice' and name in ('migrate', 'return'):
                self.video_group = None
            super().command(user, text)
        elif name == 'mcvideo-group':
            self.video_group = args[0]
            self.app('video-select', args[0])
            if 'affiliate' in args:
                self.app('video-affiliate', args[0])
        elif name == 'mcvideo-private':
            threading.Thread(target=self.place, args=('video-call', args[:1]), daemon=True).start()
        elif name == 'mcvideo-transmit':
            threading.Thread(target=self.place, args=('video-transmit', ['hold']), daemon=True).start()
        elif name in ('mcvideo-call', 'mcvideo-adhoc', 'mcvideo-chat'):
            if name == 'mcvideo-call':
                args = [self.status('alice')['mcvideo_selected_group'], *args]
            threading.Thread(target=self.place, args=(self.COMMANDS[name], args), daemon=True).start()
        elif name in self.COMMANDS:
            self.app(self.COMMANDS[name], *args)
        else:
            raise ValueError(f'the app has no command for {name}')


# ------------------------------------------------------------------------------
def body(lab):
    """The app on the container, then the scenario."""
    lab.device.connect()
    lab.device.install(lab.directory / 'android/client-a', lab.directory / 'a/artifacts/speech')
    (video_scenario if isinstance(lab, AndroidVideoLab) else scenario).body(lab)


# ------------------------------------------------------------------------------
def main():
    """Run one command."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('command', choices=['install', 'run'])
    parser.add_argument('--directory', type=Path, required=True)
    args = parser.parse_args()
    if args.command == 'install':
        install(args.directory.resolve())
        return
    sys.argv.remove('run')
    video = json.loads((args.directory / 'interconnect.json').read_text()).get('mcvideo')
    lab = AndroidVideoLab('android-video-migration', __doc__) if video else AndroidLab('android-migration', __doc__)
    lab.run(body)


if __name__ == '__main__':
    main()
