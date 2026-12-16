"""M5-13 RAG 评测脚本：Recall@5 / MRR / nDCG@10 / 引用准确率 / 检索 P95。

默认使用仓库内合成语料 + 本地 Qdrant 进程内模式 + 确定性 embedding，
保证没有 Docker/API Key 也能复现整条链路；在真机上通过环境变量切换：

    EMBEDDING_MODE=real DASHSCOPE_API_KEY=... QDRANT_MODE=remote \
        python scripts/eval_rag.py --output ../../docs/evidence/m5-eval-real.json

评测问题 60 条（五类各 12 条）；超出范围的问题不计入 Recall，单独统计“拒答率”。
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import math
import statistics
import sys
import time
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.config import Settings  # noqa: E402
from app.domain import ToolResult  # noqa: E402
from app.rag.context import build_context  # noqa: E402
from app.rag.service import RagService  # noqa: E402

DOC_TYPES = ("shop", "blog", "comment", "faq")


class CorpusJavaClient:
    """只实现 M5-02 的取数接口；评测不依赖真实 Java/MySQL。"""

    def __init__(self, corpus: list[dict]) -> None:
        self.corpus = corpus

    async def list_rag_docs(
        self, token, doc_type, *, updated_after=None, page=1, size=100, trace_id=""
    ) -> ToolResult:
        items = [doc for doc in self.corpus if doc.get("docType") == doc_type]
        start = (page - 1) * size
        batch = items[start:start + size]
        return ToolResult(
            tool="list_rag_docs",
            ok=True,
            data={
                "items": batch,
                "page": page,
                "size": size,
                "total": len(items),
                "hasMore": start + len(batch) < len(items),
            },
        )

    async def get_rag_doc(self, token, doc_type, source_id, *, trace_id="") -> ToolResult:
        for doc in self.corpus:
            if doc.get("docType") == doc_type and int(doc.get("sourceId")) == source_id:
                return ToolResult(tool="get_rag_doc", ok=True, data=doc)
        return ToolResult(tool="get_rag_doc", ok=False, code="NOT_FOUND", message="不存在")

    async def report_rag_status(self, token, items, *, trace_id="") -> ToolResult:
        return ToolResult(tool="report_rag_status", ok=True, data={"changed": len(items)})


def percentile(values: list[float], ratio: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, math.ceil(ratio * len(ordered)) - 1))
    return ordered[index]


def dcg(relevances: list[int]) -> float:
    return sum(rel / math.log2(index + 2) for index, rel in enumerate(relevances))


def evaluate_question(question: dict, docs: list[dict], context_sources: list[dict]) -> dict:
    expected = {(item["docType"], int(item["sourceId"])) for item in question.get("expected") or []}
    ranked = [
        (str(doc["payload"].get("doc_type")), int(doc["payload"].get("source_id")))
        for doc in docs
    ]
    if not expected:
        return {
            "id": question["id"],
            "category": question["category"],
            "refused": len(docs) == 0,
            "retrieved": len(docs),
        }
    hit_ranks = [index + 1 for index, item in enumerate(ranked) if item in expected]
    first_rank = hit_ranks[0] if hit_ranks else None
    relevance = [1 if item in expected else 0 for item in ranked]
    ideal = sorted(relevance, reverse=True)
    ideal_dcg = dcg(ideal)
    ndcg = dcg(relevance) / ideal_dcg if ideal_dcg > 0 else 0.0
    cited = {(item["docType"], int(item["sourceId"])) for item in context_sources}
    citation_hit = bool(expected & cited)
    mapping_ok = all(
        item["n"] == index + 1 and item.get("url")
        for index, item in enumerate(context_sources)
    )
    return {
        "id": question["id"],
        "category": question["category"],
        "recall_at_5": bool(set(hit_ranks) & {1, 2, 3, 4, 5}),
        "mrr": 1.0 / first_rank if first_rank else 0.0,
        "ndcg_at_10": round(ndcg, 6),
        "citation_hit": citation_hit,
        "citation_mapping_ok": mapping_ok,
        "retrieved": len(docs),
        "first_rank": first_rank,
    }


async def run(args: argparse.Namespace) -> dict:
    corpus_path = Path(args.corpus)
    golden_path = Path(args.golden)
    corpus = json.loads(corpus_path.read_text(encoding="utf-8"))
    golden = [
        json.loads(line)
        for line in golden_path.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    if len(golden) != 60:
        raise SystemExit(f"黄金问题应为 60 条，实际 {len(golden)}")

    # 每次运行用独立子目录，避免复用上一轮的 BM25 状态与缓存
    workdir = Path(args.workdir) / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    workdir.mkdir(parents=True, exist_ok=True)

    overrides: dict[str, Any] = {
        "llm_mode": "mock",
        "agent_internal_token": "eval-token",
        "rag_enabled": True,
        "embedding_cache_dir": str(workdir / "cache"),
        "rag_keyword_fallback_path": str(workdir / "keyword.json"),
        "qdrant_mode": args.qdrant_mode,
        "qdrant_collection_base": "hmdp_eval_v3_1024",
        "qdrant_collection": "hmdp_eval_current",
        "rag_top_k": 6,
        "rerank_timeout_ms": 500,
    }
    if args.embedding_mode:
        overrides["embedding_mode"] = args.embedding_mode
    if args.rerank_mode:
        overrides["rerank_mode"] = args.rerank_mode
    settings = Settings(**overrides)

    java = CorpusJavaClient(corpus)
    service = RagService(settings, java)  # type: ignore[arg-type]
    await service.start()
    rebuild = await service.rebuild("eval-token")
    stats = await service.stats()

    results: list[dict] = []
    latencies: list[float] = []
    for question in golden:
        started = time.perf_counter()
        docs = await service.retriever.retrieve(question["question"], top_k=10)
        latencies.append((time.perf_counter() - started) * 1000)
        _context, sources = build_context(docs[: settings.rag_top_k])
        results.append(evaluate_question(question, docs, sources))

    in_scope = [item for item in results if item["category"] != "out_of_scope"]
    out_scope = [item for item in results if item["category"] == "out_of_scope"]
    metrics = {
        "questions": len(results),
        "inScope": len(in_scope),
        "recallAt5": round(sum(item["recall_at_5"] for item in in_scope) / len(in_scope), 4),
        "mrr": round(statistics.fmean(item["mrr"] for item in in_scope), 4),
        "ndcgAt10": round(statistics.fmean(item["ndcg_at_10"] for item in in_scope), 4),
        "citationAccuracy": round(
            sum(item["citation_hit"] for item in in_scope) / len(in_scope), 4
        ),
        "citationMappingOk": all(item["citation_mapping_ok"] for item in in_scope),
        "retrievalP95Ms": round(percentile(latencies, 0.95), 2),
        "outOfScopeRefusalRate": round(
            sum(item["refused"] for item in out_scope) / max(1, len(out_scope)), 4
        ),
        "rebuild": rebuild,
    }
    thresholds = {
        "recallAt5": 0.80,
        "citationAccuracy": 0.95,
        "retrievalP95Ms": 300.0,
    }
    passed = (
        metrics["recallAt5"] >= thresholds["recallAt5"]
        and metrics["citationAccuracy"] >= thresholds["citationAccuracy"]
        and metrics["retrievalP95Ms"] < thresholds["retrievalP95Ms"]
        and metrics["citationMappingOk"]
    )

    report = {
        "generatedAt": datetime.now(UTC).isoformat(),
        "config": {
            "corpus": str(corpus_path),
            "golden": str(golden_path),
            "corpusSha256": hashlib.sha256(corpus_path.read_bytes()).hexdigest(),
            "goldenSha256": hashlib.sha256(golden_path.read_bytes()).hexdigest(),
            "embedding": stats.get("embedding"),
            "rerank": stats.get("retrieval", {}).get("rerank"),
            "qdrantMode": settings.qdrant_mode,
            "collection": rebuild.get("collection"),
        },
        "metrics": metrics,
        "thresholds": thresholds,
        "passed": passed,
        "byCategory": _by_category(in_scope),
        "details": results,
    }

    await service.aclose()
    return report


def _by_category(items: list[dict]) -> dict[str, dict]:
    buckets: dict[str, list[dict]] = {}
    for item in items:
        buckets.setdefault(item["category"], []).append(item)
    return {
        category: {
            "count": len(group),
            "recallAt5": round(sum(i["recall_at_5"] for i in group) / len(group), 4),
            "mrr": round(statistics.fmean(i["mrr"] for i in group), 4),
            "citationAccuracy": round(sum(i["citation_hit"] for i in group) / len(group), 4),
        }
        for category, group in sorted(buckets.items())
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--corpus", default=str(ROOT / "evals" / "corpus_m5.json"))
    parser.add_argument("--golden", default=str(ROOT / "evals" / "golden_m5.jsonl"))
    parser.add_argument("--workdir", default=str(ROOT / ".rag-eval"))
    parser.add_argument("--output", default="")
    parser.add_argument("--qdrant-mode", default="local", choices=["local", "remote"])
    parser.add_argument("--embedding-mode", default="", choices=["", "auto", "real", "mock"])
    parser.add_argument("--rerank-mode", default="", choices=["", "auto", "real", "mock"])
    parser.add_argument("--keep", action="store_true")
    parser.add_argument("--no-gate", action="store_true", help="不因指标未达标而返回非 0")
    args = parser.parse_args()

    report = asyncio.run(run(args))
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(text, encoding="utf-8")
    metrics = report["metrics"]
    print(
        "Recall@5={recallAt5} MRR={mrr} nDCG@10={ndcgAt10} "
        "引用准确率={citationAccuracy} 检索P95={retrievalP95Ms}ms "
        "越界拒答率={outOfScopeRefusalRate}".format(**metrics)
    )
    print(
        f"embedding={report['config']['embedding']['mode']} "
        f"rerank={report['config']['rerank']['mode']} "
        f"collection={report['config']['collection']} passed={report['passed']}"
    )
    if not report["passed"] and not args.no_gate:
        sys.exit(1)


if __name__ == "__main__":
    main()
