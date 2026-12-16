"""
loadtest/results/runs/*.json 을 모아 loadtest/results/README.md 비교표를 다시 만든다.
make load-order / load-compare가 끝날 때 자동으로 실행된다. 직접 실행: python3 loadtest/results/build_index.py
"""
import json
from collections import defaultdict
from pathlib import Path

HERE = Path(__file__).parent
RUNS = HERE / "runs"


def cell(v, unit=""):
    return "-" if v is None else f"{v:,}{unit}" if isinstance(v, int) else f"{v}{unit}"


def row_md(r):
    c = r.get("consistency") or {}
    l = r.get("latencyMs") or {}
    name = r["strategy"] + (f" ({r['label']})" if r.get("label") else "")
    link = f"[{name}](runs/{r['_file']})" if r.get("_file") else name
    ok = "✅" if c.get("consistent") else ("❌" if c else "-")
    oversold = c.get("oversold")
    return (
        f"| {r['time'][5:16]} | {link} | {r['vus']} / {r['iterations']:,} / {r['stock']} | {cell(r.get('durationSec'), 's')} | {cell(r.get('rps'))} "
        f"| {r['created']:,} | {r['soldOut']:,} | {r['unavailable'] + r['conflict']} | {r['failed']} "
        f"| {cell(l.get('p50'))} | {cell(l.get('p95'))} | {cell(l.get('p99'))} | {ok}{'' if not oversold else f' 초과 {oversold}'} |"
    )


def main():
    rows = []
    for f in sorted(RUNS.glob("*.json")):
        r = json.loads(f.read_text())
        md = f.with_suffix(".md")
        r["_file"] = md.name if md.exists() else None
        rows.append(r)

    by_phase = defaultdict(list)
    for r in rows:
        by_phase[r["phase"]].append(r)

    out = [
        "# 부하 테스트 결과 모음",
        "",
        "> 자동 생성 파일입니다 (`loadtest/results/build_index.py`). 직접 고치지 말고 각 실행 파일(`runs/*.md`)의 메모란을 쓰세요.",
        "> 실행: `make load-order STRATEGY=... PHASE=phase2 LABEL=메모` → `runs/`에 md·json이 생기고 이 표가 갱신됩니다.",
        "",
        "- 조건 = VUS / 주문 수 / 재고",
        "- 응답시간 = 주문 요청(`place_order`) 클라이언트 측 ms",
        "- 503 = 과부하(SERVICE_BUSY) + 낙관적 락 충돌(STOCK_CONFLICT)",
        "",
    ]
    for phase in sorted(by_phase):
        out += [
            f"## {phase}",
            "",
            "| 시각 | 전략 | 조건 | 시간 | RPS | 성공 | 품절 | 503 | 실패 | p50 | p95 | p99 | 정합성 |",
            "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
        ]
        out += [row_md(r) for r in sorted(by_phase[phase], key=lambda r: r["time"])]
        out.append("")
    (HERE / "README.md").write_text("\n".join(out))
    print(f"결과 {len(rows)}건 → {HERE / 'README.md'}")


if __name__ == "__main__":
    main()
