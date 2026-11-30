#!/usr/bin/env python3
"""Draws the README charts (docs/img/*.svg) from results/. Standard library only.

Usage: python3 scripts/charts.py   (after scripts/benchmark.sh sustained and slow-provider)
"""
import csv
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESULTS = ROOT / "results"
OUT = ROOT / "docs" / "img"

STYLE = """<style>
  text { font: 13px -apple-system, 'Segoe UI', Helvetica, Arial, sans-serif; fill: #57606a; }
  .ink { fill: #1f2328; } .title { font-size: 15px; font-weight: 600; fill: #1f2328; }
  .grid { stroke: #d0d7de; } .band { fill: #f47230; fill-opacity: .10; }
  .deadline { fill: #257de0; } .nodeadline { fill: #f47230; } .bg { fill: #ffffff; }
  @media (prefers-color-scheme: dark) {
    .bg { fill: #0d1117; } text { fill: #8d96a0; } .ink, .title { fill: #e6edf3; } .grid { stroke: #30363d; }
    .band { fill-opacity: .16; } .deadline { fill: #338ced; } .nodeadline { fill: #e76624; }
  }
</style>"""

LABEL = {
    "virtual-executor": ("virtual-executor", "500 ms deadline, waits on executor"),
    "virtual-filter": ("virtual-filter", "500 ms deadline, waits in filter"),
    "platform": ("platform", "200 threads, Tomcat queue"),
    "virtual-executor-unbounded": ("executor, no deadline", "reference POC design"),
}


def summary(scenario, variant):
    data = json.loads((RESULTS / scenario / f"{variant}.json").read_text())
    endpoints = {e["endpoint"]: e for e in data["endpoints"]}
    ok = sum(e["total"] * e["ok_pct"] / 100 for e in data["endpoints"])
    server_file = RESULTS / scenario / f"{variant}-server-ok.txt"
    server = server_file.read_text().strip() if server_file.exists() else ""
    wasted = max(0, int(server) - round(ok)) if server else 0
    return endpoints["create"]["ok_per_s"] + endpoints["read"]["ok_per_s"], wasted


PAD = 16


def open_svg(width, height):
    """Own background (follows the theme with the text) and padding, so the chart reads on any page."""
    w, h = width + 2 * PAD, height + 2 * PAD
    return [f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}">', STYLE,
            f'<rect class="bg" width="{w}" height="{h}" rx="6"/>', f'<g transform="translate({PAD},{PAD})">']


def close_svg(svg):
    svg.append("</g></svg>")
    return "\n".join(svg)


def bars_chart():
    variants = ["virtual-executor", "virtual-filter", "platform", "virtual-executor-unbounded"]
    rows = [(v, *summary("sustained", v)) for v in variants]
    width, label_w, row_h, top = 760, 230, 34, 58
    panel = (width - label_w - 40) // 2
    height = top + row_h * len(rows) + 4
    max_ok = max(r[1] for r in rows)
    max_waste = max(r[2] for r in rows) or 1
    svg = open_svg(width, height)
    svg.append('<text class="title" x="0" y="18">Sustained overload: 300 payments/s against a capacity of 200/s</text>')
    svg.append(f'<text x="{label_w}" y="44" class="ink">Useful responses per second</text>')
    svg.append(f'<text x="{label_w + panel + 20}" y="44" class="ink">Wasted work: served after the client gave up</text>')
    for i, (v, ok, waste) in enumerate(rows):
        y = top + i * row_h
        cls = "deadline" if v in ("virtual-executor", "virtual-filter") else "nodeadline"
        name, sub = LABEL[v]
        svg.append(f'<text class="ink" x="0" y="{y + 12}">{name}</text><text x="0" y="{y + 27}">{sub}</text>')
        w1 = (panel - 60) * ok / max_ok
        svg.append(f'<rect class="{cls}" x="{label_w}" y="{y + 4}" width="{w1:.1f}" height="18" rx="3"/>')
        svg.append(f'<text class="ink" x="{label_w + w1 + 6:.1f}" y="{y + 18}">{ok:,.0f}/s</text>')
        x2 = label_w + panel + 20
        w2 = max(2, (panel - 70) * waste / max_waste)
        svg.append(f'<rect class="{cls}" x="{x2}" y="{y + 4}" width="{w2:.1f}" height="18" rx="3"/>')
        svg.append(f'<text class="ink" x="{x2 + w2 + 6:.1f}" y="{y + 18}">{waste:,}</text>')
    (OUT / "sustained.svg").write_text(close_svg(svg))


def timeline_chart():
    series = [
        ("platform", "#d29922", "platform"),
        ("virtual", "#e24d8b", "virtual (no limit)"),
        ("virtual-executor", "#338ced", "virtual-executor"),
        ("virtual-bulkhead", "#00a888", "virtual-bulkhead"),
    ]
    width, height = 760, 330
    m = {"l": 48, "r": 150, "t": 40, "b": 34}
    x_max, y_max = 120, 1500
    x = lambda s: m["l"] + s / x_max * (width - m["l"] - m["r"])
    y = lambda v: height - m["b"] - min(v, y_max) / y_max * (height - m["t"] - m["b"])
    svg = open_svg(width, height)
    svg.append('<text class="title" x="0" y="18">Slow provider (150 ms → 4 s from ~30 s to ~90 s): requests in flight</text>')
    svg.append(f'<rect class="band" x="{x(30):.1f}" y="{m["t"]}" width="{x(90) - x(30):.1f}" height="{height - m["t"] - m["b"]}"/>')
    for t in (0, 500, 1000, 1500):
        svg.append(f'<line class="grid" x1="{m["l"]}" x2="{width - m["r"]}" y1="{y(t):.1f}" y2="{y(t):.1f}"/>')
        svg.append(f'<text x="{m["l"] - 6}" y="{y(t) + 4:.1f}" text-anchor="end">{t:,}</text>')
    for s in (0, 30, 60, 90):
        svg.append(f'<text x="{x(s):.1f}" y="{height - 12}" text-anchor="middle">{s} s</text>')
    labels = []
    for variant, color, name in series:
        rows = list(csv.DictReader(open(RESULTS / "slow-provider" / f"{variant}-metrics.csv")))
        pts = [(int(r["second"]), float(r["inbound_in_flight"])) for r in rows if r["inbound_in_flight"]]
        pts = [p for p in pts if p[0] <= x_max]
        if not pts:
            continue
        d = " ".join(f'{"M" if i == 0 else "L"}{x(s):.1f},{y(v):.1f}' for i, (s, v) in enumerate(pts))
        svg.append(f'<path d="{d}" fill="none" stroke="{color}" stroke-width="2" stroke-linejoin="round"/>')
        last_s, last_v = pts[-1]
        if variant == "virtual":
            svg.append(f'<circle cx="{x(last_s):.1f}" cy="{y(last_v):.1f}" r="5" fill="{color}"/>')
            svg.append(f'<text class="ink" x="{x(last_s) + 9:.1f}" y="{y(last_v) + 4:.1f}">OutOfMemoryError</text>')
        labels.append([y(last_v), name, color])
    # end labels in the right margin, stacked without overlap and above the axis
    labels.sort()
    for i in range(1, len(labels)):
        labels[i][0] = max(labels[i][0], labels[i - 1][0] + 16)
    overflow = labels[-1][0] - (height - m["b"] - 4)
    if overflow > 0:
        for lab in labels:
            lab[0] -= overflow
    for ly, name, color in labels:
        svg.append(f'<rect x="{width - m["r"] + 10}" y="{ly - 9:.1f}" width="10" height="10" rx="2" fill="{color}"/>')
        svg.append(f'<text class="ink" x="{width - m["r"] + 26}" y="{ly:.1f}">{name}</text>')
    (OUT / "slow-provider.svg").write_text(close_svg(svg))


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    bars_chart()
    timeline_chart()
    print("wrote", ", ".join(str(p.relative_to(ROOT)) for p in sorted(OUT.glob("*.svg"))))
