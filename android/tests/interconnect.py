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
                                                     pre_established (with prepare --pre-established)|
                                                     video_private|video_group|video_adhoc|video_alias|video_regroup|
                                                     video_pre_established (with prepare --mcvideo)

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
              'pre_established', 'video_private', 'video_group', 'video_adhoc', 'video_alias', 'video_regroup',
              'video_pre_established')}  # fmt: skip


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
        """As InterconnectLab.ready."""
        self.restarted()
        super().ready()

    # ------------------------------------------------------------------------------
    def restarted(self):
        """A scenario may have restarted the clients: the app is started again then."""
        if self.start() != self.started:
            self.started, self.group = self.start(), 'sip:operations@a.test'
            # The container answers nothing for the first moments.
            self.wait('alice\'s container is back', self.booted, 60)
            self.device.connect()
            self.device.adb('shell', 'am', 'start', '-W', '-n', f'{androidlab.PACKAGE}/.app.MainActivity')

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
class AndroidVideoLab(migration.AndroidVideoLab, AndroidLab):
    """The same with --mcvideo, for the MCVideo scenarios."""

    # Commands with the same arguments, and those that the app answers only once the call is set up or has failed.
    COMMANDS = migration.AndroidVideoLab.COMMANDS | {
        'mcvideo-rejoin': 'video-rejoin', 'mcvideo-receive': 'video-receive', 'mcvideo-stop-receiving': 'video-reception-end',
        'mcvideo-emergency': 'video-emergency', 'mcvideo-imminent': 'video-imminent', 'mcvideo-fa': 'mcvideo-fa',
        'mcvideo-remote-transmit': 'video-remote', 'mcvideo-affiliation-subscribe': 'video-affiliation-subscribe',
        'mcvideo-affiliate-remote': 'video-affiliate-remote', 'mcvideo-select-remote': 'video-remote-select'}  # fmt: skip
    CALLS = {'mcvideo-private': 'video-call', 'mcvideo-private-fa': 'video-call-fa', 'mcvideo-push': 'video-push',
             'mcvideo-pull': 'video-pull', 'mcvideo-ambient': 'video-ambient'}  # fmt: skip

    def __init__(self, name, description):
        super().__init__(name, description)
        self.video_result, self.attempts = None, 0

    # ------------------------------------------------------------------------------
    def ready(self):
        """As InterconnectVideoLab.ready."""
        before = self.started
        self.restarted()
        if self.started != before:
            self.video_group = None
        super().ready()

    # ------------------------------------------------------------------------------
    def status(self, user):
        """As InterconnectLab.status."""
        status = super().status(user)
        if user != 'alice' or not status:
            return status
        video, aliases = self.app('video-status'), self.app('status').get('mcvideo_functional_aliases') or {}
        alerts, keys = self.app('alerts'), self.app('video-keys').get('group_keys') or {}
        call = video.get('active') or {}
        regroups = {one['uri']: one for one in video.get('regroups') or []}
        group = status['mcvideo_selected_group']
        key_group = (regroups.get(group) or {}).get('preconfigured') or group
        session = status['mcvideo_pre_session'] or {}
        adhoc, state = alerts.get('adhoc') or {}, (alerts.get('video') or {}).get('adhoc_alert_state') or ''
        number = re.search(r'\d+', state)
        return status | dict(
            mcvideo_affiliations=[*status['mcvideo_affiliations'], *regroups], mcvideo_group_keys=keys,
            mcvideo_group_key_id=keys.get(key_group), mcvideo_regroups=regroups, mcvideo_regroup_result=self.video_result,
            mcvideo_group=call.get('group'), mcvideo_call_type=call.get('session_type'), mcvideo_peer=call.get('peer'),
            mcvideo_call_protected=bool(call.get('protected')), mcvideo_private_key_id=call.get('pck_id'),
            mcvideo_priority=call.get('priority') or 'normal', mcvideo_participants=call.get('participants') or {},
            mcvideo_receiving=call.get('receiving'), mcvideo_alerts=self.app('video-alerts'),
            mcvideo_pre_session=dict(session, in_use=bool(session.get('call'))) if session.get('state') == 'established' else None,
            mcvideo_target_affiliations=self.app('video-procedures').get('target_affiliations') or {},
            mcvideo_adhoc_alert_state=int(number[0]) if number else 0,
            mcvideo_adhoc_alert_group=(adhoc.get('mcvideo') or adhoc.get('video') or {}).get('group'),
            mcvideo_received_adhoc_alerts={one['group']: one for one in alerts.get('received') or [] if one['adhoc']},
            mcvideo_functional_aliases=aliases.get('active') or [], mcvideo_functional_alias_status_known=aliases.get('subscribed'),
            mcvideo_functional_alias_result=dict(action=aliases.get('last_action'), status=aliases.get('last_status'),
                                                 outcomes=aliases.get('last_outcomes') or {}),
            mcvideo_calling_functional_alias=call.get('calling_alias'),
            mcvideo_called_functional_alias=call.get('called_alias'))  # fmt: skip

    # ------------------------------------------------------------------------------
    def place(self, name, args):
        """As migration.AndroidVideoLab.place; two refusals alike are still two."""
        super().place(name, args)
        if self.failed_call:
            self.attempts += 1
            self.failed_call = dict(self.failed_call, attempt=self.attempts)

    # ------------------------------------------------------------------------------
    def command(self, user, text):
        """As InterconnectLab.command."""
        name, *args = text.split()
        if user != 'alice' or not name.startswith('mcvideo-'):
            super().command(user, text)
        elif name in self.CALLS:
            args = [{'no-control': 'notc'}.get(word, word) for word in args if word != 'auto']
            threading.Thread(target=self.place, args=(self.CALLS[name], args), daemon=True).start()
        elif name == 'mcvideo-adhoc' and args[0] == 'criteria':
            super().command(user, f'mcvideo-adhoc criteria={args[1]}')
        elif name == 'mcvideo-group' and args[0] in {one['uri'] for one in self.app('video-status').get('regroups') or []}:
            super().command(user, f'mcvideo-group {args[0]}')  # affiliated by the notice
        elif name == 'mcvideo-remote-cancel':
            self.app('video-remote', args[0], 'stop')
        elif name == 'mcvideo-adhoc-alert':
            self.app('location-position', '48.2', '16.37')
            self.app('adhoc-alert', *args, *(['video'] if args[0] != 'cancel' else []))
        elif name == 'mcvideo-alert':
            self.app('video-alert', args[0], *(['48.2', '16.37'] if args[0] == 'on' else []),
                     self.status('alice')['mcvideo_selected_group'])  # fmt: skip
        elif name == 'mcvideo-fa-subscribe' and not args:
            pass  # the app follows its user's aliases by itself
        elif name == 'mcvideo-regroup':
            answer = self.app('video-regroup', *args)
            self.video_result = dict(action=args[0], regroup=args[1], status=answer['status'], warning=answer.get('warning') or '')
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
    lab = AndroidVideoLab if args.scenario.startswith('video_') else AndroidLab
    lab(f'android-{args.scenario}', __doc__).run(body)


if __name__ == '__main__':
    main()
