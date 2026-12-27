'use strict';
const $ = id => document.getElementById(id);
const view = { state: '', endpoint: '', rows: 50 };
const WORD = { pending: 'Waiting', sending: 'Sending', delivered: 'Delivered', dead: 'Dead',
  active: 'Active', paused: 'Paused', disabled: 'Disabled' };

// Everything goes in as text, never as HTML: URLs, payloads and replies come from other people's systems.
function el(tag, props, ...children) {
  const node = Object.assign(document.createElement(tag), props);
  node.append(...children.filter(c => c !== null && c !== undefined && c !== ''));
  return node;
}

async function api(path, method = 'GET') {
  const res = await fetch('api/' + path, { method, headers: { 'X-Webhooks-Admin': '1' } });
  const body = await res.json().catch(() => ({ message: 'The server gave no usable answer' }));
  if (!res.ok) throw new Error(body.message);
  return body;
}

function when(iso) {
  const seconds = Math.round((new Date(iso) - Date.now()) / 1000);
  const units = [['day', 86400], ['hour', 3600], ['minute', 60], ['second', 1]];
  const [unit, size] = units.find(([, s]) => Math.abs(seconds) >= s) || units[3];
  const text = new Intl.RelativeTimeFormat('en', { numeric: 'auto' }).format(Math.trunc(seconds / size), unit);
  return el('time', { dateTime: iso, title: new Date(iso).toLocaleString(), textContent: text });
}

const plural = (n, one, many = one + 's') => `${n.toLocaleString('en')} ${n === 1 ? one : many}`;

function toast(text) {
  $('toast').textContent = text;
  $('toast').classList.add('on');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => $('toast').classList.remove('on'), 3500);
}

async function act(path) {
  try {
    toast((await api(path, 'POST')).message);
  } catch (e) {
    toast(e.message);
  }
  await refresh();
}

function button(text, onclick) {
  return el('button', { type: 'button', textContent: text, onclick });
}

function showEndpoints(list) {
  const sum = key => list.reduce((n, e) => n + e[key], 0);
  const dead = sum('dead'), waiting = sum('waiting');
  $('summary').textContent = !list.length ? 'No endpoints registered yet'
    : dead ? `${plural(dead, 'delivery needs', 'deliveries need')} a person` + (waiting ? `, ${waiting.toLocaleString('en')} waiting` : '')
    : waiting ? `${plural(waiting, 'delivery', 'deliveries')} waiting` : 'Everything is delivered';
  $('endpoints').replaceChildren(...list.map(e => el('li', { className: 'endpoint' },
    el('div', { className: 'url', textContent: e.url }),
    el('div', { className: 'meta' }, el('span', { className: 'state ' + e.status, textContent: WORD[e.status] }),
      ` · ${e.owner} · `, el('b', { textContent: e.deliveredLastDay.toLocaleString('en') }), ' delivered in 24 h · ',
      el('b', { textContent: e.waiting.toLocaleString('en') }), ' waiting · ',
      el('b', { textContent: e.dead.toLocaleString('en') }), ' dead',
      e.eventTypes.length ? ` · only ${e.eventTypes.join(', ')}` : ''),
    e.lastError && (e.waiting || e.dead) ? el('div', { className: 'why', textContent: e.lastError }) : null,
    el('div', { className: 'actions' },
      button('Show', () => { view.endpoint = e.id; view.url = e.url; view.rows = 50; refresh(); }),
      e.dead ? button('Resend dead', () => act(`endpoints/${e.id}/replay-dead`)) : null,
      e.status === 'active' ? button('Pause', () => act(`endpoints/${e.id}/pause`))
        : button('Resume', () => act(`endpoints/${e.id}/resume`))))));
  if (!list.length) $('endpoints').replaceChildren(el('li', { className: 'empty', textContent: 'Register one with webhooks.registerEndpoint(…) and it appears here.' }));
}

function showDeliveries(list, more) {
  $('scope').hidden = !view.endpoint;
  if (view.endpoint) {
    $('scope').replaceChildren(`Only ${view.url} `, button('Show all endpoints', () => { view.endpoint = ''; refresh(); }));
  }
  $('deliveries').replaceChildren(...list.map(d => el('li', {},
    el('button', { type: 'button', className: 'delivery', onclick: () => open(d.id) },
      el('span', { className: 'state ' + d.state, textContent: WORD[d.state] }),
      el('span', { className: 'type', textContent: d.type }),
      when(d.createdAt),
      d.lastError ? el('span', { className: 'why' }, d.lastError, d.nextAttemptAt ? '. Next try ' : '',
        d.nextAttemptAt ? when(d.nextAttemptAt) : null) : null))));
  if (!list.length) $('deliveries').replaceChildren(el('li', { className: 'empty', textContent: view.state ? 'None in this state.' : 'Nothing published yet.' }));
  $('more').hidden = !more;
}

async function open(id) {
  try {
    const { delivery: d, payload, history } = await api('deliveries/' + id);
    let pretty = payload;
    try { pretty = JSON.stringify(JSON.parse(payload), null, 2); } catch { /* show it as it is */ }
    const finished = d.state === 'dead' || d.state === 'delivered';
    $('detail').replaceChildren(
      el('div', { className: 'top' },
        el('div', {}, el('h2', { id: 'detail-title', textContent: d.type }),
          el('div', { className: 'meta' }, el('span', { className: 'state ' + d.state, textContent: WORD[d.state] }), ` · ${d.owner} · ${d.url}`),
          el('div', { className: 'meta', textContent: 'webhook-id ' + d.eventId })),
        button('Close', () => $('detail').close())),
      el('h3', { textContent: plural(history.length, 'attempt') }),
      el('ul', { className: 'timeline' }, ...history.map(a => el('li', {},
        el('div', { className: 'meta' }, el('span', { className: 'state ' + (a.outcome || 'pending'), textContent: a.outcome === 'delivered' ? 'Delivered' : a.outcome ? 'Failed' : 'No result' }),
          ' ', when(a.startedAt), a.durationMs === null ? '' : ` · took ${a.durationMs.toLocaleString('en')} ms`),
        el('div', { textContent: a.outcome ? a.detail || `The receiver replied ${a.statusCode}` : d.state === 'sending' && a.number === d.attempts ? 'In progress now' : 'The app stopped before it could record what happened' }),
        a.response ? el('pre', { textContent: a.response }) : null))),
      el('h3', { textContent: 'Payload' }), el('pre', { textContent: pretty }),
      finished ? el('p', {}, button('Send again', async () => { $('detail').close(); await act(`deliveries/${d.id}/replay`); })) : '');
    if (!$('detail').open) $('detail').showModal();
  } catch (e) {
    toast(e.message);
  }
}

let latest = 0;
async function refresh() {
  const mine = ++latest;
  try {
    const endpoints = await api('endpoints');
    let rows = [], page, before = '';
    do {
      page = await api(`deliveries?state=${view.state}&endpoint=${view.endpoint}&before=${before}`);
      rows = rows.concat(page);
      before = page.length ? page.at(-1).id : '';
    } while (page.length === 50 && rows.length < view.rows);
    if (mine !== latest) return;   // a newer click already asked for something else
    const focused = document.activeElement?.closest('#endpoints, #deliveries');
    if (focused && mine !== 1 && refresh.auto) return;   // do not pull a button out from under the keyboard
    showEndpoints(endpoints);
    showDeliveries(rows, page.length === 50);
  } catch (e) {
    if (mine === latest) $('summary').textContent = 'Could not load: ' + e.message;
  }
}

$('filters').addEventListener('click', e => {
  if (!e.target.dataset || e.target.dataset.state === undefined) return;
  view.state = e.target.dataset.state;
  view.rows = 50;
  for (const b of $('filters').children) b.setAttribute('aria-pressed', b === e.target);
  refresh();
});
$('more').onclick = () => { view.rows += 50; refresh(); };
$('detail').addEventListener('click', e => { if (e.target === $('detail')) $('detail').close(); });
refresh();
setInterval(async () => {
  if (document.hidden || $('detail').open) return;
  refresh.auto = true;
  await refresh();
  refresh.auto = false;
}, 3000);
