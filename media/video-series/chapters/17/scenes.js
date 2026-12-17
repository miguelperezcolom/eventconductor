// Chapter 17's own HTML scenes (the title visual). Real product footage is in live.mjs.
window.VIEWS = Object.assign(window.VIEWS || {}, {
  flow(root, sc, H) {
    const { el, css, S, vis, eout, at, esc } = H;
    const row = el('div', 'abs', null, root); css(row, { left: 0, right: 0, top: 690, display: 'flex', justifyContent: 'center', alignItems: 'center', gap: '16px' });
    const parts = [];
    S('flow').forEach(([label, cls, cue], i) => {
      if (i) { const a = el('span', null, '→', row); css(a, { fontFamily: 'var(--mono)', fontSize: 36, color: 'var(--faint)' }); parts.push({ e: a, cue }); }
      const c = el('span', `chip ${cls}`, esc(label), row); css(c, { fontSize: 28, padding: '14px 24px' });
      parts.push({ e: c, cue });
    });
    return (t) => {
      for (const p of parts) { const v = vis(t, at(sc, p.cue) + 0.2, 1e9, 0.5); p.e.style.opacity = v; p.e.style.transform = `translateY(${(1 - eout(v)) * 24}px)`; }
    };
  },
});
