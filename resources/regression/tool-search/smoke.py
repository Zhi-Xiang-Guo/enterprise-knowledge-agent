#!/usr/bin/env python3
"""Exercise tool discovery through the deployed Agent API; credentials stay in memory.

Default cases only query demo data. --approval-fixture temporarily registers the
repository's simulated leave_submit tool and a skill, then removes those exact
fixtures in finally. Run this flag only against a local demo MCP server.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.parse
import urllib.request
import uuid

BASE = os.environ.get('RAGENT_URL', 'http://127.0.0.1:9090/api/ragent')
OUTPUT = Path(__file__).parent / 'results' / time.strftime('%Y%m%d-%H%M%S')


def save(name, data):
    OUTPUT.mkdir(parents=True, exist_ok=True)
    (OUTPUT / (name + '.json')).write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding='utf-8')


class Client:
    def __init__(self):
        self.token = None
        self.token = self.api('/auth/login', {'username': os.environ.get('RAGENT_USER', 'admin'),
                                            'password': os.environ.get('RAGENT_PASSWORD', 'admin')})['token']

    def request(self, path, data=None, method=None):
        headers = {'Content-Type': 'application/json'}
        if self.token:
            headers['Authorization'] = self.token
        body = None if data is None else json.dumps(data, ensure_ascii=False).encode()
        return urllib.request.urlopen(urllib.request.Request(BASE + path, data=body, headers=headers, method=method), timeout=360)

    def api(self, path, data=None, method=None):
        with self.request(path, data, method) as response:
            raw = response.read()
        if not raw.strip():
            return None
        value = json.loads(raw)
        if str(value.get('code')) != '0':
            raise RuntimeError(path + ': ' + str(value.get('message')))
        return value.get('data')

    def stream(self, name, question=None, conversation=None, confirmation=None):
        if confirmation is None:
            params = {'question': question}
            if conversation:
                params['conversationId'] = conversation
            path = '/agent/v1/chat?' + urllib.parse.urlencode(params)
        else:
            path = '/agent/v1/chat/confirm'
        events, lines, event = [], [], 'message'
        start = time.monotonic()
        with self.request(path, confirmation) as response:
            for raw in response:
                line = raw.decode('utf-8').rstrip('\r\n')
                if line.startswith('event:'):
                    event = line[6:].strip()
                elif line.startswith('data:'):
                    lines.append(line[5:].lstrip())
                elif not line and lines:
                    text = '\n'.join(lines)
                    try:
                        data = json.loads(text)
                    except ValueError:
                        data = text
                    events.append({'event': event, 'data': data})
                    if event == 'tool' and data.get('status') in ('done', 'failed', 'denied', 'interrupted'):
                        print(name, data.get('name'), data.get('status'), flush=True)
                    lines = []
                    if event == 'done':
                        break
                    event = 'message'
        result = {'events': events, 'seconds': round(time.monotonic() - start, 2)}
        save(name, result)
        assert any(e['event'] == 'done' for e in events), name + ': missing done'
        meta = next(e['data'] for e in events if e['event'] == 'meta')
        result['conversationId'] = meta['conversationId']
        result['tools'] = [e['data'] for e in events if e['event'] == 'tool' and
                           e['data'].get('status') in ('done', 'failed', 'denied', 'interrupted')]
        result['confirm'] = next((e['data'] for e in events if e['event'] == 'confirm'), None)
        result['finish'] = next((e['data'] for e in events if e['event'] == 'finish'), None)
        print(name, 'seconds', result['seconds'], 'confirmation', bool(result['confirm']), flush=True)
        return result


def normal(result):
    assert result['finish'] and result['finish']['messageStatus'] == 'NORMAL', 'not a normal completion'
    assert not any(t['status'] in ('failed', 'interrupted') for t in result['tools']), result['tools']


def names(result):
    return [t['name'] for t in result['tools'] if t['status'] == 'done']


def restart(container):
    subprocess.run(['docker', 'restart', container], check=True, stdout=subprocess.DEVNULL)
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        state = subprocess.check_output(['docker', 'inspect', '-f', '{{.State.Health.Status}}', container], text=True).strip()
        if state == 'healthy':
            return
        time.sleep(2)
    raise RuntimeError('Backend did not become healthy')


def run(args):
    client = Client()
    summaries = []
    if not args.only_approval:
        first = client.stream('01-search-query', '学习演示：请实时查询张三2026年年假余额，标明模拟数据，简要回答。')
        normal(first)
        assert 'search_tools' in names(first) and 'leave_query' in names(first), names(first)
        assert names(first).index('search_tools') < names(first).index('leave_query')
        summaries.append({'case': 'search-before-query', 'seconds': first['seconds'], 'tools': names(first)})

        reused = client.stream('02-reuse', '请再用当前已加载的 leave_query 实时查询同一个人的年假余额，不需要重新搜索工具。', first['conversationId'])
        normal(reused)
        assert 'leave_query' in names(reused) and 'search_tools' not in names(reused), names(reused)
        summaries.append({'case': 'same-session-reuse', 'seconds': reused['seconds'], 'tools': names(reused)})

        isolated = client.stream('03-new-session', '学习演示：请实时查询张三2026年年假余额，标明模拟数据，简要回答。')
        normal(isolated)
        assert 'search_tools' in names(isolated) and 'leave_query' in names(isolated), names(isolated)
        summaries.append({'case': 'new-session-search', 'seconds': isolated['seconds'], 'tools': names(isolated)})

        missing = client.stream('04-no-match', '请只调用 search_tools 搜索“星际飞船”，没有命中就明确告诉我没有，不要调用其它工具。')
        normal(missing)
        assert names(missing) == ['search_tools'], names(missing)
        output = json.loads(missing['tools'][0]['result'])
        assert output['tools'] == [], output
        summaries.append({'case': 'no-match', 'seconds': missing['seconds'], 'tools': names(missing)})

    if args.approval_fixture:
        node_id = skill_id = None
        code = 'tool_search_smoke_' + uuid.uuid4().hex[:10]
        try:
            node_id = client.api('/intent-tree', dict(intentCode=code, name='工具搜索回归模拟请假',
                level=2, parentCode='learning-demo', kind=2, enabled=1, mcpToolId='leave_submit',
                requireConfirm=1, description='工具搜索回归专用的模拟请假提交', examples=['申请一天事假']))
            skill_id = client.api('/agent-skills', dict(skillCode=code, name='工具搜索回归模拟请假',
                description='回归自测：提交模拟请假时先加载本手册', enabled=True, sortOrder=100,
                toolIds=['leave_submit'], content='这是本地模拟自测。用户提供假期类型、起止日期和事由后，直接发起 leave_submit 调用，由系统生成确认卡并暂停等待用户操作。不要用聊天文字代替系统确认卡；不要替用户编造参数或自行批准。'))
            question = '本地模拟自测：请加载技能 ' + code + '，提交2026-10-12当天一天事假，事由“工具搜索回归自测”。参数已核对，请直接发起 leave_submit 调用以生成系统确认卡，等待我在卡片上操作，不要只用文字询问。'
            pending = client.stream('05-skill-approval', question)
            assert pending['confirm'], 'missing confirmation'
            assert 'load_skill' in names(pending) and 'leave_submit' not in names(pending)
            if args.restart_container:
                restart(args.restart_container)
                client = Client()
            approved = client.stream('06-approved', confirmation=dict(conversationId=pending['conversationId'],
                messageId=pending['confirm']['messageId'], approved=True))
            normal(approved)
            assert names(approved).count('leave_submit') == 1, names(approved)
            summaries.append({'case': 'skill-approval-resume', 'restarted': bool(args.restart_container), 'tools': names(approved)})

            pending = client.stream('07-denial-pending', question)
            assert pending['confirm'], 'missing confirmation'
            denied = client.stream('08-denied', confirmation=dict(conversationId=pending['conversationId'],
                messageId=pending['confirm']['messageId'], approved=False))
            normal(denied)
            assert 'leave_submit' not in names(denied), names(denied)
            summaries.append({'case': 'denial-no-execution', 'tools': names(denied)})
        finally:
            if skill_id:
                client.api('/agent-skills/' + str(skill_id), method='DELETE')
            if node_id:
                client.api('/intent-tree/' + str(node_id), method='DELETE')
    save('summary', {'status': 'PASS', 'cases': summaries})
    print('PASS', OUTPUT, flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--approval-fixture', action='store_true')
    parser.add_argument('--only-approval', action='store_true', help='Only rerun the approval fixture cases')
    parser.add_argument('--restart-container', help='Restart this local backend between confirmation and approval')
    args = parser.parse_args()
    if (args.restart_container or args.only_approval) and not args.approval_fixture:
        parser.error('--restart-container requires --approval-fixture')
    run(args)
