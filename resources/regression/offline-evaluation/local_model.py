"""Optional local-only generation from a sealed retrieval run. Never send labels or query IDs."""
import json
import time
from http.client import HTTPConnection

from suite_data import CUSTOM, QA, check

PROMPTS = {
    "hotpot": ("Use only the supplied passages. Give the shortest exact answer (name, date, yes or no). "
               "For citations return the sentence labels needed for all reasoning steps, e.g. "
               '["D1.0","D3.2"], without brackets inside each label. '
               'If unsupported, return an empty answer and no citations.'),
    "squad2": ("Use only the supplied paragraph. Answer with the shortest exact contiguous span. "
               "If the paragraph does not answer the question exactly or contradicts its premise, "
               "return an empty string. Leave citations empty."),
    "custom": ("只根据所给资料，用中文简短回答问题，保留相关条件和具体数值。资料不足时将 answer 设为空字符串。"
               "不要猜测，citations 留空。")
}
SCHEMA = dict(type="object", properties=dict(answer=dict(type="string"),
              citations=dict(type="array", items=dict(type="string"))), required=["answer", "citations"])
OPTIONS = dict(temperature=0, seed=42, num_ctx=16384, num_predict=256)


def request(port, route, body=None):
    conn = HTTPConnection("127.0.0.1", port, timeout=180)
    try:
        conn.request("POST" if body else "GET", "/api/" + route,
                     json.dumps(body).encode() if body else None, {"Content-Type": "application/json"})
        result = conn.getresponse()
        check(result.status == 200, f"Ollama HTTP {result.status}")
        return json.load(result)
    finally:
        conn.close()


def profile(suite, model, port):
    check(suite in CUSTOM + QA, "No QA labels for SciFact/NFCorpus")
    models = {r["name"]: r["digest"] for r in request(port, "tags")["models"]}
    check(model in models, f"Model not installed locally: {model}")
    return dict(model=model, digest=models[model], ollama=request(port, "version")["version"],
                options=OPTIONS, think=False, format=SCHEMA, system=PROMPTS.get(suite, PROMPTS["custom"]),
                template="{context}\n\nQuestion: {question}")


def generate(port, settings, question, context):
    if not context.strip():
        return dict(status="NO_CONTEXT", answer="", refused=True, citations=[])
    messages = [dict(role="system", content=settings["system"]),
                dict(role="user", content=settings["template"].format(context=context, question=question))]
    start = time.monotonic()
    raw = None
    try:
        body = {k: settings[k] for k in ("model", "options", "think", "format")}
        result = request(port, "chat", dict(body, messages=messages, stream=False))
        raw = result["message"]["content"]
        check(result.get("done_reason") != "length", "Generation truncated")
        answer = json.loads(raw)
        check(isinstance(answer["answer"], str) and isinstance(answer["citations"], list)
              and all(isinstance(s, str) for s in answer["citations"]), "Invalid answer")
        text = answer["answer"].strip()
        return dict(status="SUCCESS", answer=text, refused=not text, citations=answer["citations"],
                    raw=raw, promptTokens=result.get("prompt_eval_count"), completionTokens=result.get("eval_count"),
                    latencyMs=round((time.monotonic() - start) * 1000))
    except (OSError, ValueError, KeyError, TypeError) as exc:
        return dict(status="ERROR", error=f"{type(exc).__name__}: {exc}"[:180], raw=raw)
