#!/usr/bin/env python3
"""Exercise initialize -> tools/list -> tools/call on the local MCP server."""
import json
import os
import urllib.request
from demo import RESULTS, save


def main():
    url = os.environ.get('RAGENT_MCP_URL', 'http://127.0.0.1:9099/mcp')
    headers = {'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream'}
    counter = 0

    def rpc(method, params=None, notification=False):
        nonlocal counter
        counter += 1
        body = {'jsonrpc': '2.0', 'method': method}
        if not notification:
            body['id'] = counter
        if params is not None:
            body['params'] = params
        req = urllib.request.Request(url, data=json.dumps(body).encode(), headers=headers)
        with urllib.request.urlopen(req, timeout=30) as response:
            session = response.headers.get('Mcp-Session-Id')
            if session:
                headers['Mcp-Session-Id'] = session
            content_type = response.headers.get('Content-Type', '')
            if notification or response.status == 202:
                return None
            if 'text/event-stream' in content_type:
                for line in response:
                    if line.startswith(b'data:'):
                        result = json.loads(line[5:])
                        if result.get('id') == counter:
                            break
                else:
                    raise RuntimeError('MCP stream ended without result')
            else:
                result = json.load(response)
        if 'error' in result:
            raise RuntimeError(str(result['error']))
        return result['result']

    init = rpc('initialize', {'protocolVersion': '2025-03-26', 'capabilities': {},
                             'clientInfo': {'name': 'ragent-learning-probe', 'version': '1.0'}})
    headers['MCP-Protocol-Version'] = init['protocolVersion']
    rpc('notifications/initialized', notification=True)
    tools = rpc('tools/list')['tools']
    print('MCP_INITIALIZED', init['serverInfo'], 'tools=', len(tools), flush=True)
    selected = ['current_date', 'leave_query', 'asset_query']
    save(RESULTS / 'mcp-catalog.json', {'server': init, 'tools': [t for t in tools if t['name'] in selected]})
    results = []
    for name, args in [('current_date', {}),
                       ('leave_query', {'employeeName': '张三', 'year': 2026, 'leaveType': '年假', 'queryType': 'balance'}),
                       ('asset_query', {'employeeName': '张三', 'assetType': '笔记本电脑', 'queryType': 'renewal'})]:
        tool = next(t for t in tools if t['name'] == name)
        if tool.get('annotations', {}).get('readOnlyHint') is not True:
            raise RuntimeError('Probe only calls explicitly read-only tools: ' + name)
        result = rpc('tools/call', {'name': name, 'arguments': args})
        results.append({'tool': name, 'arguments': args, 'result': result})
        print('MCP_RESULT', name, json.dumps(result, ensure_ascii=False)[:2400], flush=True)
        save(RESULTS / 'mcp-direct.json', results)
        if result.get('isError'):
            raise RuntimeError('MCP tool failed: ' + name)


if __name__ == '__main__':
    main()
