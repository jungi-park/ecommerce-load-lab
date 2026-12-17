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
    cond = f"{r['vus']} / {r['iterations']:,} / {r['stock']}"
    if r.get("rateLimit"):
        cond += f" · RL {r['rateLimit']}"
    q = r.get("queue")
    if q:
        fair = {True: "공정 ✅", False: "공정 ❌"}.get(q.get("fair"), "")
        cond += f" · 성공 TPS {q['successTps']}" + (f" · {fair}" if fair else "")
    served = r.get("servedLatencyMs") or {}
    return (
        f"| {r['time'][5:16]} | {link} | {cond} | {cell(r.get('durationSec'), 's')} | {cell(r.get('rps'))} "
        f"| {r['created']:,} | {r['soldOut']:,} | {r.get('rateLimited', 0):,} | {r['unavailable'] + r['conflict']} | {r['failed']} "
        f"| {cell(l.get('p50'))} | {cell(l.get('p95'))} | {cell(l.get('p99'))} | {cell(served.get('p99'))} | {ok}{'' if not oversold else f' 초과 {oversold}'} |"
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
        "> 실행 환경(PC 사양, Docker 자원, DB 설정): [ENVIRONMENT.md](ENVIRONMENT.md) — 모두 노트북 한 대에서 돌린 값이라 절대값보다 **같은 환경에서의 비교**가 의미 있습니다.",
        "",
        "- 조건 = VUS / 주문 수 / 재고",
        "- 응답시간 = 주문 요청(`place_order`) 클라이언트 측 ms",
        "- 503 = 과부하(SERVICE_BUSY) + 낙관적 락 충돌(STOCK_CONFLICT)",
        "- 429 = 레이트리밋 거절, RL 용량/초당충전",
        "- QUEUE_B{n} = 대기열(Phase 3-B), 묶음 최대 n건. 응답시간 = 줄 선 순간부터 결과를 알기까지, RPS는 결과 조회(폴링) 포함",
        "- 처리 p99 = 429를 뺀 실제로 처리된 요청(201/409)의 p99 (Phase 3부터 기록). 429는 수 ms라 전체 p99를 낮아 보이게 하므로 따로 본다",
        "",
    ]
    for phase in sorted(by_phase):
        out += [
            f"## {phase}",
            "",
            "| 시각 | 전략 | 조건 | 시간 | RPS | 성공 | 품절 | 429 | 503 | 실패 | p50 | p95 | p99 | 처리 p99 | 정합성 |",
            "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
        ]
        out += [row_md(r) for r in sorted(by_phase[phase], key=lambda r: r["time"])]
        out.append("")
    (HERE / "README.md").write_text("\n".join(out))
    print(f"결과 {len(rows)}건 → {HERE / 'README.md'}")


if __name__ == "__main__":
    main()
