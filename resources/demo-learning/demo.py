#!/usr/bin/env python3
"""Additive local RAG/MCP demo. Uses public APIs; never resets existing data.

Credentials stay in memory. Override RAGENT_USER/RAGENT_PASSWORD for a non-default
installation. Downloaded third-party content is local-only and has provenance.
"""
import argparse
import hashlib
import json
import mimetypes
import os
from pathlib import Path
import time
import urllib.parse
import urllib.request
import uuid

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
DATA = HERE / 'data'
RESULTS = HERE / 'results'
REV = '583a61b09869bc3afc4552289171f6ec188f2c76'
RAW = 'https://raw.githubusercontent.com/datawhalechina/all-in-rag/' + REV + '/'
BASE = os.environ.get('RAGENT_URL', 'http://127.0.0.1:9090/api/ragent')
CHAPTERS = ['11_hybrid_search', '12_query_construction', '13_text2sql',
            '14_query_rewriting', '15_advanced_retrieval_techniques']
POLICIES = ['hr/人事制度.md', 'it/IT资产管理.md', 'it/IT支持.md']


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')


class Client:
    def __init__(self):
        self.token = None
        self.token = self.api('/auth/login', {'username': os.environ.get('RAGENT_USER', 'admin'),
                                            'password': os.environ.get('RAGENT_PASSWORD', 'admin')})['token']

    def request(self, path, body=None, content_type='application/json', method=None, timeout=60):
        headers = {'Content-Type': content_type}
        if self.token:
            headers['Authorization'] = self.token
        return urllib.request.urlopen(urllib.request.Request(BASE + path, data=body,
                                      headers=headers, method=method), timeout=timeout)

    def api(self, path, data=None, method=None):
        body = None if data is None else json.dumps(data, ensure_ascii=False).encode()
        with self.request(path, body, method=method) as response:
            raw = response.read()
        if not raw.strip():
            return None
        result = json.loads(raw)
        if str(result.get('code')) != '0':
            raise RuntimeError(path + ': ' + str(result.get('message')))
        return result.get('data')

    def upload(self, kb_id, path):
        boundary = 'ragentdemo' + uuid.uuid4().hex
        parts = []
        fields = {'sourceType': 'file', 'processMode': 'chunk',
                  'ingestionSpec': json.dumps({'maxChars': 1024, 'overlapChars': 128, 'toleranceFactor': 2})}
        for key, value in fields.items():
            parts.append(('--' + boundary + '\r\nContent-Disposition: form-data; name="' + key +
                          '"\r\n\r\n' + value + '\r\n').encode())
        mime = mimetypes.guess_type(path.name)[0] or 'application/octet-stream'
        parts.append(('--' + boundary + '\r\nContent-Disposition: form-data; name="file"; filename="' +
                      path.name + '"\r\nContent-Type: ' + mime + '\r\n\r\n').encode())
        parts.extend([path.read_bytes(), ('\r\n--' + boundary + '--\r\n').encode()])
        with self.request('/knowledge-base/' + kb_id + '/docs/upload', b''.join(parts),
                          'multipart/form-data; boundary=' + boundary) as response:
            result = json.load(response)
        if str(result.get('code')) != '0':
            raise RuntimeError('upload ' + path.name + ': ' + str(result.get('message')))
        return result['data']


def prepare():
    DATA.mkdir(parents=True, exist_ok=True)
    manifest = []
    paths = ['docs/chapter4/' + c + '.md' for c in CHAPTERS] + ['data/C2/pdf/rag.pdf']
    for source_path in paths:
        target = DATA / Path(source_path).name
        if not target.exists():
            with urllib.request.urlopen(RAW + source_path, timeout=60) as response:
                target.write_bytes(response.read())
        manifest.append({'file': target.name, 'group': 'rag', 'url': RAW + source_path,
                         'revision': REV, 'sha256': hashlib.sha256(target.read_bytes()).hexdigest(),
                         'license': ('CC BY-NC-SA 4.0 (all-in-rag tutorial)' if target.suffix == '.md' else
                                     'Third-party Baidu Baike printout supplied by all-in-rag; original attribution retained')})
        print('READY', target.name, target.stat().st_size, flush=True)
    for policy in POLICIES:
        source = ROOT / 'resources/initializer/enterprise-knowledge-base/docs/knowledge/group' / policy
        target = DATA / ('demo_' + source.name)
        prefix = '# 学习演示资料\n\n> 来源：ragent 自带企业制度示例。仅为模拟业务，不代表任何真实公司的制度。\n\n'
        target.write_text(prefix + source.read_text(), encoding='utf-8')
        manifest.append({'file': target.name, 'group': 'enterprise', 'source': str(source.relative_to(ROOT)),
                         'sha256': hashlib.sha256(target.read_bytes()).hexdigest(), 'license': 'Apache-2.0 (ragent example)'})
    save(DATA / 'manifest.json', manifest)


def pdf_fallback():
    """Extract a text-layer PDF locally; does not add native server PDF support."""
    from pypdf import PdfReader
    source = DATA / 'rag.pdf'
    reader = PdfReader(source)
    sections = ['# 检索增强生成：公开 PDF 按页提取\n',
                '> 原文件：all-in-rag/data/C2/pdf/rag.pdf；内容为百度百科“检索增强生成”打印页。',
                '> 本地 pypdf 提取文字层，未执行 OCR，未使用 MinerU。图片和复杂表格布局不在验证范围内。\n']
    for index, page in enumerate(reader.pages, 1):
        content = page.extract_text() or ''
        if not content.strip():
            raise RuntimeError('Page %d has no text layer; OCR required' % index)
        sections.extend(['## 原 PDF 第 %d 页\n' % index, content, '\n'])
    target = DATA / 'rag_pdf_extracted.md'
    target.write_text('\n'.join(sections), encoding='utf-8')
    manifest = json.loads((DATA / 'manifest.json').read_text())
    manifest = [m for m in manifest if m['file'] != target.name]
    manifest.append({'file': target.name, 'group': 'rag', 'derivedFrom': source.name,
                     'url': RAW + 'data/C2/pdf/rag.pdf', 'extraction': 'pypdf text layer, page headings retained',
                     'pages': len(reader.pages), 'sha256': hashlib.sha256(target.read_bytes()).hexdigest()})
    save(DATA / 'manifest.json', manifest)
    print('PDF_EXTRACTED', len(reader.pages), 'pages', target.name, flush=True)


def flatten(nodes):
    for node in nodes:
        yield node
        yield from flatten(node.get('children') or [])


def setup():
    c = Client()
    settings = c.api('/rag/settings')
    save(RESULTS / 'settings.json', settings)
    model = settings['ai']['embedding']['defaultModel']
    existing = c.api('/knowledge-base?current=1&size=100')['records']
    kbs = {}
    for group, name, collection in [('rag', '学习演示-All-in-RAG', 'learning_all_in_rag'),
                                     ('enterprise', '学习演示-企业制度', 'learning_enterprise')]:
        kb = next((x for x in existing if x.get('collectionName') == collection), None)
        if kb is None:
            kb_id = c.api('/knowledge-base', {'name': name, 'collectionName': collection, 'embeddingModel': model})
            kb = c.api('/knowledge-base/' + kb_id)
        kbs[group] = kb
        print('KB', group, kb['id'], flush=True)
    save(RESULTS / 'knowledge-bases.json', kbs)
    known = {n['intentCode'] for n in flatten(c.api('/intent-tree/trees'))}
    nodes = [dict(intentCode='learning-demo', name='学习演示', level=0, kind=0, description='RAG 技术学习和企业内部助手演示'),
             dict(intentCode='learning-rag', name='RAG技术资料', level=1, kind=0, parentCode='learning-demo',
                  kbId=kbs['rag']['id'], collectionNames=['learning_all_in_rag'],
                  description='All-in-RAG 教程及 RAG 概述 PDF：混合检索、BM25、向量召回、RRF、查询构造、Text2SQL、查询重写、分发、路由、HyDE、Rerank、Cross-Encoder、ColBERT、压缩、CRAG。',
                  examples=['RRF和Rerank有什么区别？', '多轮问题如何重写？', '检索增强生成包含哪些主要过程？']),
             dict(intentCode='learning-enterprise', name='企业制度示例', level=1, kind=0, parentCode='learning-demo',
                  kbId=kbs['enterprise']['id'], collectionNames=['learning_enterprise'],
                  description='模拟公司的人事制度、年假规则、结转、请假流程、IT资产管理、电脑换新、IT支持。',
                  examples=['年假能结转吗？', '笔记本电脑几年能换新？'])]
    for tool, name, desc, examples in [
        ('leave_query', '年假余额查询（模拟）', '查询员工个人假期额度、年假余额、结转和请假明细。返回 ragent 模拟数据，回答必须标注“模拟数据”。', ['查询张三2026年的年假余额']),
        ('asset_query', 'IT资产查询（模拟）', '查询员工名下IT资产、电脑领用时间和换新资格。返回 ragent 模拟数据，回答必须标注“模拟数据”。', ['查张三的笔记本电脑换新资格']),
        ('current_date', '当前日期查询', '获取当前日期和时区，用于计算今年、明年等相对日期。', ['今天是什么日期？'])]:
        nodes.append(dict(intentCode='learning-' + tool.replace('_', '-'), name=name, level=1, kind=2,
                          parentCode='learning-demo', mcpToolId=tool, requireConfirm=0,
                          description=desc, examples=examples))
    for n in nodes:
        if n['intentCode'] not in known:
            c.api('/intent-tree', dict(enabled=1, topK=8, sortOrder=80, **n))
            print('INTENT', n['intentCode'], flush=True)
    manifest = json.loads((DATA / 'manifest.json').read_text())
    documents = []
    for group, kb in kbs.items():
        existing_docs = c.api('/knowledge-base/' + kb['id'] + '/docs?current=1&size=100')['records']
        for item in manifest:
            if item['group'] != group:
                continue
            doc = next((d for d in existing_docs if d['docName'] == item['file']), None)
            if doc is None:
                doc = c.upload(kb['id'], DATA / item['file'])
            documents.append(doc)
            save(RESULTS / 'documents.json', documents)
            if item['file'] == 'rag.pdf' and any(m['file'] == 'rag_pdf_extracted.md' for m in manifest):
                # Keep the original as provenance; only its extracted text is searchable.
                if doc.get('enabled') is not False:
                    c.api('/knowledge-base/docs/' + doc['id'] + '/enable?value=false', method='PATCH')
                print('PDF_ORIGINAL_DISABLED', doc['id'], flush=True)
                continue
            if doc['status'] == 'pending':
                c.api('/knowledge-base/docs/' + doc['id'] + '/chunk', {})
            print('DOCUMENT', doc['id'], doc['docName'], doc['status'], flush=True)
    print('META', json.dumps(c.api('/agent/v1/meta'), ensure_ascii=False), flush=True)


def status():
    c = Client()
    docs = []
    for kb in json.loads((RESULTS / 'knowledge-bases.json').read_text()).values():
        docs += c.api('/knowledge-base/' + kb['id'] + '/docs?current=1&size=100')['records']
    save(RESULTS / 'documents.json', docs)
    for doc in docs:
        print(doc['id'], doc['docName'], doc['status'], 'chunks=', doc.get('chunkCount'), flush=True)
        if doc['status'] == 'failed':
            logs = c.api('/knowledge-base/docs/' + doc['id'] + '/chunk-logs?current=1&size=2')
            save(RESULTS / ('failed-' + doc['id'] + '.json'), logs)
            for row in logs.get('records', []):
                print('FAIL', json.dumps(row, ensure_ascii=False)[:1500])


def samples():
    c = Client()
    existing = c.api('/sample-questions?current=1&size=100')['records']
    known = {q['question'] for q in existing}
    items = [
        ('混合检索原理', '根据All-in-RAG资料，RRF和Rerank有什么区别？请简要回答并引用来源。'),
        ('问题重写', '根据All-in-RAG资料，查询重写和查询路由分别解决什么问题？'),
        ('PDF资料问答', '根据检索增强生成概述PDF，RAG包含哪三个主要过程？请简要说明并引用来源。'),
        ('MCP年假查询', '这是学习演示。请调用工具查询张三2026年的年假余额，明确标注模拟数据，简要回答。'),
        ('文档＋MCP', '学习演示：请查询张三的笔记本电脑换新资格，并结合IT资产管理制度说明换新流程。标注模拟数据，简要回答。'),
        ('跨库问题', '根据资料分别回答：RRF如何融合检索结果？公司年假如何结转？请标明来源。'),
    ]
    for title, question in items:
        if question not in known:
            c.api('/sample-questions', {'title': title, 'description': '学习演示；企业制度及员工数据均为模拟数据', 'question': question})
    save(RESULTS / 'sample-questions.json', [{'title': t, 'question': q} for t, q in items])
    print('SAMPLE_QUESTIONS', len(items), flush=True)


def chat(question, name, conversation=None, workflow=False):
    c = Client()
    params = {'question': question}
    if conversation:
        params['conversationId'] = conversation
    path = ('/rag/v3/chat' if workflow else '/agent/v1/chat') + '?' + urllib.parse.urlencode(params)
    events = []
    start = time.monotonic()
    event = 'message'
    lines = []
    with c.request(path, timeout=360) as response:
        for raw in response:
            line = raw.decode('utf-8').rstrip('\r\n')
            if line.startswith('event:'):
                event = line[6:].strip()
            elif line.startswith('data:'):
                lines.append(line[5:].lstrip())
            elif not line and lines:
                content = '\n'.join(lines)
                try:
                    content = json.loads(content)
                except ValueError:
                    pass
                events.append({'event': event, 'data': content})
                is_delta = isinstance(content, dict) and 'delta' in content
                if not is_delta and event not in ['delta', 'content', 'thinking', 'token']:
                    print('EVENT', event, json.dumps(content, ensure_ascii=False)[:1600], flush=True)
                if not is_delta or len(events) % 100 == 0:
                    save(RESULTS / (name + '.json'), {'question': question, 'latencySeconds': round(time.monotonic() - start, 2), 'events': events})
                lines = []
                if event == 'done':
                    break
                event = 'message'
    save(RESULTS / (name + '.json'), {'question': question, 'latencySeconds': round(time.monotonic() - start, 2), 'events': events})
    print('CHAT_SAVED', name, len(events), round(time.monotonic() - start, 2), flush=True)
    finishes = [e['data'] for e in events if e['event'] == 'finish' and isinstance(e['data'], dict)]
    if not finishes or finishes[-1].get('messageStatus') != 'NORMAL':
        raise RuntimeError('Chat did not finish normally; inspect saved SSE events')
    if not any(e['event'] == 'done' for e in events):
        raise RuntimeError('Chat stream ended without done; inspect saved SSE events')
    failed_tools = [e['data'] for e in events if e['event'] == 'tool' and
                    isinstance(e['data'], dict) and e['data'].get('ok') is False]
    if failed_tools:
        raise RuntimeError('Tool failure in chat; inspect saved SSE events')
    return events


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['prepare', 'pdf_fallback', 'setup', 'status', 'samples', 'chat'])
    parser.add_argument('--question')
    parser.add_argument('--name', default='chat')
    parser.add_argument('--conversation')
    parser.add_argument('--workflow', action='store_true')
    args = parser.parse_args()
    if args.action == 'chat':
        if not args.question:
            parser.error('--question is required')
        chat(args.question, args.name, args.conversation, args.workflow)
    else:
        globals()[args.action]()
