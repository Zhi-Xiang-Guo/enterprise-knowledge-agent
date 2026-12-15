"""Call the configured Codex proxy twice per synthetic dialogue. No answer key in the requests."""
import argparse
import json
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from remote_probe import digest, send
from replay import ROOT, manifest, save
from summarize import CLOSE

SEEDS = HERE / "interviewer.json"
BACKGROUND = HERE / "background.json"
TEMPLATE = ROOT.parents[1] / "database/init_data_pg.sql"


def turns(overrides, data):
    for i, topic in enumerate(data["topics"]):
        user = data["questions"][i % 8].replace("{topic}", topic)
        answer = data["start"][i % 8].replace("{topic}", topic)
        answer += "".join(data["sections"][(i+j) % 6] for j in range(4))
        if str(i + 1) in overrides:
            user, answer = overrides[str(i+1)], data["ack"]
        yield {"role": "user", "content": user}
        yield {"role": "assistant", "content": answer}


def request(prompt, chunk, previous=None):
    messages = [{"role": "system", "content": prompt}]
    if previous is not None:
        messages.append({"role": "user", "content": "<previous_summary>\n" + previous + "\n</previous_summary>"})
    messages.extend(chunk)
    messages.append({"role": "user", "content": CLOSE})
    return messages


def template():
    text = TEMPLATE.read_text(encoding="utf-8").split("'AGENT_CONTEXT_COMPACTION', $prompt$", 1)[1]
    return text.split("$prompt$", 1)[0].replace("{summary_max_chars}", "1500")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    seeds = json.loads(SEEDS.read_text(encoding="utf-8"))
    data = json.loads(BACKGROUND.read_text(encoding="utf-8"))
    report = manifest(SEEDS, BACKGROUND, TEMPLATE, Path(__file__), ROOT / "replay.py",
                      ROOT / "remote_probe.py", ROOT / "summarize.py")
    prompt = template()

    def generate(seed):
        history = list(turns(seed["turns"], data))
        if len(history) != 80 or not all(1 <= int(k) <= 40 for k in seed["turns"]):
            raise ValueError("Malformed dialogue")
        first = send(request(prompt, history[:36]))
        second = send(request(prompt, history[36:72], first["text"]))
        print(seed["id"], len(first["text"]), len(second["text"]), flush=True)
        return {"id": seed["id"], "history_sha256": digest(history), "first": first, "second": second}

    report["cases"] = []
    with ThreadPoolExecutor(max_workers=3) as pool:
        for item in pool.map(generate, seeds):
            report["cases"].append(item)
            save(args.output, report)


if __name__ == "__main__":
    main()
