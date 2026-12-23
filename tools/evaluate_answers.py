"""Run registration questions against the local app and check cited rules.

Usage: python3 tools/evaluate_answers.py --port 8080
       python3 tools/evaluate_answers.py --port 8080 --dataset challenge

Rows: expected ID, outcome, source IDs, question, HTTP milliseconds.
Only an exact answer citing the expected rule scores as correct. A response
showing candidate evidence counts separately even if the expected ID appears.
P95 uses nearest rank over all requests, including the first, through body read.
"""

import argparse
import json
import math
import time
import urllib.request
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FALLBACKS = {
    "abstained": "登记规则中没有足够依据，请补充问题或向前台核实。",
    "evidence": "暂时无法生成带有效引用的答复，请展开候选规则核对原文。",
}


def read_tsv(path):
    for row in (ROOT / path).read_text(encoding="utf-8").splitlines():
        if row and not row.startswith("#"):
            yield row.split("\t")


def read_handbook():
    return {
        key: {"id": key, "title": title, "text": text}
        for key, title, text in read_tsv("src/main/resources/registration-rules.tsv")
    }


def grade(result, expected, handbook):
    if not isinstance(result, dict) or result.get("mode") != "hybrid":
        raise ValueError("Embedding model not ready. Refusing to mix retrieval modes.")
    status = result.get("status")
    sources = result.get("sources")
    if not isinstance(sources, list):
        raise ValueError("Expected a list of sources")
    if status == "abstained":
        if sources:
            raise ValueError("Abstentions must not have sources")
    elif status == "evidence":
        if not 1 <= len(sources) <= 3:
            raise ValueError("Expected one to three candidate rules")
    elif status == "answered":
        if len(sources) != 1:
            raise ValueError("Expected one cited rule")
    else:
        raise ValueError("Unknown answer status")

    seen = set()
    for source in sources:
        key = source.get("id") if isinstance(source, dict) else None
        if not isinstance(key, str) or source != handbook.get(key):
            raise ValueError(f"Source does not match the handbook: {key!r}")
        if key in seen:
            raise ValueError(f"Duplicate source: {key}")
        seen.add(key)

    if status == "answered":
        if result.get("answer") != sources[0]["text"]:
            raise ValueError("Answer does not match the cited rule")
        return "correct" if sources[0]["id"] == expected else "wrong"
    if result.get("answer") != FALLBACKS[status]:
        raise ValueError(f"Unexpected message for {status}")
    return status


def p95(samples):
    return sorted(samples)[math.ceil(0.95 * len(samples)) - 1]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--dataset", choices=("holdout", "challenge"), default="holdout")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("Use a valid local port")
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    handbook = read_handbook()
    counts = {
        "positive": Counter(correct=0, wrong=0, abstained=0, evidence=0),
        "negative": Counter(wrong=0, abstained=0, evidence=0),
    }
    timings = []
    for expected, question in read_tsv(f"src/test/resources/registration-{args.dataset}.tsv"):
        if expected != "-" and expected not in handbook:
            raise ValueError(f"Unknown expected rule: {expected}")
        request = urllib.request.Request(
            f"http://127.0.0.1:{args.port}/chat/registration-rules",
            data=question.encode("utf-8"),
            headers={"Content-Type": "text/plain;charset=UTF-8"},
        )
        start = time.perf_counter_ns()
        with client.open(request, timeout=120) as response:
            body = response.read()
            elapsed_ms = (time.perf_counter_ns() - start) / 1_000_000
        timings.append(elapsed_ms)
        try:
            result = json.loads(body)
            outcome = grade(result, expected, handbook)
        except ValueError as exc:
            raise ValueError(f"{args.dataset} question {len(timings)} ({expected}): {exc}") from exc
        counts["negative" if expected == "-" else "positive"][outcome] += 1
        ids = ",".join(s["id"] for s in result["sources"])
        print(expected, outcome, ids, question, f"{elapsed_ms:.3f}", sep="\t", flush=True)
    if not timings:
        raise ValueError("Empty evaluation dataset")
    summary = {
        "dataset": args.dataset,
        "requests": len(timings),
        **counts,
        "http_p95_ms": round(p95(timings), 3),
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
