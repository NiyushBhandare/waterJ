// The living water pool canvas. Places each paragraph where the Java engine says it belongs.
"use strict";

// ---- the pool ----------------------------------------------------------------------------
//
// Every paragraph of every unlocked file is a tile in water, sized by its length and coloured by
// its file. The engine's verdict sets its depth: picked paragraphs float at the surface, the ones
// that did not fit hang just below, repeats drift lower, off-topic ones sink, the ones you left
// out sit in their own band, and held-back ones rest sealed on the bottom. Exact copies break
// into bubbles and are gone.
//
// The water has no sides. A slow current carries everything along and round again, and a tile
// you throw keeps travelling until the water calms it. Throw one above the surface and you pin
// it; drop it in the left-out band and you leave it out. The page only asks: the engine decides,
// and the tile then swims to wherever the engine's answer says it lives.

const REEF = ['#ff6a55', '#19b6a4', '#f5c451', '#4cb3ea', '#ff9b5e', '#8e6cf2'];
const DEPTH = { picked: 0.22, unpicked: 0.39, repeated: 0.55, 'off-topic': 0.7, dropped: 0.82, secret: 0.92, empty: 0.95, duplicate: 0.14 };
const PX = 3;                                  // one pool pixel, in CSS pixels
const SURFACE = 0.12;

function seeded(a, b) {                        // a stable 0..1 per paragraph, so tiles keep their place
  let h = (a * 73856093) ^ (b * 19349663);
  h = Math.imul(h ^ (h >>> 13), 0x5bd1e995);
  return ((h ^ (h >>> 15)) >>> 0) / 4294967295;
}

function mix(hex, toward, t) {
  const p = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const [a, b] = [p(hex), p(toward)];
  return `rgb(${a.map((v, i) => Math.round(v + (b[i] - v) * t)).join(',')})`;
}

const pool = (() => {
  const canvas = $('pool');
  const ctx = canvas.getContext('2d');
  const peek = $('peek');
  let W = 0, H = 0;
  const tiles = new Map();                     // "doc:paragraph" -> tile
  const bubbles = [];
  // MonoMEK sits on a 12-pixel em, so at 12px every glyph is whole pixels, 6px wide.
  // Canvas text does not wait for web fonts: once it arrives, re-wrap with its real widths.
  const TILE_FONT = '12px MonoMEK, ui-monospace, monospace';
  if (document.fonts) document.fonts.load(TILE_FONT).then(() => { for (const tile of tiles.values()) tile.lines = null; }, () => {});
  const plankton = Array.from({ length: 80 }, (_, i) => ({ x: seeded(i, 1), y: seeded(i, 2), s: seeded(i, 3) }));
  let pointer = null, hovered = null, pinned = null, held = null, running = false, t = 0, drift = 0;
  let camY = 0, camTarget = 0, dpr = 1;          // how far down you have scrolled: the water has no bottom
  let C = {};                                  // the theme's colours, read from CSS

  function retheme() {
    const css = getComputedStyle(document.documentElement);
    const v = (name) => css.getPropertyValue(name).trim();
    C = { top: v('--water-top'), mid: v('--water-mid'), deep: v('--water-deep'), abyss: v('--water-abyss'), ink: v('--pool-ink'), paper: v('--pool-paper'), edge: v('--pool-edge'), line: v('--pool-line'), sunk: v('--pool-sunk'),
          label: v('--pool-label'), tint: parseFloat(v('--pool-tint')) || 0.6, seal: v('--pool-seal'), sealEdge: v('--pool-seal-edge'), warn: v('--warn'), blue: v('--blue') };
    for (const tile of tiles.values()) tile.lines = null;
    wake();
  }

  function resize() {
    const box = canvas.getBoundingClientRect();
    dpr = window.devicePixelRatio || 1;
    W = box.width; H = box.height;
    rope.pts = [];
    canvas.width = Math.round(W * dpr); canvas.height = Math.round(H * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.imageSmoothingEnabled = false;
    layout();
    wake();
  }

  const snap = (v) => Math.round(v / PX) * PX;
  const around = (x) => ((x % W) + W) % W;                         // the water wraps: no sides
  const towards = (from, to) => { const d = around(to - from + W / 2) - W / 2; return d; };   // shortest way round

  // Tiles are sized so that, together, they cover about a sixth of the water: big enough to read.
  function size() {
    const live = [...tiles.values()].filter((tile) => tile.fate !== 'duplicate');
    const words = live.reduce((n, tile) => n + Math.max(4, tile.info.tokens), 0) || 1;
    const scale = Math.sqrt((W * H * 0.16) / (words * 1.17));
    for (const tile of live) {
      const side = Math.max(9, Math.min(150, Math.sqrt(Math.max(4, tile.info.tokens)) * scale));
      tile.w = snap(side * 1.3);
      tile.h = snap(side * 0.9);
      tile.lines = null;
    }
  }

  function wrap(tile) {
    const pad = PX * 3, lineHeight = 15, maxLines = Math.floor((tile.h - PX * 7 - 4) / lineHeight);
    if (tile.w < 72 || maxLines < 1) return [];
    ctx.font = TILE_FONT;
    const words = tile.info.text.replace(/\s+/g, ' ').split(' ');
    const lines = [];
    let line = '';
    for (const word of words) {
      const next = line ? line + ' ' + word : word;
      if (ctx.measureText(next).width > tile.w - pad * 2 && line) {
        lines.push(line);
        if (lines.length === maxLines) break;
        line = word;
      } else line = next;
    }
    if (lines.length < maxLines && line) lines.push(line);
    if (lines.length === maxLines) lines[maxLines - 1] = lines[maxLines - 1].replace(/\s*\S*$/, '') + '...';   // MonoMEK's one-cell ellipsis reads as a full stop at 12px
    return lines;
  }

  // Each file gets a stretch of the endless current; its paragraphs sit along it in order.
  function layout() {
    if (typeof lastReport === 'undefined' || !lastReport || !lastReport.fates) return;   // app.js may not have run yet
    size();
    const open = lastReport.fates.filter((d) => !d.locked);
    const total = open.reduce((n, d) => n + Math.max(1, d.paragraphs.length), 0) || 1;
    let x0 = 0;
    for (const d of open) {
      const share = Math.max(1, d.paragraphs.length) / total;
      d.paragraphs.forEach((p, i) => {
        const tile = tiles.get(d.doc + ':' + p.paragraph);
        if (!tile) return;
        tile.home = (x0 + share * (i + 0.5) / Math.max(1, d.paragraphs.length)) * W;
        tile.ty = (DEPTH[tile.fate] + (seeded(d.doc, p.paragraph) - 0.5) * 0.06) * H;
      });
      x0 += share;
    }
  }

  function update(report) {
    if (!report.fates) return;
    const seen = new Set();
    report.fates.forEach((d) => {
      if (d.locked) return;
      const colour = REEF[d.doc % REEF.length];
      d.paragraphs.forEach((p) => {
        const key = d.doc + ':' + p.paragraph;
        seen.add(key);
        let tile = tiles.get(key);
        if (!tile) {
          tile = { key, doc: d.doc, paragraph: p.paragraph, x: W * seeded(d.doc, p.paragraph), y: H * 0.98,
            vx: 0, vy: 0, home: 0, ty: 0, w: 12, h: 9, colour, phase: seeded(p.paragraph, d.doc) * 6.28, alpha: 1, glide: 0 };
          tiles.set(key, tile);
        }
        if (tile.fate && tile.fate !== 'duplicate' && p.fate === 'duplicate') burst(tile);
        if (tile.fate === 'duplicate' && p.fate !== 'duplicate') tile.alpha = 0;
        if (tile.fate !== p.fate) tile.lines = null;
        tile.fate = p.fate;
        tile.colour = colour;
        tile.info = p;
      });
    });
    for (const key of [...tiles.keys()]) if (!seen.has(key)) tiles.delete(key);
    if (held && !tiles.has(held.key)) held = null;
    layout();
    if (pinned && !tiles.has(pinned.key)) unpin();
    else if (pinned && !editing) showPeek(pinned, pinned.x, pinned.y);      // its fate or marks may have changed
    wake();
  }

  function burst(tile) {
    if (reduceMotion) return;
    for (let i = 0; i < 9; i++) {
      bubbles.push({ x: tile.x + (Math.random() - 0.5) * tile.w, y: tile.y, vy: -0.4 - Math.random() * 0.8,
        wobble: Math.random() * 6.28, life: 1, r: 1 + Math.floor(Math.random() * 2) });
    }
  }

  // When a ticket is issued, the picked tiles give a little lift, as if taken from the water.
  function release() {
    for (const tile of tiles.values()) if (tile.fate === 'picked') tile.vy -= 3;
    wake();
  }

  function focus(doc, paragraph) {
    const tile = tiles.get(doc + ':' + paragraph);
    if (!tile) return;
    pin(tile);
    tile.vy -= 2;
    wake();
  }

  // ---- motion ----

  function step() {
    t += 1 / 60;
    camY += (camTarget - camY) * (reduceMotion ? 1 : rope.reeling ? 0.06 : 0.18);   // reeling from depth: rise with the catch
    if (!reduceMotion) drift += 0.25;                                // the current: a quarter pixel a frame, forever
    let energy = 0;
    const list = [...tiles.values()];
    const surface = H * SURFACE;
    for (const tile of list) {
      if (tile.fate === 'duplicate') {               // a copy: it has evaporated, so it stays gone
        tile.alpha = Math.max(0, tile.alpha - 0.04);
        tile.y -= 1.5;
        energy += tile.alpha;
        continue;
      }
      tile.alpha = Math.min(1, tile.alpha + 0.05);
      if (tile === rope.hooked) {                    // on the line: it eases after the ball, never teleports
        const end = rope.pts[rope.pts.length - 1];
        const k = reduceMotion ? 1 : 0.3;
        tile.x = around(tile.x + towards(tile.x, end.x) * k);
        tile.y += (end.y + tile.h / 2 + PX * 2 - tile.y) * k;
        tile.vx = 0; tile.vy = 0;
        energy += 1;
        continue;
      }
      if (tile === held) {                           // in your hand: it goes where you go
        const nx = pointer.x - held.grabX, ny = pointer.y - held.grabY;
        tile.vx = towards(tile.x, nx);
        tile.vy = ny - tile.y;
        tile.x = around(nx);
        tile.y = Math.max(4 + tile.h / 2, Math.min(camY + H - tile.h / 2 - 4, ny));
        energy += 1;
        continue;
      }
      const target = around(tile.home + drift);
      const gliding = tile.glide > 0;                // thrown: it keeps going, the water slows it gently
      const kx = reduceMotion ? 0.25 : gliding ? 0.0006 : 0.012, ky = reduceMotion ? 0.25 : 0.018;
      tile.vx += towards(tile.x, target) * kx;
      tile.vy += (tile.ty - tile.y) * ky;
      if (!reduceMotion && tile.fate !== 'secret') {
        tile.vy += Math.sin(t * 0.9 + tile.x * 0.01 + tile.phase) * 0.03;                   // swell
        if (tile.fate === 'picked' || tile.fate === 'unpicked') tile.vy += Math.sin(t * 1.3 + tile.phase) * 0.04; // bobbing
      }
      if (pointer && pointer.down && !held && !reduceMotion) {                              // stirring
        const dx = towards(pointer.x, tile.x), dy = tile.y - pointer.y, d2 = dx * dx + dy * dy;
        if (d2 < 90 * 90) { const f = (1 - Math.sqrt(d2) / 90) * 0.9; tile.vx += pointer.vx * f * 0.25; tile.vy += pointer.vy * f * 0.25; }
      }
      tile.vx *= reduceMotion ? 0.5 : gliding ? 0.994 : 0.9;
      tile.vy *= reduceMotion ? 0.5 : gliding ? 0.95 : 0.88;
      tile.x = around(tile.x + tile.vx);
      tile.y += tile.vy;
      if (gliding && Math.abs(tile.vx) < 0.4) tile.glide = 0;
      tile.y = Math.min(H - tile.h / 2 - 4, Math.max(surface + tile.h / 2 + 8, tile.y));
      energy += Math.abs(tile.vx) + Math.abs(tile.vy);
    }
    // Floating things nudge each other aside: tiles at the same depth ease apart along the
    // shallower overlap. Sorted by x and swept, so a big vault stays smooth.
    const byFate = new Map();
    for (const tile of list) if (tile.fate !== 'duplicate' && tile !== held && tile !== rope.hooked) (byFate.get(tile.fate) || byFate.set(tile.fate, []).get(tile.fate)).push(tile);
    for (const group of byFate.values()) {
      group.sort((a, b) => a.x - b.x);
      for (let pass = 0; pass < 2; pass++) {
        for (let i = 0; i < group.length; i++) {
          const a = group[i];
          for (let j = i + 1; j < group.length; j++) {
            const b = group[j];
            if (b.x - a.x > (a.w + b.w) / 2 + 8) break;
            const ox = (a.w + b.w) / 2 + 8 - Math.abs(b.x - a.x), oy = (a.h + b.h) / 2 + 8 - Math.abs(b.y - a.y);
            if (ox <= 0 || oy <= 0) continue;
            if (ox < oy) { const push = ox * 0.2 * Math.sign(b.x - a.x || 1); a.x = around(a.x - push); b.x = around(b.x + push); }
            else { const push = oy * 0.2 * Math.sign(b.y - a.y || 1); a.y -= push; b.y += push; }
          }
        }
      }
    }
    energy += stepRope();
    for (let i = bubbles.length - 1; i >= 0; i--) {
      const b = bubbles[i];
      b.y += b.vy; b.x += Math.sin(t * 4 + b.wobble) * 0.4; b.life -= 0.012;
      if (b.life <= 0 || b.y < 0) bubbles.splice(i, 1);
      energy += 1;
    }
    return energy;
  }

  // ---- the angler ----
  //
  // A fisherman sits on a dock at the surface. His line is a rope of point masses (Verlet
  // integration): each point keeps its own momentum, gravity pulls, the water drags, and a few
  // passes of distance constraints keep the points no further apart than one segment. Slack is
  // allowed, stiffness is not, so it hangs and swings like real line. The ball at the end is
  // heavier, inks a trail as it moves, and knocks tiles aside. Hold the ball, carry it onto a
  // paragraph and let go: it bites, he reels it in, and a paragraph landed at the surface is pinned. Scroll
  // down and you sink with the ball into water that never ends; the line pays out to follow.

  const ROPE = 28;
  const rope = { pts: [], len: 0, held: false, hooked: null, reeling: false, trail: [], wasWet: true, frame: 0,
                 aim: null, grab: null, tug: 0 };   // aim: what would bite if you let go now; tug: the strike, before reeling

  const ANGLER = [
    '......hhhh......',
    '.....hhhhhh.....',
    '.....bbbbbb.....',
    '..hhhhhhhhhhhh..',
    '.....sssss......',
    '....eSsssss.....',
    '.....ssss.......',
    '....cccccc......',
    '..ssccccccccC...',
    '...cccccccccC...',
    '....cccccccC....',
    '..pppppppppp....',
    '..pppppppppP....',
    '..pp............',
    '..pP............',
    '.kkk............'];
  const REELING = '...scccccccccC..';           // his arm, wound back, every other beat while reeling
  const INK = { h: '#e8bd62', b: '#8a3f22', s: '#f1c295', S: '#e2a877', e: '#2b1d14', c: '#4f93d8', C: '#3a72b0',
                p: '#6d4b33', P: '#553a27', k: '#3a2a20' };

  const S = 4;                                    // his pixels are a little bigger than the water's
  function seat() {                               // where he sits: right-hand side, on the dock
    const surface = H * SURFACE;
    const x = Math.round(W - 190), y = Math.round(surface - 13 * S - 4);
    const hand = [x + 2 * S, y + 8 * S];
    const end = rope.pts.length ? rope.pts[rope.pts.length - 1] : null;
    // The rod bends a little towards a heavy or held line.
    const pull = end && (rope.held || rope.reeling || rope.hooked) ? Math.max(-12, Math.min(12, (end.x - hand[0]) * 0.03)) : 0;
    const tip = [hand[0] - 78 + pull, hand[1] - 62 + Math.abs(pull) * 0.6];
    return { x, y, hand, tip, dock: y + 13 * S };
  }

  function stepRope() {
    const s = seat(), surface = H * SURFACE;
    const [tx, ty] = s.tip;
    const rest = surface + 30 - ty;               // at rest the ball floats just under the surface, like a bobber
    if (!rope.pts.length) {
      rope.len = rest;
      for (let i = 0; i < ROPE; i++) rope.pts.push({ x: tx, y: ty + (rest * i) / (ROPE - 1), px: tx, py: ty + (rest * i) / (ROPE - 1) });
    }
    if (rope.reeling) {
      if (rope.tug > 0) rope.tug--;                                     // the strike: the line dips before he reels
      else rope.len = Math.max(20, rope.len - Math.max(2.5, rope.len * 0.035));   // fast when long, gentle near the end
    }
    else if (!rope.held) {
      const want = Math.max(rest, camY > 4 ? camY + H * 0.55 - ty : 0);       // dive, and the line follows
      rope.len += (want - rope.len) * 0.06;
    }
    const seg = rope.len / (ROPE - 1);
    const first = rope.pts[0], end = rope.pts[ROPE - 1];
    first.x = first.px = tx;
    first.y = first.py = ty;
    for (let i = 1; i < ROPE; i++) {
      const p = rope.pts[i], wet = p.y > surface;
      const damp = reduceMotion ? 0.6 : wet ? 0.965 : 0.995;
      const vx = (p.x - p.px) * damp, vy = (p.y - p.py) * damp;
      p.px = p.x;
      p.py = p.y;
      p.x += vx + (wet && !reduceMotion ? Math.sin(t * 0.8 + p.y * 0.012 + i) * 0.015 : 0);
      p.y += vy + (wet ? 0.1 : 0.42) * (i === ROPE - 1 ? 2.2 : 1) + (i === ROPE - 1 && rope.tug > 0 ? 1.2 : 0);
    }
    if (rope.held && pointer) {
      end.x = pointer.x;
      end.y = pointer.y;
      const reach = Math.hypot(end.x - tx, end.y - ty);
      rope.len = Math.max(reach * 1.02, rope.len + (reach * 1.06 - rope.len) * 0.25);   // the reel pays out and takes up slack
    }
    for (let pass = 0; pass < 16; pass++) {
      for (let i = 0; i < ROPE - 1; i++) {
        const a = rope.pts[i], b = rope.pts[i + 1];
        const dx = b.x - a.x, dy = b.y - a.y, d = Math.hypot(dx, dy) || 1;
        if (d <= seg) continue;                   // line goes slack; it never pushes
        const aFixed = i === 0, bFixed = rope.held && i + 1 === ROPE - 1;
        if (aFixed && bFixed) continue;
        const wa = aFixed ? 0 : bFixed ? 1 : 0.5, k = (d - seg) / d;
        a.x += dx * k * wa; a.y += dy * k * wa;
        b.x -= dx * k * (1 - wa); b.y -= dy * k * (1 - wa);
      }
    }
    // Diving: the ball sinks with you, so it is always there to play with however deep you go.
    if (!rope.held && !rope.reeling && camY > 4) {
      const target = camY + H * 0.55;
      if (end.y < target - 10) { end.y += (target - end.y) * 0.06; end.py = end.y - 1; }
    }
    // The ball meets the paragraphs: a swinging ball knocks them aside.
    const bvx = end.x - end.px, bvy = end.y - end.py, speed = Math.hypot(bvx, bvy);
    // Only a free-swinging ball knocks; one you are carrying never shoves away the paragraph you aim at.
    if (!rope.held && !rope.reeling) for (const tile of tiles.values()) {
      if (tile === held || tile === rope.hooked || tile.fate === 'duplicate' || tile.alpha <= 0) continue;
      const dx = towards(end.x, tile.x), dy = tile.y - end.y;
      if (Math.abs(dx) > tile.w / 2 + PX * 3 || Math.abs(dy) > tile.h / 2 + PX * 3) continue;
      if (speed > 0.8) { tile.vx += bvx * 0.35; tile.vy += bvy * 0.35; if (Math.abs(bvx) > 2) tile.glide = 1; }
    }
    // What would bite if you let go now. The same answer decides the catch, so what you see is what you get.
    const carried = rope.held && rope.grab && Math.hypot(end.x - rope.grab.x, end.y - rope.grab.y) > 14;
    rope.aim = carried ? bite(end.x, end.y) : null;
    // Ink: the ball leaves a fading trail wherever it moves fast.
    if (speed > 0.9 && !reduceMotion) rope.trail.push({ x: end.x, y: end.y, life: 1 });
    for (let i = rope.trail.length - 1; i >= 0; i--) if ((rope.trail[i].life -= 0.006) <= 0) rope.trail.splice(i, 1);
    if (rope.trail.length > 600) rope.trail.splice(0, rope.trail.length - 600);
    // A splash where the ball goes back in.
    const wet = end.y > surface;
    if (wet && !rope.wasWet && bvy > 1.5 && !reduceMotion) {
      for (let i = 0; i < 7; i++) bubbles.push({ x: end.x + (Math.random() - 0.5) * 20, y: surface + 4, vy: -0.3 - Math.random(), wobble: Math.random() * 6.28, life: 0.8, r: 1 });
    }
    rope.wasWet = wet;
    // Reeled in: whatever is on the hook has been brought to the surface.
    if (rope.reeling && (end.y < surface - 6 || rope.len <= 20)) {
      const fish = rope.hooked;
      rope.reeling = false;
      rope.hooked = null;
      if (fish) {
        fish.glide = 1;
        fish.vx = -3;
        fish.vy = -4;                               // a little leap as it comes out of the water
        burst(fish);
        if (fish.info.mark !== 'pin') attempt(async () => { await mark(fish.doc, fish.paragraph, 'pin'); say('Landed and pinned: ' + fish.info.text.slice(0, 48).trim() + '…'); });
      }
    }
    rope.frame++;
    return speed + (rope.reeling ? 1 : 0);
  }

  /** The hookable tile nearest the ball, within a forgiving reach: paragraphs drift while you aim. */
  function bite(x, y) {
    let best = null, bestGap = PX * 8;
    for (const tile of tiles.values()) {
      if (!hookable(tile) || tile.alpha <= 0) continue;
      const gx = Math.max(0, Math.abs(towards(x, tile.x)) - tile.w / 2), gy = Math.max(0, Math.abs(y - tile.y) - tile.h / 2);
      const gap = Math.hypot(gx, gy);
      if (gap <= bestGap) { best = tile; bestGap = gap; }
    }
    return best;
  }

  function hookable(tile) {
    const f = tile.info.fate;
    return f !== 'empty' && f !== 'duplicate' && f !== 'secret' && tile.info.mark !== 'pin';
  }

  function nearBall(x, y) {
    if (!rope.pts.length) return false;
    const end = rope.pts[ROPE - 1];
    return Math.hypot(end.x - x, end.y - y) < 26;   // generous: the ball is moving when you reach for it
  }

  function drawAngler() {
    const s = seat(), surface = H * SURFACE;
    // The dock: planks from his seat to the edge, posts down into the water.
    ctx.fillStyle = '#9a6a3a';
    ctx.fillRect(s.x + 3 * S, s.dock, W - s.x, S * 2);
    ctx.fillStyle = '#6e4724';
    ctx.fillRect(s.x + 3 * S, s.dock + S * 2, W - s.x, S);
    for (let x = s.x + 6 * S; x < W; x += S * 12) ctx.fillRect(x, s.dock + S * 3, S * 2, Math.round(surface + 26 - s.dock));
    // The rod: a pixel line from his hands to the tip.
    const [hx, hy] = s.hand, [tx, ty] = s.tip, steps = Math.ceil(Math.hypot(tx - hx, ty - hy) / PX);
    for (let i = 0; i <= steps; i++) {
      ctx.fillStyle = i < steps * 0.25 ? '#5b3a1e' : '#a87a45';
      ctx.fillRect(snap(hx + ((tx - hx) * i) / steps), snap(hy + ((ty - hy) * i) / steps), PX, PX);
    }
    // Him.
    const reel = rope.reeling && Math.floor(rope.frame / 6) % 2 === 0;
    const breathe = !reduceMotion && Math.sin(t * 1.7) > 0.6 ? S : 0;
    ANGLER.forEach((row, r) => {
      const line = r === 8 && reel ? REELING : row;
      for (let c = 0; c < line.length; c++) {
        const colour = INK[line[c]];
        if (!colour) continue;
        ctx.fillStyle = colour;
        ctx.fillRect(s.x + c * S, s.y + r * S + (r < 11 ? breathe : 0), S, S);
      }
    });
  }

  function drawLine() {
    if (!rope.pts.length) return;
    for (const d of rope.trail) {                 // the ink trail, fading
      ctx.fillStyle = `rgba(${C.line},${(d.life * 0.55).toFixed(3)})`;
      ctx.fillRect(snap(d.x), snap(d.y), PX, PX);
    }
    ctx.strokeStyle = `rgba(${C.ink},0.55)`;
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(rope.pts[0].x, rope.pts[0].y);
    for (let i = 1; i < ROPE; i++) ctx.lineTo(rope.pts[i].x, rope.pts[i].y);
    ctx.stroke();
    const end = rope.pts[ROPE - 1];
    const cx = snap(end.x), cy = snap(end.y);
    ctx.fillStyle = C.blue;                       // the ball: a pixel disc of ink
    for (let dy = -3; dy <= 3; dy++) {
      const half = [1, 2, 3, 3, 3, 2, 1][dy + 3];
      ctx.fillRect(cx - half * PX, cy + dy * PX, (half * 2 + 1) * PX, PX);
    }
    ctx.fillStyle = 'rgba(255,255,255,0.8)';
    ctx.fillRect(cx - PX, cy - 2 * PX, PX, PX);
    if (rope.held || rope.hooked) { ctx.fillStyle = C.blue; outline(cx - 5 * PX, cy - 5 * PX, 11 * PX, 11 * PX); }
    if (rope.held && rope.aim && rope.aim.boxes) {   // the paragraph that will bite, and how to make it
      for (const [l, tp, w, h] of rope.aim.boxes) dashed([l - PX * 3, tp - PX * 3, w + PX * 6, h + PX * 6], C.blue);
      ctx.font = TILE_FONT;
      ctx.fillStyle = C.blue;
      const hint = 'let go to hook', wide = ctx.measureText(hint).width;
      ctx.fillText(hint, cx + 7 * PX + wide > W - 8 ? cx - 7 * PX - wide : cx + 7 * PX, cy - 4 * PX);
    }
  }

  // ---- drawing ----

  function outline(left, top, w, h) {
    ctx.fillRect(left, top, w, PX); ctx.fillRect(left, top + h - PX, w, PX);
    ctx.fillRect(left, top, PX, h); ctx.fillRect(left + w - PX, top, PX, h);
  }

  function dashed(box, colour) {
    ctx.fillStyle = colour;
    const [l, tp, w, h] = box;
    for (let x = l; x < l + w; x += PX * 2) { ctx.fillRect(x, tp, PX, PX); ctx.fillRect(x, tp + h - PX, PX, PX); }
    for (let y = tp; y < tp + h; y += PX * 2) { ctx.fillRect(l, y, PX, PX); ctx.fillRect(l + w - PX, y, PX, PX); }
  }

  function drawTile(tile, cx) {
    const { w, h } = tile;
    const left = snap(cx - w / 2), top = snap(tile.y - h / 2);
    const box = [left, top, w, h];
    const rect = (fill, edge) => { ctx.fillStyle = fill; ctx.fillRect(left, top, w, h); if (edge) { ctx.fillStyle = edge; outline(left, top, w, h); } };
    const ink = (a) => `rgba(${C.ink},${a})`;
    let text = ink(0.85);
    switch (tile.fate) {
      case 'picked': rect(mix(tile.colour, C.paper, C.tint), C.edge); break;
      case 'unpicked': rect(mix(tile.colour, C.paper, 0.82), mix(tile.colour, C.paper, 0.3)); text = ink(0.6); break;
      case 'repeated': rect(`rgba(${C.sunk},0.5)`, `rgba(${C.ink},0.25)`); text = ink(0.35); break;
      case 'off-topic': rect(`rgba(${C.sunk},0.75)`, null); text = ink(0.32); break;
      case 'dropped': rect(`rgba(${C.sunk},0.25)`, null); dashed(box, C.warn); text = C.warn; break;
      case 'secret': rect(C.seal, C.sealEdge); text = C.sealEdge; break;
      case 'duplicate': rect('rgba(76,179,234,0.2)', 'rgba(76,179,234,0.6)'); text = ink(0.2); break;
      default: ctx.fillStyle = `rgba(${C.sunk},0.9)`; ctx.fillRect(left, top, Math.max(PX * 2, w / 3), Math.max(PX * 2, h / 3)); text = null;
    }
    if (tile.fate === 'picked') {                    // its file's colour as a band along the top edge
      ctx.fillStyle = tile.colour;
      ctx.fillRect(left + PX, top + PX, w - PX * 2, PX * 2);
    }
    if (text) {                                      // the start of the paragraph itself
      if (!tile.lines) tile.lines = wrap(tile);
      ctx.fillStyle = text;
      ctx.font = TILE_FONT;
      tile.lines.forEach((line, i) => ctx.fillText(line, left + PX * 3, top + PX * 3 + 11 + i * 15 + (tile.fate === 'picked' ? PX : 0)));
    }
    ctx.fillStyle = C.blue;
    if (tile.info.mark === 'pin') ctx.fillRect(left + w - PX * 4, top - PX, PX * 4, PX * 4);       // pinned: a blue corner
    if (tile.info.changed) ctx.fillRect(left - PX, top + PX * 2, PX, h - PX * 4);                  // edited: a blue edge
    if (tile === hovered || tile === pinned || tile === held) outline(left - PX * 2, top - PX * 2, w + PX * 4, h + PX * 4);
    return box;
  }


  // ---- the deep ----
  //
  // Below the pool the water changes as you sink, the way the sea does. Depth is 8 pool pixels
  // a metre. Everything here is drawn from seeded positions, so it is the same water every time
  // you come back, and only what is on screen is drawn.
  const BIOMES = [
    { name: 'kelp forest', from: 0 },          // from the bottom of the pool
    { name: 'twilight zone', from: 250 },
    { name: 'midnight zone', from: 700 },
    { name: 'hadal zone', from: 1500 }];
  const metres = (y) => (y - H * SURFACE) / 8;
  const atMetres = (m) => H * SURFACE + m * 8;
  function biomeAt(y) {
    if (y < H) return null;
    let b = BIOMES[0];
    for (const z of BIOMES) if (metres(y) >= z.from) b = z;
    return b;
  }
  function band(name) {                        // [top, bottom) in world y, bottom = Infinity for the last
    const i = BIOMES.findIndex((z) => z.name === name);
    const top = i === 0 ? H : atMetres(BIOMES[i].from);
    return [top, i + 1 < BIOMES.length ? atMetres(BIOMES[i + 1].from) : Infinity];
  }
  const live = (y) => !reduceMotion ? y : 0;

  function drawKelp(top, bottom) {
    const ROW = 460, y0 = Math.max(top, camY - ROW), y1 = Math.min(bottom, camY + H + ROW);
    const cast = ctx.createLinearGradient(0, top, 0, bottom);         // a green cast that fades out with the forest
    cast.addColorStop(0, 'rgba(40,130,80,0.06)');
    cast.addColorStop(0.7, 'rgba(40,130,80,0.05)');
    cast.addColorStop(1, 'rgba(40,130,80,0)');
    ctx.fillStyle = cast;
    ctx.fillRect(0, Math.max(top, camY), W, Math.min(bottom, camY + H) - Math.max(top, camY));
    for (let row = Math.floor((y0 - top) / ROW); top + row * ROW < y1; row++) {
      const root = top + (row + 1) * ROW;                              // each strand grows up from here
      if (root > bottom) break;                                        // the forest ends; nothing floats rootless
      for (let i = 0; i < 11; i++) {
        const seed = seeded(row + 11, i + 3), len = 220 + seeded(i, row + 5) * 300;
        const baseX = around(seed * W + row * 131);
        const segs = Math.floor(len / (PX * 2)), phase = seed * 6.28;
        const shade = 0.45 + seeded(row, i) * 0.35;
        for (let k = 0; k < segs; k++) {
          const y = root - k * PX * 2;
          if (y < camY - 8 || y > camY + H + 8 || y < top) continue;
          const sway = Math.sin(live(t) * 0.7 + k * 0.12 + phase) * (k / segs) * 18 + (k / segs) * 10;  // leans with the current
          const x = snap(around(baseX + sway));
          ctx.fillStyle = `rgba(52,128,72,${shade})`;
          ctx.fillRect(x, snap(y), k < segs * 0.55 ? PX * 2 : PX, PX * 2);   // thicker at the holdfast
          if (k % 5 === 2 && k > 3) {                                   // a blade, alternating sides
            const side = (k / 5) % 2 < 1 ? 1 : -1;
            ctx.fillStyle = `rgba(86,160,80,${shade * 0.9})`;
            for (let b = 1; b <= 3; b++) ctx.fillRect(snap(around(x + side * b * PX)), snap(y - b * PX * 0.5), PX, PX);
          }
        }
      }
    }
  }

  function drawSchools(top, bottom) {           // little silver fish, turning together
    const ROW = 700;
    for (let row = Math.max(0, Math.floor((camY - top) / ROW) - 1); top + row * ROW < Math.min(bottom, camY + H + ROW); row++) {
      const seed = seeded(row + 33, 4), dir = seed > 0.5 ? 1 : -1;
      const cx = seed * W + live(t) * 22 * dir, cy = top + row * ROW + 120 + seeded(row, 9) * (ROW - 240) + Math.sin(live(t) * 0.5 + seed * 6) * 30;
      if (cy < top || cy > bottom || cy < camY - 60 || cy > camY + H + 60) continue;
      for (let f = 0; f < 14; f++) {
        const ox = (seeded(f, row) - 0.5) * 70 + Math.sin(live(t) * 1.1 + f) * 6, oy = (seeded(row, f) - 0.5) * 36 + Math.cos(live(t) * 0.9 + f) * 4;
        const x = snap(around(cx + ox)), y = snap(cy + oy);
        ctx.fillStyle = 'rgba(225,235,245,0.75)';
        ctx.fillRect(x, y, PX * 2, PX);
        ctx.fillStyle = 'rgba(160,180,200,0.6)';
        ctx.fillRect(snap(around(x - dir * PX)), y, PX, PX);         // tail
      }
    }
  }

  function drawJellies(top, bottom) {
    const ROW = 520;
    // Marine snow: specks of everything above, falling forever.
    ctx.fillStyle = 'rgba(235,240,255,0.22)';
    for (let screen = Math.floor(camY / H); screen <= Math.floor((camY + H) / H); screen++) {
      for (let i = 0; i < 50; i++) {
        const y = screen * H + ((seeded(i, screen + 40) * H + live(t) * (6 + seeded(screen, i) * 6)) % H);
        if (y < top || y >= bottom) continue;
        ctx.fillRect(snap(around(seeded(screen + 9, i) * W + Math.sin(live(t) * 0.4 + i) * 6)), snap(y), PX, PX);
      }
    }
    for (let row = Math.max(0, Math.floor((camY - top) / ROW) - 1); top + row * ROW < Math.min(bottom, camY + H + ROW); row++) {
      for (let i = 0; i < 4; i++) {
        const seed = seeded(row + 70, i + 1), phase = seed * 6.28;
        const pulse = (Math.sin(live(t) * 1.6 + phase) + 1) / 2;       // the bell squeezes and relaxes
        const x = snap(around(seed * W + live(t) * 4 * (seed - 0.5) + row * 211));
        const y = snap(top + row * ROW + 80 + seeded(i, row) * (ROW - 160) - pulse * 10);
        if (y < top || y > bottom || y < camY - 60 || y > camY + H + 20) continue;
        const pink = `rgba(255,${130 + Math.round(seed * 60)},200,0.55)`;
        ctx.fillStyle = pink;
        [3, 5, 7, 7].forEach((w, r) => { const half = Math.floor((w - (r > 1 ? Math.round(pulse * 2) : 0)) / 2); ctx.fillRect(x - half * PX, y + r * PX, (half * 2 + 1) * PX, PX); });
        ctx.fillStyle = 'rgba(255,200,230,0.4)';
        for (let tnt = -2; tnt <= 2; tnt += 2) for (let k = 0; k < 7; k++)
          ctx.fillRect(snap(x + tnt * PX + Math.sin(live(t) * 2 + k * 0.7 + tnt) * PX), y + (4 + k) * PX, PX, PX);
      }
    }
  }

  function drawMidnight(top, bottom, hadal) {
    // Bioluminescence: points that light up and fade, never all at once.
    for (let screen = Math.floor(camY / H); screen <= Math.floor((camY + H) / H); screen++) {
      for (let i = 0; i < (hadal ? 40 : 70); i++) {
        const y = screen * H + seeded(i, screen + 300) * H;
        if (y < top || y >= bottom) continue;
        const glow = Math.pow(Math.max(0, Math.sin(live(t) * 1.3 + seeded(screen, i + 7) * 40)), 3);
        if (glow < 0.05) continue;
        ctx.fillStyle = `rgba(110,255,225,${(0.85 * glow).toFixed(3)})`;
        const big = seeded(i, screen + 77) > 0.8 ? PX * 2 : PX;          // a few brighter ones
        ctx.fillRect(snap(around(seeded(screen + 5, i) * W + drift * 0.2)), snap(y), big, big);
      }
    }
    const ROW = hadal ? 900 : 800;
    for (let row = Math.max(0, Math.floor((camY - top) / ROW) - 1); top + row * ROW < Math.min(bottom, camY + H + ROW); row++) {
      const seed = seeded(row + (hadal ? 900 : 500), 2), y = snap(top + row * ROW + 120 + seed * (ROW - 240));
      if (y < top || y > bottom || y < camY - 80 || y > camY + H + 80) continue;
      if (!hadal) {                                                    // an anglerfish, fishing back
        const dir = seed > 0.5 ? 1 : -1, x = around(seed * W + live(t) * 12 * dir), fx = (c) => snap(around(x + c * PX * dir));
        const body = ['..oooo...', '.oooooo..', 'oooeoooo.', 'oooooooot', '.oooooo..', '..oooo...'];
        ctx.fillStyle = 'rgba(58,70,92,0.95)';
        body.forEach((r, ri) => { for (let c = 0; c < r.length; c++) if (r[c] !== '.') ctx.fillRect(fx(c), y + ri * PX, PX, PX); });
        ctx.fillStyle = 'rgba(255,255,255,0.8)';
        ctx.fillRect(fx(3), y + 2 * PX, PX, PX);                       // its eye
        ctx.fillStyle = 'rgba(120,130,150,0.9)';
        for (let k = 0; k < 4; k++) ctx.fillRect(fx(5 + Math.min(k, 2)), y - (k + 1) * PX, PX, PX);   // the rod on its head
        const lure = 0.6 + 0.4 * Math.sin(live(t) * 3 + seed * 9);
        ctx.fillStyle = `rgba(240,255,140,${lure.toFixed(3)})`;
        ctx.fillRect(fx(8), y - 5 * PX, PX * 2, PX * 2);
        ctx.fillStyle = `rgba(240,255,140,${(lure * 0.25).toFixed(3)})`;
        ctx.fillRect(fx(7), y - 6 * PX, PX * 4, PX * 4);
      } else {                                                         // a siphonophore: a long chain of lights
        const baseX = seed * W;
        for (let k = 0; k < 30; k++) {
          const gx = around(baseX + k * PX * 2 + Math.sin(live(t) * 0.35 + k * 0.3) * 12 + live(t) * 3);
          const gy = y + Math.sin(live(t) * 0.4 + k * 0.22) * 26;
          const on = (Math.sin(live(t) * 2 - k * 0.5) + 1) / 2;
          ctx.fillStyle = `rgba(160,190,255,${(0.25 + on * 0.6).toFixed(3)})`;
          ctx.fillRect(snap(gx), snap(gy), PX, PX);
        }
      }
    }
  }

  function drawDeep() {
    if (camY + H <= H) return;                                         // still in the pool
    for (const z of BIOMES) {
      const [top, bottom] = band(z.name);
      if (bottom < camY || top > camY + H) continue;
      if (z.name === 'kelp forest') { drawKelp(top, bottom); drawSchools(top, bottom); }
      else if (z.name === 'twilight zone') drawJellies(top, bottom);
      else drawMidnight(top, bottom, z.name === 'hadal zone');
      // Where a zone begins, say so, quietly.
      if (top >= camY - 20 && top <= camY + H) {
        ctx.fillStyle = C.label;
        ctx.font = TILE_FONT;
        const label = `${z.name} · ${Math.round(metres(top))} m`;
        ctx.fillText(label, snap(W / 2 - ctx.measureText(label).width / 2), snap(top + 26));
      }
    }
  }

  function draw() {
    ctx.setTransform(dpr, 0, 0, dpr, 0, -camY * dpr);           // world coordinates from here on
    const surface = H * SURFACE, deepest = H + 3200;
    // The water: lighter at the top, darker as it goes, and darker still forever below.
    const g = ctx.createLinearGradient(0, 0, 0, deepest);
    g.addColorStop(0, C.top);
    g.addColorStop((H * 0.6) / deepest, C.mid);
    g.addColorStop(H / deepest, C.deep);
    g.addColorStop(1, C.abyss);
    ctx.fillStyle = g;
    ctx.fillRect(0, camY, W, H);
    // Plankton: specks carried by the same current, a fresh field on every screen of depth.
    ctx.fillStyle = `rgba(${C.line},0.14)`;
    for (let screen = Math.floor(camY / H); screen <= Math.floor((camY + H) / H); screen++) {
      for (const p of plankton) {
        const x = around(p.x * W + drift * (0.6 + p.s * 0.8) + screen * 97);
        const y = p.y * H + screen * H + (reduceMotion ? 0 : Math.sin(t * 0.5 + p.s * 9) * 4);
        ctx.fillRect(snap(x), snap(y), PX, PX);
      }
    }
    drawDeep();
    // Depth marks below the pool: every 50 metres, for as long as you keep going.
    if (camY + H > H) {
      ctx.fillStyle = C.label;
      ctx.font = TILE_FONT;
      const metre = 8, first = Math.ceil(Math.max(H, camY) / (metre * 50)) * metre * 50;
      for (let y = first; y < camY + H; y += metre * 50) ctx.fillText(`${Math.round((y - surface) / metre)} m`, 14, y);
    }
    // The surface: a pixel wave travelling with the current. Above it is what you share.
    ctx.fillStyle = `rgba(${C.line},0.45)`;
    for (let x = 0; x < W; x += PX) ctx.fillRect(x, snap(surface + Math.sin((x - drift) * 0.03 + (reduceMotion ? 0 : t * 1.4)) * 3), PX, PX);

    // While you hold a tile, show where it can go.
    if (held) {
      const inPin = held.y < surface + 18, band = DEPTH.dropped * H, inDrop = Math.abs(held.y - band) < H * 0.05;
      ctx.fillStyle = `rgba(${C.line},${inPin ? 0.16 : 0.07})`;
      ctx.fillRect(0, 0, W, snap(surface + 18));
      ctx.fillStyle = inDrop ? 'rgba(240,136,90,0.16)' : 'rgba(240,136,90,0.07)';
      ctx.fillRect(0, snap(band - H * 0.05), W, snap(H * 0.1));
      ctx.font = TILE_FONT;
      ctx.fillStyle = C.blue;
      ctx.fillText(held.info.mark === 'pin' ? 'let go here to keep it pinned' : 'let go here to pin it', W / 2 - 80, 18);
      ctx.fillStyle = C.warn;
      ctx.fillText(held.fate === 'dropped' ? 'let go elsewhere to put it back' : 'let go here to leave it out', W / 2 - 80, band + 4);
    }

    const order = { empty: 0, secret: 1, dropped: 2, 'off-topic': 3, repeated: 4, duplicate: 5, unpicked: 6, picked: 7 };
    const top = (x) => x === held || x === rope.hooked;      // what you are holding or reeling is drawn on top
    const drawn = [...tiles.values()].sort((a, b) => top(a) - top(b) || (order[a.fate] ?? 0) - (order[b.fate] ?? 0));
    for (const tile of drawn) {
      if (tile.alpha <= 0) continue;
      ctx.globalAlpha = tile.alpha;
      tile.boxes = [drawTile(tile, tile.x)];
      // Near an edge a tile is half here and half round the other side: draw both halves.
      if (tile.x - tile.w / 2 < 0) tile.boxes.push(drawTile(tile, tile.x + W));
      if (tile.x + tile.w / 2 > W) tile.boxes.push(drawTile(tile, tile.x - W));
    }
    ctx.globalAlpha = 1;
    ctx.fillStyle = 'rgba(76,179,234,0.9)';
    for (const b of bubbles) {
      ctx.globalAlpha = Math.max(0, b.life);
      const s = (b.r + 1) * PX;
      outline(snap(b.x), snap(b.y), s, s);
    }
    ctx.globalAlpha = 1;
    drawLine();
    drawAngler();
    // Depth marks on the left edge, quiet, on top of whatever drifts past.
    ctx.fillStyle = C.label;
    ctx.font = TILE_FONT;
    const marks = [['picked', 'picked'], ['did not fit', 'unpicked'], ['said before', 'repeated'], ['off-topic', 'off-topic'], ['left out', 'dropped'], ['held back', 'secret']];
    for (const [label, fate] of marks) ctx.fillText(label, 14, DEPTH[fate] * H + 4);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    if (camY > 8) {                               // how deep you are, and the way back
      ctx.fillStyle = C.label;
      ctx.font = TILE_FONT;
      const here = biomeAt(camY + H * 0.5);
      const label = `${here ? here.name + ' \u00b7 ' : ''}${Math.round((camY + H * 0.5 - surface) / 8)} m down \u00b7 scroll up to surface`;
      ctx.fillText(label, W - ctx.measureText(label).width - 16, H - 16);
    }
  }

  // Physics runs at a fixed 60 steps a second whatever the display does, so a 120 Hz screen
  // feels the same as a 60 Hz one: same swing, same reel speed, same drift.
  const STEP = 1000 / 60;
  let last = 0, acc = 0;
  function frame(now) {
    if (!last) last = now;
    acc += Math.min(100, now - last);
    last = now;
    let energy = 1, steps = 0;
    while (acc >= STEP && steps < 6) { energy = step(); acc -= STEP; steps++; }
    draw();
    // The current never stops; with reduced motion, rest once everything has settled.
    if (!document.hidden && (!reduceMotion || energy > 0.5)) requestAnimationFrame(frame);
    else running = false;
  }

  function wake() {
    if (running || !W) return;
    running = true;
    last = 0;
    acc = STEP;                                     // take one step straight away
    requestAnimationFrame(frame);
  }

  // ---- your hands ----

  function hit(x, y) {
    let found = null;
    for (const tile of tiles.values()) {
      if (!tile.boxes || tile.fate === 'duplicate' || tile.alpha <= 0) continue;
      for (const [l, tp, w, h] of tile.boxes) if (x >= l - 3 && x <= l + w + 3 && y >= tp - 3 && y <= tp + h + 3) found = tile;
    }
    return found;
  }

  // Where a thrown tile lands decides what you asked for. The engine then decides what happens.
  function landed(tile) {
    const surface = H * SURFACE, p = tile.info;
    if (p.fate === 'empty' || p.fate === 'duplicate') return;
    let state = null;
    if (tile.y < surface + 18) state = p.fate === 'secret' || p.mark === 'pin' ? null : 'pin';
    else if (Math.abs(tile.y - DEPTH.dropped * H) < H * 0.05) state = p.fate === 'dropped' ? null : 'drop';
    else if (p.mark) state = 'none';
    if (state) attempt(() => mark(tile.doc, tile.paragraph, state));
  }

  function showPeek(tile, x, y) {
    const p = tile.info;
    peek.replaceChildren();
    const meta = el('p', 'meta');
    meta.append(`${shortName(tile.doc)} · ¶${tile.paragraph + 1} · `, el('span', 'fate', FATE[p.fate](p)));
    const note = fateNote(p);
    if (note) meta.append(' · ' + note);
    for (const tg of tags(p)) meta.append(' ', tg);
    const text = el('p', 'text', p.text.length > 320 ? p.text.slice(0, 320) + '…' : p.text);
    peek.append(meta, text);
    if (tile === pinned && p.fate !== 'duplicate' && p.fate !== 'empty') {
      const tools = el('p', 'tools');
      const doc = tile.doc, para = tile.paragraph;
      if (p.mark === 'pin') tools.append(button('Unpin', 'Let Compile decide again', () => mark(doc, para, 'none')));
      else if (p.fate !== 'secret') tools.append(button('Pin', 'Always include this paragraph', () => mark(doc, para, 'pin')));
      if (p.mark === 'drop' || p.fate === 'dropped') tools.append(button('Put back', 'Let Compile decide again', () => mark(doc, para, 'none')));
      else tools.append(button('Leave out', 'Never include this paragraph', () => mark(doc, para, 'drop'), 'link quiet'));
      tools.append(button('Edit', 'Change the wording in the sandbox', async () => {
        text.hidden = true;
        tools.hidden = true;
        openEditor(peek, doc, para, p.text, () => { text.hidden = false; tools.hidden = false; });
      }));
      peek.append(tools);
    }
    peek.hidden = false;
    const box = canvas.getBoundingClientRect(), pane = canvas.parentElement.getBoundingClientRect();
    const left = Math.min(box.left - pane.left + x + 16, pane.width - 316);
    const top = Math.min(box.top - pane.top + (y - camY) + 16, pane.height - peek.offsetHeight - 12);
    peek.style.left = Math.max(8, left) + 'px';
    peek.style.top = Math.max(8, top) + 'px';
  }

  function pin(tile) {
    pinned = tile;
    peek.classList.add('pinned');
    showPeek(tile, tile.x, tile.y);
    document.querySelectorAll('.para-item.focus').forEach((n) => n.classList.remove('focus'));
    const row = document.querySelector(`.para-item[data-key="${tile.key}"]`);
    if (row) row.classList.add('focus');
  }

  function unpin() {
    pinned = null;
    peek.classList.remove('pinned');
    peek.hidden = true;
    document.querySelectorAll('.para-item.focus').forEach((n) => n.classList.remove('focus'));
  }

  const local = (event) => { const r = canvas.getBoundingClientRect(); return [event.clientX - r.left, event.clientY - r.top + camY]; };
  canvas.addEventListener('pointermove', (event) => {
    const [x, y] = local(event);
    if (pointer) { pointer.vx = x - pointer.x; pointer.vy = y - pointer.y; pointer.x = x; pointer.y = y; }
    else pointer = { x, y, vx: 0, vy: 0, down: false };
    if (pointer.down) {
      if (pointer.candidate && !held && Math.hypot(x - pointer.startX, y - pointer.startY) >= 4) {     // a drag: pick it up
        held = pointer.candidate;
        held.grabX = pointer.startX - held.x;
        held.grabY = pointer.startY - held.y;
        if (Math.abs(held.grabX) > W / 2) held.grabX -= Math.sign(held.grabX) * W;      // grabbed by its far half
        canvas.classList.add('holding');
        peek.hidden = true;
      }
      wake();
      return;
    }
    hovered = hit(x, y);
    canvas.classList.toggle('over-tile', !!hovered || nearBall(x, y));
    if (!pinned) { if (hovered) showPeek(hovered, x, y); else peek.hidden = true; }
    wake();
  });
  canvas.addEventListener('pointerdown', (event) => {
    const [x, y] = local(event);
    const ball = nearBall(x, y);
    pointer = { x, y, vx: 0, vy: 0, down: true, startX: x, startY: y, candidate: ball ? null : hit(x, y) };
    if (ball && !rope.reeling) { rope.held = true; rope.grab = { x, y }; canvas.classList.add('holding'); peek.hidden = true; }
    canvas.setPointerCapture(event.pointerId);
  });
  canvas.addEventListener('pointerup', (event) => {
    const [x, y] = local(event);
    if (!pointer) return;
    const wasClick = !held && !rope.held && Math.hypot(x - pointer.startX, y - pointer.startY) < 4;
    pointer.down = false;
    if (rope.held) {                                  // let go of the line: reel in whatever is on it
      rope.held = false;
      canvas.classList.remove('holding');
      const end = rope.pts[ROPE - 1];
      const fish = rope.aim;                          // exactly the paragraph that was outlined
      rope.aim = null;
      rope.grab = null;
      if (fish && hookable(fish)) {
        rope.hooked = fish;
        rope.reeling = true;
        rope.tug = reduceMotion ? 0 : 10;
        camTarget = 0;                                // bring the catch up where you can see it land
        burst(fish);
        end.px = end.x; end.py = end.y;               // a strike, not a throw
      } else if (!reduceMotion) { end.px = end.x - Math.max(-30, Math.min(30, pointer.vx)); end.py = end.y - Math.max(-30, Math.min(30, pointer.vy)); }
    } else if (held) {                                       // a throw: it keeps the speed of your hand
      const tile = held;
      held = null;
      canvas.classList.remove('holding');
      if (reduceMotion) { tile.vx = 0; tile.vy = 0; }
      else { tile.vx = Math.max(-40, Math.min(40, pointer.vx * 1.2)); tile.vy = Math.max(-30, Math.min(30, pointer.vy)); tile.glide = 1; }
      landed(tile);
    } else if (wasClick) { const tile = hit(x, y); if (tile) pin(tile); else unpin(); }
    pointer.candidate = null;
    wake();
  });
  canvas.addEventListener('pointerleave', () => { hovered = null; if (!pinned) peek.hidden = true; });
  canvas.addEventListener('keydown', (event) => {
    if (event.key === 'Escape') unpin();
    if (event.key === 'Home') { camTarget = 0; wake(); }
  });
  // Scroll over the water to sink: it keeps going. Scroll back up to surface.
  canvas.addEventListener('wheel', (event) => {
    if (camTarget === 0 && event.deltaY < 0) return;
    event.preventDefault();
    camTarget = Math.max(0, camTarget + event.deltaY);
    peek.hidden = !pinned;
    wake();
  }, { passive: false });
  document.addEventListener('visibilitychange', () => { if (!document.hidden) wake(); });
  new ResizeObserver(resize).observe(canvas);
  retheme();
  return { update, focus, release, retheme };
})();

