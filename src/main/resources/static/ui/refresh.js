// 5초마다 같은 주소를 다시 읽어 main만 바꾼다. 이 파일이 없어도 화면과 버튼은 된다.
const INTERVAL = 5000;
const status = document.getElementById('refresh-status');
let updatedAt = new Date();

async function refresh() {
  // 보이지 않거나, 글을 골라 복사하려는 중이면 쉰다.
  if (document.hidden || !document.getSelection().isCollapsed) return;
  try {
    const response = await fetch(location.href, { cache: 'no-store' });
    if (!response.ok) throw new Error(response.status);
    const next = new DOMParser().parseFromString(await response.text(), 'text/html').querySelector('main');
    replace(document.querySelector('main'), next);
    updatedAt = new Date();
    status.textContent = '';
  } catch {
    status.textContent = `서버에 닿지 않습니다. ${updatedAt.toLocaleTimeString('ko-KR')}의 내용입니다.`;
  }
}

function replace(current, next) {
  if (current.innerHTML === next.innerHTML) return;
  // 펼쳐 둔 것과 keyboard로 고른 자리를 그대로 둔다. 둘 다 id로 찾는다.
  for (const details of next.querySelectorAll('details[id]')) {
    const before = document.getElementById(details.id);
    if (before) details.open = before.open;
  }
  const focused = document.activeElement?.id;
  current.replaceWith(next);
  if (focused) document.getElementById(focused)?.focus({ preventScroll: true });
}

setInterval(refresh, INTERVAL);
document.addEventListener('visibilitychange', refresh);
