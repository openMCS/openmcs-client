#!/usr/bin/env python3
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

"""The scenarios of the server's lab of two interconnected systems (openmcs-server tools/interconnect-lab.py) with this
app as alice of system a, who asks for the regroups and temporary groups. The other clients are Linux clients.

  python3 ../openmcs-server/tools/interconnect-lab.py prepare --directory DIR --project NAME --private-call ...
  tests/interconnect.py install --directory DIR     alice's client becomes a redroid container (before the lab's up)
  python3 ../openmcs-server/tools/interconnect-lab.py up --directory DIR
  tests/interconnect.py run --directory DIR --scenario regroup|temporary

MCX_OPENMCS_SERVER names another checkout of the server than ../../openmcs-server.
"""

import argparse
import importlib
from pathlib import Path
import sys

import migration

SCENARIOS = {name: f'interconnect_{name}_scenario' for name in ('regroup', 'temporary')}


# ------------------------------------------------------------------------------
class AndroidLab(migration.AndroidLab):
    """The lab of tests/migration.py, with alice's commands and status for these scenarios."""

    all_groups = False

    def __init__(self, name, description):
        super().__init__(name, description)
        self.group = 'sip:operations@a.test'
        self.result, self.xcap = None, dict(seq=0)

    # ------------------------------------------------------------------------------
    def status(self, user):
        """As InterconnectLab.status."""
        status = super().status(user)
        if user != 'alice' or not status:
            return status
        talker, regroups = self.talker(), self.regroups()
        return status | dict(affiliated=status['affiliated'] or self.group in regroups, regroups=regroups, regroup_result=self.result,
                             xcap_last=self.xcap, talkers=[talker] if talker else [])  # fmt: skip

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
