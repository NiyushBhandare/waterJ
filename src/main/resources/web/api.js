// Shared HTTP and DOM helpers for Water's page. Everything inserts text via textContent only,
// so nothing from a file can ever become markup. Strict Content-Security-Policy stays intact.
'use strict';

const token = document.querySelector('meta[name="water-token"]').content;
const $ = (id) => document.getElementById(id);
const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;

async function api(method, path, body) {
  const res = await fetch('/api/' + path, { method, body, headers: { 'X-Water-Token': token } });
  const data = await res.json();
  if (!res.ok) throw new Error(data.error || 'The request failed.');
  return data;
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function button(label, title, onClick, className = 'link') {
  const b = el('button', className, label);
  b.type = 'button';
  if (title) b.title = title;
  b.addEventListener('click', (event) => { event.preventDefault(); attempt(onClick); });
  return b;
}

const count = (n, one, many) => n.toLocaleString() + ' ' + (n === 1 ? one : many);
const listing = (items) => items.length < 2 ? items.join('') : items.slice(0, -1).join(', ') + ' and ' + items[items.length - 1];

function say(message) {
  $('status').textContent = message || '';
  $('status').hidden = !message;
}

async function attempt(work) {
  try {
    say('');
    await work();
  } catch (error) {
    say(error.message);
  }
}

function debounce(fn, ms) {
  let timer;
  return (...args) => { clearTimeout(timer); timer = setTimeout(() => fn(...args), ms); };
}
