#!/usr/bin/env python3
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

"""The scenarios of the server's lab of two interconnected systems (openmcs-server tools/interconnect-lab.py) with this
app as alice of system a, who asks for most of the calls, regroups and temporary groups. The other clients are Linux clients.

  python3 ../openmcs-server/tools/interconnect-lab.py prepare --directory DIR --project NAME --private-call ...
  tests/interconnect.py install --directory DIR     alice's client becomes a redroid container (before the lab's up)
  python3 ../openmcs-server/tools/interconnect-lab.py up --directory DIR
  tests/interconnect.py run --directory DIR --scenario adhoc|alias|regroup|regroup_aid|temporary|
                                                     chat|regroup_calls (with prepare --priority)|
                                                     pre_established (with prepare --pre-established)

MCX_OPENMCS_SERVER names another checkout of the server than ../../openmcs-server.
"""

import argparse
import importlib
from pathlib import Path
import re
import subprocess
import sys
import threading

import migration
from migration import androidlab

SCENARIOS = {name: f'interconnect_{name}_scenario' for name in
             ('adhoc', 'alias', 'regroup', 'regroup_aid', 'temporary', 'chat', 'regroup_calls',
              'pre_established')}  # fmt: skip


# ------------------------------------------------------------------------------
class AndroidLab(migration.AndroidLab):
    """The lab of tests/migration.py, with alice's commands and status for these scenarios."""

    all_groups = False
    one_talker = True  # the app has no multi-talker floor control (docs/coverage-90/MCPTT_AUDIT.md, X2)

    def __init__(self, name, description):
        super().__init__(name, description)
        self.group = 'sip:operations@a.test'
        self.result, self.xcap = None, dict(seq=0)
        self.failure, self.started = '', self.start()

    # ------------------------------------------------------------------------------
    def start(self):
        """When alice's container started."""
        return subprocess.run(['docker', 'inspect', '-f', '{{.State.StartedAt}}', self.device.container], check=True,
                              capture_output=True, text=True).stdout  # fmt: skip

    # ------------------------------------------------------------------------------
    def booted(self):
        """Commands can be run in alice's container."""
        return not subprocess.run(['docker', 'exec', self.device.container, 'true'], capture_output=True).returncode

    # ------------------------------------------------------------------------------
    def ready(self):
        """As InterconnectLab.ready. A scenario may have restarted the clients: the app is started again then."""
        if self.start() != self.started:
            self.started, self.group = self.start(), 'sip:operations@a.test'
            # The container answers nothing for the first moments.
            self.wait('alice\'s container is back', self.booted, 60)
            self.device.connect()
            self.device.adb('shell', 'am', 'start', '-W', '-n', f'{androidlab.PACKAGE}/.app.MainActivity')
        super().ready()

    # ------------------------------------------------------------------------------
    def status(self, user):
        """As InterconnectLab.status."""
        status = super().status(user)
        if user != 'alice' or not status:
            return status
        talker, regroups, alerts = self.talker(), self.regroups(), self.app('alerts')
        call = (self.app('status').get('calls') or [{}])[-1]
        aliases = self.app('status').get('functional_aliases') or {}
        code = re.search(r'\b[3-6]\d\d\b', self.failure)
        if call.get('hidden'):  # an ambient listening call the user is not shown (TS 24.379 clause 11.1.6.2.0)
            status['call_state'] = 'idle'
        return status | dict(affiliated=status['affiliated'] or self.group in regroups, regroups=regroups, regroup_result=self.result,
                             xcap_last=self.xcap, talkers=[talker] if talker else [],
                             priority=call.get('priority') or 'normal',
                             conference_participants=list((call.get('conference') or {}).get('participants') or {}),
                             last_error=self.failure, last_call_failure=dict(status=int(code[0]) if code else 0, warning=self.failure),
                             active_functional_aliases=aliases.get('active') or [],
                             last_fa_result=dict(action=aliases.get('last_action'), status=aliases.get('last_status'),
                                                 outcomes=aliases.get('last_outcomes') or {}),
                             adhoc_alert_state=alerts.get('adhoc_alert_state') or '',
                             adhoc_alert_group=((alerts.get('adhoc') or {}).get('mcptt') or {}).get('group'),
                             received_adhoc_alerts={one['group']: one for one in alerts.get('received') or [] if one['adhoc']})  # fmt: skip

    # ------------------------------------------------------------------------------
    def place(self, name, args):
        """A call, which the app answers for once it is set up or has failed."""
        try:
            self.app(name, *args)
        except RuntimeError as error:
            self.failure = str(error)

    # ------------------------------------------------------------------------------
    def regroups(self):
        """The regroups and temporary groups the app was told of."""
        return self.app('regroups').get('regroups') or {}

    # ------------------------------------------------------------------------------
    def talker(self):
        """Who has the floor in alice's call, other than alice."""
        calls = self.app('status').get('calls') or []
        talker = calls[-1].get('talker') if calls else None
        return talker if talker != self.ids['alice'] else None

    # ------------------------------------------------------------------------------
    def command(self, user, text):
        """As InterconnectLab.command."""
        name, *args = text.split()
        if user != 'alice':
            super().command(user, text)
        elif name == 'group':
            # A Linux client is affiliated to the group it selects; the app stays in the constituent group of a regroup.
            self.group = args[0]
            if self.group not in self.regroups():
                self.app('monitor', self.group)
        elif name == 'call' and args:
            self.failure = ''
            threading.Thread(target=self.place, args=('group', [self.group, *args]), daemon=True).start()
        elif name in ('emergency', 'imminent'):
            self.app('priority', name, *args)
        elif name in ('adhoc', 'chat', 'private', 'private-fa', 'first-to-answer-fa'):
            self.failure = ''
            if name == 'chat':
                args = [self.group, *args]
            args = args or [self.group]
            threading.Thread(target=self.place, args=(name, args), daemon=True).start()
        elif name == 'adhoc-alert':
            # An alert needs a location, which the container has not.
            self.app('location-position', '48.2', '16.37')
            self.app(name, *args)
        elif name == 'ambient-source':
            self.app(name, f'{androidlab.FILES}/speech/{Path(args[0]).name}')
        elif name == 'answer-mode':
            self.app(name, 'automatic' if args[0] == 'auto' else args[0])
        elif name == 'regroup':
            self.result = {key: value or '' for key, value in self.app(name, *args).items()}
        elif name in ('temporary-create', 'temporary-delete'):
            self.xcap = dict(seq=self.xcap['seq'] + 1, status=self.app(name, *args)['status'])
        else:
            super().command(user, text)


# ------------------------------------------------------------------------------
def main():
    """Run one command."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('command', choices=['install', 'run'])
    parser.add_argument('--directory', type=Path, required=True)
    parser.add_argument('--scenario', choices=sorted(SCENARIOS))
    args = parser.parse_args()
    if args.command == 'install':
        migration.install(args.directory.resolve())
        return
    if not args.scenario:
        parser.error('run needs --scenario')
    scenario = importlib.import_module(SCENARIOS[args.scenario])

    # ------------------------------------------------------------------------------
    def body(lab):
        """The app on the container, then the scenario."""
        lab.device.connect()
        lab.device.install(lab.directory / 'android/client-a', lab.directory / 'a/artifacts/speech')
        scenario.body(lab)

    sys.argv = [sys.argv[0], '--directory', str(args.directory)]
    AndroidLab(f'android-{args.scenario}', __doc__).run(body)


if __name__ == '__main__':
    main()
