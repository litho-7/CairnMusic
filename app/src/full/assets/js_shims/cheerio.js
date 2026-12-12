"use strict";

const VOID_TAGS = new Set([
  "area", "base", "br", "col", "embed", "hr", "img", "input",
  "link", "meta", "param", "source", "track", "wbr"
]);

const RAW_TEXT_TAGS = new Set(["script", "style", "textarea", "title"]);

function decodeBasicEntities(s) {
  return String(s)
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, "\"")
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&nbsp;/g, "\u00a0")
    .replace(/&#(\d+);/g, (_, d) => String.fromCodePoint(parseInt(d, 10)))
    .replace(/&#x([0-9a-fA-F]+);/g, (_, h) => String.fromCodePoint(parseInt(h, 16)));
}

function parseAttributes(attrText) {
  const attrs = {};
  const re = /([a-zA-Z0-9_:@.-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?/g;
  let m;
  while ((m = re.exec(attrText)) !== null) {
    const key = m[1].toLowerCase();
    const val = m[2] !== undefined ? m[2] : (m[3] !== undefined ? m[3] : (m[4] !== undefined ? m[4] : ""));
    attrs[key] = decodeBasicEntities(val);
  }
  return attrs;
}

function parseHtml(html) {
  const root = { type: "root", tag: "", attrs: {}, children: [], parent: null };
  const stack = [root];
  const src = String(html || "");
  let pos = 0;

  while (pos < src.length) {
    const lt = src.indexOf("<", pos);
    if (lt < 0) {
      const text = src.slice(pos);
      if (text) stack[stack.length - 1].children.push({ type: "text", data: decodeBasicEntities(text), parent: stack[stack.length - 1] });
      break;
    }
    if (lt > pos) {
      const text = src.slice(pos, lt);
      stack[stack.length - 1].children.push({ type: "text", data: decodeBasicEntities(text), parent: stack[stack.length - 1] });
    }

    if (src.startsWith("<!--", lt)) {
      const end = src.indexOf("-->", lt + 4);
      pos = end >= 0 ? end + 3 : src.length;
      continue;
    }
    if (src.startsWith("<!", lt) || src.startsWith("<?", lt)) {
      const end = src.indexOf(">", lt + 2);
      pos = end >= 0 ? end + 1 : src.length;
      continue;
    }

    const gt = src.indexOf(">", lt + 1);
    if (gt < 0) break;

    const inside = src.slice(lt + 1, gt).trim();
    pos = gt + 1;
    if (!inside) continue;

    if (inside.startsWith("/")) {
      const closeTag = inside.slice(1).trim().toLowerCase();
      for (let i = stack.length - 1; i >= 1; i--) {
        if (stack[i].tag === closeTag) {
          stack.length = i;
          break;
        }
      }
      continue;
    }

    const selfClosing = inside.endsWith("/");
    const cleanInside = selfClosing ? inside.slice(0, -1).trim() : inside;
    const spaceIdx = cleanInside.search(/\s/);
    const tag = (spaceIdx >= 0 ? cleanInside.slice(0, spaceIdx) : cleanInside).toLowerCase();
    const attrStr = spaceIdx >= 0 ? cleanInside.slice(spaceIdx + 1) : "";
    const parent = stack[stack.length - 1];
    const node = {
      type: "tag",
      tag,
      attrs: attrStr ? parseAttributes(attrStr) : {},
      children: [],
      parent
    };
    parent.children.push(node);

    if (!selfClosing && !VOID_TAGS.has(tag)) {
      if (RAW_TEXT_TAGS.has(tag)) {
        const closeRe = new RegExp(`</${tag}\\s*>`, "i");
        const m = closeRe.exec(src.slice(pos));
        if (m) {
          const rawContent = src.slice(pos, pos + m.index);
          if (rawContent) node.children.push({ type: "text", data: rawContent, parent: node });
          pos += m.index + m[0].length;
        }
      } else {
        stack.push(node);
      }
    }
  }
  return root;
}

function getText(node) {
  if (!node) return "";
  if (node.type === "text") return node.data || "";
  if (!node.children) return "";
  let out = "";
  for (const child of node.children) out += getText(child);
  return out;
}

function escapeAttr(val) {
  return String(val).replace(/&/g, "&amp;").replace(/"/g, "&quot;");
}

function renderInnerHtml(node) {
  if (!node || !node.children) return "";
  return node.children.map(renderNodeHtml).join("");
}

function renderNodeHtml(node) {
  if (node.type === "text") return node.data || "";
  if (node.type !== "tag") return renderInnerHtml(node);
  const attrParts = Object.entries(node.attrs || {}).map(([k, v]) => v === "" ? k : `${k}="${escapeAttr(v)}"`);
  const open = attrParts.length ? `<${node.tag} ${attrParts.join(" ")}>` : `<${node.tag}>`;
  if (VOID_TAGS.has(node.tag)) return open;
  return `${open}${renderInnerHtml(node)}</${node.tag}>`;
}

// --- CSS Selector Engine ---
function parseSimpleSelector(part) {
  let rest = part.trim();
  const cond = { tag: null, id: null, classes: [], attrs: [], pseudo: null };

  const pseudoMatch = rest.match(/:(first|last|eq\(\d+\))$/);
  if (pseudoMatch) {
    cond.pseudo = pseudoMatch[1];
    rest = rest.slice(0, pseudoMatch.index);
  }

  rest = rest.replace(/\[([^\]]+)\]/g, (_, expr) => {
    const m = expr.match(/^([a-zA-Z0-9_:-]+)\s*(?:([*^$|~]?=)\s*(?:"([^"]*)"|'([^']*)'|([^\]]*)))?$/);
    if (m) {
      const val = m[3] !== undefined ? m[3] : (m[4] !== undefined ? m[4] : m[5]);
      cond.attrs.push({ name: m[1].toLowerCase(), op: m[2] || null, val: val !== undefined ? val : null });
    }
    return "";
  });

  rest = rest.replace(/#([a-zA-Z0-9_-]+)/g, (_, id) => { cond.id = id; return ""; });
  rest = rest.replace(/\.([a-zA-Z0-9_-]+)/g, (_, cls) => { cond.classes.push(cls); return ""; });
  if (rest && rest !== "*") cond.tag = rest.toLowerCase();
  return cond;
}

function matchesSimple(node, cond) {
  if (!node || node.type !== "tag") return false;
  if (cond.tag && node.tag !== cond.tag) return false;
  if (cond.id && node.attrs.id !== cond.id) return false;
  if (cond.classes.length > 0) {
    const nodeClasses = (node.attrs.class || "").split(/\s+/).filter(Boolean);
    for (const c of cond.classes) {
      if (!nodeClasses.includes(c)) return false;
    }
  }
  for (const attr of cond.attrs) {
    const has = Object.prototype.hasOwnProperty.call(node.attrs, attr.name);
    if (!has) return false;
    if (attr.op) {
      const actual = node.attrs[attr.name] || "";
      const target = attr.val || "";
      if (attr.op === "=" && actual !== target) return false;
      if (attr.op === "*=" && !actual.includes(target)) return false;
      if (attr.op === "^=" && !actual.startsWith(target)) return false;
      if (attr.op === "$=" && !actual.endsWith(target)) return false;
      if (attr.op === "~=" && !actual.split(/\s+/).includes(target)) return false;
    }
  }
  return true;
}

function tokenizeChain(selector) {
  const tokens = [];
  const spaced = selector.replace(/\s*>\s*/g, " > ").trim();
  for (const raw of spaced.split(/\s+/)) {
    if (!raw) continue;
    if (raw === ">") tokens.push(">");
    else tokens.push(parseSimpleSelector(raw));
  }
  return tokens;
}

function collectDescendants(node, out) {
  for (const child of node.children || []) {
    if (child.type === "tag") {
      out.push(child);
      collectDescendants(child, out);
    }
  }
}

function querySingleChain(roots, chain) {
  let current = [];
  const allRootTags = [];
  for (const r of roots) collectDescendants(r, allRootTags);

  let stepIdx = 0;
  const firstCond = chain[stepIdx++];
  current = allRootTags.filter((n) => matchesSimple(n, firstCond));
  current = applyPseudo(current, firstCond.pseudo);

  while (stepIdx < chain.length) {
    const token = chain[stepIdx++];
    if (token === ">") {
      const nextCond = chain[stepIdx++];
      const next = [];
      for (const n of current) {
        for (const ch of n.children || []) {
          if (ch.type === "tag" && matchesSimple(ch, nextCond) && !next.includes(ch)) next.push(ch);
        }
      }
      current = applyPseudo(next, nextCond.pseudo);
    } else {
      const next = [];
      for (const n of current) {
        const desc = [];
        collectDescendants(n, desc);
        for (const d of desc) {
          if (matchesSimple(d, token) && !next.includes(d)) next.push(d);
        }
      }
      current = applyPseudo(next, token.pseudo);
    }
  }
  return current;
}

function applyPseudo(nodes, pseudo) {
  if (!pseudo) return nodes;
  if (pseudo === "first") return nodes.length ? [nodes[0]] : [];
  if (pseudo === "last") return nodes.length ? [nodes[nodes.length - 1]] : [];
  const eqMatch = pseudo.match(/^eq\((\d+)\)$/);
  if (eqMatch) {
    const idx = parseInt(eqMatch[1], 10);
    return nodes[idx] ? [nodes[idx]] : [];
  }
  return nodes;
}

function querySelectorAll(roots, selector) {
  const groups = String(selector || "").split(",").map((s) => s.trim()).filter(Boolean);
  const out = [];
  for (const g of groups) {
    const chain = tokenizeChain(g);
    if (chain.length === 0) continue;
    for (const n of querySingleChain(roots, chain)) {
      if (!out.includes(n)) out.push(n);
    }
  }
  return out;
}

function load(html) {
  const root = parseHtml(html);

  class CheerioWrapper {
    constructor(nodes) {
      this._nodes = Array.isArray(nodes) ? nodes : (nodes ? [nodes] : []);
      this.length = this._nodes.length;
      for (let i = 0; i < this._nodes.length; i++) {
        this[i] = this._nodes[i];
      }
    }

    find(selector) {
      return new CheerioWrapper(querySelectorAll(this._nodes, selector));
    }

    children(selector) {
      const kids = [];
      for (const n of this._nodes) {
        for (const c of n.children || []) {
          if (c.type === "tag" && !kids.includes(c)) kids.push(c);
        }
      }
      if (!selector) return new CheerioWrapper(kids);
      const cond = parseSimpleSelector(selector);
      return new CheerioWrapper(kids.filter((k) => matchesSimple(k, cond)));
    }

    parent() {
      const parents = [];
      for (const n of this._nodes) {
        if (n.parent && n.parent.type === "tag" && !parents.includes(n.parent)) parents.push(n.parent);
      }
      return new CheerioWrapper(parents);
    }

    eq(index) {
      const idx = index < 0 ? this._nodes.length + index : index;
      return new CheerioWrapper(this._nodes[idx] ? [this._nodes[idx]] : []);
    }

    first() { return this.eq(0); }
    last() { return this.eq(this._nodes.length - 1); }

    filter(selectorOrFn) {
      if (typeof selectorOrFn === "function") {
        return new CheerioWrapper(this._nodes.filter((n, i) => selectorOrFn.call(n, i, n)));
      }
      const cond = parseSimpleSelector(String(selectorOrFn));
      return new CheerioWrapper(this._nodes.filter((n) => matchesSimple(n, cond)));
    }

    each(cb) {
      for (let i = 0; i < this._nodes.length; i++) {
        if (cb.call(this._nodes[i], i, this._nodes[i]) === false) break;
      }
      return this;
    }

    map(cb) {
      const res = [];
      for (let i = 0; i < this._nodes.length; i++) {
        const val = cb.call(this._nodes[i], i, this._nodes[i]);
        if (val !== undefined && val !== null) res.push(val);
      }
      return {
        get: () => res,
        toArray: () => res
      };
    }

    get(index) {
      if (index === undefined) return this._nodes.slice();
      const idx = index < 0 ? this._nodes.length + index : index;
      return this._nodes[idx];
    }

    toArray() { return this._nodes.slice(); }

    text() {
      return this._nodes.map(getText).join("");
    }

    html() {
      return this._nodes[0] ? renderInnerHtml(this._nodes[0]) : null;
    }

    attr(name) {
      const n = this._nodes[0];
      if (!n || !n.attrs) return undefined;
      return n.attrs[String(name).toLowerCase()];
    }

    data(name) {
      return name ? this.attr("data-" + name) : undefined;
    }

    val() {
      return this.attr("value") || "";
    }

    hasClass(className) {
      const n = this._nodes[0];
      if (!n || !n.attrs || !n.attrs.class) return false;
      return n.attrs.class.split(/\s+/).includes(className);
    }
  }

  function $(selector, context) {
    if (!selector) return new CheerioWrapper([]);
    if (selector instanceof CheerioWrapper) return selector;
    if (typeof selector === "object" && selector.type) return new CheerioWrapper([selector]);
    const sel = String(selector).trim();
    if (sel.startsWith("<")) {
      return new CheerioWrapper(parseHtml(sel).children.filter((c) => c.type === "tag"));
    }
    const ctxNodes = context ? $(context)._nodes : [root];
    return new CheerioWrapper(querySelectorAll(ctxNodes, sel));
  }

  $.html = (node) => node ? renderNodeHtml($(node)._nodes[0] || root) : renderInnerHtml(root);
  $.text = (node) => node ? $(node).text() : getText(root);
  $.root = () => new CheerioWrapper([root]);
  return $;
}

module.exports = { load };
