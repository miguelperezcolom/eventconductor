const _e = (t) => (e, i) => {
  i !== void 0 ? i.addInitializer(() => {
    customElements.define(t, e);
  }) : customElements.define(t, e);
};
const N = globalThis, V = N.ShadowRoot && (N.ShadyCSS === void 0 || N.ShadyCSS.nativeShadow) && "adoptedStyleSheets" in Document.prototype && "replace" in CSSStyleSheet.prototype, Y = /* @__PURE__ */ Symbol(), X = /* @__PURE__ */ new WeakMap();
let me = class {
  constructor(e, i, s) {
    if (this._$cssResult$ = !0, s !== Y) throw Error("CSSResult is not constructable. Use `unsafeCSS` or `css` instead.");
    this.cssText = e, this.t = i;
  }
  get styleSheet() {
    let e = this.o;
    const i = this.t;
    if (V && e === void 0) {
      const s = i !== void 0 && i.length === 1;
      s && (e = X.get(i)), e === void 0 && ((this.o = e = new CSSStyleSheet()).replaceSync(this.cssText), s && X.set(i, e));
    }
    return e;
  }
  toString() {
    return this.cssText;
  }
};
const Ae = (t) => new me(typeof t == "string" ? t : t + "", void 0, Y), ve = (t, ...e) => {
  const i = t.length === 1 ? t[0] : e.reduce((s, r, o) => s + ((n) => {
    if (n._$cssResult$ === !0) return n.cssText;
    if (typeof n == "number") return n;
    throw Error("Value passed to 'css' function must be a 'css' function result: " + n + ". Use 'unsafeCSS' to pass non-literal values, but take care to ensure page security.");
  })(r) + t[o + 1], t[0]);
  return new me(i, t, Y);
}, Ee = (t, e) => {
  if (V) t.adoptedStyleSheets = e.map((i) => i instanceof CSSStyleSheet ? i : i.styleSheet);
  else for (const i of e) {
    const s = document.createElement("style"), r = N.litNonce;
    r !== void 0 && s.setAttribute("nonce", r), s.textContent = i.cssText, t.appendChild(s);
  }
}, Q = V ? (t) => t : (t) => t instanceof CSSStyleSheet ? ((e) => {
  let i = "";
  for (const s of e.cssRules) i += s.cssText;
  return Ae(i);
})(t) : t;
const { is: Se, defineProperty: ke, getOwnPropertyDescriptor: Pe, getOwnPropertyNames: Te, getOwnPropertySymbols: Oe, getPrototypeOf: Ce } = Object, L = globalThis, ee = L.trustedTypes, Fe = ee ? ee.emptyScript : "", Re = L.reactiveElementPolyfillSupport, k = (t, e) => t, H = { toAttribute(t, e) {
  switch (e) {
    case Boolean:
      t = t ? Fe : null;
      break;
    case Object:
    case Array:
      t = t == null ? t : JSON.stringify(t);
  }
  return t;
}, fromAttribute(t, e) {
  let i = t;
  switch (e) {
    case Boolean:
      i = t !== null;
      break;
    case Number:
      i = t === null ? null : Number(t);
      break;
    case Object:
    case Array:
      try {
        i = JSON.parse(t);
      } catch {
        i = null;
      }
  }
  return i;
} }, J = (t, e) => !Se(t, e), te = { attribute: !0, type: String, converter: H, reflect: !1, useDefault: !1, hasChanged: J };
Symbol.metadata ??= /* @__PURE__ */ Symbol("metadata"), L.litPropertyMetadata ??= /* @__PURE__ */ new WeakMap();
let x = class extends HTMLElement {
  static addInitializer(e) {
    this._$Ei(), (this.l ??= []).push(e);
  }
  static get observedAttributes() {
    return this.finalize(), this._$Eh && [...this._$Eh.keys()];
  }
  static createProperty(e, i = te) {
    if (i.state && (i.attribute = !1), this._$Ei(), this.prototype.hasOwnProperty(e) && ((i = Object.create(i)).wrapped = !0), this.elementProperties.set(e, i), !i.noAccessor) {
      const s = /* @__PURE__ */ Symbol(), r = this.getPropertyDescriptor(e, s, i);
      r !== void 0 && ke(this.prototype, e, r);
    }
  }
  static getPropertyDescriptor(e, i, s) {
    const { get: r, set: o } = Pe(this.prototype, e) ?? { get() {
      return this[i];
    }, set(n) {
      this[i] = n;
    } };
    return { get: r, set(n) {
      const c = r?.call(this);
      o?.call(this, n), this.requestUpdate(e, c, s);
    }, configurable: !0, enumerable: !0 };
  }
  static getPropertyOptions(e) {
    return this.elementProperties.get(e) ?? te;
  }
  static _$Ei() {
    if (this.hasOwnProperty(k("elementProperties"))) return;
    const e = Ce(this);
    e.finalize(), e.l !== void 0 && (this.l = [...e.l]), this.elementProperties = new Map(e.elementProperties);
  }
  static finalize() {
    if (this.hasOwnProperty(k("finalized"))) return;
    if (this.finalized = !0, this._$Ei(), this.hasOwnProperty(k("properties"))) {
      const i = this.properties, s = [...Te(i), ...Oe(i)];
      for (const r of s) this.createProperty(r, i[r]);
    }
    const e = this[Symbol.metadata];
    if (e !== null) {
      const i = litPropertyMetadata.get(e);
      if (i !== void 0) for (const [s, r] of i) this.elementProperties.set(s, r);
    }
    this._$Eh = /* @__PURE__ */ new Map();
    for (const [i, s] of this.elementProperties) {
      const r = this._$Eu(i, s);
      r !== void 0 && this._$Eh.set(r, i);
    }
    this.elementStyles = this.finalizeStyles(this.styles);
  }
  static finalizeStyles(e) {
    const i = [];
    if (Array.isArray(e)) {
      const s = new Set(e.flat(1 / 0).reverse());
      for (const r of s) i.unshift(Q(r));
    } else e !== void 0 && i.push(Q(e));
    return i;
  }
  static _$Eu(e, i) {
    const s = i.attribute;
    return s === !1 ? void 0 : typeof s == "string" ? s : typeof e == "string" ? e.toLowerCase() : void 0;
  }
  constructor() {
    super(), this._$Ep = void 0, this.isUpdatePending = !1, this.hasUpdated = !1, this._$Em = null, this._$Ev();
  }
  _$Ev() {
    this._$ES = new Promise((e) => this.enableUpdating = e), this._$AL = /* @__PURE__ */ new Map(), this._$E_(), this.requestUpdate(), this.constructor.l?.forEach((e) => e(this));
  }
  addController(e) {
    (this._$EO ??= /* @__PURE__ */ new Set()).add(e), this.renderRoot !== void 0 && this.isConnected && e.hostConnected?.();
  }
  removeController(e) {
    this._$EO?.delete(e);
  }
  _$E_() {
    const e = /* @__PURE__ */ new Map(), i = this.constructor.elementProperties;
    for (const s of i.keys()) this.hasOwnProperty(s) && (e.set(s, this[s]), delete this[s]);
    e.size > 0 && (this._$Ep = e);
  }
  createRenderRoot() {
    const e = this.shadowRoot ?? this.attachShadow(this.constructor.shadowRootOptions);
    return Ee(e, this.constructor.elementStyles), e;
  }
  connectedCallback() {
    this.renderRoot ??= this.createRenderRoot(), this.enableUpdating(!0), this._$EO?.forEach((e) => e.hostConnected?.());
  }
  enableUpdating(e) {
  }
  disconnectedCallback() {
    this._$EO?.forEach((e) => e.hostDisconnected?.());
  }
  attributeChangedCallback(e, i, s) {
    this._$AK(e, s);
  }
  _$ET(e, i) {
    const s = this.constructor.elementProperties.get(e), r = this.constructor._$Eu(e, s);
    if (r !== void 0 && s.reflect === !0) {
      const o = (s.converter?.toAttribute !== void 0 ? s.converter : H).toAttribute(i, s.type);
      this._$Em = e, o == null ? this.removeAttribute(r) : this.setAttribute(r, o), this._$Em = null;
    }
  }
  _$AK(e, i) {
    const s = this.constructor, r = s._$Eh.get(e);
    if (r !== void 0 && this._$Em !== r) {
      const o = s.getPropertyOptions(r), n = typeof o.converter == "function" ? { fromAttribute: o.converter } : o.converter?.fromAttribute !== void 0 ? o.converter : H;
      this._$Em = r;
      const c = n.fromAttribute(i, o.type);
      this[r] = c ?? this._$Ej?.get(r) ?? c, this._$Em = null;
    }
  }
  requestUpdate(e, i, s, r = !1, o) {
    if (e !== void 0) {
      const n = this.constructor;
      if (r === !1 && (o = this[e]), s ??= n.getPropertyOptions(e), !((s.hasChanged ?? J)(o, i) || s.useDefault && s.reflect && o === this._$Ej?.get(e) && !this.hasAttribute(n._$Eu(e, s)))) return;
      this.C(e, i, s);
    }
    this.isUpdatePending === !1 && (this._$ES = this._$EP());
  }
  C(e, i, { useDefault: s, reflect: r, wrapped: o }, n) {
    s && !(this._$Ej ??= /* @__PURE__ */ new Map()).has(e) && (this._$Ej.set(e, n ?? i ?? this[e]), o !== !0 || n !== void 0) || (this._$AL.has(e) || (this.hasUpdated || s || (i = void 0), this._$AL.set(e, i)), r === !0 && this._$Em !== e && (this._$Eq ??= /* @__PURE__ */ new Set()).add(e));
  }
  async _$EP() {
    this.isUpdatePending = !0;
    try {
      await this._$ES;
    } catch (i) {
      Promise.reject(i);
    }
    const e = this.scheduleUpdate();
    return e != null && await e, !this.isUpdatePending;
  }
  scheduleUpdate() {
    return this.performUpdate();
  }
  performUpdate() {
    if (!this.isUpdatePending) return;
    if (!this.hasUpdated) {
      if (this.renderRoot ??= this.createRenderRoot(), this._$Ep) {
        for (const [r, o] of this._$Ep) this[r] = o;
        this._$Ep = void 0;
      }
      const s = this.constructor.elementProperties;
      if (s.size > 0) for (const [r, o] of s) {
        const { wrapped: n } = o, c = this[r];
        n !== !0 || this._$AL.has(r) || c === void 0 || this.C(r, void 0, o, c);
      }
    }
    let e = !1;
    const i = this._$AL;
    try {
      e = this.shouldUpdate(i), e ? (this.willUpdate(i), this._$EO?.forEach((s) => s.hostUpdate?.()), this.update(i)) : this._$EM();
    } catch (s) {
      throw e = !1, this._$EM(), s;
    }
    e && this._$AE(i);
  }
  willUpdate(e) {
  }
  _$AE(e) {
    this._$EO?.forEach((i) => i.hostUpdated?.()), this.hasUpdated || (this.hasUpdated = !0, this.firstUpdated(e)), this.updated(e);
  }
  _$EM() {
    this._$AL = /* @__PURE__ */ new Map(), this.isUpdatePending = !1;
  }
  get updateComplete() {
    return this.getUpdateComplete();
  }
  getUpdateComplete() {
    return this._$ES;
  }
  shouldUpdate(e) {
    return !0;
  }
  update(e) {
    this._$Eq &&= this._$Eq.forEach((i) => this._$ET(i, this[i])), this._$EM();
  }
  updated(e) {
  }
  firstUpdated(e) {
  }
};
x.elementStyles = [], x.shadowRootOptions = { mode: "open" }, x[k("elementProperties")] = /* @__PURE__ */ new Map(), x[k("finalized")] = /* @__PURE__ */ new Map(), Re?.({ ReactiveElement: x }), (L.reactiveElementVersions ??= []).push("2.1.2");
const Me = { attribute: !0, type: String, converter: H, reflect: !1, hasChanged: J }, qe = (t = Me, e, i) => {
  const { kind: s, metadata: r } = i;
  let o = globalThis.litPropertyMetadata.get(r);
  if (o === void 0 && globalThis.litPropertyMetadata.set(r, o = /* @__PURE__ */ new Map()), s === "setter" && ((t = Object.create(t)).wrapped = !0), o.set(i.name, t), s === "accessor") {
    const { name: n } = i;
    return { set(c) {
      const l = e.get.call(this);
      e.set.call(this, c), this.requestUpdate(n, l, t, !0, c);
    }, init(c) {
      return c !== void 0 && this.C(n, void 0, t, c), c;
    } };
  }
  if (s === "setter") {
    const { name: n } = i;
    return function(c) {
      const l = this[n];
      e.call(this, c), this.requestUpdate(n, l, t, !0, c);
    };
  }
  throw Error("Unsupported decorator location: " + s);
};
function F(t) {
  return (e, i) => typeof i == "object" ? qe(t, e, i) : ((s, r, o) => {
    const n = r.hasOwnProperty(o);
    return r.constructor.createProperty(o, s), n ? Object.getOwnPropertyDescriptor(r, o) : void 0;
  })(t, e, i);
}
function D(t) {
  return F({ ...t, state: !0, attribute: !1 });
}
const G = globalThis, ie = (t) => t, z = G.trustedTypes, se = z ? z.createPolicy("lit-html", { createHTML: (t) => t }) : void 0, be = "$lit$", g = `lit$${Math.random().toFixed(9).slice(2)}$`, $e = "?" + g, Ne = `<${$e}>`, w = document, T = () => w.createComment(""), O = (t) => t === null || typeof t != "object" && typeof t != "function", K = Array.isArray, Ue = (t) => K(t) || typeof t?.[Symbol.iterator] == "function", B = `[ 	
\f\r]`, E = /<(?:(!--|\/[^a-zA-Z])|(\/?[a-zA-Z][^>\s]*)|(\/?$))/g, re = /-->/g, oe = />/g, f = RegExp(`>|${B}(?:([^\\s"'>=/]+)(${B}*=${B}*(?:[^ 	
\f\r"'\`<>=]|("|')|))|$)`, "g"), ne = /'/g, ae = /"/g, ge = /^(?:script|style|textarea|title)$/i, fe = (t) => (e, ...i) => ({ _$litType$: t, strings: e, values: i }), a = fe(1), R = fe(2), _ = /* @__PURE__ */ Symbol.for("lit-noChange"), d = /* @__PURE__ */ Symbol.for("lit-nothing"), le = /* @__PURE__ */ new WeakMap(), y = w.createTreeWalker(w, 129);
function ye(t, e) {
  if (!K(t) || !t.hasOwnProperty("raw")) throw Error("invalid template strings array");
  return se !== void 0 ? se.createHTML(e) : e;
}
const He = (t, e) => {
  const i = t.length - 1, s = [];
  let r, o = e === 2 ? "<svg>" : e === 3 ? "<math>" : "", n = E;
  for (let c = 0; c < i; c++) {
    const l = t[c];
    let h, u, p = -1, v = 0;
    for (; v < l.length && (n.lastIndex = v, u = n.exec(l), u !== null); ) v = n.lastIndex, n === E ? u[1] === "!--" ? n = re : u[1] !== void 0 ? n = oe : u[2] !== void 0 ? (ge.test(u[2]) && (r = RegExp("</" + u[2], "g")), n = f) : u[3] !== void 0 && (n = f) : n === f ? u[0] === ">" ? (n = r ?? E, p = -1) : u[1] === void 0 ? p = -2 : (p = n.lastIndex - u[2].length, h = u[1], n = u[3] === void 0 ? f : u[3] === '"' ? ae : ne) : n === ae || n === ne ? n = f : n === re || n === oe ? n = E : (n = f, r = void 0);
    const $ = n === f && t[c + 1].startsWith("/>") ? " " : "";
    o += n === E ? l + Ne : p >= 0 ? (s.push(h), l.slice(0, p) + be + l.slice(p) + g + $) : l + g + (p === -2 ? c : $);
  }
  return [ye(t, o + (t[i] || "<?>") + (e === 2 ? "</svg>" : e === 3 ? "</math>" : "")), s];
};
class C {
  constructor({ strings: e, _$litType$: i }, s) {
    let r;
    this.parts = [];
    let o = 0, n = 0;
    const c = e.length - 1, l = this.parts, [h, u] = He(e, i);
    if (this.el = C.createElement(h, s), y.currentNode = this.el.content, i === 2 || i === 3) {
      const p = this.el.content.firstChild;
      p.replaceWith(...p.childNodes);
    }
    for (; (r = y.nextNode()) !== null && l.length < c; ) {
      if (r.nodeType === 1) {
        if (r.hasAttributes()) for (const p of r.getAttributeNames()) if (p.endsWith(be)) {
          const v = u[n++], $ = r.getAttribute(p).split(g), q = /([.?@])?(.*)/.exec(v);
          l.push({ type: 1, index: o, name: q[2], strings: $, ctor: q[1] === "." ? Le : q[1] === "?" ? De : q[1] === "@" ? Ie : I }), r.removeAttribute(p);
        } else p.startsWith(g) && (l.push({ type: 6, index: o }), r.removeAttribute(p));
        if (ge.test(r.tagName)) {
          const p = r.textContent.split(g), v = p.length - 1;
          if (v > 0) {
            r.textContent = z ? z.emptyScript : "";
            for (let $ = 0; $ < v; $++) r.append(p[$], T()), y.nextNode(), l.push({ type: 2, index: ++o });
            r.append(p[v], T());
          }
        }
      } else if (r.nodeType === 8) if (r.data === $e) l.push({ type: 2, index: o });
      else {
        let p = -1;
        for (; (p = r.data.indexOf(g, p + 1)) !== -1; ) l.push({ type: 7, index: o }), p += g.length - 1;
      }
      o++;
    }
  }
  static createElement(e, i) {
    const s = w.createElement("template");
    return s.innerHTML = e, s;
  }
}
function A(t, e, i = t, s) {
  if (e === _) return e;
  let r = s !== void 0 ? i._$Co?.[s] : i._$Cl;
  const o = O(e) ? void 0 : e._$litDirective$;
  return r?.constructor !== o && (r?._$AO?.(!1), o === void 0 ? r = void 0 : (r = new o(t), r._$AT(t, i, s)), s !== void 0 ? (i._$Co ??= [])[s] = r : i._$Cl = r), r !== void 0 && (e = A(t, r._$AS(t, e.values), r, s)), e;
}
class ze {
  constructor(e, i) {
    this._$AV = [], this._$AN = void 0, this._$AD = e, this._$AM = i;
  }
  get parentNode() {
    return this._$AM.parentNode;
  }
  get _$AU() {
    return this._$AM._$AU;
  }
  u(e) {
    const { el: { content: i }, parts: s } = this._$AD, r = (e?.creationScope ?? w).importNode(i, !0);
    y.currentNode = r;
    let o = y.nextNode(), n = 0, c = 0, l = s[0];
    for (; l !== void 0; ) {
      if (n === l.index) {
        let h;
        l.type === 2 ? h = new M(o, o.nextSibling, this, e) : l.type === 1 ? h = new l.ctor(o, l.name, l.strings, this, e) : l.type === 6 && (h = new je(o, this, e)), this._$AV.push(h), l = s[++c];
      }
      n !== l?.index && (o = y.nextNode(), n++);
    }
    return y.currentNode = w, r;
  }
  p(e) {
    let i = 0;
    for (const s of this._$AV) s !== void 0 && (s.strings !== void 0 ? (s._$AI(e, s, i), i += s.strings.length - 2) : s._$AI(e[i])), i++;
  }
}
class M {
  get _$AU() {
    return this._$AM?._$AU ?? this._$Cv;
  }
  constructor(e, i, s, r) {
    this.type = 2, this._$AH = d, this._$AN = void 0, this._$AA = e, this._$AB = i, this._$AM = s, this.options = r, this._$Cv = r?.isConnected ?? !0;
  }
  get parentNode() {
    let e = this._$AA.parentNode;
    const i = this._$AM;
    return i !== void 0 && e?.nodeType === 11 && (e = i.parentNode), e;
  }
  get startNode() {
    return this._$AA;
  }
  get endNode() {
    return this._$AB;
  }
  _$AI(e, i = this) {
    e = A(this, e, i), O(e) ? e === d || e == null || e === "" ? (this._$AH !== d && this._$AR(), this._$AH = d) : e !== this._$AH && e !== _ && this._(e) : e._$litType$ !== void 0 ? this.$(e) : e.nodeType !== void 0 ? this.T(e) : Ue(e) ? this.k(e) : this._(e);
  }
  O(e) {
    return this._$AA.parentNode.insertBefore(e, this._$AB);
  }
  T(e) {
    this._$AH !== e && (this._$AR(), this._$AH = this.O(e));
  }
  _(e) {
    this._$AH !== d && O(this._$AH) ? this._$AA.nextSibling.data = e : this.T(w.createTextNode(e)), this._$AH = e;
  }
  $(e) {
    const { values: i, _$litType$: s } = e, r = typeof s == "number" ? this._$AC(e) : (s.el === void 0 && (s.el = C.createElement(ye(s.h, s.h[0]), this.options)), s);
    if (this._$AH?._$AD === r) this._$AH.p(i);
    else {
      const o = new ze(r, this), n = o.u(this.options);
      o.p(i), this.T(n), this._$AH = o;
    }
  }
  _$AC(e) {
    let i = le.get(e.strings);
    return i === void 0 && le.set(e.strings, i = new C(e)), i;
  }
  k(e) {
    K(this._$AH) || (this._$AH = [], this._$AR());
    const i = this._$AH;
    let s, r = 0;
    for (const o of e) r === i.length ? i.push(s = new M(this.O(T()), this.O(T()), this, this.options)) : s = i[r], s._$AI(o), r++;
    r < i.length && (this._$AR(s && s._$AB.nextSibling, r), i.length = r);
  }
  _$AR(e = this._$AA.nextSibling, i) {
    for (this._$AP?.(!1, !0, i); e !== this._$AB; ) {
      const s = ie(e).nextSibling;
      ie(e).remove(), e = s;
    }
  }
  setConnected(e) {
    this._$AM === void 0 && (this._$Cv = e, this._$AP?.(e));
  }
}
class I {
  get tagName() {
    return this.element.tagName;
  }
  get _$AU() {
    return this._$AM._$AU;
  }
  constructor(e, i, s, r, o) {
    this.type = 1, this._$AH = d, this._$AN = void 0, this.element = e, this.name = i, this._$AM = r, this.options = o, s.length > 2 || s[0] !== "" || s[1] !== "" ? (this._$AH = Array(s.length - 1).fill(new String()), this.strings = s) : this._$AH = d;
  }
  _$AI(e, i = this, s, r) {
    const o = this.strings;
    let n = !1;
    if (o === void 0) e = A(this, e, i, 0), n = !O(e) || e !== this._$AH && e !== _, n && (this._$AH = e);
    else {
      const c = e;
      let l, h;
      for (e = o[0], l = 0; l < o.length - 1; l++) h = A(this, c[s + l], i, l), h === _ && (h = this._$AH[l]), n ||= !O(h) || h !== this._$AH[l], h === d ? e = d : e !== d && (e += (h ?? "") + o[l + 1]), this._$AH[l] = h;
    }
    n && !r && this.j(e);
  }
  j(e) {
    e === d ? this.element.removeAttribute(this.name) : this.element.setAttribute(this.name, e ?? "");
  }
}
class Le extends I {
  constructor() {
    super(...arguments), this.type = 3;
  }
  j(e) {
    this.element[this.name] = e === d ? void 0 : e;
  }
}
class De extends I {
  constructor() {
    super(...arguments), this.type = 4;
  }
  j(e) {
    this.element.toggleAttribute(this.name, !!e && e !== d);
  }
}
class Ie extends I {
  constructor(e, i, s, r, o) {
    super(e, i, s, r, o), this.type = 5;
  }
  _$AI(e, i = this) {
    if ((e = A(this, e, i, 0) ?? d) === _) return;
    const s = this._$AH, r = e === d && s !== d || e.capture !== s.capture || e.once !== s.once || e.passive !== s.passive, o = e !== d && (s === d || r);
    r && this.element.removeEventListener(this.name, this, s), o && this.element.addEventListener(this.name, this, e), this._$AH = e;
  }
  handleEvent(e) {
    typeof this._$AH == "function" ? this._$AH.call(this.options?.host ?? this.element, e) : this._$AH.handleEvent(e);
  }
}
class je {
  constructor(e, i, s) {
    this.element = e, this.type = 6, this._$AN = void 0, this._$AM = i, this.options = s;
  }
  get _$AU() {
    return this._$AM._$AU;
  }
  _$AI(e) {
    A(this, e);
  }
}
const Be = G.litHtmlPolyfillSupport;
Be?.(C, M), (G.litHtmlVersions ??= []).push("3.3.3");
const We = (t, e, i) => {
  const s = i?.renderBefore ?? e;
  let r = s._$litPart$;
  if (r === void 0) {
    const o = i?.renderBefore ?? null;
    s._$litPart$ = r = new M(e.insertBefore(T(), o), o, void 0, i ?? {});
  }
  return r._$AI(t), r;
};
const Z = globalThis;
class P extends x {
  constructor() {
    super(...arguments), this.renderOptions = { host: this }, this._$Do = void 0;
  }
  createRenderRoot() {
    const e = super.createRenderRoot();
    return this.renderOptions.renderBefore ??= e.firstChild, e;
  }
  update(e) {
    const i = this.render();
    this.hasUpdated || (this.renderOptions.isConnected = this.isConnected), super.update(e), this._$Do = We(i, this.renderRoot, this.renderOptions);
  }
  connectedCallback() {
    super.connectedCallback(), this._$Do?.setConnected(!0);
  }
  disconnectedCallback() {
    super.disconnectedCallback(), this._$Do?.setConnected(!1);
  }
  render() {
    return _;
  }
}
P._$litElement$ = !0, P.finalized = !0, Z.litElementHydrateSupport?.({ LitElement: P });
const Ve = Z.litElementPolyfillSupport;
Ve?.({ LitElement: P });
(Z.litElementVersions ??= []).push("4.2.2");
const Ye = ve`
    .nbtn {
        display: inline-flex;
        align-items: center;
        gap: .35em;
        box-sizing: border-box;
        margin: 0;
        border: none;
        border-radius: var(--lumo-border-radius-m, 4px);
        padding: 0 calc(var(--lumo-space-s, .5rem) + 2px);
        height: var(--lumo-size-s, 1.75rem);
        font-family: inherit;
        font-size: var(--lumo-font-size-s, .875rem);
        font-weight: 500;
        line-height: 1;
        cursor: pointer;
        white-space: nowrap;
        background: transparent;
        color: var(--lumo-primary-text-color, #1676f3);
        transition: background-color .1s;
    }
    .nbtn:hover { background: var(--lumo-primary-color-10pct, rgba(22, 118, 243, .1)); }
    .nbtn:disabled { cursor: default; opacity: .5; background: transparent; }
    .nbtn.primary {
        background: var(--lumo-primary-color, #1676f3);
        color: var(--lumo-primary-contrast-color, #fff);
    }
    .nbtn.primary:hover { background: var(--lumo-primary-color, #1676f3); filter: brightness(1.08); }
    .nbtn svg { width: 1em; height: 1em; flex-shrink: 0; }
`, j = (t) => R`
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"
         stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${t}</svg>`, de = j(R`
    <line x1="12" y1="5" x2="12" y2="19"></line>
    <line x1="5" y1="12" x2="19" y2="12"></line>`), ce = j(R`
    <line x1="18" y1="6" x2="6" y2="18"></line>
    <line x1="6" y1="6" x2="18" y2="18"></line>`), pe = j(R`
    <polyline points="18 15 12 9 6 15"></polyline>`), he = j(R`
    <polyline points="6 9 12 15 18 9"></polyline>`);
var Je = Object.defineProperty, Ge = Object.getOwnPropertyDescriptor, b = (t, e, i, s) => {
  for (var r = s > 1 ? void 0 : s ? Ge(e, i) : e, o = t.length - 1, n; o >= 0; o--)
    (n = t[o]) && (r = (s ? n(e, i, r) : n(r)) || r);
  return s && r && Je(e, i, r), r;
};
const we = [
  "integer",
  "string",
  "number",
  "date",
  "time",
  "dateTime",
  "bool",
  "array",
  "file",
  "status",
  "money",
  "component",
  "menu",
  "range",
  "action",
  "actionGroup",
  "dateRange"
], Ke = [
  "regular",
  "radio",
  "checkbox",
  "textarea",
  "toggle",
  "combobox",
  "select",
  "email",
  "password",
  "richText",
  "listBox",
  "html",
  "markdown",
  "image",
  "icon",
  "link",
  "money",
  "grid",
  "color",
  "choice",
  "popover",
  "slider",
  "button",
  "stars"
], S = "regular", Ze = ["radio", "select", "combobox", "listBox", "choice"], U = ["header", "paragraph", "markdown", "quote", "notice", "divider", "image", "component"], W = {
  header: "Header",
  paragraph: "Paragraph",
  markdown: "Markdown",
  quote: "Quote",
  notice: "Notice",
  divider: "Divider",
  image: "Image",
  component: "Web component"
}, xe = ["header", "paragraph", "markdown", "quote", "notice"], Xe = ["info", "success", "warning", "error"];
function ue(t) {
  return t.split(",").map((e) => e.trim()).filter(Boolean);
}
const Qe = { name: "New Form", fields: [] };
function et(t) {
  let e = t.length + 1;
  const i = new Set(t.map((s) => s.id));
  for (; i.has("field" + e); ) e++;
  return { id: "field" + e, label: "Field " + e, dataType: "string", stereotype: "regular", required: !1 };
}
function tt(t, e) {
  let i = 1;
  const s = new Set(t.map((o) => o.id));
  for (; s.has(e + i); ) i++;
  const r = e + i;
  switch (e) {
    case "header":
      return { id: r, element: e, text: "Section title", level: 2 };
    case "notice":
      return { id: r, element: e, text: "Something the person should know", theme: "info" };
    case "image":
      return { id: r, element: e, src: "/images/example.png", label: "Describe the image" };
    case "component":
      return { id: r, element: e, tag: "my-component", attributes: {} };
    case "divider":
      return { id: r, element: e };
    default:
      return { id: r, element: e, text: e === "markdown" ? "Some **Markdown** text" : "Some text" };
  }
}
function it(t) {
  return Object.entries(t ?? {}).map(([e, i]) => e + "=" + i).join(`
`);
}
function st(t) {
  const e = {};
  for (const i of t.split(`
`)) {
    const s = i.indexOf("=");
    s > 0 && (e[i.slice(0, s).trim()] = i.slice(s + 1).trim());
  }
  return e;
}
let m = class extends P {
  constructor() {
    super(...arguments), this.value = '{"name":"New Form","fields":[]}', this.readOnly = !1, this.noExpand = !1, this.dark = !1, this.form = { name: "New Form", fields: [] }, this.editingId = null, this.showPreview = !0, this.fullscreen = !1;
  }
  // ── Lifecycle ─────────────────────────────────────────────────────────────
  updated(t) {
    if (t.has("value"))
      try {
        const e = JSON.parse(this.value);
        this.form = ot(e);
      } catch {
      }
  }
  // ── Mutation helpers ──────────────────────────────────────────────────────
  /** Serialise the current form back out in the schema's JSON shape and notify the host. */
  emit() {
    const t = JSON.stringify(at(this.form), null, 2);
    this.dispatchEvent(new CustomEvent("value-changed", { detail: { value: t }, bubbles: !0, composed: !0 }));
  }
  updateForm(t) {
    this.form = { ...this.form, ...t }, this.emit();
  }
  updateField(t, e) {
    const i = this.form.fields.map((s, r) => r === t ? { ...s, ...e } : s);
    this.form = { ...this.form, fields: i }, this.emit();
  }
  /** Every option edit goes through here, so one path patches the list and emits. */
  updateOptions(t, e) {
    if (this.readOnly) return;
    const i = this.form.fields[t];
    this.updateField(t, { options: e([...i.options ?? []]) });
  }
  addOption(t) {
    this.updateOptions(t, (e) => [...e, { value: "" }]);
  }
  updateOption(t, e, i) {
    this.updateOptions(t, (s) => s.map((r, o) => o === e ? { ...r, ...i } : r));
  }
  removeOption(t, e) {
    this.updateOptions(t, (i) => i.filter((s, r) => r !== e));
  }
  moveOption(t, e, i) {
    this.updateOptions(t, (s) => {
      const r = e + i;
      if (r < 0 || r >= s.length) return s;
      const [o] = s.splice(e, 1);
      return s.splice(r, 0, o), s;
    });
  }
  addField() {
    if (this.readOnly) return;
    const t = et(this.form.fields);
    this.form = { ...this.form, fields: [...this.form.fields, t] }, this.editingId = t.id, this.emit();
  }
  addElement(t) {
    if (this.readOnly || !U.includes(t)) return;
    const e = tt(this.form.fields, t);
    this.form = { ...this.form, fields: [...this.form.fields, e] }, this.editingId = e.id, this.emit();
  }
  removeField(t) {
    if (this.readOnly) return;
    const e = this.form.fields[t];
    this.form = { ...this.form, fields: this.form.fields.filter((i, s) => s !== t) }, this.editingId === e?.id && (this.editingId = null), this.emit();
  }
  moveField(t, e) {
    if (this.readOnly) return;
    const i = t + e;
    if (i < 0 || i >= this.form.fields.length) return;
    const s = [...this.form.fields], [r] = s.splice(t, 1);
    s.splice(i, 0, r), this.form = { ...this.form, fields: s }, this.emit();
  }
  toggleEditing(t) {
    this.editingId = this.editingId === t ? null : t;
  }
  toggleFullscreen() {
    this.fullscreen ? document.fullscreenElement === this && document.exitFullscreen() : this.requestFullscreen?.().catch(() => {
    });
  }
  connectedCallback() {
    super.connectedCallback(), this.fsHandler = () => {
      this.fullscreen = document.fullscreenElement === this;
    }, document.addEventListener("fullscreenchange", this.fsHandler);
  }
  disconnectedCallback() {
    super.disconnectedCallback(), this.fsHandler && document.removeEventListener("fullscreenchange", this.fsHandler);
  }
  // ── Render ────────────────────────────────────────────────────────────────
  render() {
    const t = this.readOnly;
    return a`
            <div class="root ${this.fullscreen ? "fullscreen" : ""}">
                <div class="viewbar">
                    <span class="title">Form editor</span>
                    <span class="spacer"></span>
                    <button class="vbtn" @click="${() => this.showPreview = !this.showPreview}"
                            title="${this.showPreview ? "Hide preview" : "Show preview"}">
                        ${this.showPreview ? "Hide preview" : "Show preview"}
                    </button>
                    ${this.noExpand ? d : a`
                        <button class="vbtn" @click="${() => this.toggleFullscreen()}"
                                title="${this.fullscreen ? "Exit full screen" : "Full screen"}">
                            ${this.fullscreen ? "Exit" : "Expand"}
                        </button>`}
                </div>
                <div class="body ${this.showPreview ? "split" : ""}">
                    <div class="editor">
                        ${this.renderFormMeta(t)}
                        ${this.renderFieldList(t)}
                    </div>
                    ${this.showPreview ? a`<div class="preview">${this.renderPreview()}</div>` : d}
                </div>
            </div>`;
  }
  renderFormMeta(t) {
    return a`
            <div class="section">
                <label class="lbl">Name</label>
                <input class="inp" ?readonly="${t}" .value="${this.form.name ?? ""}"
                       @input="${(e) => this.updateForm({ name: e.target.value })}"/>
                <label class="lbl">Description</label>
                <textarea class="inp" rows="2" ?readonly="${t}" .value="${this.form.description ?? ""}"
                          @input="${(e) => this.updateForm({ description: e.target.value })}"></textarea>
                <label class="lbl" title="Who may work on a task showing this form: a caller must hold every one of these roles. Comma-separated; empty means anyone.">Required roles</label>
                <input class="inp" ?readonly="${t}" placeholder="e.g. reception, admin" .value="${(this.form.requiredRoles ?? []).join(", ")}"
                       @change="${(e) => this.updateForm({ requiredRoles: ue(e.target.value) })}"/>
                <label class="lbl" title="A caller must hold every one of these OAuth scopes to work on the task. Comma-separated; empty means anyone.">Required scopes</label>
                <input class="inp" ?readonly="${t}" placeholder="e.g. bookings:write" .value="${(this.form.requiredScopes ?? []).join(", ")}"
                       @change="${(e) => this.updateForm({ requiredScopes: ue(e.target.value) })}"/>
            </div>`;
  }
  renderFieldList(t) {
    return a`
            <div class="section">
                <div class="section-head">
                    <span class="lbl">Fields (${this.form.fields.length})</span>
                    ${t ? d : a`
                        <span class="add-group">
                            <select class="inp add-element" title="Add a display element: shown, never asked"
                                    @change="${(e) => {
      const i = e.target;
      this.addElement(i.value), i.value = "";
    }}">
                                <option value="" selected>+ Add element…</option>
                                ${U.map((e) => a`<option value="${e}">${W[e]}</option>`)}
                            </select>
                            <button class="nbtn primary" @click="${() => this.addField()}">
                                ${de} Add field
                            </button>
                        </span>`}
                </div>
                ${this.form.fields.length === 0 ? a`<div class="empty">No fields yet.${t ? "" : " Use “Add field” to start."}</div>` : this.form.fields.map((e, i) => this.renderFieldRow(e, i, t))}
            </div>`;
  }
  renderFieldRow(t, e, i) {
    const s = this.editingId === t.id;
    return a`
            <div class="field-row ${s ? "open" : ""}">
                <div class="field-head" @click="${() => this.toggleEditing(t.id)}">
                    <span class="field-caret">${s ? "▾" : "▸"}</span>
                    <span class="field-name">${t.element ? rt(t) : t.label || t.id}</span>
                    <span class="field-meta">${t.element ? W[t.element] + " · shown, not asked" : a`${t.dataType}${t.stereotype && t.stereotype !== S ? " · " + t.stereotype : ""}${t.required ? " · required" : ""}${t.output ? " · output" : ""}`}</span>
                    <span class="spacer"></span>
                    ${i ? d : a`
                        <button class="icon-btn" title="Move up" ?disabled="${e === 0}"
                                @click="${(r) => {
      r.stopPropagation(), this.moveField(e, -1);
    }}">${pe}</button>
                        <button class="icon-btn" title="Move down" ?disabled="${e === this.form.fields.length - 1}"
                                @click="${(r) => {
      r.stopPropagation(), this.moveField(e, 1);
    }}">${he}</button>
                        <button class="icon-btn danger" title="Remove"
                                @click="${(r) => {
      r.stopPropagation(), this.removeField(e);
    }}">${ce}</button>`}
                </div>
                ${s ? this.renderFieldEditor(t, e, i) : d}
            </div>`;
  }
  renderFieldEditor(t, e, i) {
    return t.element ? this.renderElementEditor(t, e, i) : a`
            <div class="field-body">
                <div class="grid2">
                    <div>
                        <label class="lbl">ID</label>
                        <input class="inp" ?readonly="${i}" .value="${t.id}"
                               @input="${(s) => this.updateField(e, { id: s.target.value })}"/>
                    </div>
                    <div>
                        <label class="lbl">Label</label>
                        <input class="inp" ?readonly="${i}" .value="${t.label}"
                               @input="${(s) => this.updateField(e, { label: s.target.value })}"/>
                    </div>
                    <div>
                        <label class="lbl">Data type</label>
                        <select class="inp" ?disabled="${i}" .value="${t.dataType}"
                                @change="${(s) => this.updateField(e, { dataType: s.target.value })}">
                            ${we.map((s) => a`<option value="${s}" ?selected="${s === t.dataType}">${s}</option>`)}
                        </select>
                    </div>
                    <div>
                        <label class="lbl">Stereotype</label>
                        <select class="inp" ?disabled="${i}" .value="${t.stereotype ?? S}"
                                @change="${(s) => this.updateField(e, { stereotype: s.target.value })}">
                            ${Ke.map((s) => a`<option value="${s}" ?selected="${s === (t.stereotype ?? S)}">${s}</option>`)}
                        </select>
                    </div>
                </div>
                <label class="checkline">
                    <input type="checkbox" ?disabled="${i || !!t.output}" .checked="${!!t.required && !t.output}"
                           @change="${(s) => this.updateField(e, { required: s.target.checked })}"/>
                    Required
                </label>
                <label class="checkline" title="Shows the process variable of the same id, read-only; never submitted">
                    <input type="checkbox" ?disabled="${i}" .checked="${!!t.output}"
                           @change="${(s) => {
      const r = s.target.checked;
      this.updateField(e, r ? { output: r, required: !1 } : { output: r });
    }}"/>
                    Output (shows the process variable, read-only)
                </label>
                <label class="lbl">Description</label>
                <textarea class="inp" rows="2" ?readonly="${i}" .value="${t.description ?? ""}"
                          @input="${(s) => this.updateField(e, { description: s.target.value })}"></textarea>
                ${Ze.includes(t.stereotype ?? S) ? this.renderChoices(t, e, i) : d}
            </div>`;
  }
  /** A display element's own properties: only what its kind uses. */
  renderElementEditor(t, e, i) {
    const s = t.element, r = (o) => o.target.value;
    return a`
            <div class="field-body">
                <div class="grid2">
                    <div>
                        <label class="lbl">ID</label>
                        <input class="inp" ?readonly="${i}" .value="${t.id}"
                               @input="${(o) => this.updateField(e, { id: r(o) })}"/>
                    </div>
                    <div>
                        <label class="lbl">Element</label>
                        <select class="inp" ?disabled="${i}" .value="${s}"
                                @change="${(o) => this.updateField(e, { element: r(o) })}">
                            ${U.map((o) => a`<option value="${o}" ?selected="${o === s}">${W[o]}</option>`)}
                        </select>
                    </div>
                    ${s === "header" ? a`
                        <div>
                            <label class="lbl">Level</label>
                            <select class="inp" ?disabled="${i}" .value="${String(t.level ?? 2)}"
                                    @change="${(o) => this.updateField(e, { level: Number(r(o)) })}">
                                ${[1, 2, 3, 4].map((o) => a`<option value="${o}" ?selected="${o === (t.level ?? 2)}">${"H" + o}</option>`)}
                            </select>
                        </div>` : d}
                    ${s === "notice" ? a`
                        <div>
                            <label class="lbl">Tone</label>
                            <select class="inp" ?disabled="${i}" .value="${t.theme ?? "info"}"
                                    @change="${(o) => this.updateField(e, { theme: r(o) })}">
                                ${Xe.map((o) => a`<option value="${o}" ?selected="${o === (t.theme ?? "info")}">${o}</option>`)}
                            </select>
                        </div>` : d}
                </div>
                ${xe.includes(s) ? a`
                    <label class="lbl">Text</label>
                    <textarea class="inp" rows="${s === "markdown" ? 5 : 2}" ?readonly="${i}" .value="${t.text ?? ""}"
                              @input="${(o) => this.updateField(e, { text: o.target.value })}"></textarea>
                    <div class="hint">\${name} shows the process variable of that name, always as text.</div>` : d}
                ${s === "quote" ? a`
                    <label class="lbl">Who said it</label>
                    <input class="inp" ?readonly="${i}" .value="${t.description ?? ""}"
                           @input="${(o) => this.updateField(e, { description: r(o) })}"/>` : d}
                ${s === "image" ? a`
                    <label class="lbl">Image url</label>
                    <input class="inp" placeholder="/images/map.png" ?readonly="${i}" .value="${t.src ?? ""}"
                           @input="${(o) => this.updateField(e, { src: r(o) })}"/>
                    <label class="lbl">Alt text</label>
                    <input class="inp" ?readonly="${i}" .value="${t.label ?? ""}"
                           @input="${(o) => this.updateField(e, { label: r(o) })}"/>
                    <div class="hint">Relative to this server, or http(s).</div>` : d}
                ${s === "component" ? a`
                    <label class="lbl">Custom element tag</label>
                    <input class="inp" placeholder="star-rating" ?readonly="${i}" .value="${t.tag ?? ""}"
                           @input="${(o) => this.updateField(e, { tag: r(o) })}"/>
                    <label class="lbl">Attributes (one name=value per line)</label>
                    <textarea class="inp" rows="3" ?readonly="${i}" .value="${it(t.attributes)}"
                              @change="${(o) => this.updateField(e, { attributes: st(o.target.value) })}"></textarea>
                    <div class="hint">The script that defines the tag is the operator's to register (forms.web-components.&lt;tag&gt;); a tag that is not registered is not shown. No on… handlers, style, src or href.</div>` : d}
            </div>`;
  }
  /**
   * The choices a picking field offers. Shown only for the stereotypes that take them, so the
   * panel says what the field actually has: switching a field to "radio" is what reveals it.
   */
  renderChoices(t, e, i) {
    const s = t.options ?? [], r = !!t.optionsSource;
    return a`
            <div class="choices">
                <div class="section-head">
                    <span class="lbl">Choices</span>
                    <select class="inp mode" ?disabled="${i}" .value="${r ? "rest" : "fixed"}"
                            @change="${(o) => this.setChoicesMode(e, o.target.value)}">
                        <option value="fixed" ?selected="${!r}">listed here</option>
                        <option value="rest" ?selected="${r}">from a REST endpoint</option>
                    </select>
                </div>
                ${r ? this.renderOptionsSource(t.optionsSource, e, i) : this.renderFixedChoices(s, e, i)}
            </div>`;
  }
  /** The endpoint descriptor. A field declares this or its own list, never both. */
  renderOptionsSource(t, e, i) {
    const s = (r) => this.updateField(e, { optionsSource: { ...t, ...r }, options: void 0 });
    return a`
            <label class="lbl">URL</label>
            <input class="inp" placeholder="https://api.example.com/countries" ?readonly="${i}"
                   .value="${t.url ?? ""}"
                   @input="${(r) => s({ url: r.target.value })}"/>
            <div class="grid2">
                <div>
                    <label class="lbl">Items path</label>
                    <input class="inp" placeholder="(response root)" ?readonly="${i}"
                           .value="${t.itemsPath ?? ""}"
                           @input="${(r) => s({ itemsPath: r.target.value })}"/>
                </div>
                <div>
                    <label class="lbl">Method</label>
                    <input class="inp" placeholder="GET" ?readonly="${i}" .value="${t.method ?? ""}"
                           @input="${(r) => s({ method: r.target.value })}"/>
                </div>
                <div>
                    <label class="lbl">Value path</label>
                    <input class="inp" placeholder="value" ?readonly="${i}" .value="${t.valuePath ?? ""}"
                           @input="${(r) => s({ valuePath: r.target.value })}"/>
                </div>
                <div>
                    <label class="lbl">Label path</label>
                    <input class="inp" placeholder="label" ?readonly="${i}" .value="${t.labelPath ?? ""}"
                           @input="${(r) => s({ labelPath: r.target.value })}"/>
                </div>
            </div>
            <label class="checkline">
                <input type="checkbox" ?disabled="${i}" .checked="${!!t.proxy}"
                       @change="${(r) => s({ proxy: r.target.checked })}"/>
                Fetch through the server (no CORS, secrets stay server-side)
            </label>
            <div class="hint">${t.proxy ? "The server calls the endpoint. A ${secret.X} placeholder in the url or a header is resolved there and never reaches the browser." : "The browser calls the endpoint: it must be reachable from there and allow CORS, and a header written here is one the browser can read."}</div>`;
  }
  renderFixedChoices(t, e, i) {
    return a`
            <div class="section-head">
                <span class="lbl">${t.length} listed</span>
                ${i ? d : a`
                    <button class="nbtn" @click="${() => this.addOption(e)}">${de} Add choice</button>`}
            </div>
                ${t.length === 0 ? a`<div class="empty">No choices yet.${i ? "" : " The field will render empty."}</div>` : t.map((s, r) => a`
                        <div class="choice-row">
                            <input class="inp" placeholder="value" ?readonly="${i}" .value="${s.value ?? ""}"
                                   @input="${(o) => this.updateOption(e, r, { value: o.target.value })}"/>
                            <input class="inp" placeholder="${s.value || "label"}" ?readonly="${i}"
                                   .value="${s.label ?? ""}"
                                   @input="${(o) => this.updateOption(e, r, { label: o.target.value })}"/>
                            ${i ? d : a`
                                <button class="icon-btn" title="Move up" ?disabled="${r === 0}"
                                        @click="${() => this.moveOption(e, r, -1)}">${pe}</button>
                                <button class="icon-btn" title="Move down" ?disabled="${r === t.length - 1}"
                                        @click="${() => this.moveOption(e, r, 1)}">${he}</button>
                                <button class="icon-btn danger" title="Remove"
                                        @click="${() => this.removeOption(e, r)}">${ce}</button>`}
                        </div>`)}`;
  }
  /** Switching mode drops the other side, so the saved field only ever carries one of the two. */
  setChoicesMode(t, e) {
    this.readOnly || this.updateField(t, e === "rest" ? { optionsSource: { url: "", valuePath: "value", labelPath: "label" }, options: void 0 } : { optionsSource: void 0, options: [] });
  }
  // ── Live preview ───────────────────────────────────────────────────────────
  /** A faithful "what the user will see" render of the form as real (inert) inputs. */
  renderPreview() {
    return a`
            <div class="preview-card">
                <div class="preview-title">${this.form.name || "Untitled form"}</div>
                ${this.form.description ? a`<div class="preview-desc">${this.form.description}</div>` : d}
                ${this.form.fields.length === 0 ? a`<div class="empty">Add fields to see the form preview.</div>` : this.form.fields.map((t) => this.renderPreviewField(t))}
            </div>`;
  }
  /** A display element as the task page will show it; ${name} is drawn as a placeholder chip. */
  renderPreviewElement(t) {
    const e = t.text ?? "";
    switch (t.element) {
      case "header": {
        const i = t.level ?? 2;
        return i === 1 ? a`<h1 class="pv-h">${e}</h1>` : i === 3 ? a`<h3 class="pv-h">${e}</h3>` : i === 4 ? a`<h4 class="pv-h">${e}</h4>` : a`<h2 class="pv-h">${e}</h2>`;
      }
      case "paragraph":
        return a`<p class="pv-p">${e}</p>`;
      case "markdown":
        return a`<div class="pv-p pv-md" title="Rendered as Markdown on the task page">${e}</div>`;
      case "quote":
        return a`<blockquote class="pv-quote">${e}${t.description ? a`<div class="pv-cite">— ${t.description}</div>` : d}</blockquote>`;
      case "notice":
        return a`<div class="pv-notice ${t.theme ?? "info"}">${e}</div>`;
      case "divider":
        return a`<hr class="pv-hr"/>`;
      case "image":
        return a`<div class="pv-image" title="${t.src ?? ""}">🖼 ${t.label || t.src || "image"}</div>`;
      case "component":
        return a`<div class="pv-component">&lt;${t.tag || "my-component"}&gt;${Object.keys(t.attributes ?? {}).length ? " " + Object.entries(t.attributes ?? {}).map(([i, s]) => i + '="' + s + '"').join(" ") : ""}</div>`;
      default:
        return d;
    }
  }
  renderPreviewField(t) {
    if (t.element) return this.renderPreviewElement(t);
    const e = a`<label class="pv-label">${t.label || t.id}${t.required && !t.output ? a`<span class="pv-req">*</span>` : d}</label>`, i = t.output ? a`<div class="pv-output">\${${t.id || "variable"}}</div>` : this.renderPreviewControl(t);
    return a`
            <div class="pv-field">
                ${e}
                ${i}
                ${t.description ? a`<div class="pv-hint">${t.description}</div>` : d}
            </div>`;
  }
  /** Maps dataType + stereotype to the closest real input, so the preview reads like the form. */
  renderPreviewControl(t) {
    const e = t.stereotype ?? S, i = t.label || t.id;
    if (t.dataType === "bool" || e === "checkbox" || e === "toggle")
      return a`<input class="pv-check" type="checkbox" disabled/>`;
    if (e === "textarea" || e === "richText" || e === "html" || e === "markdown" || t.dataType === "component")
      return a`<textarea class="pv-inp" rows="3" disabled placeholder="${i}"></textarea>`;
    if (t.optionsSource)
      return a`<select class="pv-inp" disabled><option>${t.optionsSource.url ? "From " + t.optionsSource.url : "From a REST endpoint…"}</option></select>`;
    const s = (t.options ?? []).filter((o) => o?.value);
    if (e === "select" || e === "combobox" || e === "listBox" || e === "choice" || e === "menu" || t.dataType === "status" || t.dataType === "menu")
      return a`<select class="pv-inp" disabled>
                ${s.length === 0 ? a`<option>Select…</option>` : s.map((o) => a`<option>${o.label || o.value}</option>`)}
            </select>`;
    if (e === "radio") {
      const o = s.length === 0 ? [{ value: "a", label: "Option A" }, { value: "b", label: "Option B" }] : s;
      return a`<div class="pv-radio">${o.map((n) => a`<label><input type="radio" disabled/> ${n.label || n.value}</label>`)}</div>`;
    }
    if (e === "slider" || e === "range" || t.dataType === "range")
      return a`<input class="pv-inp" type="range" disabled/>`;
    if (e === "color" || t.dataType === "status" && e === "color")
      return a`<input class="pv-inp" type="color" disabled/>`;
    if (e === "button" || t.dataType === "action" || t.dataType === "actionGroup")
      return a`<button class="pv-inp pv-btn" disabled>${i}</button>`;
    if (e === "stars")
      return a`<div class="pv-stars">★★★☆☆</div>`;
    if (t.dataType === "file" || e === "image")
      return a`<input class="pv-inp" type="file" disabled/>`;
    const r = t.dataType === "integer" || t.dataType === "number" || t.dataType === "money" ? "number" : t.dataType === "date" ? "date" : t.dataType === "time" ? "time" : t.dataType === "dateTime" ? "datetime-local" : t.dataType === "dateRange" ? "date" : e === "email" ? "email" : e === "password" ? "password" : e === "link" ? "url" : "text";
    return a`<input class="pv-inp" type="${r}" disabled placeholder="${i}"/>`;
  }
};
m.styles = [Ye, ve`
        :host {
            display: block;
            height: 100%;
            font-family: var(--lumo-font-family, system-ui, sans-serif);
            /* Themeable palette (modux-style). Light defaults; :host([dark]) maps onto Lumo. Kept
               identical to eventconductor-workflow-graph so the two dress alike in either host. */
            --ec-canvas-bg: #f8fafc;
            --ec-surface: #ffffff;
            --ec-border: #e2e8f0;
            --ec-text: #1e293b;
            --ec-text-dim: #64748b;
            --ec-text-faint: #94a3b8;
            --ec-primary: #2563eb;
            --ec-hover: #f1f5f9;
            --ec-danger: #dc2626;
        }
        :host([dark]) {
            --ec-canvas-bg: var(--lumo-shade-5pct, #16181a);
            --ec-surface: var(--lumo-base-color, #1f2123);
            --ec-border: var(--lumo-contrast-20pct, #3a3d42);
            --ec-text: var(--lumo-body-text-color, #e8e9ea);
            --ec-text-dim: var(--lumo-secondary-text-color, #a8adb4);
            --ec-text-faint: var(--lumo-tertiary-text-color, #7d838b);
            --ec-primary: var(--lumo-primary-color, #60a5fa);
            --ec-hover: var(--lumo-contrast-10pct, #2a2e34);
            --ec-danger: var(--lumo-error-color, #f87171);
        }
        .root {
            display: flex; flex-direction: column; height: 100%;
            background: var(--ec-surface); color: var(--ec-text);
            border: 1px solid var(--ec-border); border-radius: 9px; overflow: hidden;
        }
        :host(:fullscreen) { width: 100vw; height: 100vh; }
        :host(:fullscreen) .root { border-radius: 0; border: none; }

        .viewbar {
            display: flex; align-items: center; gap: .5rem;
            padding: .4rem .6rem; border-bottom: 1px solid var(--ec-border);
            background: color-mix(in srgb, var(--ec-surface) 88%, transparent);
        }
        .viewbar .title { font-weight: 600; font-size: .9rem; color: var(--ec-text); }
        .spacer { flex: 1; }
        .vbtn {
            border: none; border-radius: 6px; background: transparent; color: var(--ec-text-dim);
            padding: .25rem .55rem; font: inherit; font-size: .82rem; cursor: pointer;
        }
        .vbtn:hover { background: var(--ec-hover); color: var(--ec-text); }

        .body { flex: 1; min-height: 0; overflow: auto; }
        .body.split { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
        .editor { padding: .8rem; min-width: 0; overflow: auto; }
        .preview {
            padding: .8rem; min-width: 0; overflow: auto;
            border-left: 1px solid var(--ec-border); background: var(--ec-canvas-bg);
        }

        .section { margin-bottom: 1rem; }
        .section-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: .4rem; }
        .lbl { display: block; font-size: .72rem; font-weight: 600; text-transform: uppercase;
               letter-spacing: .04em; color: var(--ec-text-dim); margin: .5rem 0 .2rem; }
        .inp {
            box-sizing: border-box; width: 100%; padding: .4rem .5rem;
            border: 1px solid var(--ec-border); border-radius: 6px;
            background: var(--ec-surface); color: var(--ec-text); font: inherit; font-size: .85rem;
        }
        .inp:focus { outline: none; border-color: var(--ec-primary); }
        .inp[readonly], .inp[disabled] { background: var(--ec-hover); color: var(--ec-text-dim); }
        select.inp { appearance: auto; }
        textarea.inp { resize: vertical; }
        .grid2 { display: grid; grid-template-columns: 1fr 1fr; gap: .2rem .6rem; }
        .checkline { display: flex; align-items: center; gap: .4rem; margin: .5rem 0 .2rem;
                     font-size: .85rem; color: var(--ec-text); }
        .empty { padding: .8rem; color: var(--ec-text-faint); font-size: .85rem; font-style: italic; }

        .field-row { border: 1px solid var(--ec-border); border-radius: 7px; margin-bottom: .4rem;
                     background: var(--ec-surface); overflow: hidden; }
        .field-row.open { border-color: var(--ec-primary); }
        .field-head { display: flex; align-items: center; gap: .4rem; padding: .45rem .5rem; cursor: pointer; }
        .field-head:hover { background: var(--ec-hover); }
        .field-caret { color: var(--ec-text-faint); width: 1rem; }
        .field-name { font-weight: 600; font-size: .85rem; color: var(--ec-text); }
        .field-meta { font-size: .72rem; color: var(--ec-text-dim); }
        .icon-btn {
            display: inline-flex; align-items: center; justify-content: center;
            width: 1.5rem; height: 1.5rem; padding: 0; border: none; border-radius: 5px;
            background: transparent; color: var(--ec-text-dim); cursor: pointer;
        }
        .icon-btn svg { width: 1rem; height: 1rem; }
        .icon-btn:hover { background: var(--ec-hover); color: var(--ec-text); }
        .icon-btn.danger:hover { color: var(--ec-danger); }
        .icon-btn:disabled { opacity: .35; cursor: default; background: transparent; }
        .field-body { padding: .2rem .6rem .6rem; border-top: 1px solid var(--ec-border); }
        .choices { margin-top: .5rem; padding-top: .4rem; border-top: 1px dashed var(--ec-border); }
        .choice-row { display: flex; align-items: center; gap: .3rem; margin-bottom: .25rem; }
        .choice-row .inp { flex: 1; min-width: 0; }
        .inp.mode { width: auto; margin: 0; padding: .1rem .3rem; font-size: .72rem; }
        .hint { font-size: .72rem; color: var(--ec-text-dim); margin-top: .35rem; }

        /* preview */
        .preview-card { max-width: 30rem; }
        .preview-title { font-size: 1.05rem; font-weight: 700; color: var(--ec-text); margin-bottom: .2rem; }
        .preview-desc { font-size: .85rem; color: var(--ec-text-dim); margin-bottom: .8rem; }
        .pv-field { margin-bottom: .8rem; }
        .pv-label { display: block; font-size: .8rem; font-weight: 600; color: var(--ec-text); margin-bottom: .25rem; }
        .pv-req { color: var(--ec-danger); margin-left: .15rem; }
        .pv-inp {
            box-sizing: border-box; width: 100%; padding: .4rem .5rem;
            border: 1px solid var(--ec-border); border-radius: 6px;
            background: var(--ec-surface); color: var(--ec-text); font: inherit; font-size: .85rem;
        }
        .pv-check { width: 1.1rem; height: 1.1rem; }
        .pv-btn { width: auto; cursor: default; background: var(--ec-primary); color: #fff; border: none; }
        .pv-radio { display: flex; gap: 1rem; font-size: .85rem; color: var(--ec-text); }
        .pv-stars { color: #f59e0b; font-size: 1.1rem; letter-spacing: .1rem; }
        .pv-output { padding: 6px 8px; border-radius: 6px; background: var(--ec-canvas-bg); color: var(--ec-text-dim); font-family: var(--lumo-font-family-monospace, ui-monospace, monospace); font-size: 12px; }
        .pv-hint { font-size: .75rem; color: var(--ec-text-faint); margin-top: .2rem; }
    
        /* display elements */
        .add-group { display: inline-flex; gap: .4rem; align-items: center; }
        .add-element { width: auto; padding: .25rem .4rem; }
        .pv-h { margin: .6rem 0 .3rem; color: var(--ec-text); }
        .pv-p { margin: .3rem 0; white-space: pre-line; color: var(--ec-text); }
        .pv-md { font-family: var(--lumo-font-family-monospace, ui-monospace, monospace); font-size: .85rem; color: var(--ec-text-dim); }
        .pv-quote { margin: .4rem 0; padding: .2rem .8rem; border-left: 4px solid var(--ec-border); color: var(--ec-text-dim); font-style: italic; white-space: pre-line; }
        .pv-cite { font-style: normal; font-size: .85rem; margin-top: .2rem; }
        .pv-notice { margin: .4rem 0; padding: .5rem .75rem; border-radius: 6px; background: #e0ecff; color: #1e3a8a; }
        .pv-notice.success { background: #e2f3e6; color: #22703a; }
        .pv-notice.warning { background: #fdf0dc; color: #925a13; }
        .pv-notice.error { background: #f6e0da; color: #a5502e; }
        .pv-hr { border: none; border-top: 1px solid var(--ec-border); margin: .6rem 0; }
        .pv-image, .pv-component { margin: .4rem 0; padding: .5rem .75rem; border: 1px dashed var(--ec-border); border-radius: 6px; color: var(--ec-text-dim); font-size: .85rem; }
        .pv-component { font-family: var(--lumo-font-family-monospace, ui-monospace, monospace); }
    `];
b([
  F()
], m.prototype, "value", 2);
b([
  F({ type: Boolean })
], m.prototype, "readOnly", 2);
b([
  F({ type: Boolean, attribute: "no-expand" })
], m.prototype, "noExpand", 2);
b([
  F({ type: Boolean, reflect: !0 })
], m.prototype, "dark", 2);
b([
  D()
], m.prototype, "form", 2);
b([
  D()
], m.prototype, "editingId", 2);
b([
  D()
], m.prototype, "showPreview", 2);
b([
  D()
], m.prototype, "fullscreen", 2);
m = b([
  _e("eventconductor-form-editor")
], m);
function rt(t) {
  const i = (t.element === "component" ? "<" + (t.tag ?? "") + ">" : t.element === "image" ? t.label || t.src || "" : t.element === "divider" ? "———" : t.text ?? "").replace(/\s+/g, " ").trim();
  return (i.length > 48 ? i.slice(0, 47) + "…" : i) || t.id;
}
function ot(t) {
  return !t || typeof t != "object" ? { ...Qe } : {
    id: t.id ?? void 0,
    name: t.name ?? "New Form",
    description: t.description ?? void 0,
    fields: Array.isArray(t.fields) ? t.fields.map(nt) : [],
    requiredScopes: Array.isArray(t.requiredScopes) ? t.requiredScopes.map(String) : void 0,
    requiredRoles: Array.isArray(t.requiredRoles) ? t.requiredRoles.map(String) : void 0
  };
}
function nt(t) {
  return t?.element && U.includes(t.element) ? {
    id: t.id ?? "",
    element: t.element,
    label: t.label ?? void 0,
    description: t.description ?? void 0,
    text: t.text ?? void 0,
    level: t.level ?? void 0,
    theme: t.theme ?? void 0,
    tag: t.tag ?? void 0,
    attributes: t.attributes ? { ...t.attributes } : void 0,
    src: t.src ?? void 0
  } : {
    id: t?.id ?? "",
    label: t?.label ?? "",
    dataType: we.includes(t?.dataType ?? "") ? t.dataType : "string",
    stereotype: t?.stereotype ?? void 0,
    required: t?.required ?? void 0,
    description: t?.description ?? void 0,
    output: t?.output ?? void 0,
    options: Array.isArray(t?.options) ? t.options.map((e) => ({ value: e?.value ?? "", label: e?.label ?? void 0 })) : void 0,
    optionsSource: t?.optionsSource ? { ...t.optionsSource } : void 0
  };
}
function at(t) {
  const e = { name: t.name ?? "", fields: (t.fields ?? []).map(dt) };
  return t.id && (e.id = t.id), t.description != null && t.description !== "" && (e.description = t.description), t.requiredScopes !== void 0 && (e.requiredScopes = t.requiredScopes), t.requiredRoles !== void 0 && (e.requiredRoles = t.requiredRoles), e;
}
function lt(t) {
  const e = { id: t.id ?? "", element: t.element }, i = t.element;
  return xe.includes(i) && (e.text = t.text ?? ""), i === "header" && t.level && t.level !== 2 && (e.level = t.level), i === "notice" && t.theme && t.theme !== "info" && (e.theme = t.theme), i === "quote" && t.description && (e.description = t.description), i === "image" && (e.src = t.src ?? "", t.label && (e.label = t.label)), i === "component" && (e.tag = t.tag ?? "", t.attributes && Object.keys(t.attributes).length > 0 && (e.attributes = t.attributes)), e;
}
function dt(t) {
  if (t.element) return lt(t);
  const e = { id: t.id ?? "", label: t.label ?? "", dataType: t.dataType ?? "string" };
  t.stereotype != null && t.stereotype !== "" && (e.stereotype = t.stereotype), t.output ? e.output = !0 : t.required && (e.required = !0), t.description != null && t.description !== "" && (e.description = t.description);
  const i = (t.options ?? []).filter((r) => r.value).map((r) => r.label != null && r.label !== "" && r.label !== r.value ? { value: r.value, label: r.label } : { value: r.value });
  i.length > 0 && (e.options = i);
  const s = t.optionsSource;
  if (s?.url) {
    const r = { url: s.url };
    s.method && (r.method = s.method), s.headers && Object.keys(s.headers).length > 0 && (r.headers = s.headers), s.body && (r.body = s.body), s.itemsPath && (r.itemsPath = s.itemsPath), s.valuePath && (r.valuePath = s.valuePath), s.labelPath && (r.labelPath = s.labelPath), s.proxy && (r.proxy = !0), e.optionsSource = r, delete e.options;
  }
  return e;
}
export {
  m as EventConductorFormEditor
};
