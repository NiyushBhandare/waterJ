// Bioluminescent Proof & Context Spine visualizer — renders the compiled evidence spine as a
// luminous central trunk, linked passages/claims/concepts as branching neural filaments, and
// filtered-out corpus files as quiet peripheral dust. Zero external dependencies, deterministic.
'use strict';

window.spine = (() => {
  const canvas = document.getElementById('spine');
  const poolPane = document.querySelector('.pane.pool');
  const peek = document.getElementById('peek');
  if (!canvas) {
    return { active: false, show() {}, hide() {}, update() {}, exportPng() {} };
  }
  const ctx = canvas.getContext('2d');

  let active = false;
  let state = { report: null, docs: [], bigStats: null, xrefs: [], onSelect: null };
  let geometry = null;
  let hoveredNode = null;
  let dpr = Math.min(window.devicePixelRatio || 1, 2);
  let width = 800;
  let height = 900;

  // Deterministic Mulberry32 PRNG seeded from corpus fingerprint so identical data draws the same tree.
  function makeRng(seedStr) {
    let h = 2166136261 >>> 0;
    for (let i = 0; i < seedStr.length; i++) {
      h ^= seedStr.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    let a = h || 0x9e3779b9;
    return () => {
      a = (a + 0x6D2B79F5) >>> 0;
      let t = Math.imul(a ^ (a >>> 15), 1 | a);
      t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
    };
  }

  function shortDocName(docs, docId) {
    const d = docs[docId];
    if (!d) return 'doc';
    const base = d.name.split('/').pop();
    return base.replace(/\.(lean|pdf|md|txt|tex|html?|docx|java|py)$/i, '');
  }

  // Pull a crisp mathematical/structural milestone label (Lean theorem/lemma name, section, or doc stem).
  function extractMilestoneLabel(pick, docs) {
    const txt = (pick.text || '').trim();
    const leanMatch = txt.match(/\b(?:theorem|lemma|def|proposition|corollary|structure|class|conjecture)\s+([A-Za-z_][A-Za-z0-9_.']{2,34})/i);
    if (leanMatch) {
      const parts = leanMatch[1].split('.');
      return parts[parts.length - 1].slice(0, 28);
    }
    const secMatch = txt.match(/^(?:#{1,4}\s*)?(?:Theorem|Lemma|Proposition|Remark|Section|Decision)\s+([A-Za-z0-9_.\-]{2,26})/i);
    if (secMatch) return secMatch[1].slice(0, 26);
    const stem = shortDocName(docs, pick.doc);
    if (stem && stem.toLowerCase() !== 'remark' && stem.length >= 3) {
      return stem.length > 26 ? stem.slice(0, 24) + '\u2026' : stem;
    }
    const words = txt.match(/\b[A-Z][a-zA-Z]{3,22}\b/g) || txt.match(/\b[a-z]{5,20}\b/g) || [];
    const skip = new Set(['The', 'This', 'That', 'There', 'These', 'With', 'From', 'Into', 'Where', 'When', 'Which', 'Also', 'About', 'Their']);
    for (const w of words) {
      if (!skip.has(w)) return w;
    }
    return `${stem || 'doc'} \u00B6${pick.paragraph + 1}`;
  }

  function extractSubTerms(text) {
    const matches = (text || '').match(/\b[A-Za-z][A-Za-z0-9_]{4,26}\b/g) || [];
    const seen = new Set();
    const out = [];
    const stops = new Set(['there', 'their', 'which', 'where', 'these', 'those', 'about', 'would', 'could', 'should', 'other', 'after', 'before', 'because', 'between', 'through', 'import', 'theorem', 'lemma', 'exact', 'intro', 'apply', 'refine']);
    for (const m of matches) {
      const low = m.toLowerCase();
      if (stops.has(low) || seen.has(low)) continue;
      seen.add(low);
      out.push(m);
      if (out.length >= 6) break;
    }
    return out;
  }

  function buildGeometry() {
    const { report, docs, bigStats, xrefs } = state;
    const W = width;
    const H = height;
    const picks = report && report.picks ? report.picks : [];
    const seedKey = `${picks.length}:${report ? report.used : 0}:${docs.length}:${report ? report.purpose : ''}`;
    const rng = makeRng(seedKey);

    const cx = W * 0.50;
    const topY = Math.max(46, H * 0.068);
    const botY = H - Math.max(36, H * 0.045);
    const spanY = Math.max(120, botY - topY);

    // 1. Central meandering spine curve (120 steps for silky organic flow)
    const STEPS = 120;
    const phase1 = 1.6 + rng() * 1.4;
    const phase2 = 4.2 + rng() * 2.2;
    const drift = (rng() - 0.5) * 0.04;
    const spinePts = [];
    for (let i = 0; i <= STEPS; i++) {
      const t = i / STEPS;
      const sway = Math.sin(t * Math.PI * 1.85 + phase1) * (W * 0.082)
                 + Math.sin(t * Math.PI * 4.2 + phase2) * (W * 0.022)
                 + (t - 0.5) * W * drift;
      const jitter = (i === 0 || i === STEPS) ? 0 : (rng() - 0.5) * 3.8;
      // Pull top crown cleanly near center
      const taperTop = Math.min(1, t * 4.5);
      spinePts.push({
        t,
        x: cx + sway * taperTop + jitter,
        y: topY + t * spanY,
      });
    }

    const ptAt = (t) => {
      const clamped = Math.max(0, Math.min(1, t));
      const f = clamped * STEPS;
      const idx = Math.min(STEPS - 1, Math.floor(f));
      const frac = f - idx;
      const a = spinePts[idx];
      const b = spinePts[idx + 1];
      return { x: a.x + (b.x - a.x) * frac, y: a.y + (b.y - a.y) * frac };
    };

    // 2. Map real picks along the trunk (rank highest-value named theorems & substantive passages near the top crown)
    const labelQuality = (pick) => {
      const txt = (pick.text || '').trim();
      if (/\b(?:theorem|lemma|conjecture|proposition)\s+[A-Za-z_]/i.test(txt)) return 3;
      const alphaWords = (txt.match(/[A-Za-z]{3,}/g) || []).length;
      if (alphaWords >= 6) return 2;
      if (alphaWords >= 3) return 1;
      return 0;
    };
    const ranked = picks.map((p, idx) => ({ pick: p, idx, q: labelQuality(p) }))
      .sort((a, b) => (b.pick.score || 0) - (a.pick.score || 0) || b.q - a.q || a.idx - b.idx);

    const nodes = [];
    const pickIdxToNode = new Map();
    const nNodes = ranked.length;
    for (let i = 0; i < nNodes; i++) {
      const { pick, idx, q } = ranked[i];
      const t = nNodes <= 1 ? 0.05 : 0.015 + (i / (nNodes - 1)) * 0.94;
      const pos = ptAt(t);
      const label = extractMilestoneLabel(pick, docs);
      const terms = extractSubTerms(pick.text);
      const node = {
        id: i,
        pickIdx: idx,
        pick,
        t,
        x: pos.x,
        y: pos.y,
        label,
        terms,
        quality: q,
        docName: shortDocName(docs, pick.doc),
        side: i % 2 === 0 ? -1 : 1,
        score: pick.score || 1,
      };
      nodes.push(node);
      pickIdxToNode.set(idx, node);
    }

    // 3. Build lush dendritic branches radiating from real picks + themes + document files
    const branches = [];
    const maxSpread = Math.min(W * 0.37, 320);

    // Major & minor branches driven by actual picks (rich glowing violet dendritic canopy)
    const sourceCount = Math.max(nodes.length, 1);
    const desiredBranches = Math.min(340, Math.max(120, nodes.length * 6));
    for (let b = 0; b < desiredBranches; b++) {
      const node = nodes.length > 0 ? nodes[b % nodes.length] : null;
      const baseT = node
        ? Math.max(0.01, Math.min(0.98, node.t + (rng() - 0.5) * (0.65 / Math.sqrt(sourceCount))))
        : 0.03 + (b / desiredBranches) * 0.93;
      const start = ptAt(baseT);
      const side = (b % 2 === 0 ? -1 : 1);
      // Organic envelope: fuller in the upper-middle, gently tapering at top crown & bottom root
      const envelope = 0.52 + 0.48 * Math.sin(Math.pow(baseT, 0.72) * Math.PI);
      const reach = maxSpread * envelope * (0.36 + 0.72 * rng());
      const verticalLift = (rng() - 0.48) * spanY * 0.16;
      const endX = Math.max(W * 0.10, Math.min(W * 0.90, start.x + side * reach));
      const endY = Math.max(18, Math.min(H - 18, start.y + verticalLift));

      const cp1x = start.x + side * reach * (0.28 + rng() * 0.25);
      const cp1y = start.y + verticalLift * 0.18 + (rng() - 0.5) * 48;
      const cp2x = start.x + side * reach * (0.64 + rng() * 0.28);
      const cp2y = endY + (rng() - 0.5) * 56;

      const isMajor = (b < Math.min(72, nodes.length * 2 + 24)) || (rng() < 0.28);
      const thickness = isMajor ? (7.5 + rng() * 9.5) : (2.2 + rng() * 4.0);

      // Generate 1-4 delicate terminal sub-twigs curling off the tip
      const twigs = [];
      const nTwigs = isMajor ? 2 + Math.floor(rng() * 3) : (rng() < 0.65 ? 1 : 0);
      for (let tw = 0; tw < nTwigs; tw++) {
        const frac = 0.55 + rng() * 0.42;
        const p = cubicPt(start.x, start.y, cp1x, cp1y, cp2x, cp2y, endX, endY, frac);
        const ang = (side < 0 ? Math.PI : 0) + (rng() - 0.5) * 1.65;
        const len = 16 + rng() * (isMajor ? 52 : 28);
        const tx = p.x + Math.cos(ang) * len;
        const ty = p.y + Math.sin(ang) * len;
        const cpx = (p.x + tx) * 0.5 + (rng() - 0.5) * 20;
        const cpy = (p.y + ty) * 0.5 + (rng() - 0.5) * 20;
        twigs.push({ x0: p.x, y0: p.y, cpx, cpy, x1: tx, y1: ty });
      }

      branches.push({
        nodeId: node ? node.id : -1,
        side,
        x0: start.x, y0: start.y,
        cp1x, cp1y, cp2x, cp2y,
        x1: endX, y1: endY,
        thickness,
        isMajor,
        bright: 0.42 + rng() * 0.58,
        twigs,
      });
    }

    // 4. Cross-link gossamer arcs connecting real related passages across the spine
    const arcs = [];
    if (xrefs && xrefs.length) {
      for (let i = 0; i < xrefs.length; i++) {
        const a = pickIdxToNode.get(i);
        if (!a) continue;
        for (const lk of (xrefs[i] || [])) {
          const b = pickIdxToNode.get(lk.toIdx);
          if (!b || a.id === b.id) continue;
          const side = ((a.id + b.id) % 2 === 0) ? -1 : 1;
          const midY = (a.y + b.y) * 0.5;
          const bow = side * (36 + Math.abs(a.y - b.y) * 0.28 + rng() * 28);
          arcs.push({
            from: a,
            to: b,
            cpx: cx + bow,
            cpy: midY,
            shared: lk.shared,
          });
        }
      }
    }

    // 5. Peripheral dust = filtered-out files / unpicked paragraphs never sent to the AI
    const totalPool = report && report.engine ? report.engine.pool : 0;
    const filteredOut = bigStats && bigStats.connected && bigStats.scannedFiles > bigStats.loadedFiles
      ? (bigStats.scannedFiles - bigStats.loadedFiles)
      : Math.max(0, totalPool - picks.length);
    const dustCount = Math.min(720, Math.max(180, Math.round(Math.log10(filteredOut + 10) * 145)));
    const dust = [];
    for (let i = 0; i < dustCount; i++) {
      const x = rng() * W;
      const y = rng() * H;
      const ang = rng() * Math.PI * 2;
      const len = 4 + rng() * 14;
      const curve = (rng() - 0.5) * 6;
      const alpha = 0.06 + rng() * 0.16;
      dust.push({ x, y, ang, len, curve, alpha });
    }

    // 6. Select up to 14 crisp non-overlapping callout labels (left & right margins)
    const callouts = [];
    const seenLabels = new Set();
    const leftYs = [];
    const rightYs = [];
    const minGap = 24;

    const placeCallout = (node, preferredSide) => {
      if (!node || callouts.length >= 16) return;
      const key = node.label.toLowerCase();
      if (seenLabels.has(key)) return;
      const ys = preferredSide < 0 ? leftYs : rightYs;
      // Avoid crowding near top/bottom legend
      if (node.y < 36 || node.y > H - 62) return;
      let targetY = node.y;
      for (const prev of ys) {
        if (Math.abs(prev - targetY) < minGap) {
          targetY = prev + minGap;
        }
      }
      if (targetY > H - 64) return;
      if (ys.some((prev) => Math.abs(prev - targetY) < minGap - 2)) return;

      // Anchor leader line to a real branch tip on that side if one exists, otherwise to the spine node
      const branch = branches.find((br) => br.nodeId === node.id && br.side === preferredSide && br.isMajor);
      const ax = branch ? branch.x1 : node.x;
      const ay = branch ? branch.y1 : node.y;

      seenLabels.add(key);
      ys.push(targetY);
      callouts.push({
        node,
        side: preferredSide,
        label: node.label,
        labelX: preferredSide < 0 ? 14 : W - 14,
        labelY: targetY,
        anchorX: ax,
        anchorY: ay,
      });
    };

    // Prefer substantive named nodes (skip tiny equation fragments like "remark ¶21" when better ones exist)
    const substantive = nodes.filter((n) => n.quality >= 1 && !/^remark\s*\u00B6/i.test(n.label));
    const calloutPool = substantive.length >= 4 ? substantive : nodes;
    if (calloutPool.length > 0) placeCallout(calloutPool[0], -1);
    if (calloutPool.length > 1) placeCallout(calloutPool[1], 1);

    // Spread remaining milestone callouts evenly down the full vertical height
    const stride = Math.max(1, Math.floor(calloutPool.length / 14));
    for (let i = 2; i < calloutPool.length && callouts.length < 15; i += stride) {
      placeCallout(calloutPool[i], (callouts.length % 2 === 0) ? -1 : 1);
    }
    // Fill from any remaining unique doc/theme milestones if we have fewer than 10
    for (let i = 2; i < calloutPool.length && callouts.length < 12; i++) {
      placeCallout(calloutPool[i], (callouts.length % 2 === 0) ? -1 : 1);
    }

    return { spinePts, nodes, branches, arcs, dust, callouts, filteredOut, picksCount: picks.length };
  }

  function cubicPt(x0, y0, x1, y1, x2, y2, x3, y3, t) {
    const u = 1 - t;
    const tt = t * t, uu = u * u, uuu = uu * u, ttt = tt * t;
    return {
      x: uuu * x0 + 3 * uu * t * x1 + 3 * u * tt * x2 + ttt * x3,
      y: uuu * y0 + 3 * uu * t * y1 + 3 * u * tt * y2 + ttt * y3,
    };
  }

  function render() {
    if (!active) return;
    if (!geometry) geometry = buildGeometry();
    const g = geometry;
    const W = width;
    const H = height;

    ctx.save();
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    // 0. Pure obsidian void backdrop with ultra-subtle deep indigo vignette
    ctx.globalCompositeOperation = 'source-over';
    ctx.fillStyle = '#06060b';
    ctx.fillRect(0, 0, W, H);

    const bgGrad = ctx.createRadialGradient(W * 0.5, H * 0.45, 20, W * 0.5, H * 0.48, Math.max(W, H) * 0.68);
    bgGrad.addColorStop(0, 'rgba(54, 16, 88, 0.22)');
    bgGrad.addColorStop(0.55, 'rgba(20, 8, 36, 0.08)');
    bgGrad.addColorStop(1, 'rgba(4, 4, 8, 0)');
    ctx.fillStyle = bgGrad;
    ctx.fillRect(0, 0, W, H);

    // 1. Peripheral dust ("files never reached / filtered out locally")
    ctx.lineCap = 'round';
    for (const d of g.dust) {
      ctx.strokeStyle = `rgba(116, 94, 152, ${d.alpha.toFixed(3)})`;
      ctx.lineWidth = 1.1;
      ctx.beginPath();
      ctx.moveTo(d.x, d.y);
      const ex = d.x + Math.cos(d.ang) * d.len;
      const ey = d.y + Math.sin(d.ang) * d.len;
      const mx = (d.x + ex) * 0.5 - Math.sin(d.ang) * d.curve;
      const my = (d.y + ey) * 0.5 + Math.cos(d.ang) * d.curve;
      ctx.quadraticCurveTo(mx, my, ex, ey);
      ctx.stroke();
    }

    if (g.picksCount === 0) {
      ctx.fillStyle = 'rgba(206, 192, 232, 0.55)';
      ctx.font = '13px "MonoMEK", ui-monospace, SFMono-Regular, Menlo, monospace';
      ctx.textAlign = 'center';
      ctx.fillText('Add files or scan an archive to grow the proof spine.', W * 0.5, H * 0.5);
      ctx.restore();
      return;
    }

    // 2. Additive bioluminescent rendering for branches, cross-links & central spine
    ctx.globalCompositeOperation = 'lighter';

    // 2a. Thick translucent violet glow ribbons (under-sheath)
    for (const br of g.branches) {
      const hi = hoveredNode && br.nodeId === hoveredNode.id;
      ctx.strokeStyle = hi ? 'rgba(240, 140, 255, 0.38)' : `rgba(148, 46, 238, ${(0.115 * br.bright).toFixed(3)})`;
      ctx.lineWidth = hi ? br.thickness * 1.4 : br.thickness;
      ctx.beginPath();
      ctx.moveTo(br.x0, br.y0);
      ctx.bezierCurveTo(br.cp1x, br.cp1y, br.cp2x, br.cp2y, br.x1, br.y1);
      ctx.stroke();
    }

    // 2b. Crisp luminous violet-magenta nerve fibers + terminal dendritic twigs
    for (const br of g.branches) {
      const hi = hoveredNode && br.nodeId === hoveredNode.id;
      ctx.strokeStyle = hi ? 'rgba(255, 228, 255, 0.94)' : `rgba(208, 84, 255, ${(0.34 * br.bright).toFixed(3)})`;
      ctx.lineWidth = hi ? 2.2 : (br.isMajor ? 1.65 : 0.95);
      ctx.beginPath();
      ctx.moveTo(br.x0, br.y0);
      ctx.bezierCurveTo(br.cp1x, br.cp1y, br.cp2x, br.cp2y, br.x1, br.y1);
      ctx.stroke();

      // Inner razor-thin incandescent capillary on major branches
      if (br.isMajor || hi) {
        ctx.strokeStyle = hi ? 'rgba(255, 255, 255, 0.96)' : `rgba(252, 210, 255, ${(0.40 * br.bright).toFixed(3)})`;
        ctx.lineWidth = hi ? 1.15 : 0.65;
        ctx.stroke();
      }

      // Secondary curling dendritic twigs
      for (const tw of br.twigs) {
        ctx.strokeStyle = hi ? 'rgba(255, 215, 255, 0.85)' : `rgba(192, 74, 252, ${(0.32 * br.bright).toFixed(3)})`;
        ctx.lineWidth = hi ? 1.25 : 0.85;
        ctx.beginPath();
        ctx.moveTo(tw.x0, tw.y0);
        ctx.quadraticCurveTo(tw.cpx, tw.cpy, tw.x1, tw.y1);
        ctx.stroke();
      }
    }

    // 2c. Interconnected cross-link gossamer threads curving across the spine
    for (const arc of g.arcs) {
      const hi = hoveredNode && (arc.from.id === hoveredNode.id || arc.to.id === hoveredNode.id);
      ctx.strokeStyle = hi ? 'rgba(255, 240, 255, 0.82)' : 'rgba(232, 152, 255, 0.16)';
      ctx.lineWidth = hi ? 1.5 : 0.75;
      ctx.beginPath();
      ctx.moveTo(arc.from.x, arc.from.y);
      ctx.quadraticCurveTo(arc.cpx, arc.cpy, arc.to.x, arc.to.y);
      ctx.stroke();
    }

    // 2d. Central luminous spine trunk (4-layer plasma core)
    const drawSpinePath = (offsetAmp, freq) => {
      ctx.beginPath();
      for (let i = 0; i < g.spinePts.length; i++) {
        const p = g.spinePts[i];
        const ox = offsetAmp ? Math.sin(p.t * Math.PI * freq) * offsetAmp : 0;
        if (i === 0) ctx.moveTo(p.x + ox, p.y);
        else ctx.lineTo(p.x + ox, p.y);
      }
      ctx.stroke();
    };

    // Wide outer aura
    ctx.strokeStyle = 'rgba(142, 46, 232, 0.24)';
    ctx.lineWidth = 26;
    drawSpinePath(0, 0);

    // Mid neon-violet sheath
    ctx.strokeStyle = 'rgba(208, 86, 255, 0.42)';
    ctx.lineWidth = 9.5;
    drawSpinePath(0, 0);

    // Braided companion filaments tightly hugging the spine
    ctx.strokeStyle = 'rgba(238, 156, 255, 0.42)';
    ctx.lineWidth = 1.4;
    drawSpinePath(4.5, 11);
    drawSpinePath(-4.0, 15);

    // White-hot central nerve filament
    ctx.strokeStyle = 'rgba(255, 242, 255, 0.96)';
    ctx.lineWidth = 2.0;
    drawSpinePath(0, 0);

    // Crown radiant orb at the top of the spine
    const crown = g.spinePts[0];
    const orb = ctx.createRadialGradient(crown.x, crown.y, 1, crown.x, crown.y, 34);
    orb.addColorStop(0, 'rgba(255, 252, 255, 0.95)');
    orb.addColorStop(0.28, 'rgba(232, 128, 255, 0.65)');
    orb.addColorStop(0.65, 'rgba(148, 48, 232, 0.22)');
    orb.addColorStop(1, 'rgba(148, 48, 232, 0)');
    ctx.fillStyle = orb;
    ctx.beginPath();
    ctx.arc(crown.x, crown.y, 34, 0, Math.PI * 2);
    ctx.fill();

    // Highlight hovered spine node with an incandescent pulse dot
    if (hoveredNode) {
      const hOrb = ctx.createRadialGradient(hoveredNode.x, hoveredNode.y, 1, hoveredNode.x, hoveredNode.y, 20);
      hOrb.addColorStop(0, 'rgba(255, 255, 255, 1)');
      hOrb.addColorStop(0.45, 'rgba(235, 140, 255, 0.75)');
      hOrb.addColorStop(1, 'rgba(160, 60, 255, 0)');
      ctx.fillStyle = hOrb;
      ctx.beginPath();
      ctx.arc(hoveredNode.x, hoveredNode.y, 20, 0, Math.PI * 2);
      ctx.fill();
    }

    // 3. Crisp monospace margin callouts + hairline horizontal leader lines
    ctx.globalCompositeOperation = 'source-over';
    ctx.font = '11px "MonoMEK", ui-monospace, SFMono-Regular, Menlo, monospace';
    ctx.textBaseline = 'middle';

    for (const c of g.callouts) {
      const hi = hoveredNode && c.node.id === hoveredNode.id;
      const textW = ctx.measureText(c.label).width;
      const lineStartX = c.side < 0 ? (c.labelX + textW + 8) : (c.labelX - textW - 8);

      // Subtle hairline leader from label margin to branch/spine anchor
      ctx.strokeStyle = hi ? 'rgba(255, 236, 255, 0.85)' : 'rgba(218, 206, 238, 0.22)';
      ctx.lineWidth = hi ? 1.1 : 0.75;
      ctx.beginPath();
      ctx.moveTo(lineStartX, c.labelY);
      if (Math.abs(c.anchorY - c.labelY) > 6) {
        const elbowX = c.side < 0
          ? Math.min(c.anchorX - 10, lineStartX + (c.anchorX - lineStartX) * 0.78)
          : Math.max(c.anchorX + 10, lineStartX + (c.anchorX - lineStartX) * 0.78);
        ctx.lineTo(elbowX, c.labelY);
      }
      ctx.lineTo(c.anchorX, c.anchorY);
      ctx.stroke();

      // Tiny anchor dot
      ctx.fillStyle = hi ? '#ffffff' : 'rgba(244, 198, 255, 0.75)';
      ctx.beginPath();
      ctx.arc(c.anchorX, c.anchorY, hi ? 3.2 : 1.9, 0, Math.PI * 2);
      ctx.fill();

      // Monospace label
      ctx.textAlign = c.side < 0 ? 'left' : 'right';
      ctx.fillStyle = hi ? '#ffffff' : 'rgba(232, 224, 245, 0.86)';
      ctx.fillText(c.label, c.labelX, c.labelY);
    }

    // 4. Bottom-left signature legend (matching reference art)
    ctx.textAlign = 'left';
    ctx.textBaseline = 'alphabetic';
    ctx.font = '10.5px "MonoMEK", ui-monospace, SFMono-Regular, Menlo, monospace';
    ctx.fillStyle = 'rgba(182, 174, 202, 0.62)';
    const legendLines = [
      `trunk = ${g.picksCount}-passage compiled spine (${state.report ? state.report.used.toLocaleString() : 0} words)`,
      `branches = ${g.arcs.length} cross-links & claims it names`,
      `dust = ${g.filteredOut.toLocaleString()} ${state.bigStats && state.bigStats.connected ? 'archive files' : 'paragraphs'} filtered locally`,
    ];
    for (let i = 0; i < legendLines.length; i++) {
      ctx.fillText(legendLines[i], 14, H - 36 + i * 13);
    }

    ctx.restore();
  }

  function resize() {
    if (!active) return;
    const rect = canvas.getBoundingClientRect();
    if (rect.width < 20 || rect.height < 20) return;
    dpr = Math.min(window.devicePixelRatio || 1, 2);
    width = rect.width;
    height = rect.height;
    canvas.width = Math.round(width * dpr);
    canvas.height = Math.round(height * dpr);
    geometry = buildGeometry();
    render();
  }

  function hitTest(clientX, clientY) {
    if (!geometry) return null;
    const rect = canvas.getBoundingClientRect();
    const x = clientX - rect.left;
    const y = clientY - rect.top;

    // 1. Check margin callout labels first (generous hit box)
    for (const c of geometry.callouts) {
      const hitX = c.side < 0 ? (x >= 8 && x <= 190) : (x >= width - 190 && x <= width - 8);
      if (hitX && Math.abs(y - c.labelY) <= 12) return c.node;
      if (Math.hypot(x - c.anchorX, y - c.anchorY) <= 14) return c.node;
    }
    // 2. Check spine nodes directly
    let best = null;
    let bestD = 22;
    for (const n of geometry.nodes) {
      const d = Math.hypot(x - n.x, y - n.y);
      if (d < bestD) { bestD = d; best = n; }
    }
    return best;
  }

  function showTooltip(node, clientX, clientY) {
    if (!peek || !poolPane) return;
    if (!node) { peek.hidden = true; return; }
    const paneRect = poolPane.getBoundingClientRect();
    peek.classList.remove('pinned');
    peek.replaceChildren();
    const meta = document.createElement('div');
    meta.className = 'meta';
    meta.textContent = `${node.docName} \u00B6${node.pick.paragraph + 1} \u00B7 ${node.pick.tokens}w \u00B7 score ${(node.score || 0).toFixed(1)}`;
    const title = document.createElement('div');
    title.className = 'fate';
    title.textContent = node.label;
    const p = document.createElement('p');
    p.className = 'text small';
    const raw = (node.pick.text || '').replace(/\s+/g, ' ').trim();
    p.textContent = raw.length > 210 ? raw.slice(0, 207) + '\u2026' : raw;
    peek.append(meta, title, p);
    peek.hidden = false;

    const px = Math.min(paneRect.width - 316, Math.max(12, clientX - paneRect.left + 16));
    const py = Math.min(paneRect.height - 170, Math.max(52, clientY - paneRect.top - 16));
    peek.style.left = px + 'px';
    peek.style.top = py + 'px';
  }

  canvas.addEventListener('mousemove', (e) => {
    if (!active) return;
    const hit = hitTest(e.clientX, e.clientY);
    canvas.style.cursor = hit ? 'pointer' : 'default';
    if (hit !== hoveredNode) {
      hoveredNode = hit;
      render();
    }
    showTooltip(hit, e.clientX, e.clientY);
  });

  canvas.addEventListener('mouseleave', () => {
    if (!active) return;
    if (hoveredNode) { hoveredNode = null; render(); }
    if (peek) peek.hidden = true;
  });

  canvas.addEventListener('click', (e) => {
    if (!active) return;
    const hit = hitTest(e.clientX, e.clientY);
    if (hit && state.onSelect) {
      state.onSelect(hit.pick.doc, hit.pick.paragraph);
    }
  });

  window.addEventListener('resize', () => { if (active) resize(); });

  return {
    get active() { return active; },
    show() {
      active = true;
      canvas.hidden = false;
      if (poolPane) poolPane.classList.add('spine-mode');
      requestAnimationFrame(() => resize());
    },
    hide() {
      active = false;
      canvas.hidden = true;
      hoveredNode = null;
      if (peek) peek.hidden = true;
      if (poolPane) poolPane.classList.remove('spine-mode');
    },
    update(report, docs, bigStats, xrefs, onSelect) {
      state = { report, docs: docs || [], bigStats, xrefs: xrefs || [], onSelect };
      hoveredNode = null;
      geometry = null;
      if (active) resize();
    },
    exportPng() {
      if (!active) return;
      render();
      const a = document.createElement('a');
      a.download = 'water-spine.png';
      a.href = canvas.toDataURL('image/png');
      a.click();
    },
  };
})();
