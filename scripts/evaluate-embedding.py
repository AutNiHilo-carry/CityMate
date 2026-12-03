"""Compare the local BGE ranker with CityMate's Java BM25 holdout report."""

import argparse
from hashlib import sha256
import json
import math
from pathlib import Path
from shutil import copyfileobj
from time import perf_counter
from urllib.request import urlopen


ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "src/test/resources/evaluation/retrieval-hybrid-holdout-v1.json"
MODEL = "BAAI/bge-small-zh-v1.5"
REVISION = "7999e1d3359715c523056ef9478215996d62a620"
WEIGHTS_SHA256 = "354763b9b1357bc9c44f62c6be2276321081ed2567773608c0d0785b61d5a026"
QUERY_PREFIX = "为这个句子生成表示以用于检索相关文章："
MODEL_FILES = ("config.json", "model.safetensors", "tokenizer.json",
               "tokenizer_config.json", "special_tokens_map.json", "vocab.txt")
TOP_K = 3


def model_files(directory, offline):
    directory.mkdir(parents=True, exist_ok=True)
    for name in MODEL_FILES:
        path = directory / name
        if path.is_file():
            continue
        if offline:
            raise FileNotFoundError(f"Missing local model file: {path}")
        partial = path.with_suffix(path.suffix + ".part")
        url = f"https://huggingface.co/{MODEL}/resolve/{REVISION}/{name}?download=true"
        with urlopen(url, timeout=45) as response, partial.open("wb") as stream:
            copyfileobj(response, stream)
        partial.replace(path)
    digest = sha256((directory / "model.safetensors").read_bytes()).hexdigest()
    if digest != WEIGHTS_SHA256:
        raise ValueError("Model weight checksum does not match the pinned BGE revision")


def evaluate(cases, field):
    relevant = [case for case in cases if case["relevant"]]
    unknown = [case for case in cases if not case["relevant"]]
    ranks = [
        [rank for rank, doc in enumerate(case[field], start=1) if doc in case["relevant"]]
        for case in relevant
    ]
    hits = sum(bool(found) for found in ranks)
    return {
        "answerableQueries": len(relevant),
        "hitCountAt3": hits,
        "hitRateAt3": hits / len(relevant),
        "macroRecallAt3": sum(len(found) / len(case["relevant"])
                             for case, found in zip(relevant, ranks)) / len(relevant),
        "mrrAt3": sum(1 / found[0] for found in ranks if found) / len(relevant),
        "unanswerableQueries": len(unknown),
        "unanswerableWithAnyRetrieval": sum(bool(case[field]) for case in unknown),
    }



def read_cases(fixture, baseline, require_full):
    queries = fixture["queries"]
    document_ids = {document["id"] for document in fixture["documents"]}
    if baseline["datasetVersion"] != fixture["version"] or len(baseline["cases"]) != len(queries):
        raise ValueError("BM25 report does not match the dataset version or query count")
    cases = []
    for query, row in zip(queries, baseline["cases"]):
        if any(query[field] != row[field] for field in ("id", "query", "category", "relevant")):
            raise ValueError(f"BM25 report does not match query {query['id']}")
        eligible = set(query.get("eligible", document_ids))
        if (not eligible or eligible - document_ids or set(query["relevant"]) - eligible
                or query.get("eligible") != row.get("eligible")):
            raise ValueError(f"Invalid or mismatched candidate scope for {query['id']}")
        ranked = row["retrievedRanked"] if require_full else row["retrievedTop3"]
        if (len(set(ranked)) != len(ranked) or set(ranked) - eligible
                or ranked[:TOP_K] != row["retrievedTop3"]):
            raise ValueError(f"Invalid BM25 ranking for {query['id']}")
        cases.append({**query, "bm25Ranked": ranked, "bm25Top3": row["retrievedTop3"]})
    return cases


def reciprocal_rank_fusion(rankings, constant):
    scores = {}
    for ranked in rankings:
        for position, document_id in enumerate(ranked, start=1):
            scores[document_id] = scores.get(document_id, 0.0) + 1 / (constant + position)
    return sorted(scores, key=lambda document_id: (-scores[document_id], document_id))


def select_hybrid_parameters(development):
    comparisons = []
    for constant in (60, 10):
        fused = [
            {**row, "rrfTop3": reciprocal_rank_fusion(
                (row["bm25Ranked"], row["embeddingRanked"]), constant)[:TOP_K]}
            for row in development
        ]
        comparisons.append({"constant": constant, **evaluate(fused, "rrfTop3")})
    selected = max(comparisons, key=lambda row: (row["mrrAt3"], row["macroRecallAt3"]))
    # This threshold is an offline evidence-screening probe, calibrated on development only.
    highest_unanswerable = max(row["embeddingBestCosine"] for row in development if not row["relevant"])
    return selected["constant"], math.nextafter(highest_unanswerable, math.inf), comparisons


def evaluate_candidate_window(encode, documents, queries):
    query = next(query for query in queries if query["id"] == "h01")
    evidence = next(doc for doc in documents if doc["id"] == query["relevant"][0])
    vectors = encode(["会员积分折扣。", evidence["title"] + " " + evidence["content"]])
    scores = (vectors @ encode([QUERY_PREFIX + query["query"]])[0]).tolist()
    eligible = [(i, scores[0]) for i in range(1, 201)] + [(201, scores[1])]

    def rank(candidates):
        return [doc for doc, _ in sorted(candidates, key=lambda item: (-item[1], item[0]))[:TOP_K]]

    return {
        "queryId": query["id"],
        "syntheticEligibleChunks": len(eligible),
        "relevantCandidateId": 201,
        "top3AfterExistingCutoff": rank(eligible[:200]),
        "top3OverAllEligible": rank(eligible),
    }

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bm25-report", type=Path, required=True)
    parser.add_argument("--model-dir", type=Path,
                        default=ROOT / "target/retrieval-models/bge-small-zh-v1.5-7999e1d")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--hybrid", action="store_true", help="Include the offline RRF comparison.")
    parser.add_argument("--business", action="store_true", help="Use the scoped business holdout.")
    args = parser.parse_args()
    if args.business and not args.hybrid:
        parser.error("--business requires --hybrid")

    fixture_path = FIXTURE.with_name("retrieval-business-holdout-v1.json") if args.business else FIXTURE
    fixture_bytes = fixture_path.read_bytes()
    fixture = json.loads(fixture_bytes)
    bm25_bytes = args.bm25_report.read_bytes()
    baseline = json.loads(bm25_bytes)
    baseline_key = "businessExpanded" if args.business else "holdoutExpanded"
    holdout = read_cases(fixture, baseline[baseline_key], args.hybrid)

    model_files(args.model_dir, args.offline)
    import torch
    import transformers
    from transformers import AutoModel, AutoTokenizer

    torch.set_num_threads(2)
    tokenizer = AutoTokenizer.from_pretrained(args.model_dir, local_files_only=True)
    model = AutoModel.from_pretrained(args.model_dir, local_files_only=True).eval()

    def encode(texts):
        tokens = tokenizer(texts, padding=True, truncation=True, max_length=512,
                           return_tensors="pt")
        with torch.inference_mode():
            return torch.nn.functional.normalize(model(**tokens).last_hidden_state[:, 0], dim=1)

    def dense_cases(rows, documents):
        vectors = encode([doc["title"] + " " + doc["content"] for doc in documents])
        encode([QUERY_PREFIX + rows[0]["query"]])
        cases = []
        timings = []
        for row in rows:
            started = perf_counter()
            scores = (vectors @ encode([QUERY_PREFIX + row["query"]])[0]).tolist()
            eligible = set(row.get("eligible", (doc["id"] for doc in documents)))
            ranked = sorted(
                ((doc, score) for doc, score in zip(documents, scores) if doc["id"] in eligible),
                key=lambda item: (-item[1], item[0]["id"]),
            )
            timings.append((perf_counter() - started) * 1000)
            top = ranked[:TOP_K]
            cases.append({
                **row,
                "embeddingRanked": [doc["id"] for doc, _ in ranked],
                "embeddingTop3": [doc["id"] for doc, _ in top],
                "embeddingCosineTop3": [round(score, 6) for _, score in top],
                "embeddingBestCosine": ranked[0][1],
            })
        return cases, timings

    documents = fixture["documents"]
    cases, timings = dense_cases(holdout, documents)
    hybrid = {}
    if args.hybrid:
        dev_path = FIXTURE.with_name("retrieval-v1.json")
        dev_bytes = dev_path.read_bytes()
        dev = json.loads(dev_bytes)
        development, _ = dense_cases(
            read_cases(dev, baseline["developmentExpanded"], True), dev["documents"])
        constant, threshold, comparisons = select_hybrid_parameters(development)
        for row in cases:
            row["rrfTop3"] = reciprocal_rank_fusion(
                (row["bm25Ranked"], row["embeddingRanked"]), constant)[:TOP_K]
            row["screenedRrfTop3"] = (
                row["rrfTop3"] if row["embeddingBestCosine"] >= threshold else [])
        hybrid = {
            "developmentFixtureSha256": sha256(dev_bytes).hexdigest(),
            "rrfConstant": constant,
            "developmentRrfComparisons": comparisons,
            "developmentDenseScoreThreshold": threshold,
            "rrf": evaluate(cases, "rrfTop3"),
            "rrfWithOfflineEvidenceScreen": evaluate(cases, "screenedRrfTop3"),
        }
        if args.business:
            fields = ("bm25Top3", "embeddingTop3", "rrfTop3", "screenedRrfTop3")
            categories = {}
            for category in sorted({row["category"] for row in cases}):
                group = [row for row in cases if row["category"] == category]
                categories[category] = {field: evaluate(group, field) for field in fields}
            hybrid["byCategory"] = categories
        else:
            hybrid["candidateWindow"] = evaluate_candidate_window(encode, documents, fixture["queries"])

    report = {
        "fixtureSha256": sha256(fixture_bytes).hexdigest(),
        "bm25ReportSha256": sha256(bm25_bytes).hexdigest(),
        "fixture": fixture_path.name,
        "model": MODEL,
        "revision": REVISION,
        "weightsSha256": WEIGHTS_SHA256,
        "torchVersion": torch.__version__,
        "transformersVersion": transformers.__version__,
        "cpuThreads": torch.get_num_threads(),
        "documentCount": len(documents),
        "documentMaxTokens": 512,
        "queryPrefix": QUERY_PREFIX,
        "similarity": "cosine with L2-normalized CLS embeddings",
        "scoreThreshold": None,
        "queryEncodingAndRankingP95Ms": round(sorted(timings)[math.ceil(0.95 * len(timings)) - 1], 3),
        "bm25": evaluate(cases, "bm25Top3"),
        "embedding": evaluate(cases, "embeddingTop3"),
        **hybrid,
        "cases": cases,
    }
    if args.output is None:
        report_name = "business-holdout-v1.json" if args.business else "embedding-holdout-v1.json"
        args.output = ROOT / "target/retrieval-evaluation" / report_name
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    fields = ("bm25", "embedding", "rrf") if args.hybrid else ("bm25", "embedding")
    print(json.dumps({name: report[name] for name in fields}, indent=2))


if __name__ == "__main__":
    main()
