// Water's controls, briefing sheet, sandbox, vault and ticket. Shared helpers live in api.js,
// the living pool in pool.js, "before you copy" in health.js, and reply verification in check.js.
'use strict';

const nameOf = (doc) => (documents[doc] ? documents[doc].name : 'a file');
const shortName = (doc) => nameOf(doc).split('/').pop();

// ---- state -------------------------------------------------------------------------------

let documents = [];
let includeSecrets = false;
let expand = true;
let issuedText = null;            // the exact text the current ticket was issued for
let lastReport = null;
let version = -1;                 // the engine's change counter, polled to notice vault changes
let vault = null;                 // the connected vault's status, or null
let showDiff = false;
let compactBriefing = false;
let carryOverText = '';
let secretHints = [];
let bigCorpusStats = null;
let lastParaNodes = new Map();
let editing = 0;                  // open editors: no refresh while you type
const openDocs = new Set();       // which file branches are unfolded

// ---- files -------------------------------------------------------------------------------

const FATE = {
  picked: () => 'picked',
  unpicked: () => 'did not fit',
  'off-topic': () => 'off-topic',
  secret: () => 'held back',
  empty: () => 'no words',
  repeated: (f) => `${Math.round(f.repeated * 100)}% said before`,
  duplicate: (f) => `copy of ${shortName(f.ofDoc)} ¶${f.ofParagraph + 1}`,
  dropped: () => 'left out by you',
};

// Pins, drops and edits are yours; the tags say so wherever a paragraph appears.
function tags(p) {
  const out = [];
  if (p.mark === 'pin') out.push(el('span', 'tag', 'pinned'));
  if (p.changed) out.push(el('span', 'tag', 'edited'));
  return out;
}

async function mark(doc, paragraph, state) {
  await api('POST', `mark?id=${doc}&paragraph=${paragraph}&state=${state}`);
  await refresh();
}

// Replaces a paragraph's text with an editor. Saving changes only the sandbox copy, never the file.
function openEditor(host, doc, paragraph, text, after) {
  editing++;
  const box = el('div', 'editor');
  const area = el('textarea');
  area.value = text;
  area.rows = Math.min(14, Math.max(4, Math.ceil(text.length / 44)));
  area.setAttribute('aria-label', 'Edit this paragraph');
  const tools = el('p', 'tools');
  const close = () => { editing = Math.max(0, editing - 1); box.remove(); if (after) after(); };
  tools.append(
    button('Save', 'Change it in the sandbox. Your file stays as it is.', async () => {
      await api('POST', `edit?id=${doc}&paragraph=${paragraph}`, area.value);
      editing = Math.max(0, editing - 1);
      await refresh();
    }),
    button('Cancel', '', async () => close(), 'link quiet'),
    el('span', 'muted', 'Leave it empty to take the paragraph out. A blank line splits it in two.'));
  box.append(area, tools);
  host.append(box);
  area.focus();
  area.addEventListener('keydown', (event) => { if (event.key === 'Escape') close(); });
}

function fateNote(f) {
  if (f.fate === 'picked' || f.fate === 'unpicked') {
    if (f.also.length > 0 && f.matched === 0) return 'via ' + listing(f.also);
    if (f.score > 0) return 'relevance ' + f.score.toFixed(2);
  }
  if (f.fate === 'unpicked') return 'did not fit, or added nothing new';
  if (f.fate === 'secret') return 'looks like a password or key';
  if (f.fate === 'dropped') return 'you left it out';
  return '';
}

function showDocuments(state) {
  documents = state.docs;
  version = state.version;
  $('n-files').textContent = documents.length ? String(documents.length) : '';
  $('docs-empty').hidden = documents.length > 0;
  $('clear').hidden = documents.length === 0;
  renderTree();
}

function renderTree() {
  const fates = new Map((lastReport && lastReport.fates ? lastReport.fates : []).map((d) => [d.doc, d]));
  const list = $('docs');
  list.replaceChildren();
  for (const doc of documents) {
    const item = el('li', 'doc' + (doc.locked ? ' locked' : ''));
    const branch = el('details');
    branch.open = openDocs.has(doc.sha256);
    branch.addEventListener('toggle', () => { if (branch.open) openDocs.add(doc.sha256); else openDocs.delete(doc.sha256); });
    const summary = el('summary');
    summary.append(el('span', 'label', doc.name));
    if (doc.format !== 'text') summary.append(el('span', 'badge', doc.format));
    if (doc.edited) summary.append(el('span', 'tag', 'edited'));
    summary.append(el('span', 'count', doc.locked ? 'locked' : String(doc.paragraphs)));
    branch.append(summary);

    const children = el('ul', 'branch');
    const actions = el('li', 'doc-actions');
    actions.append(
      button(doc.locked ? 'Unlock' : 'Lock', doc.locked ? 'Allow this file to be shared again' : 'Keep this file out of everything you share',
          async () => { await api('POST', `lock?id=${doc.id}&locked=${!doc.locked}`); await refresh(); }));
    if (doc.edited) {
      actions.append(button('Revert', 'Throw away your edits to this file', async () => { await api('POST', `revert?id=${doc.id}`); await refresh(); }));
      if (vault && doc.origin && doc.format === 'text') {
        actions.append(button('Apply to note', 'Write your edits into the note in your vault. The original is backed up first.', async () => {
          const done = await api('POST', `vault/apply?id=${doc.id}`);
          say(`Written to ${done.note}. The original is in ${done.backup}.`);
          await refresh();
          await loadVault();
        }));
      }
    }
    actions.append(
      button('Remove', doc.origin ? 'Forget this note until it changes in your vault' : 'Forget this file',
          async () => { openDocs.delete(doc.sha256); showDocuments(await api('DELETE', `document?id=${doc.id}`)); await compile(); }, 'link quiet'),
      el('span', 'muted', count(doc.tokens, 'word', 'words')));
    children.append(actions);
    if (doc.stale) children.append(el('li', 'flag', 'The note changed after you edited it. Revert to see the new version.'));
    for (const note of doc.notes || []) children.append(el('li', 'flag plain', note));
    if (doc.secrets) children.append(el('li', 'flag', count(doc.secrets, 'password or key found', 'passwords or keys found')));
    if (doc.personal) children.append(el('li', 'flag plain', count(doc.personal, 'email address', 'email addresses')));
    if (doc.locked) children.append(el('li', 'muted', 'Locked, so nothing in it is read or shared.'));
    const f = fates.get(doc.id);
    if (f) {
      for (const p of f.paragraphs) {
        const row = el('li', 'para-item ' + p.fate);
        row.dataset.key = doc.id + ':' + p.paragraph;
        row.append(el('span', 'pn', '¶' + (p.paragraph + 1)), el('span', 'fate', FATE[p.fate](p)), ...tags(p));
        let hint = '';
        if (p.fate === 'unpicked' && lastReport) {
          const needed = Math.max(1, (lastReport.used + p.tokens) - lastReport.budget);
          hint = `Needs ~${needed} more words (or pin it) — `;
        } else if (p.fate === 'duplicate') {
          hint = `Exact copy of ${shortName(p.ofDoc)} \u00B6${p.ofParagraph + 1} — `;
        }
        row.title = hint + p.text.slice(0, 200);
        row.addEventListener('click', () => pool.focus(doc.id, p.paragraph));
        children.append(row);
      }
    }
    branch.append(children);
    item.append(branch);
    list.append(item);
  }
}

async function refresh() {
  showDocuments(await api('GET', 'state'));
  try {
    const sec = await api('GET', 'secrets');
    secretHints = sec.secrets || [];
  } catch (e) { secretHints = []; }
  try { await health.load(); } catch (e) { /* the strip is advice: never block the briefing */ }
  await compile();
}

// Which picked files to send. Choosing is the person's job; the engine still checks every byte.
const READABLE = /\.(txt|md|markdown|text|pdf|docx|odt|epub|html?|xhtml)$/i;
function wanted(file) {
  const path = file.webkitRelativePath || file.name;
  return READABLE.test(file.name) && !path.split('/').some((part) => part.startsWith('.')) && file.size <= 32 * 1024 * 1024;
}

async function addFiles(files) {
  const all = Array.from(files);
  const chosen = all.filter(wanted);
  const problems = [];
  for (const file of chosen) {
    try {
      await api('POST', 'documents?name=' + encodeURIComponent(file.webkitRelativePath || file.name), file);
    } catch (error) {
      problems.push(`${file.name}: ${error.message}`);
    }
  }
  await refresh();
  const skipped = all.length - chosen.length;
  if (skipped > 0) problems.unshift(`Skipped ${count(skipped, 'file', 'files')}: not a note, PDF, Word, OpenDocument, EPUB or web page, hidden, or over 32 MB.`);
  say(problems.join('  '));
}

for (const id of ['files', 'folder']) {
  $(id).addEventListener('change', (event) => attempt(async () => {
    await addFiles(event.target.files);
    event.target.value = '';
  }));
}
$('clear').addEventListener('click', () => attempt(async () => {
  openDocs.clear();
  showDocuments(await api('DELETE', 'documents'));
  await compile();
}));

let dragDepth = 0;
const carriesFiles = (event) => event.dataTransfer && Array.from(event.dataTransfer.types).includes('Files');
window.addEventListener('dragenter', (event) => {
  if (!carriesFiles(event)) return;
  event.preventDefault();
  dragDepth++;
  document.body.classList.add('dropping');
});
window.addEventListener('dragover', (event) => { if (carriesFiles(event)) event.preventDefault(); });
window.addEventListener('dragleave', () => {
  dragDepth = Math.max(0, dragDepth - 1);
  if (dragDepth === 0) document.body.classList.remove('dropping');
});
window.addEventListener('drop', (event) => {
  if (!carriesFiles(event)) return;
  event.preventDefault();
  dragDepth = 0;
  document.body.classList.remove('dropping');
  attempt(() => addFiles(event.dataTransfer.files));
});

// ---- purpose, themes, left out -----------------------------------------------------------

function settings(detail = true) {
  return `budget=${$('budget').value}&purpose=${encodeURIComponent($('purpose').value)}`
      + `&secrets=${includeSecrets}&expand=${expand}&detail=${detail}`;
}

function showThemes(report) {
  const inPurpose = new Set(report.purposeTopics);
  const cleanThemes = report.themes.filter((t) => t.word.length >= 3 && /[a-z]/i.test(t.word));
  $('theme-list').replaceChildren(...cleanThemes.map((theme) => {
    const on = inPurpose.has(theme.word);
    const row = el('li', 'theme' + (on ? ' on' : ''));
    const b = el('button', '', theme.word);
    b.type = 'button';
    b.title = `In ${count(theme.paragraphs, 'paragraph', 'paragraphs')}. Click to ${on ? 'take it out of' : 'add it to'} the purpose.`;
    b.addEventListener('click', () => {
      const input = $('purpose');
      input.value = on ? input.value.split(/\s+/).filter((w) => w && !w.toLowerCase().startsWith(theme.word)).join(' ')
          : (input.value.trim() + ' ' + theme.word).trim();
      attempt(compile);
    });
    row.append(b, el('span', 'count', String(theme.paragraphs)));
    return row;
  }));
  $('n-themes').textContent = cleanThemes.length ? String(cleanThemes.length) : '';
  $('t-themes').hidden = cleanThemes.length === 0;
}

function showLearned(report) {
  const box = $('learned-text');
  box.replaceChildren();
  const focused = report.purposeTopics.length > 0;
  if (focused && expand && report.related.length > 0) {
    box.append('Also matching ');
    report.related.forEach((r, i) => {
      if (i > 0) box.append(i === report.related.length - 1 ? ' and ' : ', ');
      box.append(el('b', '', r.word), ` (with ${r.via} in ${count(r.together, 'paragraph', 'paragraphs')})`);
    });
    box.append('. Learned from your files.');
  } else if (focused && !expand) {
    box.append('Matching your words only.');
  }
  $('expand').textContent = expand ? 'Match my words only' : 'Also match related words';
  $('learned').hidden = !(focused && (report.related.length > 0 || !expand));
}

function showNotices(report) {
  const list = $('notices');
  list.replaceChildren();
  const add = (text, className) => { const li = el('li', className, text); list.append(li); return li; };
  const hasText = report.picks.length > 0;
  if (report.exactDuplicates > 0) add(count(report.exactDuplicates, 'exact copy, evaporated', 'exact copies, evaporated'));
  if (report.mostlyRepeated > 0) add(count(report.mostlyRepeated, 'paragraph that mostly repeated earlier text', 'paragraphs that mostly repeated earlier text'));
  const offTopic = report.engine.pool - report.candidates;
  if (report.purposeTopics.length > 0 && offTopic > 0) add(count(offTopic, 'paragraph', 'paragraphs') + ' about something else');
  if (hasText && report.unpicked > 0) add(count(report.unpicked, 'paragraph that did not fit', 'paragraphs that did not fit') + ' or added nothing new');
  if (report.lockedDocuments > 0) add(count(report.lockedDocuments, 'locked file', 'locked files') + ', completely');
  const dropped = (report.fates || []).reduce((n, d) => n + d.paragraphs.filter((p) => p.fate === 'dropped').length, 0);
  if (dropped > 0) add(count(dropped, 'paragraph', 'paragraphs') + ' you left out');
  if (report.purposeMissing.length > 0) add('nothing in your files mentions ' + listing(report.purposeMissing));
  if (report.heldBack > 0 || report.secretsIncluded) {
    const item = add(report.secretsIncluded ? 'paragraphs that look like they hold a password or key are now going out'
        : count(report.heldBack, 'paragraph that looks like it holds', 'paragraphs that look like they hold') + ' a password or key', 'warn');
    const box = el('input');
    box.type = 'checkbox';
    box.checked = report.secretsIncluded;
    box.addEventListener('change', () => { includeSecrets = box.checked; attempt(compile); });
    const label = el('label', '', 'include anyway');
    label.prepend(box);
    item.append(label);
  }
  if (report.personal > 0) add('still going out: ' + count(report.personal, 'email address', 'email addresses'), 'warn');
  $('n-leftout').textContent = list.children.length ? String(list.children.length) : '';
  $('t-leftout').hidden = list.children.length === 0;
}

function showEngine(report) {
  const e = report.engine;
  const pct = (x) => (x * 100).toFixed(x < 0.1 ? 2 : 1) + '%';
  const rows = [
    ['Suffix array', `${e.tokensIndexed.toLocaleString()} words`, `built in ${e.indexMs.toFixed(1)} ms`],
    ['Longest repeat', count(e.longestRepeat, 'word', 'words'), 'from the LCP array'],
    ['Bloom filter', `${e.bloom.bits.toLocaleString()} bits`, `${e.bloom.hashes} hashes, ${e.bloom.inserted} seen`],
    ['False positives', pct(e.bloom.probedFpr), `theory ${pct(e.bloom.theoreticalFpr)}`],
    ['Exact checks', String(e.bloom.confirmations), `${count(e.bloom.falsePositives, 'false alarm', 'false alarms')} caught`],
    ['Candidates', `${report.candidates} of ${e.pool}`, report.purposeTopics.length ? 'ranked by BM25' : 'all of them'],
    ['Selection', report.totalWeight ? pct(report.coveredWeight / report.totalWeight) : 'none', `floor ${pct(report.guarantee)} of best`],
    ['Last run', `${(e.cleanMs + e.selectMs).toFixed(1)} ms`, `clean ${e.cleanMs.toFixed(1)}, select ${e.selectMs.toFixed(1)}`],
  ];
  $('engine').replaceChildren(...rows.map(([name, value, note]) => {
    const row = el('div');
    const dd = el('dd', '', value);
    dd.append(el('small', '', note));
    row.append(el('dt', '', name), el('span', 'dots'), dd);
    return row;
  }));
}

// ---- the context, the ticket -------------------------------------------------------------

// A paragraph that only matched through a learned word says which one.
const reason = (pick) => (pick.matched === 0 && pick.also.length > 0 ? 'via ' + listing(pick.also) : '');

function showContext(report) {
  lastReport = report;
  showThemes(report);
  showLearned(report);
  showNotices(report);
  showEngine(report);
  renderTree();
  const hasText = report.picks.length > 0;
  const unlocked = documents.filter((doc) => !doc.locked).length;

  const tally = $('tally');
  tally.replaceChildren();
  if (documents.length) tally.append(report.tokensOriginal.toLocaleString(), el('small', '', ' words in \u2192 '), report.used.toLocaleString(), el('small', '', ' out'));
  else tally.append(el('small', '', 'No files yet'));
  showStory(report, hasText, unlocked);

  // 1-second visual source breakdown bar (zero-read overview of what goes to the AI).
  const sourceStrip = $('source-strip');
  sourceStrip.hidden = !hasText;
  if (hasText) {
    const wordsByDoc = new Map();
    const parasByDoc = new Map();
    for (const pick of report.picks) {
      wordsByDoc.set(pick.doc, (wordsByDoc.get(pick.doc) || 0) + pick.tokens);
      parasByDoc.set(pick.doc, (parasByDoc.get(pick.doc) || 0) + 1);
    }
    const entries = Array.from(wordsByDoc.entries());
    const totalWords = Math.max(1, report.used);
    const bar = $('source-bar');
    const legend = $('source-legend');
    bar.replaceChildren();
    legend.replaceChildren();
    entries.forEach(([docId, words], idx) => {
      const c = 'c' + (idx % 6);
      const pct = Math.max(1, Math.round((words / totalWords) * 100));
      const seg = el('span', 'source-seg ' + c);
      seg.style.flex = String(words);
      seg.title = `${shortName(docId)}: ${words.toLocaleString()} words (${pct}%)`;
      bar.append(seg);

      if (idx < 6) {
        const item = el('span', 'source-item');
        item.append(el('span', 'source-dot ' + c), `${shortName(docId)} ${pct}% (${parasByDoc.get(docId)}\u00B6)`);
        legend.append(item);
      }
    });
    if (entries.length > 6) {
      legend.append(el('span', 'source-item muted', `+${entries.length - 6} more files`));
    }
  }

  // Calm reading sheet: grouped by source file, hover-only micro-actions, question last.
  const feed = $('feed');
  feed.classList.toggle('compact', compactBriefing);
  $('toggle-compact').textContent = compactBriefing ? 'Full text' : 'Compact';
  feed.replaceChildren();
  let xrefs = [];
  const paraNodes = new Map();
  if (hasText) {
    if (carryOverText.trim()) {
      const carryBox = el('section', 'carry-preview');
      carryBox.append(el('span', 'small muted', 'Where we are (placed first when copied)'), el('p', 'small', carryOverText.trim()));
      feed.append(carryBox);
    }
    // Build interconnected cross-links between picked paragraphs sharing rare concepts across documents.
    xrefs = buildCrossLinks(report.picks);
    const notes = health.annotate(report);
    const olderDocs = new Set();
    for (const pick of report.picks) {
      const a = notes.get(pick.doc + ':' + pick.paragraph);
      if (a && a.older) olderDocs.add(pick.doc);
    }
    let prevDoc = -1;
    let section = null;
    for (let idx = 0; idx < report.picks.length; idx++) {
      const pick = report.picks[idx];
      if (pick.doc !== prevDoc) {
        section = el('section', 'doc-group');
        const heading = el('h3', 'doc-heading small', shortName(pick.doc));
        if (olderDocs.has(pick.doc)) heading.append(el('span', 'tag out', 'older draft'));
        section.append(heading);
        feed.append(section);
        prevDoc = pick.doc;
      }
      const a = notes.get(pick.doc + ':' + pick.paragraph);
      const block = el('div', 'doc-para' + (pick.mark === 'pin' ? ' pinned' : '') + (pick.changed ? ' changed' : '')
          + (a && a.older ? ' older' : '') + (a && a.level === 'warn' ? ' flagged' : ''));
      const key = `${pick.doc}:${pick.paragraph}`;
      paraNodes.set(key, block);
      const gutter = el('span', 'para-gutter small muted', `\u00B6${pick.paragraph + 1}`);
      const body = el('div', 'para-body');
      const text = el('p', 'text');
      health.paint(text, pick.text, a ? a.marks : []);
      const foot = el('div', 'para-foot');
      const badges = el('span', 'para-badges');
      const why = reason(pick);
      if (why) badges.append(el('span', 'muted small', why));
      for (const t of tags(pick)) badges.append(t);
      if (a) for (const n of a.notes) body.append(el('p', 'para-note small', n));
      const tools = el('span', 'para-tools small');
      tools.append(
        button('Edit', 'Change the wording here. Your file stays as it is.', async () => {
          text.hidden = true;
          foot.hidden = true;
          openEditor(body, pick.doc, pick.paragraph, pick.text, () => { text.hidden = false; foot.hidden = false; });
        }),
        pick.mark === 'pin'
          ? button('Unpin', 'Let Compile decide about this paragraph again', () => mark(pick.doc, pick.paragraph, 'none'))
          : button('Pin', 'Always include this paragraph', () => mark(pick.doc, pick.paragraph, 'pin')),
        button('Leave out', 'Never include this paragraph', () => mark(pick.doc, pick.paragraph, 'drop'), 'link quiet'));
      foot.append(badges, tools);
      body.prepend(text);                      // the text first, then what to know about it
      body.append(foot);

      const links = xrefs[idx] || [];
      if (links.length > 0) {
        const xrow = el('div', 'xref-row');
        for (const lk of links) {
          const target = report.picks[lk.toIdx];
          const label = `\u2194 ${shortName(target.doc)} \u00B6${target.paragraph + 1} (${lk.shared})`;
          const pill = el('button', 'xref-pill', label);
          pill.type = 'button';
          pill.title = `Jump to linked passage in ${shortName(target.doc)} sharing "${lk.shared}"`;
          pill.addEventListener('click', () => {
            const node = paraNodes.get(`${target.doc}:${target.paragraph}`);
            if (!node) return;
            node.scrollIntoView({ behavior: reduceMotion ? 'auto' : 'smooth', block: 'center' });
            node.classList.remove('xref-flash');
            void node.offsetWidth;
            node.classList.add('xref-flash');
            setTimeout(() => node.classList.remove('xref-flash'), 1400);
          });
          xrow.append(pill);
        }
        body.append(xrow);
      }

      block.append(gutter, body);
      section.append(block);
    }
    if (report.purpose && report.purpose.trim()) {
      const qBox = el('section', 'question-block');
      qBox.append(el('span', 'small muted', 'Question (placed last when copied)'), el('p', 'question-text', report.purpose));
      feed.append(qBox);
    }
  }
  lastParaNodes = paraNodes;
  health.render(report);
  showSandbox(report);

  if (report.text !== issuedText) draftTicket(report);   // a ticket stays issued until the text changes
  pool.update(report);
  if (window.spine) {
    window.spine.update(report, documents, bigCorpusStats, xrefs, (docId, paraIdx) => {
      const node = lastParaNodes.get(`${docId}:${paraIdx}`);
      if (!node) return;
      node.scrollIntoView({ behavior: reduceMotion ? 'auto' : 'smooth', block: 'center' });
      node.classList.remove('xref-flash');
      void node.offsetWidth;
      node.classList.add('xref-flash');
      setTimeout(() => node.classList.remove('xref-flash'), 1400);
    });
  }
  saveSessionSoon();
}

// The story: one plain sentence of before and after, one line of facts, then where the words come from.
const TARGETS = {
  claude: { name: 'Claude', tokens: 200000 },
  gpt: { name: 'GPT', tokens: 128000 },
  gemini: { name: 'Gemini', tokens: 1000000 },
  local: { name: 'a local 8k model', tokens: 6144 },
};

function showStory(report, hasText, unlocked) {
  const line = $('summary');
  const meta = $('story-meta');
  meta.textContent = '';
  if (documents.length === 0) { line.textContent = 'Drop files to build a briefing.'; return; }
  if (!hasText && report.purposeTopics.length > 0 && report.candidates === 0) { line.textContent = 'Nothing in your files matches that question.'; return; }
  if (!hasText) { line.textContent = unlocked === 0 ? 'Every file is locked.' : 'Nothing fits. Raise the size limit.'; return; }
  const cut = report.tokensOriginal > 0 ? Math.max(0, Math.round((1 - report.used / report.tokensOriginal) * 100)) : 0;
  line.replaceChildren(
    el('span', 'story-num', report.used.toLocaleString()),
    ` of ${report.tokensOriginal.toLocaleString()} words go out`,
    el('span', 'story-cut', cut > 0 ? `${cut}% less to read` : 'all of it'));
  const target = TARGETS[$('target-model').value] || TARGETS.claude;
  const est = Math.round(report.used * 1.33);
  const parts = [`${count(report.picks.length, 'paragraph', 'paragraphs')} from ${count(report.sources.length, 'file', 'files')}`];
  const repeats = report.exactDuplicates + report.mostlyRepeated;
  if (repeats > 0) parts.push(count(repeats, 'repeat', 'repeats') + ' removed');
  parts.push(`~${est.toLocaleString()} tokens, ${est <= target.tokens ? 'fits' : 'too big for'} ${target.name}`);
  meta.textContent = parts.join(' \u00B7 ');
}

function showTargetLabel() {
  const target = TARGETS[$('target-model').value] || TARGETS.claude;
  $('share').textContent = 'Copy for ' + ($('target-model').value === 'local' ? 'local model' : target.name);
}

// The sandbox: what your edits, pins and drops changed, against your files exactly as they are.
function showSandbox(report) {
  const sb = report.sandbox;
  $('sandbox').hidden = !sb;
  if (!sb) { $('diff').hidden = true; showDiff = false; return; }
  const parts = [];
  if (sb.edited) parts.push(count(sb.edited, 'edited file', 'edited files'));
  if (sb.pinned) parts.push(count(sb.pinned, 'pin', 'pins'));
  if (sb.dropped) parts.push(count(sb.dropped, 'left out', 'left out'));
  $('sandbox-counts').textContent = listing(parts);
  const delta = report.used - sb.baselineUsed;
  const words = delta === 0 ? 'the same number of words' : `${Math.abs(delta).toLocaleString()} ${Math.abs(delta) === 1 ? 'word' : 'words'} ${delta > 0 ? 'more' : 'fewer'}`;
  const moved = [];
  if (sb.added) moved.push(count(sb.added, 'paragraph', 'paragraphs') + ' in');
  if (sb.removed) moved.push(count(sb.removed, 'paragraph', 'paragraphs') + ' out');
  $('sandbox-summary').textContent = `Against your files as they are: ${words} (${sb.baselineUsed.toLocaleString()} \u2192 ${report.used.toLocaleString()})`
      + (moved.length ? `, ${listing(moved)}.` : '.') + ' Your files are untouched until you apply an edit.';
  $('sandbox-diff').textContent = showDiff ? 'Hide changes' : 'Show changes';
  const diff = $('diff');
  diff.hidden = !showDiff;
  if (showDiff) {
    diff.replaceChildren(...sb.changes.map((c) => c.op === 'EQUAL' ? document.createTextNode(c.text)
        : el(c.op === 'INSERT' ? 'ins' : 'del', '', c.text)));
  }
}

$('sandbox-diff').addEventListener('click', () => { showDiff = !showDiff; if (lastReport) showSandbox(lastReport); });
$('toggle-compact').addEventListener('click', () => {
  compactBriefing = !compactBriefing;
  $('feed').classList.toggle('compact', compactBriefing);
  $('toggle-compact').textContent = compactBriefing ? 'Full text' : 'Compact';
});
$('sandbox-clear').addEventListener('click', () => attempt(async () => {
  await api('POST', 'sandbox/clear');
  showDiff = false;
  await refresh();
}));

// ---- the vault ---------------------------------------------------------------------------

async function loadVault() {
  const v = await api('GET', 'vault');
  vault = v.connected ? v.status : null;
  const box = $('vault');
  box.replaceChildren();
  $('save-vault').hidden = !vault;
  if (!vault) {
    $('n-vault').textContent = '';
    box.append(el('p', 'muted small', 'Connect an Obsidian vault, or any folder of notes, by starting Water with it:'),
        el('p', 'vault-note', './run.sh --vault ~/path/to/vault'),
        el('p', 'muted small', 'Water then reads it, follows your changes as you write, and saves contexts back into it.'));
    return;
  }
  $('n-vault').textContent = String(vault.notes);
  box.append(el('p', '', vault.name),
      el('p', 'muted small', `Watching ${count(vault.notes, 'note', 'notes')}${vault.converted ? `, ${vault.converted} converted to Markdown` : ''}. `
          + 'Water writes only inside its Water folder there, and to a note only when you apply an edit.'));
  if (vault.skipped) box.append(el('p', 'flag', `${count(vault.skipped, 'file', 'files')} over the limit were skipped.`));
  if (vault.problems.length) {
    const list = el('ul', 'vault-problems');
    list.append(...vault.problems.map((p) => el('li', '', p)));
    box.append(list);
  }
  const tools = el('p', 'tools');
  tools.append(button('Look again now', 'Scan the vault for changes', async () => { await api('POST', 'vault/sync'); await refresh(); await loadVault(); }));
  if (vault.lastWrite) tools.append(el('span', 'muted', 'Last written: ' + vault.lastWrite));
  box.append(tools);
}

$('save-vault').addEventListener('click', () => attempt(async () => {
  const ticket = issuedText !== null && lastReport && lastReport.text === issuedText ? $('ticket').textContent : '';
  const saved = await api('POST', 'vault/save?' + settings(false), ticket);
  $('share-note').textContent = 'Saved to ' + saved.path;
  await loadVault();
}));

// Notes change while you work. The engine counts changes; when its count moves, catch up.
// Quietly: a poll must never clear or replace a message you are reading.
setInterval(async () => {
  if (document.hidden || editing > 0) return;
  try {
    const v = await api('GET', 'version');
    if (v.version !== version) {
      await refresh();
      if (vault) await loadVault();
    }
  } catch (error) {
    // Water stopped, or the network blinked: try again on the next tick.
  }
}, 2500);

function draftTicket(report) {
  issuedText = null;
  saved.hide();                                      // the card described the last copy, not this text
  const card = $('ticket-card');
  card.classList.remove('issued', 'just-issued');
  card.classList.add('draft');
  $('ticket-state').textContent = 'Draft';
  $('ticket-summary').textContent = 'Draft';
  $('r-words').textContent = report.used.toLocaleString();
  $('r-paragraphs').textContent = report.picks.length.toLocaleString();
  $('r-files').textContent = report.sources.length.toLocaleString();
  $('r-date').textContent = 'not yet';
  $('r-serial').textContent = 'No. ----';
  $('strip').replaceChildren();
  $('ticket').hidden = true;
  $('copy-ticket').hidden = true;
  $('share-note').textContent = '';
  $('copy-status').textContent = '';
  $('ticket-fine').textContent = 'Copy the briefing to issue this ticket. It holds fingerprints and counts, never the text.';
  $('share').disabled = report.picks.length === 0;
}

// Leaders need a dotted run between label and value; add it to the static rows once.
for (const row of document.querySelectorAll('.ticket .leaders div')) row.insertBefore(el('span', 'dots'), row.querySelector('dd'));

async function compile() {
  showContext(await api('GET', 'compile?' + settings(true)));
}

const compileSoon = debounce(() => attempt(compile), 160);
$('purpose').addEventListener('input', compileSoon);
$('budget').addEventListener('input', () => { $('budget-out').textContent = Number($('budget').value).toLocaleString(); compileSoon(); });
$('auto-elbow').addEventListener('click', () => attempt(async () => {
  const model = $('target-model').value;
  const res = await api('GET', `compile-v2?budget=0&purpose=${encodeURIComponent($('purpose').value)}&model=${model}&secrets=${includeSecrets}&expand=${expand}`);
  const elbowWords = Math.max(50, Math.min(5000, Math.round((res.report.elbowTokens / 1.33) / 50) * 50));
  $('budget').value = String(elbowWords);
  $('budget-out').textContent = elbowWords.toLocaleString();
  await compile();
  say(`Snapped to optimal elbow (~${res.report.elbowTokens.toLocaleString()} tokens, ${Math.round(res.report.elbowCoverage * 100)}% coverage).`);
}));
$('target-model').addEventListener('change', () => { showTargetLabel(); if (lastReport) showContext(lastReport); });
$('ask-safely').addEventListener('change', () => { if (lastReport) draftTicket(lastReport); });
$('seal-secrets').addEventListener('change', () => { if (lastReport) { draftTicket(lastReport); health.render(lastReport); } });
$('expand').addEventListener('click', () => { expand = !expand; attempt(compile); });
$('time-machine-btn').addEventListener('click', () => attempt(async () => {
  const diff = $('diff');
  if (!diff.hidden && diff.dataset.mode === 'time-machine') {
    diff.hidden = true;
    diff.dataset.mode = '';
    $('time-machine-btn').textContent = 'Compare with last copy';
    return;
  }
  const tm = await api('GET', 'time-machine?' + settings(false));
  if (!tm.hadPrevious) { say('Copy a briefing first to compare changes against it.'); return; }
  diff.replaceChildren(...(tm.segments || []).map((c) => c.op === 'EQUAL' ? document.createTextNode(c.text)
      : el(c.op === 'INSERT' ? 'ins' : 'del', '', c.text)));
  diff.dataset.mode = 'time-machine';
  diff.hidden = false;
  $('time-machine-btn').textContent = 'Hide comparison';
}));

// Draws the text's fingerprint as bars: two bits of each hex digit set a bar's width, two the gap after it.
function drawStrip(hex) {
  $('strip').replaceChildren(...Array.from(hex).flatMap((digit) => {
    const value = parseInt(digit, 16);
    return [el('i', `bar s${value & 3}`), el('i', `s${value >> 2}`)];
  }));
}

const when = (seconds) => new Date(seconds * 1000).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });

$('share').addEventListener('click', () => attempt(async () => {
  const model = $('target-model').value;
  const fmt = model === 'claude' ? 'xml' : 'md';
  const askSafely = $('ask-safely').checked;
  const seal = $('seal-secrets').checked;
  const shared = await api('POST', 'share?' + settings(true) + `&labeled=true&format=${fmt}&askSafely=${askSafely}&seal=${seal}`);
  $('time-machine-btn').hidden = false;
  showContext(shared.report);                       // show exactly the text the ticket is issued for
  const copyText = shared.text || shared.report.text;
  await navigator.clipboard.writeText(copyText);
  issuedText = shared.report.text;
  const card = $('ticket-card');
  card.classList.remove('draft');
  card.classList.add('issued');
  const serial = 'No. ' + shared.textSha256.slice(0, 4) + ' ' + shared.textSha256.slice(4, 8);
  $('ticket-state').textContent = 'Issued';
  $('ticket-summary').textContent = serial + ' \u00B7 Signed';
  $('r-date').textContent = when(shared.issuedAt);
  $('r-serial').textContent = serial;
  $('ticket-fine').textContent = `The bars are the fingerprint of the briefing you copied. Signed by key ${shared.signer}.`;
  $('ticket').textContent = shared.ticket;
  $('ticket').hidden = false;
  $('copy-ticket').hidden = false;
  drawStrip(shared.textSha256);
  void card.offsetWidth;
  card.classList.add('just-issued');
  $('share-note').textContent = 'Briefing copied.';
  $('copy-status').textContent = 'Copied \u00B7 ' + serial;
  saved.show(shared.report, shared, health.rows());
  pool.release();
}));
$('copy-ticket').addEventListener('click', () => attempt(async () => {
  await navigator.clipboard.writeText($('ticket').textContent);
  $('share-note').textContent = 'Ticket copied.';
}));

// ---- check a ticket ----------------------------------------------------------------------

$('check').addEventListener('click', () => attempt(async () => {
  const result = await api('POST', 'check', $('check-ticket').value.trim() + '\n' + $('check-text').value);
  const verdict = $('verdict');
  verdict.className = 'verdict ' + (result.valid ? 'good' : 'bad');
  verdict.textContent = result.valid ? 'Genuine, and it matches this text.'
      : result.signatureValid ? 'The ticket is genuine, but this is not the text it was issued for.' : 'This is not a genuine ticket.';
  if (result.signatureValid) {
    verdict.append(el('small', '', `Signed by key ${result.signer} on ${when(result.issuedAt)}, for ${count(result.words, 'word', 'words')} `
        + `in ${count(result.paragraphs, 'paragraph', 'paragraphs')} from ${count(result.sources, 'file', 'files')}.`));
  }
}));

// ---- find --------------------------------------------------------------------------------

async function search() {
  const query = $('q').value;
  $('hits').replaceChildren();
  $('search-count').textContent = '';
  if (!query.trim()) return;
  const result = await api('GET', 'search?q=' + encodeURIComponent(query));
  $('search-count').textContent = result.count === 0 ? 'Not found.'
      : count(result.count, 'place', 'places') + (result.count > result.hits.length ? `, showing the first ${result.hits.length}.` : '.');
  for (const hit of result.hits) {
    const item = el('li');
    item.append(el('span', 'where', nameOf(hit.doc)), hit.before, el('mark', '', hit.match), hit.after);
    $('hits').append(item);
  }
}

async function suggest() {
  const typed = $('q').value;
  const lastWord = typed.split(/\s+/).pop();
  const list = $('suggestions');
  if (!lastWord || lastWord.length > 64) { list.replaceChildren(); return; }
  const result = await api('GET', 'complete?prefix=' + encodeURIComponent(lastWord) + '&k=6');
  const stem = typed.slice(0, typed.length - lastWord.length);
  list.replaceChildren(...result.suggestions.map((s) => { const o = el('option'); o.value = stem + s.word; return o; }));
}
$('q').addEventListener('input', debounce(() => attempt(async () => { await suggest(); await search(); }), 150));

// ---- tree controls -----------------------------------------------------------------------

const allBranches = () => document.querySelectorAll('.tree details');
$('open-all').addEventListener('click', () => allBranches().forEach((d) => { d.open = true; }));
$('close-all').addEventListener('click', () => allBranches().forEach((d) => { d.open = false; }));
$('go-find').addEventListener('click', () => { $('t-find').open = true; $('q').focus(); });
$('dice').addEventListener('click', () => {
  const themes = lastReport ? lastReport.themes : [];
  if (!themes.length) return;
  const current = $('purpose').value.trim();
  const choices = themes.filter((th) => th.word !== current);
  const from = choices.length ? choices : themes;
  $('purpose').value = from[Math.floor(Math.random() * from.length)].word;
  attempt(compile);
});

// ---- light and dark ----------------------------------------------------------------------
// Follows the system until you choose; your choice is remembered in this browser only.

function applyTheme(choice) {
  if (choice) document.documentElement.dataset.theme = choice;
  else delete document.documentElement.dataset.theme;
  const dark = choice ? choice === 'dark' : window.matchMedia('(prefers-color-scheme: dark)').matches;
  $('theme').textContent = dark ? 'Light' : 'Dark';
  pool.retheme();
}
let themeChoice = null;
try { themeChoice = localStorage.getItem('water-theme'); } catch (e) { /* storage blocked: follow the system */ }
applyTheme(themeChoice === 'dark' || themeChoice === 'light' ? themeChoice : null);
$('theme').addEventListener('click', () => {
  const dark = document.documentElement.dataset.theme ? document.documentElement.dataset.theme === 'dark'
      : window.matchMedia('(prefers-color-scheme: dark)').matches;
  const next = dark ? 'light' : 'dark';
  try { localStorage.setItem('water-theme', next); } catch (e) { /* this session only */ }
  applyTheme(next);
});
window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
  if (!document.documentElement.dataset.theme) applyTheme(null);
});

// ---- session persistence & undo ----------------------------------------------------------

let sessionEnabled = false;
let sessionLocation = '';

const saveSessionSoon = debounce(async () => {
  if (!sessionEnabled || vault || documents.length === 0) return;
  try {
    const q = `purpose=${encodeURIComponent($('purpose').value)}&budget=${$('budget').value}`;
    const res = await api('POST', 'session/save?' + q);
    updateSessionControls(res.saved);
  } catch (e) { /* non-fatal: never interrupt work */ }
}, 400);

function updateSessionControls(saved) {
  const show = sessionEnabled && !vault && (saved || documents.length > 0);
  $('forget-session').hidden = !show;
  $('session-note').hidden = !show;
  if (show) $('session-note').textContent = `Session saved locally in ${sessionLocation}.`;
}

async function loadSession() {
  const info = await api('GET', 'session');
  sessionEnabled = !!info.enabled;
  sessionLocation = info.location || '~/.waterj/session';
  if (info.saved) {
    if (info.purpose) $('purpose').value = info.purpose;
    if (info.budget) {
      $('budget').value = String(info.budget);
      $('budget-out').textContent = Number(info.budget).toLocaleString();
    }
  }
  if (info.carryOver) {
    carryOverText = info.carryOver;
    $('carry-over').value = info.carryOver;
    $('n-carryover').textContent = '1';
  }
  updateSessionControls(info.saved);
}

$('forget-session').addEventListener('click', () => attempt(async () => {
  await api('POST', 'session/forget');
  $('purpose').value = '';
  $('budget').value = '300';
  $('budget-out').textContent = '300';
  carryOverText = '';
  $('carry-over').value = '';
  $('n-carryover').textContent = '';
  updateSessionControls(false);
  await refresh();
  say('Session forgotten and deleted from disk.');
}));

// ---- carry-over note, saved briefings ----------------------------------------------------

const saveCarryOverSoon = debounce(async () => {
  try {
    const res = await api('POST', 'carry-over', $('carry-over').value);
    carryOverText = res.text || '';
    $('n-carryover').textContent = carryOverText.trim() ? '1' : '';
    if (lastReport) showContext(lastReport);
    saveSessionSoon();
  } catch (e) { /* non-fatal */ }
}, 350);

$('carry-over').addEventListener('input', () => {
  carryOverText = $('carry-over').value;
  $('n-carryover').textContent = carryOverText.trim() ? '1' : '';
  saveCarryOverSoon();
});

async function loadBriefings() {
  const res = await api('GET', 'briefings');
  $('t-briefings').hidden = !res.enabled;
  if (!res.enabled) return;
  const items = res.briefings || [];
  $('n-briefings').textContent = items.length ? String(items.length) : '';
  const list = $('briefing-list');
  list.replaceChildren();
  for (const b of items) {
    const row = el('li', 'briefing-row');
    const loadBtn = button(b.name, `${b.purpose || 'General overview'} (${b.budget} words, ${b.model})`, async () => {
      $('purpose').value = b.purpose || '';
      const clamped = Math.max(50, Math.min(5000, b.budget || 300));
      $('budget').value = String(clamped);
      $('budget-out').textContent = clamped.toLocaleString();
      if (['claude', 'gpt', 'gemini', 'local'].includes(b.model)) { $('target-model').value = b.model; showTargetLabel(); }
      $('ask-safely').checked = !!b.askSafely;
      await compile();
      say(`Loaded briefing "${b.name}".`);
    }, 'link b-load');
    const delBtn = button('\u00D7', 'Delete saved briefing', async () => {
      await api('DELETE', 'briefings?name=' + encodeURIComponent(b.slug));
      await loadBriefings();
    }, 'link quiet');
    row.append(loadBtn, delBtn);
    list.append(row);
  }
}

$('save-briefing').addEventListener('click', () => attempt(async () => {
  const name = $('briefing-name').value.trim();
  if (!name) { $('briefing-name').focus(); return; }
  const q = `name=${encodeURIComponent(name)}&purpose=${encodeURIComponent($('purpose').value)}`
      + `&budget=${$('budget').value}&model=${encodeURIComponent($('target-model').value)}`
      + `&askSafely=${$('ask-safely').checked}`;
  await api('POST', 'briefings?' + q);
  $('briefing-name').value = '';
  await loadBriefings();
  say(`Saved briefing "${name}".`);
}));

// ---- keyboard shortcuts & paste-anything -------------------------------------------------

const isTyping = () => {
  const a = document.activeElement;
  if (!a) return false;
  return a.tagName === 'INPUT' || a.tagName === 'TEXTAREA' || a.tagName === 'SELECT' || a.isContentEditable;
};

window.addEventListener('paste', (event) => {
  if (isTyping()) return;
  const text = event.clipboardData ? event.clipboardData.getData('text/plain') : '';
  if (!text || text.trim().length < 20) return;
  event.preventDefault();
  attempt(async () => {
    const firstLine = text.trim().split(/\r?\n/)[0].replace(/[^A-Za-z0-9 _.-]/g, '').trim().slice(0, 40) || 'pasted-note';
    const name = firstLine.endsWith('.txt') || firstLine.endsWith('.md') ? firstLine : firstLine + '.txt';
    await api('POST', 'documents?name=' + encodeURIComponent(name), text);
    await refresh();
    say(`Added "${name}" from clipboard.`);
  });
});

document.addEventListener('keydown', (event) => {
  if ((event.metaKey || event.ctrlKey) && !event.shiftKey && event.key.toLowerCase() === 'z') {
    if (isTyping()) return;
    event.preventDefault();
    attempt(async () => {
      const res = await api('POST', 'undo');
      if (res.undone) { await refresh(); say('Undid last sandbox change.'); }
    });
    return;
  }
  if (event.metaKey || event.ctrlKey || event.altKey || isTyping()) return;
  if (event.key === '/') {
    event.preventDefault();
    $('t-purpose').open = true;
    $('purpose').focus();
  } else if (event.key.toLowerCase() === 'c' && !window.getSelection().toString()) {
    const shareBtn = $('share');
    if (shareBtn && !shareBtn.disabled) {
      event.preventDefault();
      shareBtn.click();
    }
  }
});

const XREF_STOPS = new Set(['that', 'this', 'with', 'from', 'have', 'were', 'been', 'will', 'would', 'could',
  'should', 'their', 'there', 'where', 'which', 'about', 'other', 'these', 'those', 'into', 'than', 'then',
  'when', 'what', 'also', 'only', 'just', 'more', 'most', 'some', 'such', 'very', 'over', 'after', 'before',
  'theorem', 'lemma', 'proof', 'import', 'exact', 'intro', 'where', 'section']);

function buildCrossLinks(picks) {
  const n = picks.length;
  if (n < 2) return [];
  const tokenSets = picks.map((p) => {
    const words = (p.text || '').toLowerCase().match(/[a-z][a-z0-9_]{4,}/g) || [];
    const s = new Set();
    for (const w of words) if (!XREF_STOPS.has(w)) s.add(w);
    return s;
  });
  const df = new Map();
  for (const s of tokenSets) for (const w of s) df.set(w, (df.get(w) || 0) + 1);

  const out = new Array(n);
  for (let i = 0; i < n; i++) {
    const cands = [];
    for (let j = 0; j < n; j++) {
      if (i === j) continue;
      let score = 0;
      let bestWord = '';
      let bestIdf = 0;
      for (const w of tokenSets[i]) {
        if (!tokenSets[j].has(w)) continue;
        const d = df.get(w) || 1;
        if (d > Math.max(2, Math.floor(n * 0.5))) continue; // skip overly common words
        const idf = Math.log((n + 1) / (d + 0.5));
        score += idf;
        if (idf > bestIdf) { bestIdf = idf; bestWord = w; }
      }
      if (score > 0 && bestWord) {
        const crossDocBonus = picks[i].doc !== picks[j].doc ? 1.5 : 1.0;
        cands.push({ toIdx: j, score: score * crossDocBonus, shared: bestWord });
      }
    }
    cands.sort((a, b) => b.score - a.score || a.toIdx - b.toIdx);
    out[i] = cands.slice(0, 2);
  }
  return out;
}

if ($('toggle-url')) {
  $('toggle-url').addEventListener('click', () => {
    const bar = $('url-bar');
    bar.hidden = !bar.hidden;
    if (!bar.hidden) $('url-input').focus();
  });
  const pullUrl = () => attempt(async () => {
    const raw = $('url-input').value.trim();
    if (!raw) return;
    const btn = $('url-pull');
    btn.disabled = true;
    say('Pulling URL directly to this computer...');
    try {
      const res = await api('POST', 'fetch-url?url=' + encodeURIComponent(raw));
      $('url-input').value = '';
      $('url-bar').hidden = true;
      await refresh();
      const kb = Math.max(1, Math.round(res.bytes / 1024));
      say(`Pulled ${res.doc.name} (${kb} KB) — converted & cleaned 100% locally.`);
    } finally {
      btn.disabled = false;
    }
  });
  $('url-pull').addEventListener('click', pullUrl);
  $('url-input').addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); pullUrl(); } });
}

async function loadBigCorpus() {
  const b = await api('GET', 'big-corpus');
  bigCorpusStats = b;
  const bar = $('big-bar');
  if (!bar) return;
  bar.hidden = !b.connected;
  if (!b.connected) return;
  const mb = (b.scannedBytes / (1024 * 1024)).toFixed(1);
  $('big-meta').textContent = `Archive: ${b.name} · ${b.scannedFiles.toLocaleString()} files (${mb} MB) → ${b.loadedFiles} loaded in ${Math.round(b.scanMs)} ms`;
  if (b.query) $('big-query').value = b.query;
}

if ($('big-scan')) {
  const runBigScan = () => attempt(async () => {
    const q = $('big-query').value.trim();
    const btn = $('big-scan');
    btn.disabled = true;
    say('Streaming archive across CPU cores...');
    try {
      const res = await api('POST', 'big-corpus/scan?q=' + encodeURIComponent(q));
      bigCorpusStats = { ...res, connected: true };
      const mb = (res.scannedBytes / (1024 * 1024)).toFixed(1);
      $('big-meta').textContent = `Archive scanned: ${res.scannedFiles.toLocaleString()} files (${mb} MB) → ${res.loadedFiles} loaded in ${Math.round(res.scanMs)} ms`;
      if (q) $('purpose').value = q;
      await refresh();
      say(`Scanned ${res.scannedFiles.toLocaleString()} files (${mb} MB) in ${(res.scanMs / 1000).toFixed(2)} s.`);
    } finally {
      btn.disabled = false;
    }
  });
  $('big-scan').addEventListener('click', runBigScan);
  $('big-query').addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); runBigScan(); } });
}

if ($('mode-pool') && $('mode-spine')) {
  const setVizMode = (mode) => {
    const isSpine = mode === 'spine';
    $('mode-pool').classList.toggle('active', !isSpine);
    $('mode-pool').setAttribute('aria-pressed', String(!isSpine));
    $('mode-spine').classList.toggle('active', isSpine);
    $('mode-spine').setAttribute('aria-pressed', String(isSpine));
    $('spine-export').hidden = !isSpine;
    $('pool').hidden = isSpine;
    $('pool-hint').textContent = isSpine
      ? 'Hover any label or filament to inspect; click to jump to that passage in the Briefing.'
      : 'Throw a tile up to pin it, or hook it with the line. Scroll down: it keeps going.';
    if (isSpine) window.spine.show();
    else window.spine.hide();
  };
  $('mode-pool').addEventListener('click', () => setVizMode('pool'));
  $('mode-spine').addEventListener('click', () => setVizMode('spine'));
  $('spine-export').addEventListener('click', () => window.spine.exportPng());
}

showTargetLabel();
attempt(async () => { await loadVault(); await loadBigCorpus(); await loadSession(); await loadBriefings(); await refresh(); });
