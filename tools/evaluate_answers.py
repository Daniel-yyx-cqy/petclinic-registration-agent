"""Run the held-out questions against the local app and check cited rules.

Usage: python3 tools/evaluate_answers.py --port 8080
The score measures selection of the labeled rule, not free-form answer quality.
"""

import argparse
import json
import urllib.request
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def read_tsv(path):
    for row in (ROOT / path).read_text(encoding="utf-8").splitlines():
        if row and not row.startswith("#"):
            yield row.split("\t")


def grade(result, expected, handbook):
    status = result["status"]
    if result["mode"] != "hybrid":
        raise ValueError("Embedding model not ready. Refusing to mix retrieval modes.")
    if status == "answered":
        if len(result["sources"]) != 1:
            raise ValueError("Expected one cited rule")
        source = result["sources"][0]
        if source["text"] != handbook[source["id"]] or result["answer"] != source["text"]:
            raise ValueError("Answer does not match the cited rule")
        return "correct" if source["id"] == expected else "wrong"
    if status == "abstained":
        if result["sources"]:
            raise ValueError("Abstentions must not have sources")
        return "abstained"
    if status == "evidence":
        return "evidence"
    raise ValueError("Unknown answer status")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8080)
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("Use a valid local port")
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    handbook = {k: v for k, title, v in read_tsv("src/main/resources/registration-rules.tsv")}
    counts = {"positive": Counter(), "negative": Counter()}
    for expected, question in read_tsv("src/test/resources/registration-holdout.tsv"):
        request = urllib.request.Request(
            f"http://127.0.0.1:{args.port}/chat/registration-rules",
            data=question.encode("utf-8"),
            headers={"Content-Type": "text/plain;charset=UTF-8"},
        )
        with client.open(request, timeout=120) as response:
            result = json.load(response)
        outcome = grade(result, expected, handbook)
        counts["negative" if expected == "-" else "positive"][outcome] += 1
        ids = ",".join(s["id"] for s in result["sources"])
        print(expected, outcome, ids, question, sep="\t", flush=True)
    print(json.dumps(counts, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
