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
                                                     video_pre_established (with prepare --mcvideo)|
                                                     data_private|data_group|data_files|data_alias|data_regroup|
                                                     data_adhoc (with prepare --mcdata --mcdata-pre-established)|
                                                     data_migration (with --mcvideo and --migration too)|
                                                     network (with prepare --migration)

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
from migration import androidlab  # it sets the path to the server's tests
from interconnect_lab import InterconnectDataLab

SCENARIOS = {name: f'interconnect_{name}_scenario' for name in
             ('network', 'adhoc', 'alias', 'regroup', 'regroup_aid', 'temporary', 'chat', 'regroup_calls',
              'pre_established', 'video_private', 'video_group', 'video_adhoc', 'video_alias', 'video_regroup',
              'video_pre_established', 'data_private', 'data_group', 'data_files', 'data_alias', 'data_regroup',
              'data_adhoc', 'data_migration')}  # fmt: skip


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
class AndroidDataLab(InterconnectDataLab, AndroidLab):
    """The same with --mcdata: alice's MCData commands and status are the app's too, in the Linux client's words."""

    TMP = '/data/local/tmp'
    NOTICES = dict(accepted=1, rejected=2, completed=3, deferred=4)
    DISPOSITIONS = dict(UNDELIVERED=(1,), DELIVERED=(2,), READ=(2, 3), DELIVERED_AND_READ=(2, 3, 4))
    # Commands with the same arguments.
    COMMANDS = {'mcdata-pre-establish': 'mcdata-pre-establish', 'mcdata-pre-release': 'mcdata-pre-release',
                'mcdata-gdd-subscribe': 'mcdata-gdd-subscribe', 'mcdata-gdd-unsubscribe': 'mcdata-gdd-unsubscribe',
                'mcdata-msgstore-ctrl': 'msgstore-ctrl', 'mcdata-msgstore': 'msgstore', 'ipcon': 'ipcon', 'ipcon-ping': 'ipcon-ping',
                'fd-accept': 'fd-download', 'fd-reject': 'fd-reject', 'fd-cancel': 'fd-terminate', 'sds-display': 'display'}  # fmt: skip

    storage_limit = False
    follows_others = False  # the app has this for MCPTT and MCVideo
    no_conference = ('alice',)  # the app does not subscribe to the conference event of an SDS session

    def __init__(self, name, description):
        super().__init__(name, description)
        self.results, self.regroup_result, self.failures = {}, None, 0

    # ------------------------------------------------------------------------------
    def status(self, user):
        """As InterconnectLab.status."""
        status = super().status(user)
        if user != 'alice' or not status:
            return status
        try:
            return status | self.mcdata(self.app('status'), self.app('alerts'))
        except (OSError, RuntimeError, ValueError):
            return {}  # between two systems

    # ------------------------------------------------------------------------------
    def mcdata(self, app, alerts):
        """The fields mcdata_... of a Linux client's status."""
        service, aliases = app.get('mcdata') or {}, app.get('mcdata_functional_aliases') or {}
        regroups, files, media = app.get('mcdata_regroups') or {}, app.get('files') or [], app.get('media') or []
        affiliations = [group for group, state in (service.get('affiliations') or {}).items() if state == 'affiliated']
        received = [{'from': one['sender'], 'message_id': one['message_id'], 'conversation_id': one['conversation_id'],
                     'group': one.get('group') or '', 'payloads': [dict(text=one['text'])], 'plane': one['plane'],
                     'functional_alias': one.get('sender_alias'), 'called_functional_alias': one.get('called_alias')}
                    for one in app.get('inbox') or []]  # fmt: skip
        sent = app.get('outbox') or []
        notices = [{'message_id': one['message_id'], 'from': user, 'type': kind} for one in sent
                   for user, name in (one.get('notifications') or {}).items() for kind in self.DISPOSITIONS[name]]  # fmt: skip
        session = next((one for one in reversed(media) if one['kind'] == 'session' and one['state'] == 'open'), None)
        states = [one for one in (alerts.get('mcdata_groups') or {}).values()]
        ipconn = self.app('ipcon-status')
        priority = next((one['priority_states'] for one in reversed(media) if one.get('priority_states')), {})  # of the last group

        def state(name, linux):
            value = next((one[name] for one in states if one.get(name) and '1' not in one[name].split(':')[0]), '')
            return re.sub(r'^\S+', linux, value)

        number = re.search(r'\d+', alerts.get('mcdata_adhoc_alert_state') or '')
        return dict(
            mcdata_authorized=service.get('authorised'), mcdata_affiliated=bool(affiliations),
            mcdata_affiliations=[*affiliations, *regroups], mcdata_regroups=regroups, mcdata_regroup_result=self.regroup_result,
            mcdata_inbox=[one for one in received if one['plane'] == 'signalling'],
            mcdata_media_received=[one for one in received if one['plane'] != 'signalling'],
            mcdata_sent=sent, mcdata_notifications=notices, mcdata_media_notifications=notices,
            mcdata_last_result=self.results.get('sds'), mcdata_fd_last_result=self.results.get('fd'),
            mcdata_media_result=self.results.get('media'), mcdata_media_session=session,
            mcdata_files=[dict(one, message_id=one['id'], file_url=one.get('url') or '',
                               state={'completed': 'downloaded'}.get(one['state'], one['state']))
                          for one in files if one['direction'] == 'incoming'],
            mcdata_files_sent=[dict(one, message_id=one['id'], file_url=one.get('url') or '')
                               for one in files if one['direction'] == 'outgoing'],
            mcdata_file_notifications=[
                {'message_id': one.get('id'), 'from': notice['from'], 'type': self.NOTICES.get(notice['type'])}
                for one in files for notice in one.get('notification_log') or []] + [
                {'message_id': one['message_id'], 'from': notice['from'], 'type': self.NOTICES.get(notice['type'])}
                for one in media for notice in one.get('notification_log') or []],
            mcdata_media_files=[dict(name=one['file'], state=one['state'], message_id=one['message_id'],
                                     hash_verified=one['state'] == 'received')
                                for one in media if one.get('file') and not one['outgoing']],
            mcdata_ipconn=ipconn, mcdata_ipconn_pings=ipconn.get('pings') or [], mcdata_pre_session=app.get('mcdata_pre_session'),
            mcdata_functional_aliases=aliases.get('active') or [],
            mcdata_functional_aliases_take_over_possible=aliases.get('take_over_possible') or [],
            mcdata_group_emergency_state=priority.get('mdeg') or '', mcdata_group_imminent_state=priority.get('mdig') or '',
            mcdata_alert_state=state('mea', 'MDEA') or 'MDEA 1',
            mcdata_alerts_received=self.alerts_by_group(alerts), mcdata_group_dynamic_data=self.app('mcdata-gdd'),
            mcdata_adhoc_alert_state=int(number[0]) if number else 0, mcdata_adhoc_alert=(alerts.get('adhoc') or {}).get('mcdata'),
            mcdata_adhoc_alerts=self.adhoc_alerts(alerts), msgstore=self.store(),
            mcdata_last_krr=self.last_krr(), mcdata_adhoc_redirections=app.get('mcdata_adhoc_redirections') or [],
            mcdata_migratable_systems=app.get('mcdata_migratable_systems') or [],
            mcdata_migration_deauthorized=app.get('mcdata_migration_deauthorized'),
            migration_without_mcdata=app.get('migration_without_mcdata') or '')  # fmt: skip

    # ------------------------------------------------------------------------------
    def last_krr(self):
        """What the app did on its last KMS Redirect Response."""
        for line in reversed(self.app('events', '400')):
            found = re.search(r'to (sip:\S+): sent again after a KMS Redirect Response', str(line))
            if found:
                return dict(target=found[1], result='new MIKEY message')
        return None

    # ------------------------------------------------------------------------------
    def alerts_by_group(self, alerts):
        """The MCData alerts received, {group: {who: alert}}."""
        groups = {}
        for one in alerts.get('received') or []:
            if 'mcdata' in one['services'] and not one['adhoc']:
                groups.setdefault(one['group'], {})[self.ids.get(one['person'], one['person'])] = one  # shown by name
        return groups

    # ------------------------------------------------------------------------------
    def adhoc_alerts(self, alerts):
        """The ad hoc group emergency alerts the app shows."""
        return [{'from': self.ids.get(one['person'], one['person']), 'group': one['group'], 'alert': True} for one in alerts.get('received') or []
                if 'mcdata' in one['services'] and one['adhoc']]  # fmt: skip

    # ------------------------------------------------------------------------------
    def store(self):
        """The message store's objects and the last control request."""
        shown = self.app('msgstore', 'status')
        return dict(control=shown.get('control'), objects={one['id']: one for one in shown.get('objects') or [] if one})

    # ------------------------------------------------------------------------------
    def logged(self, user, name, **fields):
        """As InterconnectLab.logged: of the app, whether it has a group's key, or why the last command failed."""
        if user != 'alice':
            return super().logged(user, name, **fields)
        if name == 'group_key_installed':
            return fields['group_id'] in (self.app('keys').get('group_keys') or {})
        if name == 'client_error':  # why the last command failed, after the command itself
            return fields.get('reason', '') in (self.failure or '')
        raise ValueError(f'alice: {name}')

    # ------------------------------------------------------------------------------
    def restart_clients(self, system, roles):
        """As InterconnectDataLab.restart_clients; the app does not start with its container."""
        super().restart_clients(system, roles)
        self.restarted()

    # ------------------------------------------------------------------------------
    def key_known(self, user, group):
        """As InterconnectDataLab.key_known."""
        return self.logged(user, 'group_key_installed', group_id=group) if user == 'alice' else super().key_known(user, group)

    # ------------------------------------------------------------------------------
    def in_client(self, user, *arguments):
        """As InterconnectDataLab.in_client: the digest of a file the app has downloaded."""
        if user != 'alice':
            return super().in_client(user, *arguments)
        name = Path(arguments[1]).name
        return self.app('fd-hash', self.offered('alice', name)['id'])

    # ------------------------------------------------------------------------------
    def make_file(self, user, label, size=600):
        """As InterconnectDataLab.make_file."""
        if user != 'alice':
            return super().make_file(user, label, size)
        name = self.unique(label) + '.txt'
        path = f'{self.TMP}/{name}'
        self.device.shell(f'head -c {size} /dev/urandom | base64 | tr -d "\\n" | head -c {size} > {path}; chmod 644 {path}')
        return name, self.device.shell(f'sha256sum {path}').split()[0]

    # ------------------------------------------------------------------------------
    def sending(self, kind, name, args):
        """A message or file of the app, which answers once the server has; its result as a Linux client's."""
        try:
            answer = self.app(name, *args)
            self.results[kind] = dict(answer, message_id=answer.get('message_id') or answer.get('id'), warning=answer.get('warning') or '',
                                      status=answer.get('status') or 202)  # fmt: skip
            if kind == 'media':
                self.results[kind] = dict(self.results[kind], state='delivered', status=answer.get('status') or 200)
        except RuntimeError as error:
            self.failures += 1
            code = re.search(r'\b[3-6]\d\d\b', str(error))
            self.results[kind] = dict(message_id=f'refused-{self.failures}', status=int(code[0]) if code else 0, warning=str(error))
            self.failure = str(error)

    # ------------------------------------------------------------------------------
    def command(self, user, text):
        """As InterconnectLab.command."""
        name, *args = text.split()
        if user != 'alice':
            super().command(user, text)
            return
        disposition = {'delivery': 'delivery', 'read': 'read', 'both': 'delivery-read'}
        if name in ('sds', 'sds-group', 'sds-fa', 'sds-adhoc', 'sds-media'):
            asked = disposition.get(args[0])
            options = ['--disposition', asked] if asked else []
            self.sending('media' if name == 'sds-media' else 'sds', name, [*args[bool(asked):], *options])
        elif name == 'sds-session' and args[0] in ('send', 'close', 'rejoin', 'modify'):
            try:
                self.app(name, *args)
            except RuntimeError as error:
                # Closed by the server just before: as a Linux client, which only notes it.
                if args[0] != 'close' or 'no media plane communication is open' not in str(error):
                    raise
        elif name == 'sds-session' and args[-1] == 'cancel':
            self.app('sds-session-priority', args[0], 'off')
        elif name == 'sds-session':
            threading.Thread(target=self.sending, args=('media', name, args), daemon=True).start()
        elif name == 'sds-status':
            self.app(name, *args)
        elif name == 'fd-send':
            # The app always asks for the notifications, and offers no mandatory download: the recipient accepts the file.
            mandatory, args = 'mandatory' in args, [word for word in args if word not in ('mandatory', 'completed')]
            group, target = args[0].startswith('group='), args[0].removeprefix('group=')
            path = f'{self.TMP}/{Path(args[1]).name}'
            self.sending('fd', 'fd-send-group' if group else name, [target, path])
            if mandatory:
                recipient = next(one for one, value in self.ids.items() if value == target)
                file = Path(path).name
                self.wait(f'{recipient} is offered {file}', lambda: self.offered(recipient, file))
                super().command(recipient, f'fd-accept {self.results["fd"]["message_id"]}')
        elif name == 'fd-media':
            options = [word for word in args if word in ('mandatory', 'completed')]
            target, path = [word for word in args if word not in options]
            self.sending('media', name, [target, f'{self.TMP}/{Path(path).name}', *options])
        elif name in ('mcdata-affiliate', 'mcdata-deaffiliate'):
            self.app(name.removeprefix('mcdata-'), args[0], 'mcdata')
        elif name == 'mcdata-regroup':
            self.regroup_result = None
            self.regroup_result = self.app(name, *args)
        elif name == 'mcdata-fa':
            try:
                self.app(name, *args)
            except RuntimeError as error:
                self.failure = str(error)
        elif name == 'mcdata-alert':
            self.app('location-position', '48.2', '16.37')
            group = args[-1].removeprefix('group=')
            self.app('alert', 'off' if args[0] == 'cancel' else 'on', 'mcdata', group)
        elif name == 'mcdata-adhoc-alert':
            self.app('location-position', '48.2', '16.37')
            if args[0] == 'on':
                self.app('adhoc-alert', args[1].removeprefix('criteria='), 'mcdata')
            else:
                self.app('adhoc-alert', 'cancel', *[word.removeprefix('originated-by=') for word in args[1:]])
        elif name in self.COMMANDS:
            self.app(self.COMMANDS[name], *args)
        else:
            super().command(user, text)


# ------------------------------------------------------------------------------
class AndroidMigrationLab(AndroidDataLab, migration.AndroidVideoLab):
    """The lab prepared with --mcvideo, --mcdata and --migration: alice migrates with the three services."""

    all_groups = True

    def __init__(self, name, description):
        super().__init__(name, description)
        self.group = None  # the group of the system alice is in

    # ------------------------------------------------------------------------------
    def status(self, user):
        """As InterconnectLab.status; a service that is not missing is not named, as the Linux client does."""
        status = super().status(user)
        if user == 'alice':
            return {name: value for name, value in status.items() if value or not name.startswith('migration_without_')}
        return status

    # ------------------------------------------------------------------------------
    def command(self, user, text):
        """As InterconnectLab.command."""
        if user == 'alice' and text.split()[0] in ('migrate', 'return'):
            migration.AndroidVideoLab.command(self, user, text)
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
    # The labs whose user changes the system have a group in each.
    lab = {'data_migration': AndroidMigrationLab, 'network': migration.AndroidLab}.get(args.scenario) or {
        'video': AndroidVideoLab, 'data': AndroidDataLab}.get(args.scenario.split('_')[0], AndroidLab)  # fmt: skip
    lab(f'android-{args.scenario}', __doc__).run(body)


if __name__ == '__main__':
    main()
