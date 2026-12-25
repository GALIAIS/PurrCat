// Galiais Complete Offline Mermaid-to-SVG Renderer
// Supports: Flowchart/Graph (with Subgraphs, styles, CJK width), Sequence (alt/loop/opt/Note),
// Class Diagram, ER Diagram, State Diagram, Gantt Chart, Mindmap, Pie, XYChart.
(function (global) {
  "use strict";

  function esc(s) {
    return String(s || "")
      .replace(/&/g, "&amp;").replace(/</g, "&lt;")
      .replace(/>/g, "&gt;").replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  const SAFE_NAMED_COLORS = new Set([
    "transparent", "currentcolor",
    "aliceblue", "antiquewhite", "aqua", "aquamarine", "azure", "beige", "bisque", "black",
    "blanchedalmond", "blue", "blueviolet", "brown", "burlywood", "cadetblue", "chartreuse",
    "chocolate", "coral", "cornflowerblue", "cornsilk", "crimson", "cyan", "darkblue", "darkcyan",
    "darkgoldenrod", "darkgray", "darkgreen", "darkgrey", "darkkhaki", "darkmagenta", "darkolivegreen",
    "darkorange", "darkorchid", "darkred", "darksalmon", "darkseagreen", "darkslateblue",
    "darkslategray", "darkslategrey", "darkturquoise", "darkviolet", "deeppink", "deepskyblue",
    "dimgray", "dimgrey", "dodgerblue", "firebrick", "floralwhite", "forestgreen", "fuchsia",
    "gainsboro", "ghostwhite", "gold", "goldenrod", "gray", "green", "greenyellow", "grey",
    "honeydew", "hotpink", "indianred", "indigo", "ivory", "khaki", "lavender", "lavenderblush",
    "lawngreen", "lemonchiffon", "lightblue", "lightcoral", "lightcyan", "lightgoldenrodyellow",
    "lightgray", "lightgreen", "lightgrey", "lightpink", "lightsalmon", "lightseagreen",
    "lightskyblue", "lightslategray", "lightslategrey", "lightsteelblue", "lightyellow", "lime",
    "limegreen", "linen", "magenta", "maroon", "mediumaquamarine", "mediumblue", "mediumorchid",
    "mediumpurple", "mediumseagreen", "mediumslateblue", "mediumspringgreen", "mediumturquoise",
    "mediumvioletred", "midnightblue", "mintcream", "mistyrose", "moccasin", "navajowhite", "navy",
    "oldlace", "olive", "olivedrab", "orange", "orangered", "orchid", "palegoldenrod", "palegreen",
    "paleturquoise", "palevioletred", "papayawhip", "peachpuff", "peru", "pink", "plum", "powderblue",
    "purple", "rebeccapurple", "red", "rosybrown", "royalblue", "saddlebrown", "salmon", "sandybrown",
    "seagreen", "seashell", "sienna", "silver", "skyblue", "slateblue", "slategray", "slategrey",
    "snow", "springgreen", "steelblue", "tan", "teal", "thistle", "tomato", "turquoise", "violet",
    "wheat", "white", "whitesmoke", "yellow", "yellowgreen",
  ]);

  function parseRgbChannel(tok) {
    if (/^\d{1,3}%$/.test(tok)) {
      const n = Number(tok.slice(0, -1));
      return Number.isFinite(n) && n >= 0 && n <= 100 ? `${n}%` : null;
    }
    if (/^\d{1,3}$/.test(tok)) {
      const n = Number(tok);
      return Number.isFinite(n) && n >= 0 && n <= 255 ? String(n) : null;
    }
    return null;
  }

  function parseAlphaChannel(tok) {
    if (/^(?:0|1|0?\.\d+|1\.0+)$/.test(tok)) {
      const n = Number(tok);
      return Number.isFinite(n) && n >= 0 && n <= 1 ? String(n) : null;
    }
    if (/^\d{1,3}(?:\.\d+)?%$/.test(tok)) {
      const n = Number(tok.slice(0, -1));
      return Number.isFinite(n) && n >= 0 && n <= 100 ? `${n}%` : null;
    }
    return null;
  }

  function sanitizeCssColor(raw, fallback = "#2563eb", allowNone = false) {
    const safeFallback = typeof fallback === "string" && /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(fallback.trim())
      ? fallback.trim()
      : (fallback === "" ? "" : "#2563eb");
    if (typeof raw !== "string") return safeFallback;
    const s = raw.trim();
    if (!s || s.length > 64) return safeFallback;
    if (/["'`;<>\\{}:\r\n\0]|url\s*\(|expression\s*\(|javascript:|vbscript:|var\s*\(|\/\*/i.test(s)) {
      return safeFallback;
    }
    if (/^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(s)) return s;
    const lower = s.toLowerCase();
    if (allowNone && lower === "none") return "none";
    if (SAFE_NAMED_COLORS.has(lower)) return lower;

    const rgbM = /^(rgba?)\(\s*([^)]+)\s*\)$/i.exec(s);
    if (rgbM) {
      const fn = rgbM[1].toLowerCase();
      const parts = rgbM[2].split(/\s*,\s*/);
      if (fn === "rgb" && parts.length === 3) {
        const c = parts.map(parseRgbChannel);
        if (c.every(Boolean)) return `rgb(${c[0]}, ${c[1]}, ${c[2]})`;
      } else if (fn === "rgba" && parts.length === 4) {
        const c = parts.slice(0, 3).map(parseRgbChannel);
        const a = parseAlphaChannel(parts[3]);
        if (c.every(Boolean) && a) return `rgba(${c[0]}, ${c[1]}, ${c[2]}, ${a})`;
      }
      return safeFallback;
    }

    const hslM = /^(hsla?)\(\s*([^)]+)\s*\)$/i.exec(s);
    if (hslM) {
      const fn = hslM[1].toLowerCase();
      const parts = hslM[2].split(/\s*,\s*/);
      const parseH = tok => (/^-?\d{1,3}(?:\.\d+)?(?:deg)?$/i.test(tok) ? tok.toLowerCase() : null);
      const parsePct = tok => {
        if (!/^\d{1,3}(?:\.\d+)?%$/.test(tok)) return null;
        const n = Number(tok.slice(0, -1));
        return Number.isFinite(n) && n >= 0 && n <= 100 ? `${n}%` : null;
      };
      if (fn === "hsl" && parts.length === 3) {
        const h = parseH(parts[0]), sat = parsePct(parts[1]), lit = parsePct(parts[2]);
        if (h && sat && lit) return `hsl(${h}, ${sat}, ${lit})`;
      } else if (fn === "hsla" && parts.length === 4) {
        const h = parseH(parts[0]), sat = parsePct(parts[1]), lit = parsePct(parts[2]), a = parseAlphaChannel(parts[3]);
        if (h && sat && lit && a) return `hsla(${h}, ${sat}, ${lit}, ${a})`;
      }
      return safeFallback;
    }

    return safeFallback;
  }

  function sanitizeStrokeWidth(raw, fallback = "") {
    if (typeof raw !== "string" && typeof raw !== "number") return fallback;
    const m = /^(\d+(?:\.\d+)?)(?:px)?$/i.exec(String(raw).trim());
    if (!m) return fallback;
    const n = Number(m[1]);
    if (!Number.isFinite(n) || n < 0.4 || n > 10) return fallback;
    return String(Math.round(n * 100) / 100);
  }

  function sanitizeDashArray(raw) {
    if (typeof raw !== "string") return "";
    const s = raw.trim().replace(/\s+/g, ",");
    if (!s || s.length > 32) return "";
    return /^\d+(?:\.\d+)?(?:,\d+(?:\.\d+)?){0,7}$/.test(s) ? s : "";
  }

  function splitStyleDecls(raw) {
    const out = [];
    let cur = "", depth = 0;
    for (const ch of String(raw || "")) {
      if (ch === "(") depth++;
      else if (ch === ")" && depth > 0) depth--;
      if ((ch === "," || ch === ";") && depth === 0) {
        if (cur.trim()) out.push(cur.trim());
        cur = "";
      } else {
        cur += ch;
      }
    }
    if (cur.trim()) out.push(cur.trim());
    return out;
  }

  function parseStyleProps(raw) {
    const kv = {};
    for (const decl of splitStyleDecls(raw)) {
      const idx = decl.indexOf(":");
      if (idx <= 0) continue;
      const k = decl.slice(0, idx).trim().toLowerCase();
      const v = decl.slice(idx + 1).trim();
      if (!v) continue;
      if (k === "fill") {
        const c = sanitizeCssColor(v, "", true);
        if (c) kv.fill = c;
      } else if (k === "stroke") {
        const c = sanitizeCssColor(v, "", true);
        if (c) kv.stroke = c;
      } else if (k === "color") {
        const c = sanitizeCssColor(v, "", false);
        if (c) kv.color = c;
      } else if (k === "stroke-width") {
        const sw = sanitizeStrokeWidth(v, "");
        if (sw) kv.strokeWidth = sw;
      } else if (k === "stroke-dasharray") {
        const da = sanitizeDashArray(v);
        if (da) kv.strokeDasharray = da;
      }
    }
    return kv;
  }

  const SAFE_MERMAID_SVG_TAGS = new Set([
    "svg", "defs", "marker", "g", "path", "rect", "circle", "ellipse", "line", "polygon", "polyline", "text", "tspan",
  ]);
  const SAFE_MERMAID_SVG_ATTRS = new Set([
    "data-tip", "transform", "xmlns", "viewbox", "width", "height", "id", "class", "style",
    "x", "y", "x1", "y1", "x2", "y2", "cx", "cy", "r", "rx", "ry", "d", "points",
    "fill", "fill-opacity", "stroke", "stroke-width", "stroke-opacity", "stroke-dasharray", "stroke-linecap", "stroke-linejoin",
    "opacity", "font-size", "font-weight", "font-family", "text-anchor",
    "refx", "refy", "markerwidth", "markerheight", "orient", "marker-start", "marker-end",
  ]);

  function sanitizeGeneratedSvg(svgMarkup) {
    const input = String(svgMarkup || "");
    if (!input.trim().toLowerCase().startsWith("<svg")) return "";
    if (typeof DOMParser !== "undefined") {
      try {
        const doc = new DOMParser().parseFromString(`<div>${input}</div>`, "text/html");
        const container = doc.body && doc.body.firstElementChild;
        if (container) {
          const walk = node => {
            for (const child of [...node.childNodes]) {
              if (child.nodeType !== 1) continue;
              const tag = child.tagName.toLowerCase();
              if (child.namespaceURI !== "http://www.w3.org/2000/svg" || !SAFE_MERMAID_SVG_TAGS.has(tag)) { child.remove(); continue; }
              for (const attr of [...child.attributes]) {
                const name = attr.name.toLowerCase();
                const val = String(attr.value || "").trim();
                if (name.startsWith("on") || !SAFE_MERMAID_SVG_ATTRS.has(name)) {
                  child.removeAttribute(attr.name);
                  continue;
                }
                if (name === "fill" || name === "stroke") {
                  const cleanColor = sanitizeCssColor(val, "", true);
                  if (!cleanColor) child.removeAttribute(attr.name);
                  else child.setAttribute(attr.name, cleanColor);
                } else if (name === "marker-start" || name === "marker-end") {
                  if (!/^url\(#(?:m-arr|s-arr|c-arr)\)$/.test(val)) child.removeAttribute(attr.name);
                } else if (name === "style") {
                  const safeDecls = [];
                  for (const part of val.split(";")) {
                    const ci = part.indexOf(":");
                    if (ci <= 0) continue;
                    const pk = part.slice(0, ci).trim().toLowerCase();
                    const pv = part.slice(ci + 1).trim();
                    if (pk === "background") {
                      const c = sanitizeCssColor(pv, "", false);
                      if (c) safeDecls.push(`background:${c}`);
                    } else if (pk === "max-height" && /^\d{1,3}px$/.test(pv)) {
                      safeDecls.push("max-height:" + pv);
                    } else if (pk === "border-radius" && /^\d{1,3}(?:px)?$/.test(pv)) {
                      safeDecls.push(`border-radius:${pv}`);
                    }
                  }
                  if (safeDecls.length) child.setAttribute("style", safeDecls.join(";"));
                  else child.removeAttribute("style");
                } else if (/(?:javascript|vbscript):|data\s*:\s*text\/html/i.test(val)) {
                  child.removeAttribute(attr.name);
                }
              }
              walk(child);
            }
          };
          walk(container);
          return container.innerHTML;
        }
      } catch {}
    }
    return "";
  }

  // CJK / fullwidth / emoji-aware text pixel width estimator (prevents label overflow in SVG boxes)
  function charUnits(ch) {
    const code = ch.codePointAt(0) || 0;
    if (code > 0xFFFF) return 1.18;
    if (
      (code >= 0x1100 && code <= 0x115F) ||
      (code >= 0x2E80 && code <= 0xA4CF) ||
      (code >= 0xAC00 && code <= 0xD7AF) ||
      (code >= 0xF900 && code <= 0xFAFF) ||
      (code >= 0xFE10 && code <= 0xFE6F) ||
      (code >= 0xFF00 && code <= 0xFF60) ||
      (code >= 0xFFE0 && code <= 0xFFE6)
    ) return 1.08;
    if (code >= 0x2000 && code <= 0x206F) return 0.72;
    if (ch >= "A" && ch <= "Z") return 0.72;
    if (ch === "W" || ch === "M" || ch === "m" || ch === "w") return 0.85;
    if ("ilI1.,:;|!'` ".includes(ch)) return 0.36;
    return 0.62;
  }

  function textPx(s, fontSize = 13) {
    let units = 0;
    for (const ch of String(s || "")) units += charUnits(ch);
    return Math.ceil(units * fontSize);
  }

  function wrapLabelLines(label, maxLinePx = 224, fontSize = 13) {
    const explicit = String(label || "")
      .replace(/<br\s*\/?>/gi, "\n")
      .replace(/\\n/g, "\n")
      .split("\n")
      .map(s => s.trim())
      .filter(Boolean);
    if (!explicit.length) return [""];
    const limit = Math.max(72, maxLinePx);
    const out = [];
    for (const para of explicit) {
      if (textPx(para, fontSize) <= limit) {
        out.push(para);
        continue;
      }
      const chars = Array.from(para);
      let line = "";
      let lastBreakIdx = -1;
      for (let i = 0; i < chars.length; i++) {
        const ch = chars[i];
        const next = line + ch;
        if (textPx(next, fontSize) <= limit || !line) {
          line = next;
          if (/[\s\/\\,;，。、；）)\]}]/.test(ch)) lastBreakIdx = line.length;
          continue;
        }
        if (lastBreakIdx > 0 && lastBreakIdx >= Math.floor(line.length * 0.45)) {
          out.push(line.slice(0, lastBreakIdx).trimEnd());
          line = (line.slice(lastBreakIdx) + ch).trimStart();
        } else {
          out.push(line.trimEnd());
          line = ch.trimStart();
        }
        lastBreakIdx = -1;
      }
      if (line.trim()) out.push(line.trim());
    }
    return out.length ? out : [""];
  }

  function truncateToPx(text, maxPx, fontSize = 11.5) {
    const s = String(text || "");
    if (textPx(s, fontSize) <= maxPx) return s;
    const ellPx = textPx("…", fontSize);
    let out = "";
    for (const ch of Array.from(s)) {
      if (textPx(out + ch, fontSize) + ellPx > maxPx) break;
      out += ch;
    }
    return (out || s.slice(0, 1)) + "…";
  }

  function themePalette(dark) {
    return dark ? {
      bg: "#141821", nodeFill: "#1e2536", nodeStroke: "#60a5fa", nodeText: "#eceff4",
      muted: "#94a3b8", edge: "#94a3b8", edgeLabelBg: "#171a23", accent: "#60a5fa",
      subFill: "#171d2a", subStroke: "#334155", noteFill: "#2a2416", noteStroke: "#eab308",
      colors: ["#60a5fa", "#34d399", "#fbbf24", "#f472b6", "#a78bfa", "#fb7185", "#2dd4bf", "#f97316"],
    } : {
      bg: "#ffffff", nodeFill: "#eff6ff", nodeStroke: "#2563eb", nodeText: "#14171f",
      muted: "#64748b", edge: "#64748b", edgeLabelBg: "#ffffff", accent: "#2563eb",
      subFill: "#f8fafc", subStroke: "#cbd5e1", noteFill: "#fefce8", noteStroke: "#ca8a04",
      colors: ["#2563eb", "#059669", "#d97706", "#db2777", "#7c3aed", "#dc2626", "#0d9488", "#ea580c"],
    };
  }

  function renderWrappedTextLines(cx, cy, lines, fontSize, fill, weight = "500") {
    const safeFill = sanitizeCssColor(fill, "#14171f", false);
    const safeWeight = /^(?:normal|bold|[1-9]00)$/.test(String(weight || "")) ? String(weight) : "500";
    const safeCx = Number.isFinite(cx) ? cx : 0;
    const safeCy = Number.isFinite(cy) ? cy : 0;
    const safeSize = Number.isFinite(fontSize) && fontSize > 0 ? fontSize : 13;
    const parts = (Array.isArray(lines) ? lines : [String(lines || "")]).filter(Boolean);
    if (parts.length <= 1) {
      return `<text x="${safeCx.toFixed(1)}" y="${(safeCy + safeSize * 0.35).toFixed(1)}" text-anchor="middle" font-size="${safeSize}" font-weight="${safeWeight}" fill="${safeFill}">${esc(parts[0] || "")}</text>`;
    }
    const lineH = safeSize + 5;
    const startY = safeCy - ((parts.length - 1) * lineH) / 2 + safeSize * 0.35;
    return parts.map((p, i) => `<text x="${safeCx.toFixed(1)}" y="${(startY + i * lineH).toFixed(1)}" text-anchor="middle" font-size="${safeSize}" font-weight="${safeWeight}" fill="${safeFill}">${esc(p)}</text>`).join("");
  }

  function renderMultiLineText(cx, cy, label, fontSize, fill, weight = "500") {
    const parts = String(label || "").split(/<br\s*\/?>|\\n/i).map(s => s.trim()).filter(Boolean);
    return renderWrappedTextLines(cx, cy, parts, fontSize, fill, weight);
  }

  function stripOuterQuotes(s) {
    const t = String(s || "").trim();
    if (t.length >= 2 && ((t[0] === '"' && t[t.length - 1] === '"') || (t[0] === "'" && t[t.length - 1] === "'"))) {
      return t.slice(1, -1);
    }
    return t;
  }

  function parseNodeToken(raw) {
    const classMatch = /:::([A-Za-z0-9_-]+)\s*$/.exec(String(raw || "").trim());
    const className = classMatch ? classMatch[1] : "";
    const s = String(raw || "").trim().replace(/:::[A-Za-z0-9_-]+$/, "").trim();
    const idMatch = /^([A-Za-z0-9_.-]+)\s*([\s\S]*)$/.exec(s);
    if (idMatch && idMatch[2]) {
      const id = idMatch[1];
      const rest = idMatch[2].trim();
      const wrappers = [
        ["([", "])", "stadium"],
        ["((", "))", "circle"],
        ["[(", ")]", "cylinder"],
        ["{{", "}}", "hex"],
        ["[[", "]]", "sub"],
        ["[/", "/]", "para"],
        ["[\\", "\\]", "para"],
        ["(", ")", "round"],
        ["{", "}", "diamond"],
        ["[", "]", "rect"],
      ];
      for (const [open, close, shape] of wrappers) {
        if (rest.startsWith(open) && rest.endsWith(close) && rest.length >= open.length + close.length) {
          const inner = rest.slice(open.length, rest.length - close.length);
          return {id, label: stripOuterQuotes(inner) || id, shape, className};
        }
      }
    }
    const id = s.replace(/[^A-Za-z0-9_.-]/g, "") || ("n" + Math.random().toString(36).slice(2, 6));
    return {id, label: stripOuterQuotes(s) || id, shape: "rect", className};
  }

  function splitByAmpersand(side) {
    const parts = [];
    let cur = "", depthSq = 0, depthPar = 0, depthCur = 0, quote = "";
    for (let i = 0; i < side.length; i++) {
      const ch = side[i];
      if (quote) {
        cur += ch;
        if (ch === quote && side[i - 1] !== "\\") quote = "";
        continue;
      }
      if (ch === '"' || ch === "'") { quote = ch; cur += ch; continue; }
      if (ch === "[") depthSq++;
      else if (ch === "]" && depthSq > 0) depthSq--;
      else if (ch === "(") depthPar++;
      else if (ch === ")" && depthPar > 0) depthPar--;
      else if (ch === "{") depthCur++;
      else if (ch === "}" && depthCur > 0) depthCur--;
      if (ch === "&" && depthSq === 0 && depthPar === 0 && depthCur === 0) {
        if (cur.trim()) parts.push(cur.trim());
        cur = "";
        if (parts.length > MAX_EDGES) break;
      } else {
        cur += ch;
      }
    }
    if (cur.trim()) parts.push(cur.trim());
    return parts;
  }

  // Splits chained edges like `A[foo] -->|x| B[bar] -.-> C[baz]` respecting brackets & quotes
  function parseFlowEdgeChain(line) {
    const segments = [];
    const ops = [];
    let i = 0, n = line.length, segStart = 0;
    let depthSq = 0, depthPar = 0, depthCur = 0, quote = "";
    const matchOpAt = pos => {
      const slice = line.slice(pos);
      const midM = /^(?:--\s+([^-\n]+?)\s+(-->|---)|-\.\s+([^.\n]+?)\s+(\.->|\.-)|==\s+([^=\n]+?)\s+(==>|===))/.exec(slice);
      if (midM) {
        const label = (midM[1] || midM[3] || midM[5] || "").trim();
        const tail = midM[2] || midM[4] || midM[6] || "-->";
        return {
          len: midM[0].length,
          label,
          dashed: Boolean(midM[3]),
          thick: Boolean(midM[5]),
          bi: false,
          noArrow: tail === "---" || tail === ".-" || tail === "===",
        };
      }
      const stdM = /^(<-->|<==>|<-.->|o--o|x--x|-->|-.->|==>|---|-\.-|===|--)\s*(?:\|([^|\n]+)\|)?/.exec(slice);
      if (stdM) {
        const op = stdM[1];
        // Avoid treating `--` inside identifiers like `eval-lane` as an operator
        if (op === "--" && pos > 0 && /[A-Za-z0-9_]/.test(line[pos - 1])) return null;
        return {
          len: stdM[0].length,
          label: (stdM[2] || "").trim(),
          dashed: op.includes("-."),
          thick: op.includes("=="),
          bi: op === "<-->" || op === "<==>" || op === "<-.->",
          noArrow: op === "---" || op === "-.-" || op === "===" || op === "--" || op === "o--o" || op === "x--x",
        };
      }
      return null;
    };
    while (i < n) {
      const ch = line[i];
      if (quote) {
        if (ch === quote && line[i - 1] !== "\\") quote = "";
        i++;
        continue;
      }
      if (ch === '"' || ch === "'") { quote = ch; i++; continue; }
      if (ch === "[") { depthSq++; i++; continue; }
      if (ch === "]" && depthSq > 0) { depthSq--; i++; continue; }
      if (ch === "(") { depthPar++; i++; continue; }
      if (ch === ")" && depthPar > 0) { depthPar--; i++; continue; }
      if (ch === "{") { depthCur++; i++; continue; }
      if (ch === "}" && depthCur > 0) { depthCur--; i++; continue; }
      if (depthSq === 0 && depthPar === 0 && depthCur === 0 && (ch === "-" || ch === "=" || ch === "<" || ch === "o" || ch === "x")) {
        const prevCh = i > 0 ? line[i - 1] : " ";
        if (i > segStart && (prevCh === " " || prevCh === "\t" || prevCh === "]" || prevCh === ")" || prevCh === "}")) {
          const hit = matchOpAt(i);
          if (hit) {
            const left = line.slice(segStart, i).trim();
            if (left) {
              segments.push(left);
              ops.push(hit);
              i += hit.len;
              while (i < n && (line[i] === " " || line[i] === "\t")) i++;
              segStart = i;
              continue;
            }
          }
        }
      }
      i++;
    }
    if (!ops.length) return null;
    const tail = line.slice(segStart).trim();
    if (!tail) return null;
    segments.push(tail);
    return {segments, ops};
  }

  const MAX_NODES = 200;
  const MAX_EDGES = 400;
  function checkNodes(count) {
    if (count > MAX_NODES) throw new Error(`Mermaid 节点数超过上限 ${MAX_NODES}`);
  }
  function checkEdges(count) {
    if (count > MAX_EDGES) throw new Error(`Mermaid 展开后的边数超过上限 ${MAX_EDGES}`);
  }

  function renderFlowchart(input, dark) {
    const lines = Array.isArray(input) ? input : String(input || "").split(/\r?\n/);
    const pal = themePalette(dark);
    const header = lines[0] || "";
    const dirMatch = /\b(TD|TB|BT|LR|RL)\b/i.exec(header);
    const dir = (dirMatch ? dirMatch[1] : "TD").toUpperCase();
    const horiz = dir === "LR" || dir === "RL";
    const nodes = new Map();
    const edges = [];
    const subgraphs = [];
    const subStack = [];
    const styles = new Map();
    const classDefs = new Map();
    const nodeClasses = new Map();
    const linkStyles = new Map();

    function upsert(tok) {
      const prev = nodes.get(tok.id);
      if (!prev) checkNodes(nodes.size + subgraphs.length + 1);
      if (!prev || (prev.label === prev.id && tok.label !== tok.id)) nodes.set(tok.id, tok);
      if (tok.className) nodeClasses.set(tok.id, tok.className);
      if (subStack.length) subStack[subStack.length - 1].nodeIds.add(tok.id);
      return tok.id;
    }

    function endpoints(left, right) {
      const sources = splitByAmpersand(left);
      const targets = splitByAmpersand(right);
      checkEdges(edges.length + sources.length * targets.length);
      return [sources, targets].map(side => side.map(s => upsert(parseNodeToken(s))));
    }

    for (let i = 1; i < lines.length; i++) {
      const line = lines[i].trim().replace(/;$/, "");
      if (!line || line.startsWith("%%") || /^(click|direction)\b/i.test(line)) continue;
      const cdM = /^classDef\s+([A-Za-z0-9_-]+)\s+(.+)$/i.exec(line);
      if (cdM) {
        classDefs.set(cdM[1], parseStyleProps(cdM[2]));
        continue;
      }
      const clM = /^class\s+([A-Za-z0-9_.,\s-]+)\s+([A-Za-z0-9_-]+)$/i.exec(line);
      if (clM) {
        clM[1].split(",").map(s => s.trim()).filter(Boolean).forEach(nid => nodeClasses.set(nid, clM[2]));
        continue;
      }
      const lsM = /^linkStyle\s+(default|\d+(?:\s*,\s*\d+)*)\s+(.+)$/i.exec(line);
      if (lsM) {
        const props = parseStyleProps(lsM[2]);
        const target = lsM[1].trim().toLowerCase();
        if (target === "default") linkStyles.set("default", props);
        else target.split(",").map(s => s.trim()).forEach(idxStr => linkStyles.set(idxStr, props));
        continue;
      }
      const sgM = /^subgraph\s+(?:([A-Za-z0-9_.-]+)\s*\[([^\]]+)\]|"?([^"]+)"?)$/i.exec(line);
      if (sgM) {
        checkNodes(nodes.size + subgraphs.length + 1);
        const sg = {title: stripOuterQuotes(sgM[2] || sgM[3] || sgM[1] || ""), nodeIds: new Set()};
        subgraphs.push(sg);
        subStack.push(sg);
        continue;
      }
      if (/^end$/i.test(line)) { subStack.pop(); continue; }
      const stM = /^style\s+([A-Za-z0-9_.-]+)\s+(.+)$/i.exec(line);
      if (stM) {
        styles.set(stM[1], parseStyleProps(stM[2]));
        continue;
      }
      const chain = parseFlowEdgeChain(line);
      if (chain) {
        for (let k = 0; k < chain.ops.length; k++) {
          const op = chain.ops[k];
          const [lefts, rights] = endpoints(chain.segments[k], chain.segments[k + 1]);
          for (const a of lefts) for (const b of rights) {
            edges.push({from: a, to: b, label: op.label, dashed: op.dashed, thick: op.thick, bi: op.bi, noArrow: op.noArrow});
          }
        }
        continue;
      }
      if (/^[A-Za-z0-9_.-]+\s*[\[\(\{]/.test(line)) upsert(parseNodeToken(line));
    }
    if (!nodes.size) return `<div class="err-banner">未解析到 Flowchart 节点</div>`;

    const inDeg = new Map(), adj = new Map();
    for (const id of nodes.keys()) { inDeg.set(id, 0); adj.set(id, []); }
    for (const e of edges) { adj.get(e.from)?.push(e.to); inDeg.set(e.to, (inDeg.get(e.to) || 0) + 1); }
    const level = new Map();
    const relaxCount = new Map();
    const queue = [...nodes.keys()].filter(k => (inDeg.get(k) || 0) === 0);
    if (!queue.length) queue.push([...nodes.keys()][0]);
    for (const q of queue) { level.set(q, 0); relaxCount.set(q, 0); }
    const maxOps = Math.max(64, nodes.size * 6);
    let head = 0;
    while (head < queue.length && head < maxOps) {
      const u = queue[head++];
      const lu = level.get(u) || 0;
      for (const v of (adj.get(u) || [])) {
        const rc = relaxCount.get(v) || 0;
        if (!level.has(v) || (level.get(v) < lu + 1 && lu < 20 && rc < 3)) {
          level.set(v, lu + 1);
          relaxCount.set(v, rc + 1);
          queue.push(v);
        }
      }
    }
    for (const id of nodes.keys()) if (!level.has(id)) level.set(id, 0);

    const layers = new Map();
    for (const [id, lv] of level.entries()) {
      if (!layers.has(lv)) layers.set(lv, []);
      layers.get(lv).push(nodes.get(id));
    }
    const sortedLevels = [...layers.keys()].sort((a, b) => (dir === "BT" || dir === "RL") ? b - a : a - b);
    const levelOrderIdx = new Map();
    sortedLevels.forEach((lv, idx) => levelOrderIdx.set(lv, idx));

    const dims = new Map();
    for (const n of nodes.values()) {
      const maxTextW = n.shape === "diamond" ? 168 : 224;
      const wrapped = wrapLabelLines(n.label, maxTextW, 13);
      const maxLinePx = Math.max(...wrapped.map(s => textPx(s, 13)), 44);
      const shapeExtraW = n.shape === "diamond" ? 44 : (n.shape === "hex" || n.shape === "para" || n.shape === "sub") ? 28 : 0;
      const w = Math.max(96, maxLinePx + 34 + shapeExtraW);
      const textH = wrapped.length * 18 + 24;
      const h = n.shape === "circle" ? Math.max(54, Math.min(w, Math.max(54, textH + 10))) : Math.max(n.shape === "diamond" ? 60 : 44, textH + (n.shape === "cylinder" ? 12 : 0));
      dims.set(n.id, {w, h, lines: wrapped});
    }

    // Dynamic gap between adjacent layers so edge labels never collide with boxes
    const gapBetween = new Array(Math.max(0, sortedLevels.length - 1)).fill(horiz ? 72 : 58);
    for (const e of edges) {
      if (!e.label) continue;
      const ia = levelOrderIdx.get(level.get(e.from));
      const ib = levelOrderIdx.get(level.get(e.to));
      if (ia == null || ib == null || Math.abs(ib - ia) !== 1) continue;
      const gapIdx = Math.min(ia, ib);
      const needed = horiz ? Math.min(180, textPx(e.label, 11.5) + 40) : 64;
      gapBetween[gapIdx] = Math.max(gapBetween[gapIdx], needed);
    }

    const pos = new Map();
    const pad = 42, gapCross = 34;
    const layerCrossSpans = sortedLevels.map(lv => {
      const items = layers.get(lv);
      return items.reduce((acc, n, idx) => acc + (horiz ? dims.get(n.id).h : dims.get(n.id).w) + (idx > 0 ? gapCross : 0), 0);
    });
    const maxCrossSpan = Math.max(0, ...layerCrossSpans);
    let cursorMain = pad;
    sortedLevels.forEach((lv, lvIdx) => {
      const items = layers.get(lv);
      const layerMain = Math.max(...items.map(n => horiz ? dims.get(n.id).w : dims.get(n.id).h));
      let cursorCross = pad + Math.round((maxCrossSpan - layerCrossSpans[lvIdx]) / 2);
      items.forEach(n => {
        const {w, h, lines: wrapped} = dims.get(n.id);
        const x = horiz ? cursorMain + (layerMain - w) / 2 : cursorCross;
        const y = horiz ? cursorCross : cursorMain + (layerMain - h) / 2;
        pos.set(n.id, {x, y, w, h, cx: x + w / 2, cy: y + h / 2, node: n, lines: wrapped, lvIdx});
        cursorCross += (horiz ? h : w) + gapCross;
      });
      cursorMain += layerMain + (gapBetween[lvIdx] || 0);
    });

    // Compute overall bounds including nodes, subgraphs, routed edges and edge labels
    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    const expandBounds = (x1, y1, x2, y2) => {
      if (x1 < minX) minX = x1;
      if (y1 < minY) minY = y1;
      if (x2 > maxX) maxX = x2;
      if (y2 > maxY) maxY = y2;
    };
    for (const p of pos.values()) expandBounds(p.x, p.y, p.x + p.w, p.y + p.h);

    const sgParts = [];
    subgraphs.forEach((sg, idx) => {
      const boxes = [...sg.nodeIds].map(id => pos.get(id)).filter(Boolean);
      if (!boxes.length) return;
      const x1 = Math.min(...boxes.map(b => b.x)) - 16;
      const y1 = Math.min(...boxes.map(b => b.y)) - 30;
      const titleMinW = sg.title ? textPx(sg.title, 11.5) + 28 : 0;
      const x2 = Math.max(Math.max(...boxes.map(b => b.x + b.w)) + 16, x1 + titleMinW);
      const y2 = Math.max(...boxes.map(b => b.y + b.h)) + 16;
      expandBounds(x1, y1, x2, y2);
      const clr = pal.colors[idx % pal.colors.length];
      sgParts.push(`<rect x="${x1.toFixed(1)}" y="${y1.toFixed(1)}" width="${(x2 - x1).toFixed(1)}" height="${(y2 - y1).toFixed(1)}" rx="10" fill="${pal.subFill}" stroke="${clr}" stroke-opacity="0.45" stroke-dasharray="4,3" stroke-width="1.3"/>`);
      if (sg.title) sgParts.push(`<text x="${(x1 + 10).toFixed(1)}" y="${(y1 + 18).toFixed(1)}" font-size="11.5" font-weight="600" fill="${clr}">${esc(sg.title)}</text>`);
    });

    const nodeExtentTop = minY;
    const nodeExtentBottom = maxY;
    const nodeExtentLeft = minX;
    const nodeExtentRight = maxX;

    // Count parallel edges sharing same unordered pair so curves separate cleanly
    const pairCounts = new Map();
    const pairSeen = new Map();
    edges.forEach(e => {
      const k = e.from < e.to ? `${e.from}|${e.to}` : `${e.to}|${e.from}`;
      pairCounts.set(k, (pairCounts.get(k) || 0) + 1);
    });

    const edgeParts = [];
    const placedLabels = [];
    const defaultLinkStyle = linkStyles.get("default") || {};
    let skipLane = 0;

    edges.forEach((e, eIdx) => {
      const a = pos.get(e.from), b = pos.get(e.to);
      if (!a || !b) return;
      const ls = {...defaultLinkStyle, ...(linkStyles.get(String(eIdx)) || {})};
      const stroke = ls.stroke || pal.edge;
      const sw = ls.strokeWidth || (e.thick ? "2.6" : "1.8");
      const dashVal = ls.strokeDasharray || (e.dashed ? "5,4" : "");
      const dash = dashVal ? ` stroke-dasharray="${dashVal}"` : "";
      const startMark = e.bi ? ` marker-start="url(#m-arr)"` : "";
      const endMark = e.noArrow ? "" : ` marker-end="url(#m-arr)"`;

      const pairKey = e.from < e.to ? `${e.from}|${e.to}` : `${e.to}|${e.from}`;
      const pTotal = pairCounts.get(pairKey) || 1;
      const pIdx = pairSeen.get(pairKey) || 0;
      pairSeen.set(pairKey, pIdx + 1);
      const parallelShift = pTotal > 1 ? (pIdx - (pTotal - 1) / 2) * 20 : 0;

      const lvDiff = b.lvIdx - a.lvIdx;
      let d, lx, ly;
      if (e.from === e.to) {
        const rx = a.x + a.w, ry = a.cy;
        const loop = 34;
        d = `M ${rx.toFixed(1)} ${(ry - 8).toFixed(1)} C ${(rx + loop).toFixed(1)} ${(ry - 26).toFixed(1)}, ${(rx + loop).toFixed(1)} ${(ry + 26).toFixed(1)}, ${rx.toFixed(1)} ${(ry + 8).toFixed(1)}`;
        lx = rx + loop + 8; ly = ry;
        expandBounds(rx, ry - 26, rx + loop + 8, ry + 26);
      } else if (lvDiff === 0) {
        // Same-layer link: arc smoothly outside the shared side
        const bow = 34 + Math.abs(parallelShift);
        if (horiz) {
          const sx = a.x + a.w, sy = a.cy, ex = b.x + b.w, ey = b.cy;
          const cx = Math.max(sx, ex) + bow;
          d = `M ${sx.toFixed(1)} ${sy.toFixed(1)} C ${cx.toFixed(1)} ${sy.toFixed(1)}, ${cx.toFixed(1)} ${ey.toFixed(1)}, ${ex.toFixed(1)} ${ey.toFixed(1)}`;
          lx = cx - 4; ly = (sy + ey) / 2;
          expandBounds(Math.min(sx, ex), Math.min(sy, ey), cx + 6, Math.max(sy, ey));
        } else {
          const sx = a.cx, sy = a.y + a.h, ex = b.cx, ey = b.y + b.h;
          const cy = Math.max(sy, ey) + bow;
          d = `M ${sx.toFixed(1)} ${sy.toFixed(1)} C ${sx.toFixed(1)} ${cy.toFixed(1)}, ${ex.toFixed(1)} ${cy.toFixed(1)}, ${ex.toFixed(1)} ${ey.toFixed(1)}`;
          lx = (sx + ex) / 2; ly = cy - 4;
          expandBounds(Math.min(sx, ex), Math.min(sy, ey), Math.max(sx, ex), cy + 6);
        }
      } else if (Math.abs(lvDiff) > 1 || lvDiff < 0) {
        // Skip-layer or back-edge: bow cleanly around intermediate layers
        const laneOffset = 28 + (skipLane++ % 4) * 20;
        const goNegative = lvDiff < 0;
        if (horiz) {
          const x1 = lvDiff > 0 ? a.x + a.w : a.x;
          const x2 = lvDiff > 0 ? b.x : b.x + b.w;
          const y1 = a.cy, y2 = b.cy;
          const arcY = goNegative ? (nodeExtentTop - laneOffset) : (nodeExtentBottom + laneOffset);
          d = `M ${x1.toFixed(1)} ${y1.toFixed(1)} C ${x1.toFixed(1)} ${arcY.toFixed(1)}, ${x2.toFixed(1)} ${arcY.toFixed(1)}, ${x2.toFixed(1)} ${y2.toFixed(1)}`;
          lx = (x1 + x2) / 2;
          ly = 0.125 * y1 + 0.75 * arcY + 0.125 * y2;
          expandBounds(Math.min(x1, x2), Math.min(y1, y2, arcY), Math.max(x1, x2), Math.max(y1, y2, arcY));
        } else {
          const x1 = a.cx, x2 = b.cx;
          const y1 = lvDiff > 0 ? a.y + a.h : a.y;
          const y2 = lvDiff > 0 ? b.y : b.y + b.h;
          const arcX = goNegative ? (nodeExtentLeft - laneOffset) : (nodeExtentRight + laneOffset);
          d = `M ${x1.toFixed(1)} ${y1.toFixed(1)} C ${arcX.toFixed(1)} ${y1.toFixed(1)}, ${arcX.toFixed(1)} ${y2.toFixed(1)}, ${x2.toFixed(1)} ${y2.toFixed(1)}`;
          lx = 0.125 * x1 + 0.75 * arcX + 0.125 * x2;
          ly = (y1 + y2) / 2;
          expandBounds(Math.min(x1, x2, arcX), Math.min(y1, y2), Math.max(x1, x2, arcX), Math.max(y1, y2));
        }
      } else {
        // Adjacent forward layer edge
        const x1 = horiz ? a.x + a.w : a.cx + parallelShift * 0.45;
        const y1 = horiz ? a.cy + parallelShift * 0.45 : a.y + a.h;
        const x2 = horiz ? b.x : b.cx + parallelShift * 0.45;
        const y2 = horiz ? b.cy + parallelShift * 0.45 : b.y;
        const mx = (x1 + x2) / 2, my = (y1 + y2) / 2;
        d = horiz
          ? `M ${x1.toFixed(1)} ${y1.toFixed(1)} C ${mx.toFixed(1)} ${(y1 + parallelShift).toFixed(1)}, ${mx.toFixed(1)} ${(y2 + parallelShift).toFixed(1)}, ${x2.toFixed(1)} ${y2.toFixed(1)}`
          : `M ${x1.toFixed(1)} ${y1.toFixed(1)} C ${(x1 + parallelShift).toFixed(1)} ${my.toFixed(1)}, ${(x2 + parallelShift).toFixed(1)} ${my.toFixed(1)}, ${x2.toFixed(1)} ${y2.toFixed(1)}`;
        lx = horiz ? mx : mx + parallelShift * 0.75;
        ly = horiz ? my + parallelShift * 0.75 : my;
      }

      edgeParts.push(`<path d="${d}" fill="none" stroke="${stroke}" stroke-width="${sw}"${dash}${startMark}${endMark}/>`);
      if (e.label) {
        const lblText = truncateToPx(e.label, 148, 11.5);
        const lw = Math.max(32, textPx(lblText, 11.5) + 16);
        const lh = 21;
        // Nudge label vertically if it overlaps a previously placed edge label
        for (let tries = 0; tries < 6; tries++) {
          const hit = placedLabels.some(pl => Math.abs(lx - pl.x) < (lw + pl.w) / 2 + 4 && Math.abs(ly - pl.y) < (lh + pl.h) / 2 + 3);
          if (!hit) break;
          ly += (tries % 2 === 0 ? 1 : -1) * (Math.floor(tries / 2) + 1) * (lh + 4);
        }
        placedLabels.push({x: lx, y: ly, w: lw, h: lh});
        expandBounds(lx - lw / 2, ly - lh / 2, lx + lw / 2, ly + lh / 2);
        edgeParts.push(`<rect x="${(lx - lw / 2).toFixed(1)}" y="${(ly - lh / 2).toFixed(1)}" width="${lw.toFixed(1)}" height="${lh}" rx="5" fill="${pal.edgeLabelBg}" stroke="${stroke}" stroke-opacity="0.38"/>`);
        edgeParts.push(`<text x="${lx.toFixed(1)}" y="${(ly + 3.8).toFixed(1)}" text-anchor="middle" font-size="11.5" fill="${pal.nodeText}">${esc(lblText)}</text>`);
      }
    });

    const nodeParts = [];
    for (const p of pos.values()) {
      const {x, y, w, h, cx, cy, node, lines: wrapped} = p;
      const clsStyle = nodeClasses.has(node.id) ? (classDefs.get(nodeClasses.get(node.id)) || {}) : {};
      const st = {...clsStyle, ...(styles.get(node.id) || {})};
      const fill = st.fill || pal.nodeFill;
      const stroke = st.stroke || pal.nodeStroke;
      const txt = st.color || pal.nodeText;
      const nsw = st.strokeWidth || "1.8";
      const ndash = st.strokeDasharray ? ` stroke-dasharray="${st.strokeDasharray}"` : "";
      if (node.shape === "diamond") {
        nodeParts.push(`<polygon points="${cx.toFixed(1)},${y.toFixed(1)} ${(x + w).toFixed(1)},${cy.toFixed(1)} ${cx.toFixed(1)},${(y + h).toFixed(1)} ${x.toFixed(1)},${cy.toFixed(1)}" fill="${fill}" stroke="${stroke}" stroke-width="${nsw}"${ndash}/>`);
      } else if (node.shape === "circle") {
        const r = Math.max(24, Math.min(w, h) / 2);
        nodeParts.push(`<circle cx="${cx.toFixed(1)}" cy="${cy.toFixed(1)}" r="${r.toFixed(1)}" fill="${fill}" stroke="${stroke}" stroke-width="${nsw}"${ndash}/>`);
      } else if (node.shape === "cylinder") {
        nodeParts.push(`<path d="M ${x.toFixed(1)} ${(y + 8).toFixed(1)} A ${(w / 2).toFixed(1)} 8 0 0 1 ${(x + w).toFixed(1)} ${(y + 8).toFixed(1)} L ${(x + w).toFixed(1)} ${(y + h - 8).toFixed(1)} A ${(w / 2).toFixed(1)} 8 0 0 1 ${x.toFixed(1)} ${(y + h - 8).toFixed(1)} Z" fill="${fill}" stroke="${stroke}" stroke-width="${nsw}"${ndash}/>`);
        nodeParts.push(`<ellipse cx="${cx.toFixed(1)}" cy="${(y + 8).toFixed(1)}" rx="${(w / 2).toFixed(1)}" ry="8" fill="${fill}" stroke="${stroke}" stroke-width="1.4"/>`);
      } else if (node.shape === "hex") {
        const dx = 14;
        nodeParts.push(`<polygon points="${(x + dx).toFixed(1)},${y.toFixed(1)} ${(x + w - dx).toFixed(1)},${y.toFixed(1)} ${(x + w).toFixed(1)},${cy.toFixed(1)} ${(x + w - dx).toFixed(1)},${(y + h).toFixed(1)} ${(x + dx).toFixed(1)},${(y + h).toFixed(1)} ${x.toFixed(1)},${cy.toFixed(1)}" fill="${fill}" stroke="${stroke}" stroke-width="${nsw}"${ndash}/>`);
      } else if (node.shape === "sub") {
        nodeParts.push(`<rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${w.toFixed(1)}" height="${h.toFixed(1)}" rx="4" fill="${fill}" stroke="${stroke}" stroke-width="${nsw}"${ndash}/>`);
        nodeParts.push(`<line x1="${(x + 10).toFixed(1)}" y1="${y.toFixed(1)}" x2="${(x + 10).toFixed(1)}" y2="${(y + h).toFixed(1)}" stroke="${stroke}" stroke-width="1.4"/>`);
        nodeParts.push(`<line x1="${(x + w - 10).toFixed(1)}" y1="${y.toFixed(1)}" x2="${(x + w - 10).toFixed(1)}" y2="${(y + h).toFixed(1)}" stroke="${stroke}" stroke-width="1.4"/>`);
      } else if (node.shape === "para") {
        const skew = 12;
        nodeParts.push(`<polygon points="${(x + skew).toFixed(1)},${y.toFixed(1)} ${(x + w).toFixed(1)},${y.toFixed(1)} ${(x + w - skew).toFixed(1)},${(y + h).toFixed(1)} ${x.toFixed(1)},${(y + h).toFixed(1)}" fill="${fill}" stroke="${stroke}" stroke-width="${nsw}"${ndash}/>`);
      } else {
        const rx = node.shape === "stadium" ? h / 2 : node.shape === "round" ? 12 : 7;
        nodeParts.push(`<rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${w.toFixed(1)}" height="${h.toFixed(1)}" rx="${rx.toFixed(1)}" fill="${fill}" stroke="${stroke}" stroke-width="${nsw}"${ndash}/>`);
      }
      nodeParts.push(renderWrappedTextLines(cx, cy, wrapped, 13, txt, "500"));
    }

    const margin = 24;
    const vbX = Math.floor(minX - margin);
    const vbY = Math.floor(minY - margin);
    const vbW = Math.max(160, Math.ceil(maxX - minX + margin * 2));
    const vbH = Math.max(100, Math.ceil(maxY - minY + margin * 2));
    return [
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="${vbX} ${vbY} ${vbW} ${vbH}" width="${vbW}" height="${vbH}" style="background:${pal.bg};border-radius:10px">`,
      `<defs><marker id="m-arr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M 0 1 L 10 5 L 0 9 z" fill="${pal.edge}"/></marker></defs>`,
      ...sgParts,
      ...edgeParts,
      ...nodeParts,
      "</svg>",
    ].join("");
  }


  function renderSequence(src, dark) {
    const pal = themePalette(dark);
    const lines = src.split(/\r?\n/).map(l => l.trim()).filter(l => l && !l.startsWith("%%") && !/^sequenceDiagram/i.test(l));
    const actors = [];
    let messages = 0;
    const actorLabels = new Map();
    const events = [];
    const blockStack = [];
    function ensureActor(id, label) {
      const clean = id.trim();
      if (!actors.includes(clean)) {
        checkNodes(actors.length + 1);
        actors.push(clean);
      }
      if (label) actorLabels.set(clean, label.trim());
    }
    for (const line of lines) {
      const pm = /^(?:participant|actor)\s+([A-Za-z0-9_.-]+)(?:\s+as\s+(.+))?$/i.exec(line);
      if (pm) { ensureActor(pm[1], pm[2] || pm[1]); continue; }
      const bm = /^(alt|opt|loop|par|rect|critical|break)\s*(.*)$/i.exec(line);
      if (bm) {
        const blk = {kind: bm[1].toLowerCase(), label: bm[2].trim(), startRow: events.length, elses: [], endRow: -1};
        blockStack.push(blk);
        events.push({type: "blockStart", blk});
        continue;
      }
      const em = /^(else|and)\s*(.*)$/i.exec(line);
      if (em && blockStack.length) {
        blockStack[blockStack.length - 1].elses.push({row: events.length, label: em[2].trim()});
        events.push({type: "blockElse"});
        continue;
      }
      if (/^end$/i.test(line)) {
        const blk = blockStack.pop();
        if (blk) blk.endRow = events.length;
        continue;
      }
      const nm = /^Note\s+(right of|left of|over)\s+([^:]+):\s*(.*)$/i.exec(line);
      if (nm) {
        const targets = nm[2].split(",").map(s => s.trim()).filter(Boolean);
        targets.forEach(t => ensureActor(t));
        events.push({type: "note", pos: nm[1].toLowerCase(), targets, text: nm[3].trim()});
        continue;
      }
      const mm = /^([^:\-]+?)\s*(-->>|->>|-->|->|--x|-x|--\)|-\))\s*[+-]?([^:]+?)\s*:\s*(.*)$/.exec(line);
      if (mm) {
        const from = mm[1].trim(), op = mm[2], to = mm[3].trim(), label = mm[4].trim();
        checkEdges(++messages);
        ensureActor(from); ensureActor(to);
        events.push({type: "msg", from, to, label, dashed: op.startsWith("--")});
      }
    }
    if (!actors.length) return null;

    const actorW = actors.map(a => Math.max(96, textPx(actorLabels.get(a) || a, 13) + 28));
    const colGaps = new Array(Math.max(0, actors.length - 1)).fill(56);
    const actorIdxMap = new Map(actors.map((a, i) => [a, i]));
    events.forEach(ev => {
      if (ev.type !== "msg" || !ev.label || ev.from === ev.to) return;
      const ia = actorIdxMap.get(ev.from), ib = actorIdxMap.get(ev.to);
      if (ia == null || ib == null || Math.abs(ib - ia) !== 1) return;
      const gIdx = Math.min(ia, ib);
      const needed = textPx(ev.label, 11.5) + 34 - (actorW[gIdx] + actorW[gIdx + 1]) / 2;
      if (needed > colGaps[gIdx]) colGaps[gIdx] = Math.min(220, Math.ceil(needed));
    });
    const xPos = new Map();
    let curX = 34;
    actors.forEach((a, i) => {
      xPos.set(a, curX + actorW[i] / 2);
      curX += actorW[i] + (colGaps[i] || 0);
    });
    const maxSelfExtra = events.reduce((acc, ev) => {
      if (ev.type === "msg" && ev.from === ev.to) {
        return Math.max(acc, (xPos.get(ev.from) || 0) + 56 + textPx(ev.label, 11.5) + 24);
      }
      return acc;
    }, 0);
    const width = Math.max(360, curX + 34, maxSelfExtra);
    const topY = 24, boxH = 38, rowH = 44;
    const bodyStart = topY + boxH + 34;
    const totalRows = Math.max(1, events.length);
    const height = bodyStart + totalRows * rowH + 62;

    const parts = [
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${width} ${height}" width="${width}" height="${height}" style="background:${pal.bg};border-radius:10px">`,
      `<defs><marker id="s-arr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M 0 1 L 10 5 L 0 9 z" fill="${pal.edge}"/></marker></defs>`,
    ];
    // Lifelines & headers/footers
    actors.forEach((a, i) => {
      const cx = xPos.get(a), w = actorW[i];
      const lbl = actorLabels.get(a) || a;
      parts.push(`<line x1="${cx}" y1="${topY + boxH}" x2="${cx}" y2="${height - 46}" stroke="${pal.edge}" stroke-dasharray="4,4" stroke-opacity="0.5"/>`);
      parts.push(`<rect x="${cx - w / 2}" y="${topY}" width="${w}" height="${boxH}" rx="8" fill="${pal.nodeFill}" stroke="${pal.nodeStroke}" stroke-width="1.6"/>`);
      parts.push(`<text x="${cx}" y="${topY + 23}" text-anchor="middle" font-size="12.5" font-weight="600" fill="${pal.nodeText}">${esc(lbl)}</text>`);
      parts.push(`<rect x="${cx - w / 2}" y="${height - 46}" width="${w}" height="32" rx="7" fill="${pal.nodeFill}" stroke="${pal.nodeStroke}" stroke-width="1.2" opacity="0.85"/>`);
      parts.push(`<text x="${cx}" y="${height - 26}" text-anchor="middle" font-size="11.5" fill="${pal.nodeText}">${esc(lbl)}</text>`);
    });
    // Blocks (alt/loop/opt)
    events.forEach(ev => {
      if (ev.type !== "blockStart") return;
      const b = ev.blk;
      const endR = b.endRow > b.startRow ? b.endRow : events.length;
      const y1 = bodyStart + b.startRow * rowH - 16;
      const y2 = bodyStart + endR * rowH - 8;
      parts.push(`<rect x="18" y="${y1}" width="${width - 36}" height="${Math.max(36, y2 - y1)}" rx="7" fill="${pal.subFill}" fill-opacity="0.55" stroke="${pal.accent}" stroke-opacity="0.5" stroke-width="1.2"/>`);
      const badgeW = Math.max(46, textPx(b.kind, 11) + 16);
      parts.push(`<rect x="18" y="${y1}" width="${badgeW}" height="20" rx="4" fill="${pal.accent}"/>`);
      parts.push(`<text x="${18 + badgeW / 2}" y="${y1 + 14}" text-anchor="middle" font-size="11" font-weight="700" fill="#ffffff">${esc(b.kind)}</text>`);
      if (b.label) parts.push(`<text x="${26 + badgeW}" y="${y1 + 14}" font-size="11.5" font-weight="600" fill="${pal.nodeText}">[${esc(b.label)}]</text>`);
      b.elses.forEach(el => {
        const ey = bodyStart + el.row * rowH - 12;
        parts.push(`<line x1="18" y1="${ey}" x2="${width - 18}" y2="${ey}" stroke="${pal.accent}" stroke-dasharray="5,4" stroke-opacity="0.5"/>`);
        if (el.label) parts.push(`<text x="28" y="${ey + 14}" font-size="11" fill="${pal.muted}">[${esc(el.label)}]</text>`);
      });
    });
    // Messages & notes
    events.forEach((ev, idx) => {
      const y = bodyStart + idx * rowH + 8;
      if (ev.type === "note") {
        const xs = ev.targets.map(t => xPos.get(t)).filter(v => v != null);
        const minX = Math.min(...xs), maxX = Math.max(...xs);
        const nw = Math.max(100, textPx(ev.text, 11.5) + 22);
        let nx = (minX + maxX) / 2 - nw / 2;
        if (ev.pos === "right of") nx = maxX + 14;
        else if (ev.pos === "left of") nx = minX - nw - 14;
        nx = Math.max(16, Math.min(width - nw - 16, nx));
        parts.push(`<rect x="${nx}" y="${y - 16}" width="${nw}" height="28" rx="6" fill="${pal.noteFill}" stroke="${pal.noteStroke}" stroke-width="1.2"/>`);
        parts.push(`<text x="${nx + nw / 2}" y="${y + 2}" text-anchor="middle" font-size="11.5" fill="${pal.nodeText}">${esc(ev.text)}</text>`);
      } else if (ev.type === "msg") {
        const x1 = xPos.get(ev.from), x2 = xPos.get(ev.to);
        const dash = ev.dashed ? ` stroke-dasharray="5,4"` : "";
        if (x1 === x2) {
          parts.push(`<path d="M ${x1} ${y - 6} H ${x1 + 42} V ${y + 12} H ${x1 + 2}" fill="none" stroke="${pal.edge}" stroke-width="1.6"${dash} marker-end="url(#s-arr)"/>`);
          parts.push(`<text x="${x1 + 48}" y="${y + 4}" font-size="11.5" fill="${pal.nodeText}">${esc(ev.label)}</text>`);
        } else {
          parts.push(`<line x1="${x1}" y1="${y}" x2="${x2}" y2="${y}" stroke="${pal.edge}" stroke-width="1.6"${dash} marker-end="url(#s-arr)"/>`);
          const lw = textPx(ev.label, 11.5) + 12;
          parts.push(`<rect x="${(x1 + x2) / 2 - lw / 2}" y="${y - 18}" width="${lw}" height="16" rx="4" fill="${pal.edgeLabelBg}" opacity="0.92"/>`);
          parts.push(`<text x="${(x1 + x2) / 2}" y="${y - 6}" text-anchor="middle" font-size="11.5" fill="${pal.nodeText}">${esc(ev.label)}</text>`);
        }
      }
    });
    parts.push("</svg>");
    return parts.join("");
  }

  function clipRectEndpoint(fromBox, toBox) {
    const dx = toBox.cx - fromBox.cx, dy = toBox.cy - fromBox.cy;
    if (Math.abs(dx) < 0.001 && Math.abs(dy) < 0.001) return {x: toBox.cx, y: toBox.cy};
    const hw = toBox.w / 2 + 2, hh = toBox.h / 2 + 2;
    const tx = Math.abs(dx) > 0.001 ? hw / Math.abs(dx) : Infinity;
    const ty = Math.abs(dy) > 0.001 ? hh / Math.abs(dy) : Infinity;
    const t = Math.min(tx, ty, 1);
    return {x: toBox.cx - dx * t, y: toBox.cy - dy * t};
  }

  function renderClassDiagram(src, dark) {
    const pal = themePalette(dark);
    const lines = src.split(/\r?\n/).map(l => l.trim()).filter(l => l && !l.startsWith("%%") && !/^classDiagram/i.test(l));
    const classes = new Map();
    const rels = [];
    let curClass = null;
    function ensure(name) {
      const k = name.trim();
      if (!classes.has(k)) {
        checkNodes(classes.size + 1);
        classes.set(k, {name: k, fields: [], methods: []});
      }
      return classes.get(k);
    }
    for (const line of lines) {
      if (line === "}") { curClass = null; continue; }
      const cm = /^class\s+([A-Za-z0-9_.-]+)(?:\s*\{)?$/.exec(line);
      if (cm) { const c = ensure(cm[1]); if (line.endsWith("{")) curClass = c; continue; }
      if (curClass) {
        if (line.includes("(")) curClass.methods.push(line);
        else curClass.fields.push(line);
        continue;
      }
      const rm = /^([A-Za-z0-9_.-]+)\s*(<\|--|--\|>|\*--|--\*|o--|--o|<--|-->|\.\.>|\.\.\|>|--)\s*([A-Za-z0-9_.-]+)(?:\s*:\s*(.*))?$/.exec(line);
      if (rm) {
        checkEdges(rels.length + 1);
        ensure(rm[1]); ensure(rm[3]);
        rels.push({from: rm[1], op: rm[2], to: rm[3], label: (rm[4] || "").trim()});
        continue;
      }
      const mm = /^([A-Za-z0-9_.-]+)\s*:\s*(.+)$/.exec(line);
      if (mm) {
        const c = ensure(mm[1]);
        if (mm[2].includes("(")) c.methods.push(mm[2].trim());
        else c.fields.push(mm[2].trim());
      }
    }
    const list = [...classes.values()];
    if (!list.length) return null;
    const cols = Math.min(3, Math.max(1, Math.ceil(Math.sqrt(list.length))));
    const pad = 28, gapX = 54, gapY = 48;
    const boxes = new Map();
    let maxW = 0, maxH = 0;
    const colWidths = new Array(cols).fill(170);
    const rowHeights = new Array(Math.ceil(list.length / cols)).fill(80);
    list.forEach((c, idx) => {
      const allLines = [c.name, ...c.fields, ...c.methods];
      const bw = Math.max(156, ...allLines.map(s => textPx(s, 12) + 26));
      const bh = 34 + Math.max(1, c.fields.length) * 18 + (c.methods.length ? 10 + c.methods.length * 18 : 8);
      c._w = bw; c._h = bh;
      colWidths[idx % cols] = Math.max(colWidths[idx % cols], bw);
      rowHeights[Math.floor(idx / cols)] = Math.max(rowHeights[Math.floor(idx / cols)], bh);
    });
    list.forEach((c, idx) => {
      const col = idx % cols, row = Math.floor(idx / cols);
      let x = pad; for (let k = 0; k < col; k++) x += colWidths[k] + gapX;
      let y = pad; for (let k = 0; k < row; k++) y += rowHeights[k] + gapY;
      boxes.set(c.name, {x, y, w: c._w, h: c._h, cx: x + c._w / 2, cy: y + c._h / 2, c});
      maxW = Math.max(maxW, x + c._w + pad);
      maxH = Math.max(maxH, y + c._h + pad);
    });
    const parts = [
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${maxW} ${maxH}" width="${maxW}" height="${maxH}" style="background:${pal.bg};border-radius:10px">`,
      `<defs><marker id="c-arr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M 0 1 L 10 5 L 0 9 z" fill="${pal.edge}"/></marker></defs>`,
    ];
    rels.forEach(r => {
      const a = boxes.get(r.from), b = boxes.get(r.to);
      if (!a || !b) return;
      const p1 = clipRectEndpoint(b, a);
      const p2 = clipRectEndpoint(a, b);
      const dash = r.op.includes("..") ? ` stroke-dasharray="5,4"` : "";
      parts.push(`<line x1="${p1.x.toFixed(1)}" y1="${p1.y.toFixed(1)}" x2="${p2.x.toFixed(1)}" y2="${p2.y.toFixed(1)}" stroke="${pal.edge}" stroke-width="1.6"${dash} marker-end="url(#c-arr)"/>`);
      if (r.label) {
        const mx = (p1.x + p2.x) / 2, my = (p1.y + p2.y) / 2;
        const lw = textPx(r.label, 11) + 12;
        parts.push(`<rect x="${(mx - lw / 2).toFixed(1)}" y="${(my - 10).toFixed(1)}" width="${lw}" height="18" rx="4" fill="${pal.edgeLabelBg}" opacity="0.92"/>`);
        parts.push(`<text x="${mx.toFixed(1)}" y="${(my + 3).toFixed(1)}" text-anchor="middle" font-size="11" fill="${pal.muted}">${esc(r.label)}</text>`);
      }
    });
    boxes.forEach(({x, y, w, h, c}) => {
      parts.push(`<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="8" fill="${pal.nodeFill}" stroke="${pal.nodeStroke}" stroke-width="1.6"/>`);
      parts.push(`<rect x="${x}" y="${y}" width="${w}" height="28" rx="8" fill="${pal.nodeStroke}" fill-opacity="0.16"/>`);
      parts.push(`<text x="${x + w / 2}" y="${y + 18}" text-anchor="middle" font-size="12.5" font-weight="700" fill="${pal.nodeText}">${esc(c.name)}</text>`);
      let cy = y + 44;
      c.fields.forEach(f => { parts.push(`<text x="${x + 10}" y="${cy}" font-size="11.5" font-family="monospace" fill="${pal.nodeText}">${esc(f)}</text>`); cy += 18; });
      if (c.methods.length) {
        if (c.fields.length) parts.push(`<line x1="${x}" y1="${cy - 10}" x2="${x + w}" y2="${cy - 10}" stroke="${pal.nodeStroke}" stroke-opacity="0.35"/>`);
        c.methods.forEach(m => { parts.push(`<text x="${x + 10}" y="${cy}" font-size="11.5" font-family="monospace" fill="${pal.accent}">${esc(m)}</text>`); cy += 18; });
      }
    });
    parts.push("</svg>");
    return parts.join("");
  }

  function renderErDiagram(src, dark) {
    const pal = themePalette(dark);
    const lines = src.split(/\r?\n/).map(l => l.trim()).filter(l => l && !l.startsWith("%%") && !/^erDiagram/i.test(l));
    const entities = new Map();
    const rels = [];
    let cur = null;
    function ensure(name) {
      const k = name.trim();
      if (!entities.has(k)) {
        checkNodes(entities.size + 1);
        entities.set(k, {name: k, attrs: []});
      }
      return entities.get(k);
    }
    for (const line of lines) {
      if (line === "}") { cur = null; continue; }
      const em = /^([A-Za-z0-9_-]+)\s*\{$/.exec(line);
      if (em) { cur = ensure(em[1]); continue; }
      if (cur) { cur.attrs.push(line); continue; }
      const rm = /^([A-Za-z0-9_-]+)\s+([|o}][|o]--[|o][|o{]|[|o}][|o]\.\.[|o][|o{]|[|o}\.{-]+)\s+([A-Za-z0-9_-]+)(?:\s*:\s*(.*))?$/.exec(line);
      if (rm) {
        checkEdges(rels.length + 1);
        ensure(rm[1]); ensure(rm[3]);
        rels.push({from: rm[1], card: rm[2], to: rm[3], label: (rm[4] || "").replace(/^"|"$/g, "").trim()});
      }
    }
    const list = [...entities.values()];
    if (!list.length) return null;
    const cols = Math.min(3, Math.max(1, Math.ceil(Math.sqrt(list.length))));
    const pad = 30, gapX = 72, gapY = 54;
    const boxes = new Map();
    const colW = new Array(cols).fill(160), rowH = new Array(Math.ceil(list.length / cols)).fill(64);
    list.forEach((e, i) => {
      e._w = Math.max(148, textPx(e.name, 13) + 28, ...e.attrs.map(a => textPx(a, 11.5) + 26));
      e._h = 32 + Math.max(1, e.attrs.length) * 18 + 8;
      colW[i % cols] = Math.max(colW[i % cols], e._w);
      rowH[Math.floor(i / cols)] = Math.max(rowH[Math.floor(i / cols)], e._h);
    });
    let maxW = 0, maxH = 0;
    list.forEach((e, i) => {
      const c = i % cols, r = Math.floor(i / cols);
      let x = pad; for (let k = 0; k < c; k++) x += colW[k] + gapX;
      let y = pad; for (let k = 0; k < r; k++) y += rowH[k] + gapY;
      boxes.set(e.name, {x, y, w: e._w, h: e._h, cx: x + e._w / 2, cy: y + e._h / 2, e});
      maxW = Math.max(maxW, x + e._w + pad);
      maxH = Math.max(maxH, y + e._h + pad);
    });
    const parts = [`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${maxW} ${maxH}" width="${maxW}" height="${maxH}" style="background:${pal.bg};border-radius:10px">`];
    rels.forEach(r => {
      const a = boxes.get(r.from), b = boxes.get(r.to);
      if (!a || !b) return;
      const p1 = clipRectEndpoint(b, a);
      const p2 = clipRectEndpoint(a, b);
      parts.push(`<line x1="${p1.x.toFixed(1)}" y1="${p1.y.toFixed(1)}" x2="${p2.x.toFixed(1)}" y2="${p2.y.toFixed(1)}" stroke="${pal.edge}" stroke-width="1.6"/>`);
      const mx = (p1.x + p2.x) / 2, my = (p1.y + p2.y) / 2;
      const lbl = r.label || r.card;
      const lw = textPx(lbl, 11) + 14;
      parts.push(`<rect x="${(mx - lw / 2).toFixed(1)}" y="${(my - 10).toFixed(1)}" width="${lw}" height="19" rx="5" fill="${pal.edgeLabelBg}" stroke="${pal.edge}" stroke-opacity="0.35"/>`);
      parts.push(`<text x="${mx.toFixed(1)}" y="${(my + 3).toFixed(1)}" text-anchor="middle" font-size="11" fill="${pal.nodeText}">${esc(lbl)}</text>`);
    });
    boxes.forEach(({x, y, w, h, e}) => {
      parts.push(`<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="7" fill="${pal.nodeFill}" stroke="${pal.nodeStroke}" stroke-width="1.6"/>`);
      parts.push(`<rect x="${x}" y="${y}" width="${w}" height="28" rx="7" fill="${pal.nodeStroke}" fill-opacity="0.18"/>`);
      parts.push(`<text x="${x + w / 2}" y="${y + 18}" text-anchor="middle" font-size="12.5" font-weight="700" fill="${pal.nodeText}">${esc(e.name)}</text>`);
      e.attrs.forEach((a, idx) => {
        parts.push(`<text x="${x + 10}" y="${y + 44 + idx * 18}" font-size="11.5" font-family="monospace" fill="${pal.nodeText}">${esc(a)}</text>`);
      });
    });
    parts.push("</svg>");
    return parts.join("");
  }


  function renderGantt(src, dark) {
    const pal = themePalette(dark);
    const lines = src.split(/\r?\n/).map(l => l.trim()).filter(l => l && !l.startsWith("%%") && !/^gantt/i.test(l));
    let title = "项目进度甘特图";
    let curSection = "阶段";
    const tasks = [];
    let autoStart = 0;
    const endById = new Map();
    for (const line of lines) {
      if (/^title\s+/i.test(line)) { title = line.replace(/^title\s+/i, "").trim(); continue; }
      if (/^(?:dateFormat|axisFormat|excludes|todayMarker|tickInterval)\b/i.test(line)) continue;
      if (/^section\s+/i.test(line)) { curSection = line.replace(/^section\s+/i, "").trim(); continue; }
      const cm = /^([^:]+):\s*(.+)$/.exec(line);
      if (!cm) continue;
      const name = cm[1].trim();
      const parts = cm[2].split(",").map(s => s.trim()).filter(Boolean);
      let id = "", status = "", start = autoStart, dur = 3;
      for (const p of parts) {
        if (/^(done|active|crit|milestone)$/i.test(p)) { status = p.toLowerCase(); continue; }
        const am = /^after\s+([A-Za-z0-9_-]+)$/i.exec(p);
        if (am && endById.has(am[1])) { start = endById.get(am[1]); continue; }
        const dm = /^(\d+)\s*([dwmh])$/i.exec(p);
        if (dm) { dur = Math.max(1, Number(dm[1]) * (dm[2].toLowerCase() === "w" ? 7 : 1)); continue; }
        if (/^\d{4}-\d{2}-\d{2}$/.test(p)) { continue; }
        if (!id && /^[A-Za-z][A-Za-z0-9_-]*$/.test(p)) id = p;
      }
      if (status === "milestone") dur = 0;
      const end = start + dur;
      if (id) endById.set(id, end);
      autoStart = Math.max(autoStart, end);
      tasks.push({section: curSection, name, status, start, dur: Math.max(0.5, dur), end});
    }
    if (!tasks.length) return null;
    const totalUnits = Math.max(10, ...tasks.map(t => t.end));
    const labelW = Math.min(200, Math.max(110, ...tasks.map(t => textPx(t.name, 11.5) + 22)));
    const W = Math.max(520, labelW + 340);
    const barArea = W - labelW - 36;
    const rowH = 30, topY = 46;
    const H = topY + tasks.length * rowH + 28;
    const sections = [...new Set(tasks.map(t => t.section))];
    const parts = [
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="${W}" height="${H}" style="background:${pal.bg};border-radius:10px">`,
      `<text x="18" y="28" font-size="14" font-weight="700" fill="${pal.nodeText}">${esc(title)}</text>`,
    ];
    for (let g = 0; g <= 5; g++) {
      const gx = labelW + (barArea * g) / 5;
      parts.push(`<line x1="${gx}" y1="${topY - 6}" x2="${gx}" y2="${H - 20}" stroke="${pal.subStroke}" stroke-dasharray="3,3"/>`);
    }
    tasks.forEach((t, idx) => {
      const y = topY + idx * rowH;
      const clr = t.status === "crit" ? "#ef4444" : pal.colors[sections.indexOf(t.section) % pal.colors.length];
      if (idx % 2 === 1) parts.push(`<rect x="10" y="${y}" width="${W - 20}" height="${rowH}" rx="4" fill="${pal.subFill}" opacity="0.55"/>`);
      parts.push(`<text x="16" y="${y + 19}" font-size="11.5" fill="${pal.nodeText}">${esc(truncateToPx(t.name, labelW - 24, 11.5))}</text>`);
      const bx = labelW + (t.start / totalUnits) * barArea;
      const bw = Math.max(12, (t.dur / totalUnits) * barArea);
      if (t.status === "milestone") {
        const my = y + rowH / 2;
        parts.push(`<polygon points="${bx},${my - 7} ${bx + 7},${my} ${bx},${my + 7} ${bx - 7},${my}" fill="${clr}"/>`);
      } else {
        const op = t.status === "done" ? "0.55" : "0.9";
        parts.push(`<rect x="${bx.toFixed(1)}" y="${y + 6}" width="${bw.toFixed(1)}" height="${rowH - 12}" rx="5" fill="${clr}" fill-opacity="${op}"/>`);
      }
    });
    parts.push("</svg>");
    return parts.join("");
  }

  function renderMindmap(src, dark) {
    const pal = themePalette(dark);
    const rawLines = src.split(/\r?\n/).filter(l => l.trim() && !l.trim().startsWith("%%") && !/^mindmap\b/i.test(l.trim()));
    if (!rawLines.length) return null;
    checkNodes(rawLines.length);
    const nodes = [];
    const stack = [];
    for (const raw of rawLines) {
      const indent = (raw.match(/^(\s*)/)?.[1] || "").replace(/\t/g, "  ").length;
      const label = raw.trim().replace(/^(?:\(\(|\(\[|\{\{|\(|\[|\{)|(?:\)\)|\]\)|\}\}|\)|\]|\})$/g, "").trim();
      const node = {label, indent, children: [], parent: null, depth: 0};
      while (stack.length && stack[stack.length - 1].indent >= indent) stack.pop();
      if (stack.length) {
        const p = stack[stack.length - 1];
        node.parent = p; node.depth = p.depth + 1;
        p.children.push(node);
      }
      stack.push(node);
      nodes.push(node);
    }
    const root = nodes.find(n => !n.parent) || nodes[0];
    let leafCursor = 0;
    function layout(node, branchIdx) {
      node.branchIdx = node.depth === 1 ? branchIdx : (node.parent ? node.parent.branchIdx : 0);
      node.w = Math.max(88, textPx(node.label, node.depth === 0 ? 14 : 12.5) + 26);
      node.h = node.depth === 0 ? 38 : 30;
      if (!node.children.length) {
        node.y = 32 + leafCursor * 44;
        leafCursor++;
      } else {
        node.children.forEach((c, idx) => layout(c, node.depth === 0 ? idx : node.branchIdx));
        const first = node.children[0].y, last = node.children[node.children.length - 1].y;
        node.y = (first + last) / 2;
      }
    }
    layout(root, 0);
    const depthX = new Map();
    function calcX(node, x) {
      node.x = x;
      depthX.set(node.depth, Math.max(depthX.get(node.depth) || 0, x + node.w));
      node.children.forEach(c => calcX(c, x + node.w + 46));
    }
    calcX(root, 26);
    let maxW = 340, maxH = 120;
    nodes.forEach(n => {
      maxW = Math.max(maxW, (n.x || 0) + (n.w || 100) + 30);
      maxH = Math.max(maxH, (n.y || 0) + (n.h || 32) + 30);
    });
    const parts = [`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${maxW} ${maxH}" width="${maxW}" height="${maxH}" style="background:${pal.bg};border-radius:10px">`];
    nodes.forEach(n => {
      if (!n.parent) return;
      const p = n.parent;
      const clr = pal.colors[n.branchIdx % pal.colors.length];
      const x1 = p.x + p.w, y1 = p.y + p.h / 2, x2 = n.x, y2 = n.y + n.h / 2;
      const mx = (x1 + x2) / 2;
      parts.push(`<path d="M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}" fill="none" stroke="${clr}" stroke-width="1.8" stroke-opacity="0.75"/>`);
    });
    nodes.forEach(n => {
      const clr = n.depth === 0 ? pal.accent : pal.colors[n.branchIdx % pal.colors.length];
      const fill = n.depth === 0 ? clr : pal.nodeFill;
      const txt = n.depth === 0 ? "#ffffff" : pal.nodeText;
      parts.push(`<rect x="${n.x}" y="${n.y}" width="${n.w}" height="${n.h}" rx="${n.depth === 0 ? 19 : 9}" fill="${fill}" stroke="${clr}" stroke-width="${n.depth === 0 ? 0 : 1.5}"/>`);
      parts.push(`<text x="${n.x + n.w / 2}" y="${n.y + n.h / 2 + 4.5}" text-anchor="middle" font-size="${n.depth === 0 ? 13.5 : 12}" font-weight="${n.depth === 0 ? "700" : "500"}" fill="${txt}">${esc(n.label)}</text>`);
    });
    parts.push("</svg>");
    return parts.join("");
  }

  function renderPie(src, dark) {
    const pal = themePalette(dark);
    const lines = src.split(/\r?\n/).map(l => l.trim()).filter(l => l && !l.startsWith("%%") && !/^pie\b/i.test(l));
    let title = "";
    const items = [];
    for (const line of lines) {
      if (/^title\s+/i.test(line)) { title = line.replace(/^title\s+/i, "").trim(); continue; }
      const m = /^"?([^":]+)"?\s*:\s*([0-9.]+)/.exec(line);
      if (m) items.push({label: m[1].trim(), value: parseFloat(m[2])});
    }
    const total = items.reduce((s, x) => s + x.value, 0);
    if (!items.length || total <= 0) return null;
    const cx = 135, cy = title ? 155 : 132, r = 92;
    const maxLegendPx = Math.max(140, ...items.map(it => textPx(`${it.label} (100.0%)`, 12)));
    const width = Math.max(440, 276 + Math.min(280, maxLegendPx) + 22);
    const height = Math.max(268, (title ? 72 : 42) + items.length * 24 + 24);
    const parts = [`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${width} ${height}" width="${width}" height="${height}" style="background:${pal.bg};border-radius:10px">`];
    if (title) parts.push(`<text x="${width / 2}" y="28" text-anchor="middle" font-size="14" font-weight="600" fill="${pal.nodeText}">${esc(title)}</text>`);
    let angle = -Math.PI / 2;
    items.forEach((it, idx) => {
      const frac = it.value / total;
      const slice = frac * Math.PI * 2;
      const color = pal.colors[idx % pal.colors.length];
      if (frac >= 0.9999) {
        parts.push(`<circle cx="${cx}" cy="${cy}" r="${r}" fill="${color}"/>`);
      } else {
        const x1 = cx + r * Math.cos(angle), y1 = cy + r * Math.sin(angle);
        const x2 = cx + r * Math.cos(angle + slice), y2 = cy + r * Math.sin(angle + slice);
        const large = slice > Math.PI ? 1 : 0;
        parts.push(`<path d="M ${cx} ${cy} L ${x1.toFixed(1)} ${y1.toFixed(1)} A ${r} ${r} 0 ${large} 1 ${x2.toFixed(1)} ${y2.toFixed(1)} Z" fill="${color}" stroke="${pal.bg}" stroke-width="1.6"/>`);
      }
      const ly = (title ? 68 : 44) + idx * 24;
      const pct = (frac * 100).toFixed(1);
      const maxLblW = width - 276 - 18;
      parts.push(`<rect x="258" y="${ly - 10}" width="12" height="12" rx="3" fill="${color}"/>`);
      parts.push(`<text x="276" y="${ly}" font-size="12" fill="${pal.nodeText}">${esc(truncateToPx(`${it.label} (${pct}%)`, maxLblW, 12))}</text>`);
      angle += slice;
    });
    parts.push("</svg>");
    return parts.join("");
  }

  function renderXyChart(src, dark) {
    const pal = themePalette(dark);
    const lines = src.split(/\r?\n/).map(l => l.trim()).filter(l => l && !l.startsWith("%%"));
    let title = "";
    let xLabels = [];
    const series = [];
    for (const line of lines) {
      if (/^title\s+/i.test(line)) title = line.replace(/^title\s+/i, "").replace(/^"|"$/g, "").trim();
      else if (/^x-axis\s+\[/i.test(line)) {
        const m = /\[([^\]]+)\]/.exec(line);
        if (m) xLabels = m[1].split(",").map(s => s.trim().replace(/^"|"$/g, ""));
      } else if (/^(bar|line)\s+\[/i.test(line)) {
        const m = /^(bar|line)\s+\[([^\]]+)\]/i.exec(line);
        if (m) series.push({type: m[1].toLowerCase(), values: m[2].split(",").map(v => parseFloat(v.trim())).filter(Number.isFinite)});
      }
    }
    if (!series.length) return null;
    const allV = series.flatMap(s => s.values);
    const minV = Math.min(0, ...(allV.length ? allV : [0]));
    const maxV = Math.max(minV + 1, ...(allV.length ? allV : [1]));
    const range = (maxV - minV) || 1;
    const W = 480, H = 250, padL = 48, padR = 18, padT = title ? 40 : 20, padB = 36;
    const plotW = W - padL - padR, plotH = H - padT - padB;
    const yOf = v => padT + plotH - ((v - minV) / range) * plotH;
    const count = Math.max(xLabels.length, ...series.map(s => s.values.length), 1);
    const parts = [`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" width="${W}" height="${H}" style="background:${pal.bg};border-radius:10px">`];
    if (title) parts.push(`<text x="${W / 2}" y="24" text-anchor="middle" font-size="14" font-weight="600" fill="${pal.nodeText}">${esc(title)}</text>`);
    for (let t = 0; t <= 4; t++) {
      const val = minV + (range * t) / 4;
      const y = yOf(val);
      parts.push(`<line x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}" stroke="${pal.subStroke}" stroke-dasharray="${t === 0 ? "" : "3,3"}"/>`);
      parts.push(`<text x="${padL - 6}" y="${(y + 4).toFixed(1)}" text-anchor="end" font-size="10.5" fill="${pal.muted}">${Math.round(val)}</text>`);
    }
    const maxXLabelPx = Math.max(24, ...Array.from({length: count}, (_, i) => textPx(xLabels[i] || `#${i + 1}`, 11)));
    const xStep = Math.max(1, Math.ceil((maxXLabelPx + 10) / (plotW / count)));
    for (let i = 0; i < count; i += xStep) {
      const x = padL + (i + 0.5) * (plotW / count);
      parts.push(`<text x="${x.toFixed(1)}" y="${H - 12}" text-anchor="middle" font-size="11" fill="${pal.muted}">${esc(truncateToPx(xLabels[i] || `#${i + 1}`, (plotW / count) * xStep - 6, 11))}</text>`);
    }
    const barSeriesCount = series.filter(s => s.type === "bar").length;
    let barSeriesIdx = 0;
    const baseY = yOf(0);
    series.forEach((s, si) => {
      const clr = pal.colors[si % pal.colors.length];
      if (s.type === "bar") {
        const slotW = plotW / count;
        const groupW = Math.min(slotW * 0.72, slotW - 4);
        const gap = barSeriesCount > 1 ? 2 : 0;
        const bw = Math.max(4, (groupW - gap * (barSeriesCount - 1)) / Math.max(1, barSeriesCount));
        const bi = barSeriesIdx++;
        s.values.forEach((v, i) => {
          const x = padL + i * slotW + (slotW - groupW) / 2 + bi * (bw + gap);
          const y = yOf(v);
          const top = Math.min(y, baseY);
          const bh = Math.max(1, Math.abs(baseY - y));
          parts.push(`<rect x="${x.toFixed(1)}" y="${top.toFixed(1)}" width="${bw.toFixed(1)}" height="${bh.toFixed(1)}" rx="4" fill="${clr}" fill-opacity="0.85"/>`);
        });
      } else {
        const pts = s.values.map((v, i) => `${(padL + (i + 0.5) * (plotW / count)).toFixed(1)},${yOf(v).toFixed(1)}`);
        parts.push(`<polyline points="${pts.join(" ")}" fill="none" stroke="${clr}" stroke-width="2.2"/>`);
      }
    });
    parts.push("</svg>");
    return parts.join("");
  }

  function render(source, dark) {
    const src = String(source || "").trim();
    const first = (src.split(/\r?\n/).find(l => l.trim() && !l.trim().startsWith("%%")) || "").trim().toLowerCase();
    if (first.startsWith("sequencediagram")) return renderSequence(src, dark);
    if (first.startsWith("classdiagram")) return renderClassDiagram(src, dark);
    if (first.startsWith("erdiagram")) return renderErDiagram(src, dark);
    if (first.startsWith("gantt")) return renderGantt(src, dark);
    if (first.startsWith("mindmap")) return renderMindmap(src, dark);
    if (first.startsWith("pie")) return renderPie(src, dark);
    if (first.startsWith("xychart")) return renderXyChart(src, dark);
    if (first.startsWith("statediagram")) {
      const normalized = src
        .replace(/^stateDiagram(?:-v2)?/i, "flowchart TD")
        .replace(/\[\*\]/g, "START_END((●))");
      return renderFlowchart(normalized, dark);
    }
    return renderFlowchart(src, dark);
  }

  global.GaliaisMermaid = {render, sanitizeGeneratedSvg, sanitizeCssColor};
})(window);
