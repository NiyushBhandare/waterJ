// Before you copy: everything in the briefing that the AI should not have to guess about.
// Clashing numbers, two versions of a paragraph, text hidden on a web page that talks to the AI,
// notes marked internal, secrets and email addresses. Each row says what is wrong and offers the
// fix in one click; the same findings are marked inline in the briefing (app.js asks annotate()).
// Builds all DOM with textContent only, like every other script here.
'use strict';

const health = (() => {
  let conflicts = [];        // numeric clashes from /api/conflicts, each with suggestion keepA | keepB
  let drift = [];            // paragraph versions from /api/drift (CONFLICT and NEAR_DUPLICATE pairs)
  let driftSuggestions = [];
  let lastRows = [];         // what the strip showed last, for the saved card

  // Notes that say "do not pass this on". Advisory: a person decides, the page only points.
  const INTERNAL = [
    /\b(do not|don't|never) (share|distribute|forward|circulate)\b/i,
    /\bnot for (external|public)( use| release| distribution)?\b/i,
    /\b(confidential|strictly private|internal (only|use only))\b/i,
    /\binternal draft\b/i,
  ];
  function internalMark(text) {
    for (const re of INTERNAL) { const m = re.exec(text); if (m) return m; }
    return null;
  }
  // The sentence a phrase sits in, shortened to fit one line of the strip.
  function sentenceAround(text, at, length) {
    let from = Math.max(0, at), to = Math.max(0, at) + length;
    while (from > 0 && !/[.!?\n]/.test(text[from - 1])) from--;
    while (to < text.length && !/[.!?\n]/.test(text[to])) to++;
    const s = text.slice(from, Math.min(text.length, to + 1)).trim();
    return s.length > 90 ? s.slice(0, 87).trimEnd() + '...' : s;
  }

  async function load() {
    if (!documents.length) { conflicts = []; drift = []; driftSuggestions = []; return; }
    const [nc, dr] = await Promise.all([api('GET', 'conflicts'), api('GET', 'drift')]);
    conflicts = (nc.conflicts || []).map((c, i) => ({ ...c, suggestion: (nc.suggestions || [])[i] || 'keepB' }));
    drift = dr.pairs || [];
    driftSuggestions = dr.suggestions || [];
  }

  // ---- reading the findings against what actually goes out --------------------------------

  const key = (doc, paragraph) => doc + ':' + paragraph;
  const where = (doc, paragraph) => `${shortName(doc)} \u00B6${paragraph + 1}`;

  function money(value, unit) {
    if (unit === 'usd') return '$' + value;
    if (unit === 'eur') return '\u20AC' + value;
    if (unit === 'gbp') return '\u00A3' + value;
    if (unit === 'inr') return '\u20B9' + value;
    return unit ? `${value} ${unit}` : String(value);
  }

  const ACRONYMS = new Set(['api', 'sla', 'url', 'db', 'id', 'ui', 'cpu', 'gpu', 'ram', 'ttl', 'rps', 'qps']);
  const capital = (s) => {
    if (!s) return s;
    const words = s.split(' ').map((w) => (ACRONYMS.has(w.toLowerCase()) ? w.toUpperCase() : w));
    return words[0][0].toUpperCase() + words.join(' ').slice(1);
  };

  // Each finding becomes a row: { level: 'warn' | 'ok' | 'info', title, detail, actions, keys }.
  function findings(report) {
    const out = [];
    const going = new Set(report.picks.map((p) => key(p.doc, p.paragraph)));
    const fates = report.fates || [];
    const paragraphText = new Map();
    for (const d of fates) for (const p of d.paragraphs) paragraphText.set(key(d.doc, p.paragraph), p.text || '');
    for (const p of report.picks) paragraphText.set(key(p.doc, p.paragraph), p.text);
    const resolve = (a, b, choice) => async () => {
      await api('POST', `drift/resolve?docA=${a.doc}&paraA=${a.paragraph}&docB=${b.doc}&paraB=${b.paragraph}&choice=${choice}`);
      await refresh();
    };
    const covered = new Set();   // paragraph pairs already explained by a clashing number

    // 1. The same thing, two different numbers.
    for (const c of conflicts) {
      const aOut = going.has(key(c.a.doc, c.a.paragraph));
      const bOut = going.has(key(c.b.doc, c.b.paragraph));
      if (!aOut && !bOut) continue;
      covered.add(key(c.a.doc, c.a.paragraph) + '|' + key(c.b.doc, c.b.paragraph));
      const newer = c.suggestion === 'keepA' ? c.a : c.b;
      const older = newer === c.a ? c.b : c.a;
      const newerOut = newer === c.a ? aOut : bOut;
      const olderOut = newer === c.a ? bOut : aOut;
      if (newerOut && !olderOut) continue;      // only the newer value goes out: nothing to settle
      const va = money(c.a.value, c.unit), vb = money(c.b.value, c.unit);
      out.push({
        level: 'warn',
        title: `${capital(c.subject)}: ${va} or ${vb}?`,
        detail: `${where(c.a.doc, c.a.paragraph)} says ${va}, ${where(c.b.doc, c.b.paragraph)} says ${vb}. `
            + (aOut && bOut ? 'Both go out, so the AI has to guess.' : 'Only the older one goes out.'),
        actions: [
          [`Keep ${money(newer.value, c.unit)} (newer)`, `Leave out ${where(older.doc, older.paragraph)}`,
            resolve(c.a, c.b, newer === c.a ? 'keepA' : 'keepB')],
          [`Keep ${money(older.value, c.unit)}`, `Leave out ${where(newer.doc, newer.paragraph)}`,
            resolve(c.a, c.b, older === c.a ? 'keepA' : 'keepB')],
        ],
        keys: [key(c.a.doc, c.a.paragraph), key(c.b.doc, c.b.paragraph)],
      });
    }

    // 2. Two versions of one paragraph (Drafts & versions), unless a clash above already says so.
    drift.forEach((p, i) => {
      const a = { doc: p.docA, paragraph: p.paraA };
      const b = { doc: p.docB, paragraph: p.paraB };
      const aOut = going.has(key(a.doc, a.paragraph));
      const bOut = going.has(key(b.doc, b.paragraph));
      if (!aOut && !bOut) return;
      if (covered.has(key(a.doc, a.paragraph) + '|' + key(b.doc, b.paragraph))) return;
      const suggested = driftSuggestions[i] || 'keepB';
      const newer = suggested === 'keepA' ? a : b;
      const older = newer === a ? b : a;
      if (going.has(key(newer.doc, newer.paragraph)) && !going.has(key(older.doc, older.paragraph))) return;
      const near = p.kind === 'NEAR_DUPLICATE';
      out.push({
        level: near ? 'info' : 'warn',
        title: near ? 'Nearly the same paragraph, twice' : 'Two versions of the same paragraph',
        detail: `${where(a.doc, a.paragraph)} and ${where(b.doc, b.paragraph)}, ${count(p.changedWords, 'word', 'words')} apart.`,
        diff: p.diff || [],
        actions: [
          [`Keep ${where(newer.doc, newer.paragraph)} (newer)`, 'Leave out the other version', resolve(a, b, newer === a ? 'keepA' : 'keepB')],
          [`Keep ${where(older.doc, older.paragraph)}`, 'Leave out the other version', resolve(a, b, older === a ? 'keepA' : 'keepB')],
        ],
        keys: [key(a.doc, a.paragraph), key(b.doc, b.paragraph)],
      });
    });

    // 3. Text hidden on a web page, and instructions aimed at the AI.
    for (const doc of documents) {
      if (doc.locked) continue;
      const notes = (doc.notes || []).filter((n) => n.startsWith('Hidden-text warning'));
      const talks = notes.some((n) => /\("([^"]{4,120})"\)/.test(n));
      const hiddenNote = notes.find((n) => /visually hidden/.test(n));
      const hiddenBlocks = hiddenNote ? Number((/(\d+) visually hidden/.exec(hiddenNote) || [0, 1])[1]) : 0;
      for (const note of notes) {
        if (talks && note === hiddenNote) continue;      // said together with the instruction below
        const phrase = /\("([^"]{4,120})"\)/.exec(note);
        if (phrase) {
          const lower = phrase[1].toLowerCase();
          const d = fates.find((f) => f.doc === doc.id);
          const hit = d && d.paragraphs.find((p) => (p.text || '').toLowerCase().includes(lower));
          const goesOut = hit && going.has(key(doc.id, hit.paragraph));
          if (hit && hit.fate === 'dropped') continue;
          const said = hit ? sentenceAround(hit.text, hit.text.toLowerCase().indexOf(lower), lower.length) : phrase[1];
          out.push({
            level: goesOut ? 'warn' : 'info',
            title: goesOut ? 'Goes out: an instruction aimed at the AI' : 'A file talks to the AI',
            detail: `${hit ? where(doc.id, hit.paragraph) : doc.name.split('/').pop()}: \u201C${said}\u201D`
                + (hiddenBlocks ? ` The page hides ${count(hiddenBlocks, 'block', 'blocks')} from readers, but not from the AI.` : '')
                + (goesOut ? ' A model may follow it.' : ' It is not in this briefing.'),
            actions: hit ? [['Leave it out', 'Never include this paragraph', () => mark(doc.id, hit.paragraph, 'drop')]] : [],
            keys: hit ? [key(doc.id, hit.paragraph)] : [],
            mark: phrase[1],
          });
        } else if (/visually hidden/.test(note)) {
          const n = /(\d+) visually hidden/.exec(note);
          out.push({
            level: 'info',
            title: 'Text hidden on a web page',
            detail: `${doc.name.split('/').pop()} has ${count(n ? Number(n[1]) : 1, 'block', 'blocks')} a reader never sees (display:none, opacity 0 or white on white). The AI would still read it.`,
            actions: [],
            keys: [],
          });
        } else {
          out.push({ level: 'info', title: 'Invisible characters', detail: `${doc.name.split('/').pop()}: ${note.replace(/^Hidden-text warning:\s*/, '')}.`, actions: [], keys: [] });
        }
      }
    }

    // 4. Notes that say they are internal.
    for (const p of report.picks) {
      const m = internalMark(p.text);
      if (!m) continue;
      out.push({
        level: 'warn',
        title: 'Goes out: a note marked internal',
        detail: `${where(p.doc, p.paragraph)}: \u201C${sentenceAround(p.text, m.index, m[0].length)}\u201D`,
        actions: [['Leave it out', 'Never include this paragraph', () => mark(p.doc, p.paragraph, 'drop')]],
        keys: [key(p.doc, p.paragraph)],
        mark: m[0],
      });
    }

    // 5. Secrets and email addresses.
    const sealing = $('seal-secrets').checked;
    const setSeal = (on) => async () => { $('seal-secrets').checked = on; draftTicket(lastReport); render(lastReport); };
    if (report.secretsIncluded) {
      out.push({
        level: 'warn', title: 'Secrets go out as written',
        detail: 'Paragraphs that look like they hold a password or key are in the briefing.',
        actions: [['Hold them back', 'Keep those paragraphs out', async () => { includeSecrets = false; await compile(); }],
          ['Send sealed instead', 'Replace each value with a placeholder like <API_KEY_1>', async () => { includeSecrets = false; $('seal-secrets').checked = true; await compile(); }]],
        keys: [],
      });
    } else if (report.heldBack > 0) {
      const docsHeld = new Set(fates.filter((d) => d.paragraphs.some((p) => p.fate === 'secret')).map((d) => d.doc));
      const hints = secretHints.filter((s) => docsHeld.has(s.doc));
      const listed = hints.slice(0, 3).map((s) => `${s.kind}, ${s.docName.split('/').pop()} line ${s.line}`);
      const more = hints.length > 3 ? ` and ${hints.length - 3} more` : '';
      out.push(sealing
        ? { level: 'ok', title: count(report.heldBack, 'secret goes out sealed', 'secrets go out sealed'),
            detail: `Each value becomes a placeholder like <API_KEY_1>. Paste the AI's answer into Check reply and Unseal puts them back, on this computer only.${listed.length ? ' ' + listing(listed) + more + '.' : ''}`,
            actions: [['Hold them back instead', 'Leave those paragraphs out altogether', setSeal(false)]], keys: [] }
        : { level: 'ok', title: count(report.heldBack, 'secret held back', 'secrets held back'),
            detail: listed.length ? listing(listed) + more + '.' : 'Paragraphs that look like they hold a password or key stay here.',
            actions: [['Send sealed instead', 'Include them with each value replaced by a placeholder like <API_KEY_1>', setSeal(true)]], keys: [] });
    }
    if (report.personal > 0) {
      out.push(sealing
        ? { level: 'ok', title: count(report.personal, 'email address goes out sealed', 'email addresses go out sealed'), detail: 'Each becomes a placeholder like <EMAIL_1>.', actions: [], keys: [] }
        : { level: 'warn', title: count(report.personal, 'email address goes out', 'email addresses go out'), detail: 'They are in the paragraphs being sent.',
            actions: [['Seal them', 'Replace each with a placeholder like <EMAIL_1>', setSeal(true)]], keys: [] });
    }
    return out;
  }

  // ---- the strip ---------------------------------------------------------------------------

  function render(report) {
    const box = $('health');
    const list = $('health-list');
    const head = $('health-head');
    list.replaceChildren();
    if (!report || report.picks.length === 0) { box.hidden = true; return []; }
    const rows = findings(report);
    lastRows = rows;
    const order = { warn: 0, info: 1, ok: 2 };
    rows.sort((a, b) => order[a.level] - order[b.level]);
    const warnings = rows.filter((r) => r.level === 'warn').length;
    box.hidden = false;
    box.classList.toggle('settled', warnings === 0);
    head.textContent = warnings === 0 ? 'Ready to copy' : `${count(warnings, 'thing', 'things')} to settle before you copy`;
    $('health-note').textContent = warnings === 0
      ? (rows.length ? 'Nothing the AI would have to guess about.' : 'No clashing numbers, hidden instructions, secrets or internal notes in what goes out.')
      : 'Settle them here, or copy anyway.';
    for (const r of rows) {
      const item = el('li', 'check-row ' + r.level);
      item.append(el('span', 'check-mark', r.level === 'warn' ? '!' : r.level === 'ok' ? '\u2713' : 'i'));
      const body = el('div', 'check-body');
      body.append(el('p', 'check-title', r.title), el('p', 'check-detail small', r.detail));
      if (r.diff && r.diff.length) {
        const d = el('p', 'check-diff diff small');
        for (const seg of r.diff) {
          if (seg.op === 'EQUAL') d.append(document.createTextNode(seg.text));
          else d.append(el(seg.op === 'INSERT' ? 'ins' : 'del', '', seg.text));
        }
        body.append(d);
      }
      if (r.actions.length) {
        const acts = el('p', 'check-actions small');
        r.actions.forEach(([label, title, fn], i) => acts.append(button(label, title, fn, i === 0 ? 'link' : 'link quiet')));
        body.append(acts);
      }
      item.append(body);
      list.append(item);
    }
    return rows;
  }

  // ---- inline marks for the briefing document ----------------------------------------------

  // Returns Map "doc:paragraph" -> { notes: [string], marks: [string], older: bool, level }.
  function annotate(report) {
    const out = new Map();
    const at = (k) => { if (!out.has(k)) out.set(k, { notes: [], marks: [], older: false, level: '' }); return out.get(k); };
    const going = new Set(report.picks.map((p) => key(p.doc, p.paragraph)));
    for (const c of conflicts) {
      const sides = [[c.a, c.b], [c.b, c.a]];
      const newer = c.suggestion === 'keepA' ? c.a : c.b;
      for (const [mine, other] of sides) {
        const k = key(mine.doc, mine.paragraph);
        if (!going.has(k)) continue;
        const a = at(k);
        a.level = 'warn';
        a.marks.push(mine.snippet && mine.snippet.includes(mine.value) ? { within: mine.snippet, text: mine.value } : { text: mine.value });
        a.notes.push(`Says ${money(mine.value, c.unit)}; ${where(other.doc, other.paragraph)} says ${money(other.value, c.unit)}`
            + (mine === newer ? ' (older)' : ' (looks newer)') + '.');
        if (mine !== newer) a.older = true;
      }
    }
    drift.forEach((p, i) => {
      if (p.kind !== 'CONFLICT') return;
      const suggested = driftSuggestions[i] || 'keepB';
      const olderDoc = suggested === 'keepA' ? p.docB : p.docA;
      const olderPara = suggested === 'keepA' ? p.paraB : p.paraA;
      const k = key(olderDoc, olderPara);
      if (!going.has(k)) return;
      const a = at(k);
      a.older = true;
      if (!a.level) a.level = 'warn';
      const otherDoc = olderDoc === p.docA ? p.docB : p.docA;
      const otherPara = olderDoc === p.docA ? p.paraB : p.paraA;
      if (!a.notes.length) a.notes.push(`Older version of ${where(otherDoc, otherPara)}.`);
    });
    for (const r of findings(report)) {
      if (!r.mark) continue;
      for (const k of r.keys) {
        if (!going.has(k)) continue;
        const a = at(k);
        a.level = 'warn';
        a.marks.push({ text: r.mark });
        a.notes.push(r.title + '.');
      }
    }
    return out;
  }

  // Fills node with text, wrapping each marked phrase in <mark class="clash">. textContent only.
  function paint(node, text, marks) {
    const ranges = [];
    const lower = text.toLowerCase();
    for (const m of marks) {
      let from = 0;
      if (m.within) { const w = text.indexOf(m.within); if (w >= 0) from = w; }
      let i = lower.indexOf(m.text.toLowerCase(), from);
      // A number must stand alone: "29" should not light up inside "290".
      while (i >= 0 && /^\d/.test(m.text) && (/\d/.test(text[i - 1] || '') || /\d/.test(text[i + m.text.length] || ''))) {
        i = lower.indexOf(m.text.toLowerCase(), i + 1);
      }
      if (i < 0) continue;
      let start = i, end = i + m.text.length;
      if (/^\d/.test(m.text)) {
        if (/[$\u20AC\u00A3\u20B9]/.test(text[start - 1] || '')) start--;
        const unit = /^\s?(ms|s|seconds?|minutes?|hours?|days?|%)\b/.exec(text.slice(end));
        if (unit) end += unit[0].length;
      }
      if (!ranges.some(([s, e]) => start < e && end > s)) ranges.push([start, end]);
    }
    ranges.sort((a, b) => a[0] - b[0]);
    node.replaceChildren();
    let pos = 0;
    for (const [s, e] of ranges) {
      if (s > pos) node.append(document.createTextNode(text.slice(pos, s)));
      node.append(el('mark', 'clash', text.slice(s, e)));
      pos = e;
    }
    if (pos < text.length) node.append(document.createTextNode(text.slice(pos)));
  }

  return { load, render, annotate, paint, rows: () => lastRows };
})();
