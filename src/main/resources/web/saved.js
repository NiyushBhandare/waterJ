// What you saved: a poster that appears the moment you copy a briefing. One big number (the words
// the AI never has to read) cut by a grid of glass cells; a few of your paragraphs tumble through
// it as pool tiles, frosted where they pass behind the glass; a trail of pilcrows, one per
// paragraph in your files, bright if it went out and dim if it stayed here. It describes one copy
// and goes away as soon as the briefing changes. Builds all DOM with textContent only.
'use strict';

const saved = (() => {
  const session = { copies: 0, words: 0 };
  const PIP = { picked: 'sent', secret: 'held', dropped: 'yours', repeated: 'repeat', duplicate: 'repeat' };

  const tileText = (text) => {
    const t = (text || '').replace(/^#+\s*/, '').replace(/\s+/g, ' ').trim();
    return t.length > 46 ? t.slice(0, 43).trimEnd() + '...' : t;
  };

  // Up to four tiles: two that went out, two that stayed. Where they land is fixed, so the poster
  // composes the same way every time; which paragraphs they show is yours.
  const SPOTS = [
    { x: 47, y: 30, r: -17, kind: 'sent' }, { x: 63, y: 44, r: 11, kind: 'sent' },
    { x: 85, y: 34, r: -8, kind: 'cut' }, { x: 55, y: 60, r: 23, kind: 'cut' },
  ];

  function tumble(report) {
    const layer = $('saved-tumble');
    layer.replaceChildren();
    const sent = report.picks.filter((p) => p.text && !/^#/.test(p.text.trim())).slice(0, 2);
    const cut = [];
    for (const d of report.fates || []) {
      if (d.locked) continue;
      for (const p of d.paragraphs) {
        if (cut.length < 2 && ['unpicked', 'off-topic', 'repeated', 'duplicate', 'dropped'].includes(p.fate)
            && p.text && !/^#/.test(p.text.trim())) cut.push(p);
      }
    }
    const pools = { sent, cut };
    SPOTS.forEach((spot, i) => {
      const p = pools[spot.kind].shift();
      if (!p) return;
      const tile = el('div', 'ptile ' + spot.kind);
      tile.style.left = spot.x + '%';
      tile.style.top = spot.y + '%';
      tile.style.setProperty('--r', spot.r + 'deg');
      tile.style.animationDelay = (i * 70) + 'ms';
      tile.append(el('span', 'ptile-text', tileText(p.text)));
      layer.append(tile);
    });
  }

  // One pilcrow per paragraph, strung along a slow wave down the empty cell on the right.
  function trail(report) {
    const layer = $('saved-trail');
    layer.replaceChildren();
    const all = [];
    for (const d of report.fates || []) if (!d.locked) for (const p of d.paragraphs) all.push(p.fate);
    const n = Math.min(all.length, 120);
    for (let i = 0; i < n; i++) {
      const t = n > 1 ? i / (n - 1) : 0.5;
      const pip = el('i', 'pip ' + (PIP[all[i]] || 'cut'), '\u00B6');
      pip.style.left = (70 + t * 27 + Math.sin(t * Math.PI * 3) * 3) + '%';
      pip.style.top = (44 + t * 20 + Math.sin(t * Math.PI * 2.4) * 5) + '%';
      layer.append(pip);
    }
  }

  function show(report, shared, rows) {
    const card = $('saved');
    const used = report.used;
    const before = report.tokensOriginal;
    const cut = Math.max(0, before - used);
    const pct = before > 0 ? Math.round((cut / before) * 100) : 0;
    session.copies++;
    session.words += cut;

    $('saved-serial').textContent = 'No. ' + shared.textSha256.slice(0, 4) + ' ' + shared.textSha256.slice(4, 8);
    $('saved-big').replaceChildren(el('span', 'saved-num', cut.toLocaleString()));
    $('saved-unit').textContent = cut === 1 ? 'word saved' : 'words saved';
    const target = TARGETS[$('target-model').value] || TARGETS.claude;
    const reader = target.name === 'a local 8k model' ? 'Your local model' : target.name;
    $('saved-line').textContent = cut > 0
      ? `${reader} never has to read them. ${used.toLocaleString()} of ${before.toLocaleString()} words went out, ${pct}% less.`
      : `Everything in your files went out: ${used.toLocaleString()} words.`;

    const lines = [];
    const repeats = report.exactDuplicates + report.mostlyRepeated;
    if (repeats) lines.push(['Repeats removed', String(repeats)]);
    if (shared.sealedSecrets) lines.push(['Secrets sealed', String(shared.sealedSecrets)]);
    else if (report.heldBack) lines.push(['Secrets held back', String(report.heldBack)]);
    if (shared.sealedPersonal) lines.push(['Emails sealed', String(shared.sealedPersonal)]);
    const dropped = report.sandbox ? report.sandbox.dropped : 0;
    if (dropped) lines.push(['Left out by you', String(dropped)]);
    const kept = rows.filter((r) => r.title === 'A file talks to the AI').length;
    if (kept) lines.push([kept === 1 ? 'Injection kept out' : 'Injections kept out', String(kept)]);
    lines.push(['Tokens not spent', '~' + Math.round(cut * 1.33).toLocaleString()]);
    $('saved-facts').replaceChildren(...lines.map(([name, value]) => {
      const row = el('div');
      row.append(el('dt', '', name), el('dd', '', value));
      return row;
    }));

    const open = rows.filter((r) => r.level === 'warn').length;
    $('saved-open').textContent = open ? `Copied with ${count(open, 'thing', 'things')} unsettled.` : '';
    $('saved-open').hidden = open === 0;
    $('saved-session').textContent = session.copies > 1
      ? `This session: ${count(session.copies, 'copy', 'copies')}, ${count(session.words, 'word', 'words')} saved.` : '';

    tumble(report);
    trail(report);

    card.dataset.summary = [
      `\u224B water: ${used.toLocaleString()} of ${before.toLocaleString()} words sent, ${pct}% less`,
      lines.map(([n, v]) => `${n.toLowerCase()} ${v}`).join(' \u00B7 '),
    ].join('\n');
    card.hidden = false;
    card.classList.remove('arrive');
    void card.offsetWidth;
    card.classList.add('arrive');
  }

  function hide() { $('saved').hidden = true; }

  $('saved-close').addEventListener('click', hide);
  $('saved-copy').addEventListener('click', () => attempt(async () => {
    await navigator.clipboard.writeText($('saved').dataset.summary || '');
    $('saved-copy').textContent = 'Copied';
    setTimeout(() => { $('saved-copy').textContent = 'Copy as text'; }, 1400);
  }));

  return { show, hide };
})();
