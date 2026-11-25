// Check the answer: verifies every [file ¶n] citation and quoted sentence in a pasted AI reply
// using the Java suffix-array engine (/api/check-answer). Builds all DOM with textContent only.
'use strict';

(() => {
  const tabBriefing = $('tab-briefing');
  const tabCheck = $('tab-check');
  const panelBriefing = $('panel-briefing');
  const panelCheck = $('panel-check');
  const input = $('reply-input');
  const runBtn = $('reply-run');
  const unsealBtn = $('reply-unseal');
  const clearBtn = $('reply-clear');
  const summary = $('reply-summary');
  const list = $('reply-claims');

  function showTab(which) {
    const checking = which === 'check';
    tabBriefing.classList.toggle('active', !checking);
    tabCheck.classList.toggle('active', checking);
    tabBriefing.setAttribute('aria-selected', String(!checking));
    tabCheck.setAttribute('aria-selected', String(checking));
    panelBriefing.hidden = checking;
    panelCheck.hidden = !checking;
    if (checking) input.focus();
  }

  tabBriefing.addEventListener('click', () => showTab('briefing'));
  tabCheck.addEventListener('click', () => showTab('check'));

  async function verifyReply() {
    const text = input.value;
    if (!text.trim()) {
      summary.className = 'reply-summary muted small';
      summary.textContent = 'Paste an AI answer containing quotes or [file ¶n] citations to check.';
      list.replaceChildren();
      return;
    }
    const report = await api('POST', 'check-answer', text);
    renderReport(report, text);
  }

  // The sentence a citation backs, as the engine reads it: back to the previous full stop or line.
  function claimAround(text, start, end) {
    let from = start;
    while (from > 0 && start - from < 240) {
      const c = text[from - 1];
      if (c === '\n' || (/[.!?]/.test(c) && /\s/.test(text[from] || '') && from < start)) break;
      from--;
    }
    return text.slice(from, end).trim();
  }

  function renderReport(report, text) {
    list.replaceChildren();
    if (report.total === 0) {
      summary.className = 'reply-summary muted small';
      summary.textContent = 'No quoted sentences (4+ words) or [file \u00B6n] citations found in this reply.';
      return;
    }
    const parts = [];
    if (report.found) parts.push(`${report.found} found`);
    const wrongCites = report.claims.filter((c) => c.status === 'CLOSE' && c.kind === 'CITATION').length;
    const altered = report.close - wrongCites;
    if (wrongCites) parts.push(`${wrongCites} ${wrongCites === 1 ? 'citation does' : 'citations do'} not match the file`);
    if (altered) parts.push(`${altered} altered`);
    if (report.missing) parts.push(`${report.missing} not in your files`);
    if (report.locked) parts.push(`${report.locked} in locked files`);
    summary.className = 'reply-summary small ' + (report.missing || report.locked || report.close ? 'warn' : 'good');
    summary.textContent = `${parts.join(' \u00B7 ')} (${report.ms.toFixed(1)} ms)`;

    for (const c of report.claims) {
      const statusClass = c.status === 'FOUND' ? 'found'
        : c.status === 'CLOSE' ? (c.kind === 'CITATION' ? 'wrong' : 'close')
        : c.status === 'LOCKED' ? 'locked' : 'missing';
      const item = el('article', 'claim ' + statusClass);
      const head = el('div', 'claim-head');
      const pillText = c.status === 'FOUND' ? (c.kind === 'CITATION' ? 'matches' : 'found')
        : c.status === 'CLOSE' ? (c.kind === 'CITATION' ? 'does not match' : 'altered quote')
        : c.status === 'LOCKED' ? 'locked file' : 'not in your files';
      const pill = el('span', 'claim-pill ' + statusClass, pillText);
      const kind = el('span', 'muted small', c.kind === 'CITATION' ? 'citation' : 'quote');
      const where = el('span', 'claim-where small', c.detail);
      head.append(pill, kind, where);

      const quote = el('p', 'claim-raw');
      if (c.kind === 'QUOTE') quote.textContent = `\u201C${c.raw}\u201D`;
      else {
        const said = claimAround(text, c.replyStart, c.replyStart).replace(/\s+$/, '');
        if (said) quote.append(said + ' ');
        quote.append(el('span', 'claim-cite', c.raw));
      }
      item.append(head, quote);

      if (c.status === 'CLOSE' && c.kind === 'CITATION' && c.diff && c.diff.length > 0) {
        // The file is right and the reply is not: name both numbers, strike neither.
        const fileSays = c.diff.filter((seg) => seg.op === 'DELETE').map((seg) => seg.text).join(', ');
        const replySays = c.diff.filter((seg) => seg.op === 'INSERT').map((seg) => seg.text).join(', ');
        const box = el('p', 'claim-diff small');
        if (fileSays) box.append(el('span', 'muted', 'File says '), el('span', 'num-file', fileSays), el('span', 'muted', ', reply says '));
        else box.append(el('span', 'muted', 'Reply says '));
        box.append(el('span', 'num-reply', replySays));
        item.append(box);
        if (c.snippet) item.append(el('p', 'claim-snippet small muted', c.snippet));
      } else if (c.status === 'CLOSE' && c.diff && c.diff.length > 0) {
        const diffBox = el('p', 'claim-diff diff small');
        diffBox.append(el('span', 'muted', 'File vs reply: '));
        for (const seg of c.diff) {
          if (seg.op === 'EQUAL') diffBox.append(document.createTextNode(seg.text));
          else diffBox.append(el(seg.op === 'INSERT' ? 'ins' : 'del', '', seg.text));
        }
        item.append(diffBox);
      } else if (c.snippet) {
        item.append(el('p', 'claim-snippet small muted', c.snippet));
      }
      if ((c.status === 'FOUND' || c.status === 'CLOSE') && c.doc >= 0 && c.paragraph >= 0 && typeof pool !== 'undefined' && pool.focus) {
        const jump = button('Show in pool', 'Highlight this paragraph in the pool', () => pool.focus(c.doc, c.paragraph));
        const foot = el('p', 'claim-foot small');
        foot.append(jump);
        item.append(foot);
      }
      list.append(item);
    }
  }

  runBtn.addEventListener('click', () => attempt(verifyReply));
  unsealBtn.addEventListener('click', () => attempt(async () => {
    if (!input.value.trim()) return;
    const res = await api('POST', 'unseal', input.value);
    input.value = res.text;
    summary.className = 'reply-summary small ' + (res.restored > 0 ? 'good' : 'muted');
    summary.textContent = res.restored > 0
      ? `Restored ${res.restored} sealed value(s) locally from RAM.`
      : 'No sealed session placeholders found in this reply.';
  }));
  clearBtn.addEventListener('click', () => {
    input.value = '';
    summary.textContent = '';
    list.replaceChildren();
    input.focus();
  });
  input.addEventListener('keydown', (e) => {
    if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
      e.preventDefault();
      attempt(verifyReply);
    }
  });
})();
