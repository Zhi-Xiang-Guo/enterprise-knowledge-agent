"""Shared remote probe transport. One input digest, one answer. Never dump HTTP headers."""
import hashlib
import json
import os
import time
import urllib.error

from replay import CHAT, post


def digest(value):
    encoded = json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    return hashlib.sha256(encoded.encode()).hexdigest()


def send(messages, timeout_retries=1):
    url = os.environ["CODEX_PROXY_V1"].rstrip("/") + "/chat/completions"
    request = {"model": CHAT, "stream": False, "reasoning_effort": "low", "messages": messages}
    start = time.monotonic()
    for attempt in range(timeout_retries + 1):
        try:
            reply = post(url, request, os.getenv("CODEX_PROXY_KEY"))
            break
        except (urllib.error.URLError, TimeoutError) as error:
            if attempt >= timeout_retries or getattr(error, "code", 500) not in (408, 429, 500, 502, 503, 504):
                raise
            time.sleep(2)
    choice = reply["choices"][0]
    if reply["model"] != CHAT or choice["finish_reason"] != "stop":
        raise ValueError("Unexpected model or incomplete output")
    usage = reply.get("usage", {})
    return {
        "request_sha256": digest(request),
        "response_sha256": digest(reply),
        "elapsed_ms": round(1000 * (time.monotonic() - start)),
        "attempts": attempt + 1, "prompt_tokens": usage.get("prompt_tokens"),
        "cached_tokens": usage.get("prompt_tokens_details", {}).get("cached_tokens"),
        "completion_tokens": usage.get("completion_tokens"),
        "text": choice["message"]["content"].strip(),
    }


def ask(system, prompt):
    return send([{"role": "system", "content": system}, {"role": "user", "content": prompt}])
