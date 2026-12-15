#!/usr/bin/env python3
"""Verify public GitHub + DeepWiki over MCP, then through the real Agent/LLM."""
import importlib.util
import json
import os
from pathlib import Path
import time
import urllib.request

HERE = Path(__file__).resolve().parent
OUTPUT = HERE / 'results' / time.strftime('%Y%m%d-%H%M%S')


def save(name, value):
    OUTPUT.mkdir(parents=True, exist_ok=True)
    (OUTPUT / (name + '.json')).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')


class Mcp:
    def __init__(self, url):
        self.url, self.counter = url, 0
        self.headers = {'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream'}
        self.initialization = self.rpc('initialize', {'protocolVersion': '2025-06-18', 'capabilities': {},
                                                    'clientInfo': {'name': 'ragent-public-regression', 'version': '1'}})
        self.headers['MCP-Protocol-Version'] = self.initialization['protocolVersion']
        self.rpc('notifications/initialized', notification=True)

    def rpc(self, method, params=None, notification=False):
        self.counter += 1
        body = {'jsonrpc': '2.0', 'method': method}
        if not notification:
            body['id'] = self.counter
        if params is not None:
            body['params'] = params
        req = urllib.request.Request(self.url, json.dumps(body).encode(), headers=self.headers)
        with urllib.request.urlopen(req, timeout=90) as response:
            if response.headers.get('Mcp-Session-Id'):
                self.headers['Mcp-Session-Id'] = response.headers['Mcp-Session-Id']
            if notification or response.status == 202:
                return None
            if 'text/event-stream' in response.headers.get('Content-Type', ''):
                for line in response:
                    if line.startswith(b'data:'):
                        result = json.loads(line[5:])
                        if result.get('id') == self.counter:
                            break
                else:
                    raise RuntimeError('MCP response missing')
            else:
                result = json.load(response)
        if 'error' in result:
            raise RuntimeError(str(result['error']))
        return result['result']

    def tools(self):
        tools, params, seen = [], {}, set()
        while True:
            page = self.rpc('tools/list', params)
            tools.extend(page['tools'])
            cursor = page.get('nextCursor')
            if not cursor:
                return tools
            assert cursor not in seen, 'Repeated pagination cursor'
            seen.add(cursor)
            params = {'cursor': cursor}

    def close(self):
        if 'Mcp-Session-Id' in self.headers:
            try:
                with urllib.request.urlopen(urllib.request.Request(self.url, headers=self.headers, method='DELETE'), timeout=10):
                    pass
            except Exception:
                pass


def direct():
    evidence = []
    cases = [
        ('github_public', os.environ.get('RAGENT_MCP_URL', 'http://127.0.0.1:9099/mcp'), [
            ('get_repository', {'owner': 'modelcontextprotocol', 'repo': 'java-sdk'}),
            ('search_issues', {'owner': 'modelcontextprotocol', 'repo': 'java-sdk', 'state': 'open', 'limit': 3})]),
        ('deepwiki', 'https://mcp.deepwiki.com/mcp', [
            ('read_wiki_structure', {'repoName': 'modelcontextprotocol/java-sdk'})]),
    ]
    for name, url, calls in cases:
        client = Mcp(url)
        try:
            catalog = client.tools()
            names = {tool['name'] for tool in catalog}
            selected = [tool for tool in catalog if tool['name'] in {call[0] for call in calls}]
            save(name + '-catalog', {'serverInfo': client.initialization['serverInfo'], 'tools': selected,
                                    'toolCount': len(catalog)})
            for tool, args in calls:
                assert tool in names, (name, tool, names)
                started = time.monotonic()
                result = client.rpc('tools/call', {'name': tool, 'arguments': args})
                entry = {'service': name, 'tool': tool, 'arguments': args, 'result': result,
                         'seconds': round(time.monotonic() - started, 3)}
                save(name + '-' + tool, entry)
                assert not result.get('isError'), entry
                texts = '\n'.join(part.get('text', '') for part in result.get('content', []))
                assert texts.strip(), entry
                if name == 'github_public':
                    value = json.loads(texts)
                    assert value['repository'] == 'modelcontextprotocol/java-sdk'
                    if tool == 'get_repository':
                        assert value['full_name'] == 'modelcontextprotocol/java-sdk'
                    else:
                        assert isinstance(value['issues'], list)
                        assert all('/issues/' in issue['html_url'] for issue in value['issues'])
                else:
                    assert 'modelcontextprotocol/java-sdk' in texts and len(texts) > 100
                evidence.append({k: entry[k] for k in ['service', 'tool', 'seconds']})
                print('MCP PASS', name, tool, entry['seconds'], flush=True)
        finally:
            client.close()
    return evidence


def agent():
    spec = importlib.util.spec_from_file_location('tool_smoke', HERE.parent / 'tool-search' / 'smoke.py')
    old = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(old)
    old.OUTPUT = OUTPUT
    client = old.Client()
    results = []
    first = client.stream('agent-01-github', '请使用 GitHub 工具实时查询公开仓库 modelcontextprotocol/java-sdk 的最新概况，以及最近更新的3条未关闭 Issue（排除 PR，不限定标签）。给出数据来源和链接，简要回答。')
    old.normal(first)
    names = old.names(first)
    assert 'search_tools' in names, names
    assert 'github_public__get_repository' in names and 'github_public__search_issues' in names, names
    assert names.index('search_tools') < names.index('github_public__get_repository'), names
    results.append({'case': 'github-search-and-call', 'tools': names, 'seconds': first['seconds'], 'conversationId': first['conversationId']})
    second = client.stream('agent-02-deepwiki', '请用 DeepWiki 工具读取 modelcontextprotocol/java-sdk 的文档目录，只列出前三个主题，不需要阅读全文。')
    old.normal(second)
    names = old.names(second)
    assert 'search_tools' in names and 'deepwiki__read_wiki_structure' in names, names
    results.append({'case': 'deepwiki-search-and-call', 'tools': names, 'seconds': second['seconds'], 'conversationId': second['conversationId']})
    third = client.stream('agent-03-reuse', '请用刚才已加载的 GitHub 仓库概况工具再次实时查询 modelcontextprotocol/java-sdk，仅回答 Stars 数量和来源链接；不需要重新搜索工具。', first['conversationId'])
    old.normal(third)
    names = old.names(third)
    assert 'github_public__get_repository' in names and 'search_tools' not in names, names
    results.append({'case': 'same-session-reuse', 'tools': names, 'seconds': third['seconds'], 'conversationId': third['conversationId']})
    return results


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--direct-only', action='store_true')
    args = parser.parse_args()
    report = {'status': 'RUNNING', 'startedAt': time.strftime('%Y-%m-%dT%H:%M:%S%z')}
    try:
        report['direct'] = direct()
        if not args.direct_only:
            report['agent'] = agent()
        report['status'] = 'PASS'
    except Exception as exc:
        report['status'] = 'FAIL'
        report['error'] = str(exc)
        raise
    finally:
        save('summary', report)
        print(report['status'], OUTPUT, flush=True)
