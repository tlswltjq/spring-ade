// 5초마다 같은 주소를 다시 읽어 main만 바꾼다. 이 파일이 없어도 화면과 버튼은 된다.
const INTERVAL = 5000;
const TIMEOUT = 15000;
const status = document.getElementById('refresh-status');
let updatedAt = new Date();
let running = false;

// 글을 골라 복사하려는 중이다. 또는 버튼을 누르려는 중이다. 이때 바꾸면 "취소"를 누르려던 자리에 "다시 맡기기"가 올 수 있다.
// 칸을 고르거나 고친 뒤에도 바꾸지 않는다. 적은 것이 사라진다.
const busy = () =>
  !document.getSelection().isCollapsed ||
  document.querySelector('main button:is(:hover, :focus, :active), main :is(input, textarea, select):focus') !== null ||
  [...document.querySelectorAll('main :is(input, textarea, option)')].some(changed);

const changed = field => {
  if (field.matches('option')) return field.selected !== field.defaultSelected;
  if (field.matches('[type=radio], [type=checkbox]')) return field.checked !== field.defaultChecked;
  return field.value !== field.defaultValue;
};

async function refresh() {
  // 앞의 것이 아직 오지 않았거나 보이지 않으면 쉰다.
  if (running || document.hidden || busy()) return;
  running = true;
  try {
    const response = await fetch(location.href, { cache: 'no-store', signal: AbortSignal.timeout(TIMEOUT) });
    if (!response.ok) throw new Error(response.status);
    const next = new DOMParser().parseFromString(await response.text(), 'text/html').querySelector('main');
    // 읽는 사이에 시작했을 수 있다. 다음 차례에 다시 읽는다.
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
  if (current.innerHTML === next.innerHTML) return;
  const focused = document.activeElement?.id;
  const scrolled = [...current.querySelectorAll('[id]')].filter(it => it.scrollTop || it.scrollLeft).map(it => [it.id, it.scrollTop, it.scrollLeft]);
  current.replaceWith(next);
  for (const [id, top, left] of scrolled) document.getElementById(id)?.scrollTo(left, top);
  if (focused) document.getElementById(focused)?.focus({ preventScroll: true });
}

setInterval(refresh, INTERVAL);
document.addEventListener('visibilitychange', refresh);
