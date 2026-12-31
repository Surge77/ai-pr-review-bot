const KEY = 'dashboard-api-key';
const status = document.getElementById('status');
const login = document.getElementById('login');
const keyInput = document.getElementById('key');
const reviews = document.getElementById('reviews');
const cards = new Map(); // delivery id -> elements of that review's card

const client = new StompJs.Client({
  webSocketFactory: () => new SockJS('/ws'),
  reconnectDelay: 2000,
  onConnect: () => {
    show('connected', 'up');
    login.hidden = true;
    client.subscribe('/topic/progress', (msg) => render(JSON.parse(msg.body)));
  },
  // The server answers a wrong key with an ERROR frame; retrying would not help.
  onStompError: () => {
    sessionStorage.removeItem(KEY);
    login.hidden = false;
    client.deactivate();
    show('access denied — check the API key', 'down');
  },
  onWebSocketClose: () => {
    if (client.active) show('disconnected — retrying…', 'down');
  },
});

function connect(key) {
  sessionStorage.setItem(KEY, key);
  client.connectHeaders = { 'X-API-Key': key };
  show('connecting…', '');
  client.activate();
}

function show(text, className) {
  status.textContent = text;
  status.className = className;
}

// Repository and file names come from pull requests, i.e. from strangers. They are
// only ever set as text, never parsed as HTML.
function element(tag, className, text) {
  const el = document.createElement(tag);
  el.className = className;
  el.textContent = text;
  return el;
}

function card(e) {
  if (!cards.has(e.deliveryId)) {
    const section = element('section', 'review', '');
    const bar = element('div', 'bar', '');
    const fill = element('span', '', '');
    const feed = element('ul', '', '');
    bar.append(fill);
    section.append(element('h2', '', `${e.repoFullName}#${e.prNumber}`), bar, feed);
    reviews.prepend(section);
    cards.set(e.deliveryId, { fill, feed });
  }
  return cards.get(e.deliveryId);
}

function render(e) {
  const { fill, feed } = card(e);
  if (e.filesTotal > 0) {
    fill.style.width = `${Math.round((e.filesDone / e.filesTotal) * 100)}%`;
  }
  const li = element('li', e.stage, '');
  li.append(
    element('span', 'stage', e.stage),
    element('span', 'message', e.message),
    element('time', '', new Date(e.timestamp).toLocaleTimeString()),
  );
  feed.prepend(li);
}

login.addEventListener('submit', (event) => {
  event.preventDefault();
  connect(keyInput.value);
  keyInput.value = '';
});

const savedKey = sessionStorage.getItem(KEY);
if (savedKey) connect(savedKey);
