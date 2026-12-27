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

MCX_OPENMCS_SERVER names another checkout of the server than ../../openmcs-server. The other clients are Linux clients.
"""

import argparse
import ipaddress
import json
import os
from pathlib import Path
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
from interconnect_lab import InterconnectLab  # noqa: E402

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
            {key: app.get(key) for key in ('migratable_systems', 'migrated_to', 'migration_error', 'last_forwarding', 'last_error',
                                          'pre_session')},
            logged_off=app.get('logged_off'), registered=app.get('registered'),
            authorized=service.get('authorised'), affiliated=groups.get(group) == 'affiliated', group_id=group,
            call_state='idle' if state in ('released', 'ended') else state, call_type=call.get('type'),
            private_peer=call.get('peer'), talking=call.get('floor') == 'HAS_PERMISSION',
            received_packets=sum(burst['frames'] for one in ever for burst in one.get('bursts', [])
                                 if burst['direction'] == 'received'))  # fmt: skip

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
def body(lab):
    """The app on the container, then the scenario."""
    lab.device.connect()
    lab.device.install(lab.directory / 'android/client-a', lab.directory / 'a/artifacts/speech')
    scenario.body(lab)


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
    AndroidLab('android-migration', __doc__).run(body)


if __name__ == '__main__':
    main()
