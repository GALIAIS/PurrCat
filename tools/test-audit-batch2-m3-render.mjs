import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

function viewer() {
  const writes = [];
  const classes = {toggle() {}, add() {}, remove() {}};
  const stage = {
    classList: classes,
    querySelector() { return null; },
    querySelectorAll() { return []; },
    set innerHTML(html) { writes.push(html); },
    get innerHTML() { return writes.at(-1); },
  };
  const document = {
    getElementById: () => stage,
    documentElement: {classList: classes},
    body: {classList: classes},
  };
  const window = {addEventListener() {}};
  const context = vm.createContext({window, document});
  for (const name of ["mermaid", "latex", "renderer"]) {
    const file = new URL(`../runtime/artifact-${name}.js`, import.meta.url);
    vm.runInContext(readFileSync(file, "utf8"), context);
  }
  return {window, stage, writes};
}

function diagram(count, arrow = "-->") {
  const side = prefix => Array.from({length: count}, (_, i) => prefix + i).join(" & ");
  return `flowchart TD\n${side("L")} ${arrow} ${side("R")}`;
}

test("flowchart construction checks individual and cumulative budgets", () => {
  const {GaliaisMermaid: engine} = viewer().window;
  assert.match(engine.render(diagram(20)), /<svg/);
  for (const arrow of ["-->", "-- label -->"]) {
    assert.throws(() => engine.render(diagram(21, arrow)), /边数超过上限 400/);
  }
  assert.throws(() => engine.render(diagram(20) + "\nL0 --> R0"), /边数超过上限 400/);
  const nodes = Array.from({length: 201}, (_, i) => `N${i}[Label]`).join("\n");
  assert.throws(() => engine.render("flowchart TD\n" + nodes), /节点数超过上限 200/);
});

test("math and document entry points return escaped source when a budget is exhausted", () => {
  const engine = viewer().window.GaliaisLatex;
  for (const render of Object.values(engine)) {
    for (const formula of ["{".repeat(40) + "<x>" + "}".repeat(40), "a".repeat(9000) + "<x>", " ".repeat(33000) + "<x>"]) {
      const result = render(formula);
      assert.match(result, /超出渲染预算/);
      assert.ok(result.includes(formula.replace("<x>", "&lt;x&gt;")));
      assert.ok(!result.includes("<x>"));
    }
    assert.match(render("\\frac{1}{2}"), /m-frac/);
  }
});

test("renderer removes previous canvas before reporting current failure", () => {
  const {window, writes, stage} = viewer();
  window.GaliaisStudio.render({kind: "code", content: "previous canvas"});
  assert.match(stage.innerHTML, /previous canvas/);
  window.GaliaisStudio.render({kind: "mermaid", content: diagram(21)});
  assert.equal(writes.at(-2), "");
  assert.match(stage.innerHTML, /mermaid 渲染失败.*边数超过上限 400/);
  window.GaliaisStudio.render({kind: "code", content: "next canvas"});
  assert.match(stage.innerHTML, /next canvas/);
});

test("mermaid flowchart wraps long labels, chains edges, applies classDef/linkStyle and avoids overlapping labels", () => {
  const {GaliaisMermaid: engine} = viewer().window;
  const src = [
    "flowchart LR",
    '  A["eval-lane (编排/TUI/沙箱/熔断)"] --> B["16 个被测仓 (统一 ./eval-run)"] --> C["result-channel-aggregator 汇总归档与双通道复核"]',
    '  D["admission-baselines (官方直连基线)"] -.->|vendor| B',
    '  E["authelia-core (核心认证内核)"] -.->|vendor| B',
    "  D --> C",
    "  classDef hi fill:#dbeafe,stroke:#1d4ed8,color:#1e3a8a,stroke-width:2px",
    "  class B hi",
    "  linkStyle 0 stroke:#059669,stroke-width:2.5px",
  ].join("\n");
  const svg = engine.render(src, false);
  assert.match(svg, /^<svg[^>]+viewBox="/);
  // Chained edge A --> B --> C splits into 3 separate nodes (not garbled `B --> C` label)
  assert.ok(!svg.includes("--&gt;"));
  assert.ok(svg.includes("eval-lane"));
  assert.ok(svg.includes("16 个被测仓"));
  assert.ok(svg.includes("汇总归档"));
  // Long label on C wraps into multiple <text> lines so text never bursts out of its box
  const cLines = svg.match(/<text[^>]*>[^<]*(?:result-channel|汇总归档|双通道复核)[^<]*<\/text>/g) || [];
  assert.ok(cLines.length >= 2, `Expected wrapped text lines for long label, got: ${cLines.join(" | ")}`);
  // classDef and linkStyle are actually applied to output SVG
  assert.ok(svg.includes('fill="#dbeafe"'));
  assert.ok(svg.includes('stroke="#1d4ed8"'));
  assert.ok(svg.includes('stroke="#059669"'));
  // Both vendor edge labels render cleanly at distinct positions
  const vendorTexts = [...svg.matchAll(/<text x="([^"]+)" y="([^"]+)"[^>]*>vendor<\/text>/g)].map(m => [Number(m[1]), Number(m[2])]);
  assert.equal(vendorTexts.length, 2);
  const dy = Math.abs(vendorTexts[0][1] - vendorTexts[1][1]);
  const dx = Math.abs(vendorTexts[0][0] - vendorTexts[1][0]);
  assert.ok(dy >= 18 || dx >= 32, `Parallel edge labels collided: ${JSON.stringify(vendorTexts)}`);
});

test("mermaid pie, xychart and viewer css keep legends and zoom controls free of clipping", () => {
  const {GaliaisMermaid: engine} = viewer().window;
  const pieSvg = engine.render('pie\ntitle 分布\n"超长中文业务模块名称测试分类 A": 60\n"模块 B": 40', false);
  const pieW = Number(/viewBox="0 0 (\d+)/.exec(pieSvg)?.[1] || 0);
  assert.ok(pieW >= 440, `Pie SVG width should expand for long legend: ${pieW}`);

  const xySvg = engine.render('xychart-beta\nx-axis ["Q1", "Q2", "Q3"]\nbar [10, -5, 25]\nbar [14, 8, 18]', false);
  const rects = [...xySvg.matchAll(/<rect x="([^"]+)"/g)].map(m => Number(m[1]));
  assert.equal(rects.length, 6);
  assert.notEqual(rects[0], rects[3], "Grouped bar series must not overlap at identical x");

  const viewerHtml = readFileSync(new URL("../runtime/artifact-viewer.html", import.meta.url), "utf8");
  assert.match(viewerHtml, /body\.inline #stage\.svg-stage \{[^}]*height:\s*100vh/);
  assert.match(viewerHtml, /\.svg-wrap svg \{[^}]*max-height:\s*100%/);
  assert.match(viewerHtml, /\.svg-zoom-bar \{[^}]*bottom:\s*8px/);

  const rendererJs = readFileSync(new URL("../runtime/artifact-renderer.js", import.meta.url), "utf8");
  assert.match(rendererJs, /onGestureLock/);
  assert.match(rendererJs, /lockedInlineHeightPx/);
});
