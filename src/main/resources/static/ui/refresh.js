// 5초마다 같은 주소를 다시 읽어 main과 메뉴의 할 일의 수만 바꾼다. 이 파일이 없어도 화면과 버튼은 된다.
const INTERVAL = 5000;
const TIMEOUT = 15000;
const status = document.getElementById('refresh-status');
let updatedAt = new Date();
let running = false;

// 글을 골라 복사하려는 중이다. 또는 버튼을 누르려는 중이다. 이때 바꾸면 "취소"를 누르려던 자리에 "다시 맡기기"가 올 수 있다.
// 칸을 고르거나 고친 뒤에도 바꾸지 않는다. 적은 것이 사라진다(hasChanged는 form.js에 있다).
const busy = () =>
  !document.getSelection().isCollapsed ||
  document.querySelector('main :is(button, .button):is(:hover, :focus, :active), main :is(input, textarea, select):focus') !== null ||
  hasChanged(document.querySelector('main'));

async function refresh() {
  // 앞의 것이 아직 오지 않았거나 보이지 않으면 쉰다. 적는 중에도 메뉴의 수는 바꾼다.
  if (running || document.hidden) return;
  running = true;
  try {
    const response = await fetch(location.href, { cache: 'no-store', signal: AbortSignal.timeout(TIMEOUT) });
    // 로그인이 끝나 로그인하는 화면으로 옮겨졌다.
    if (response.redirected) return busy() || location.reload();
    if (!response.ok) throw new Error(response.status);
    const page = new DOMParser().parseFromString(await response.text(), 'text/html');
    const next = page.querySelector('main');
    const count = document.getElementById('inbox-count');
    if (count) count.textContent = page.getElementById('inbox-count')?.textContent ?? '';
    if (busy()) return;
    replace(document.querySelector('main'), next);
    updatedAt = new Date();
    status.textContent = '';
  } catch {
    status.textContent = `서버에 닿지 않습니다. ${updatedAt.toLocaleTimeString('ko-KR')}의 내용입니다.`;
  } finally {
    running = false;
  }
}

function replace(current, next) {
  // 펼쳐 둔 것, 안에서 내려 읽던 자리, keyboard로 고른 자리를 그대로 둔다. 모두 id로 찾는다.
  for (const details of next.querySelectorAll('details[id]')) {
    const before = document.getElementById(details.id);
    if (before) details.open = before.open;
  }
  if (withoutTokens(current) === withoutTokens(next)) return copyTokens(current, next);
  const focused = document.activeElement?.id;
  const scrolled = [...current.querySelectorAll('[id]')].filter(it => it.scrollTop || it.scrollLeft).map(it => [it.id, it.scrollTop, it.scrollLeft]);
  // 위에 줄이 늘거나 줄어도 읽던 곳이 밀리지 않게, 지금 보이는 첫 줄을 바꾼 뒤에도 같은 높이에 둔다. 맨 위를 보고 있으면 새 것이 보이게 그대로 둔다.
  const seen = scrollY > 0 ? [...current.querySelectorAll('[id]')].filter(it => it.getBoundingClientRect().top >= 0).map(it => [it.id, it.getBoundingClientRect().top]) : [];
  current.replaceWith(next);
  const kept = seen.find(([id]) => document.getElementById(id));
  if (kept) scrollBy(0, document.getElementById(kept[0]).getBoundingClientRect().top - kept[1]);
  for (const [id, top, left] of scrolled) document.getElementById(id)?.scrollTo(left, top);
  if (focused) document.getElementById(focused)?.focus({ preventScroll: true });
}

// 로그인이 있는 서버의 form에는 CSRF token이 숨어 있다. 같은 token이라도 그릴 때마다 글자가 다르다. 그것만 바뀌었으면 화면을 그대로 두고 값만 옮긴다.
const TOKENS = 'input[name=_csrf]';
const withoutTokens = main => main.innerHTML.replaceAll(/(name="_csrf" value=")[^"]*/g, '$1');
function copyTokens(current, next) {
  const tokens = next.querySelectorAll(TOKENS);
  current.querySelectorAll(TOKENS).forEach((input, index) => { input.value = tokens[index].value; });
}

setInterval(refresh, INTERVAL);
document.addEventListener('visibilitychange', refresh);
