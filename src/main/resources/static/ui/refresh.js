// 5초마다 같은 주소를 다시 읽어 main과 메뉴의 할 일의 수만 바꾼다. 이 파일이 없어도 화면과 버튼은 된다.
const INTERVAL = 5000;
const TIMEOUT = 15000;
// 화면을 바꾸지 않고 쉰 지 이만큼 지나면 그렇다고 말한다. 버튼을 스쳐 한 번 건너뛴 것까지 말하면 어지럽다.
const QUIET = 10000;
const status = document.getElementById('refresh-status');
let updatedAt = new Date();
let running = false;

// 글을 골라 복사하려는 중이다. 또는 버튼을 누르려는 중이다. 이때 바꾸면 "취소"를 누르려던 자리에 "다시 시도"가 올 수 있다.
// 칸을 고르거나 고친 뒤에도 바꾸지 않는다. 적은 것이 사라진다(hasChanged는 form.js에 있다).
// 누르다 만 버튼에도 초점이 남으므로 keyboard로 고른 것(:focus-visible)만 본다. link는 새 tab에서 연 뒤에도 초점이 남아, 초점으로는 보지 않는다. 손가락으로 누르는 기기에서는 누른 뒤에도 :hover가 남는다.
const HOVER = matchMedia('(hover: hover)').matches ? ':hover, ' : '';
const PRESSING = `main button:is(${HOVER}:focus-visible, :active), main .button:is(${HOVER}:active)`;
// 쉬는 이유. 쉬지 않으면 없다.
function busy() {
  if (document.querySelector('main :is(input, textarea, select):focus') || hasChanged(document.querySelector('main'))) return '적는 동안';
  if (!document.getSelection().isCollapsed) return '글을 고른 동안';
  if (document.querySelector(PRESSING)) return '버튼 위에 있는 동안';
}

// 같은 말이면 그대로 둔다. role=status라서 바뀔 때마다 screen reader가 읽는다.
let told = '';
function tell(text, paused = false, link = false) {
  if (text === told) return;
  told = text;
  status.classList.toggle('paused', paused);
  status.replaceChildren(text);
  if (link) {
    // 여기서 바꾸면 적은 것이 사라진다. 새 tab에서 연다.
    const latest = Object.assign(document.createElement('a'), { href: location.href, target: '_blank', textContent: '새 내용 보기' });
    status.append(' ', latest);
  }
}
const shown = () => `${updatedAt.toLocaleTimeString('ko-KR', { timeStyle: 'short' })}의 내용입니다.`;

// 쉬는 동안 서버의 화면이 달라졌는지. "3분 전"은 저절로 바뀌므로 제목과 상태와 질문과 버튼만 견준다. 버튼의 글은 form.js가 바꾸기도 한다.
const outline = main => [...main.querySelectorAll('h1, h2, legend, .badge, button')].map(it => it.dataset.original ?? it.textContent).join('\n');

function tellPaused(reason, next) {
  if (outline(document.querySelector('main')) !== outline(next)) tell('이 화면의 내용이 바뀌었습니다.', true, true);
  else tell(new Date() - updatedAt < QUIET ? '' : `${reason} 새로 고치지 않습니다. ${shown()}`, true);
}

async function refresh() {
  // 앞의 것이 아직 오지 않았거나 보이지 않으면 쉰다. 적는 중에도 메뉴의 수는 바꾼다.
  // form을 보내고 다음 화면을 기다리는 동안(sending은 form.js에 있다)에도 쉰다. 바꾸면 누른 버튼이 다시 누를 수 있는 것처럼 보인다.
  if (running || sending || document.hidden) return;
  running = true;
  try {
    const response = await fetch(location.href, { cache: 'no-store', signal: AbortSignal.timeout(TIMEOUT) });
    const html = await response.text();
    if (sending) return;
    // 로그인이 끝나 로그인하는 화면으로 옮겨졌다.
    if (response.redirected) {
      if (busy()) tell('로그인이 끝났습니다. 적던 것은 복사해 두고 다시 로그인해 주세요.');
      else location.reload();
      return;
    }
    if (!response.ok) throw new Error(response.status);
    const page = new DOMParser().parseFromString(html, 'text/html');
    const next = page.querySelector('main');
    const count = document.getElementById('inbox-count');
    if (count) count.textContent = page.getElementById('inbox-count')?.textContent ?? '';
    const reason = busy();
    if (reason) return tellPaused(reason, next);
    // 닿았으므로 앞에서 닿지 않는다고 적은 것도 지운다.
    tell('');
    replace(document.querySelector('main'), next);
    updatedAt = new Date();
  } catch {
    tell(`서버에 연결할 수 없습니다. ${shown()}`);
  } finally {
    running = false;
  }
}

function replace(current, next) {
  // 펼쳐 둔 것, 안에서 내려 읽던 자리, keyboard로 고른 자리를 그대로 둔다. 모두 id로 찾는다.
  for (const details of next.querySelectorAll('details[id]')) {
    const before = document.getElementById(details.id);
    // 같을 때도 적으면 글자가 달라져 바뀐 화면으로 보인다.
    if (before && details.open !== before.open) details.open = before.open;
  }
  if (withoutTokens(current) === withoutTokens(next)) return copyTokens(current, next);
  const focused = document.activeElement?.id;
  const scrolled = [...current.querySelectorAll(`[id], ${WRITTEN}`)].filter(it => it.scrollTop || it.scrollLeft).map(it => [finderOf(it), it.scrollTop, it.scrollLeft]);
  // 위에 줄이 늘거나 줄어도 읽던 곳이 밀리지 않게, 바꾼 뒤에도 같은 높이에 둔다. 맨 위를 보고 있으면 새 것이 보이게 그대로 둔다.
  const anchor = scrollY > 0 ? anchorOf(current, next) : undefined;
  const top = anchor?.getBoundingClientRect().top;
  current.replaceWith(next);
  if (anchor) scrollBy(0, document.getElementById(anchor.id).getBoundingClientRect().top - top);
  for (const [find, top, left] of scrolled) find()?.scrollTo(left, top);
  if (focused) document.getElementById(focused)?.focus({ preventScroll: true });
}

// agent의 글에 든 code와 표에는 id가 없다. 몇 번째인지로 찾는다.
const WRITTEN = '.markdown :is(pre, table)';
function finderOf(element) {
  if (element.id) return () => document.getElementById(element.id);
  const id = element.closest('[id]').id;
  const index = [...document.getElementById(id).querySelectorAll(WRITTEN)].indexOf(element);
  return () => document.getElementById(id)?.querySelectorAll(WRITTEN)[index];
}

// 지금 보이는 것부터 아래로, 바꾼 뒤에도 제자리에 있는 것 가운데 첫 번째. 다른 자리로 옮겨 간 줄을 따라가면 화면이 튄다.
function anchorOf(current, next) {
  const places = new Map([...next.querySelectorAll('[id]')].map((it, index) => [it.id, index]));
  const kept = unmoved([...current.querySelectorAll('[id]')].filter(it => places.has(it.id)), it => places.get(it.id));
  const shown = kept.filter(it => it.getBoundingClientRect().bottom > 0);
  // 위로 넘어간 것은 안에 id가 있는 것이 없을 때만 본다. 긴 묶음의 시작은 읽던 곳이 아니다.
  return shown.find(it => it.getBoundingClientRect().top >= 0 || !shown.some(other => other !== it && it.contains(other)));
}

// 서로의 순서가 그대로인 것을 가장 많이 남긴다. 빠진 것이 자리를 옮긴 것이다. 보이지 않는 위쪽까지 함께 보아야 맨 위로 올라간 줄을 알 수 있다.
function unmoved(items, placeOf) {
  const lengths = [];
  for (let i = items.length - 1; i >= 0; i--) {
    lengths[i] = 1;
    for (let j = i + 1; j < items.length; j++) if (placeOf(items[j]) > placeOf(items[i])) lengths[i] = Math.max(lengths[i], lengths[j] + 1);
  }
  let left = Math.max(...lengths);
  let last = -1;
  return items.filter((it, index) => {
    if (lengths[index] !== left || placeOf(it) < last) return false;
    last = placeOf(it);
    left--;
    return true;
  });
}

// 로그인이 있는 서버의 form에는 CSRF token이, 일을 맡기는 form에는 한 번만 접수하게 하는 key가 숨어 있다. 그릴 때마다 글자가 다르다. 그것만 바뀌었으면 화면을 그대로 두고 값만 옮긴다.
const TOKENS = 'input[type=hidden]:is([name=_csrf], [name=key])';
const withoutTokens = main => main.innerHTML.replaceAll(/(name="(?:_csrf|key)" value=")[^"]*/g, '$1');
function copyTokens(current, next) {
  const tokens = next.querySelectorAll(TOKENS);
  current.querySelectorAll(TOKENS).forEach((input, index) => { input.value = tokens[index].value; });
}

setInterval(refresh, INTERVAL);
// 쉰다고 말했으면 그 까닭이 끝나자마자 새로 고친다.
setInterval(() => { if (status.matches('.paused:not(:empty)') && !busy()) refresh(); }, 1000);
document.addEventListener('visibilitychange', refresh);
