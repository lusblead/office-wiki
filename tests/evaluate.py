"""Score a disposable, already running Office Wiki using its bundled CLI.

Use a dedicated Windows test account. Set LOCALAPPDATA to an isolated local
directory before initializing the empty test Wiki with its semantic component.
Run tests/evaluate.py --test-localappdata ABSOLUTE_DIRECTORY --seed-empty-test-db
under that same environment. Leaves the synthetic pages in the test database.
No arguments only validates the fixture. Never initializes a user database.
"""
import argparse
import ctypes
import json
import os
from pathlib import Path
import stat
import subprocess
import tempfile

APP = Path(__file__).resolve().parents[1]
METHODS = ("lexical", "short", "hybrid")


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def cli(*args):
    # Invoke the exact wiki.cmd entry point without cmd.exe interpreting arguments.
    agent = APP / "agent"
    process = subprocess.run(
        [agent / "python.exe", "-B", "-X", "utf8", agent / "wiki_cli.py", *args],
        cwd=APP, stdin=subprocess.DEVNULL, capture_output=True, timeout=120)
    value = json.loads(process.stdout)
    require(process.returncode == 0 and value["ok"],
            f"{args[0]} failed: {value.get('error', {}).get('code', 'CLI_ERROR')}")
    return value["data"]


def check_environment(local):
    require(os.name == "nt" and local.is_absolute() and not local.drive.startswith("\\\\"),
            "Use a Windows test account and an absolute local test path.")
    require(Path(os.environ.get("LOCALAPPDATA", "")) == local and ".." not in local.parts,
            "LOCALAPPDATA must already equal --test-localappdata.")
    default = ctypes.create_unicode_buffer(260)
    # A disposable profile may lack the default directory. Resolve its name
    # without creating it or requiring it to exist (CSIDL_FLAG_DONT_VERIFY).
    require(ctypes.windll.shell32.SHGetFolderPathW(None, 28 | 0x4000, None, 0, default) == 0,
            "Cannot determine the normal Windows Local AppData path.")
    require(local.resolve() != Path(default.value).resolve(), "Normal user profile refused.")
    root = local / "SharedKnowledgeWiki" / "office-local"
    db = root / "data" / "shared-wiki.db"
    require(db.is_file() and all(not p.lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT
                                 for p in (db, *db.parents)), "Missing or redirected test database.")
    state = cli("status")
    require(state["initialized"] and state["running"] and Path(state["root"]) == root,
            "Start the specified isolated Wiki before evaluating.")
    require(cli("index", "wait", "--timeout", "90")["readyPages"] == 0,
            "Expected an empty test index with the semantic component enabled.")
    require(cli("overview", "--limit", "1")["total"] == 0, "Refusing a nonempty Wiki.")


def seed(local, docs):
    with tempfile.TemporaryDirectory(prefix="synthetic-", dir=local) as folder:
        for title, body in docs:
            (Path(folder) / (title + ".md")).write_text(body, encoding="utf-8")
        receipt = cli("import", folder)
    pages = {p["itemId"]: p["title"] for p in receipt["pages"]}
    require(receipt["status"] == "COMPLETED" and set(pages.values()) == {t for t, _ in docs},
            "Unexpected import result.")
    state = cli("index", "wait", "--timeout", "90")
    require(state["readyPages"] == len(docs), "Index did not converge.")
    return pages


def evaluate(questions, pages):
    rows = []
    for case in questions:
        row = dict(case)
        for method in METHODS:
            query = case["short"] if method == "short" else case["q"]
            mode = "hybrid" if method == "hybrid" else "lexical"
            answer = cli("search", query, "--mode", mode, "--limit", "5")
            if method == "hybrid":
                require(answer["retrieval"]["requestedMode"] == "hybrid" and not answer["degraded"],
                        "Hybrid search degraded. Do not count this as a hybrid run.")
            hits = answer["items"]
            require(len({x["itemId"] for x in hits}) == len(hits) and
                    all(pages.get(x["itemId"]) == x["title"] and x["revision"] == 1 for x in hits),
                    "Unexpected document, version or duplicate hit.")
            top = [x["title"] for x in hits]
            rank = next((i for i, title in enumerate(top, 1) if title in case["expected"]), None)
            row[method] = {"top": top, "rank": rank}
        rows.append(row)
    summary = {}
    for kind in sorted({q["kind"] for q in rows}):
        group = [row for row in rows if row["kind"] == kind]
        summary[kind] = {"n": len(group)}
        for method in METHODS:
            if kind == "none":
                counts = {"falsePositives": sum(bool(r[method]["top"]) for r in group)}
            else:
                counts = {f"hit@{k}": sum((r[method]["rank"] or 6) <= k for r in group) for k in (1, 3)}
            summary[kind][method] = counts
    return {"summary": summary, "results": rows}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--test-localappdata", type=Path)
    parser.add_argument("--seed-empty-test-db", action="store_true")
    args = parser.parse_args()
    fixture = json.loads(Path(__file__).with_name("retrieval.json").read_text(encoding="utf-8"))
    docs, questions = fixture["docs"], fixture["questions"]
    titles = {t for t, _ in docs}
    require(len(titles) == len(docs) and all(t and not set(t) & set('/\\:*?"<>|') for t in titles),
            "Invalid or duplicate title.")
    for case in questions:
        require(case["q"] and case["short"] and set(case["expected"]) <= titles and
                (case["kind"] == "none") == (not case["expected"]), "Invalid fixture.")
    if not args.seed_empty_test_db:
        print(json.dumps({"docs": len(docs), "questions": len(questions), "mode": "validate-only"}))
        return
    require(args.test_localappdata, "Explicit --test-localappdata required.")
    check_environment(args.test_localappdata)
    result = evaluate(questions, seed(args.test_localappdata, docs))
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
