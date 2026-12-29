// 같은 form을 두 번 보내지 않는다. 두 번째 요청은 첫 번째가 바꾼 뒤에 닿아, 된 일을 안 됐다고 보여 준다.
let sending = false;
let waiting;
const SENDING_LIMIT = 30000;
function release() {
  clearTimeout(waiting);
  sending = false;
  for (const button of document.querySelectorAll('[aria-busy]')) button.removeAttribute('aria-busy');
}

// 고치거나 고른 칸인지. refresh.js도 쓴다.
const changed = field => {
  if (field.matches('option')) {
    // HTML에 고른 것을 적지 않았으면 browser가 첫 번째를 고른다. 사람이 고른 것이 아니다.
    const options = [...field.closest('select').options];
    const initial = options.find(it => it.defaultSelected) ?? options[0];
    return field.selected !== (field === initial);
  }
  if (field.matches('[type=radio], [type=checkbox]')) return field.checked !== field.defaultChecked;
  return field.value !== field.defaultValue;
};
const hasChanged = element => [...element.querySelectorAll('input, textarea, option')].some(changed);

document.addEventListener('submit', event => {
  // 고치지 않고 누른 것도 센다. 5초마다 바꾼 화면의 칸에는 앞에서 센 것이 남아 있지 않다.
  count(event.target, true);
  if (!event.target.reportValidity()) {
    event.preventDefault();
    return;
  }
  // 보내면 화면을 새로 연다. 다른 form에 적은 것은 사라진다. data-unsent는 거절되어 다시 보여 준 것이다.
  const losing = [...document.forms].some(form => form !== event.target && (hasChanged(form) || 'unsent' in form.dataset));
  if (sending || (losing && !confirm('다른 칸에 적거나 고른 것이 사라집니다. 계속할까요?'))) {
    event.preventDefault();
    return;
  }
  sending = true;
  event.submitter?.setAttribute('aria-busy', 'true');
  // 사용자가 페이지 이동을 멈추면 화면이 그대로 남는다. 멈췄다고 알려 주는 event가 없어, 기다린 뒤 다시 누를 수 있게 한다.
  waiting = setTimeout(release, SENDING_LIMIT);
});
// link를 누르거나 닫아도 적은 것이 사라진다. browser가 묻는다. 목록을 거르는 칸(GET)은 잃을 것이 없다.
// form.method는 쓰지 않는다. 이름이 method인 칸이 있으면 그 칸이다.
addEventListener('beforeunload', event => {
  if (!sending && [...document.forms].some(form => form.getAttribute('method')?.toLowerCase() === 'post' && (hasChanged(form) || 'unsent' in form.dataset))) event.preventDefault();
});
// 뒤로 가기로 돌아온 화면에서는 다시 보낼 수 있다. browser가 적던 것을 되살렸을 수 있다.
addEventListener('pageshow', () => {
  release();
  for (const form of document.forms) show(form);
});

// 되돌릴 수 없는 form은 Enter로 보내지 않는다. 버튼을 눌러야 한다.
document.addEventListener('keydown', event => {
  if (event.key === 'Enter' && !event.isComposing && event.target.matches('form[data-permanent] input')) event.preventDefault();
});

// 되돌릴 수 없는 일을 확인하는 칸(details.confirm)은 바깥을 누르거나 Esc를 눌러도 닫힌다.
// 서버가 다시 확인하라고 펼쳐 보낸 것은 읽기 전에 닫히지 않게, 사람이 펼친 것만 바깥을 눌러 닫는다. 화면을 새로 고쳐도 알 수 있게 id로 기억한다.
const opened = new Set();
document.addEventListener('click', event => {
  const summary = event.target.closest('details.confirm > summary');
  if (summary) opened.add(summary.parentElement.id);
});
// 안의 글을 끌어서 고르다가 바깥에서 손을 떼면 닫지 않는다. 휴대폰에서 화면을 넘기는 것은 pointerup이 오지 않는다.
let pressed;
document.addEventListener('pointerdown', event => { pressed = event.target; });
document.addEventListener('pointerup', () => {
  for (const it of document.querySelectorAll('details.confirm[open]')) if (opened.has(it.id) && !it.contains(pressed)) it.open = false;
});
document.addEventListener('keydown', event => {
  if (event.key !== 'Escape' || event.isComposing) return;
  for (const it of document.querySelectorAll('details.confirm[open]')) {
    // 닫으면 안에 있던 초점이 사라진다. 연 버튼으로 돌려놓는다.
    if (it.contains(document.activeElement)) it.querySelector('summary').focus();
    it.open = false;
  }
});

// 고친 것이 있으면 버튼에 그렇게 적는다. 고치는 칸을 접어도 고친 것은 그대로 보내진다.
document.addEventListener('input', event => { if (event.target.form) show(event.target.form); });
function show(form) {
  label(form);
  count(form);
  limitPriors(form);
}
function label(form) {
  const button = [...form.elements].find(it => it.dataset.edited);
  if (!button) return;
  button.dataset.original ??= button.textContent;
  button.textContent = hasChanged(form.querySelector('details')) ? button.dataset.edited : button.dataset.original;
}

// 같은 이슈의 작업은 범위가 달라야 그 뒤에 시작할 수 있다. 적은 범위에 맞춰 고를 수 있는 것을 바꾼다.
// 이미 고른 것은 잠그지 않는다. 잠근 것은 보내지지 않아 말없이 바로 시작한다. 그대로 보내면 서버가 이유를 알려 준다.
function limitPriors(form) {
  const scope = form.querySelector('[name=scope]')?.value.trim() || '*';
  for (const box of form.querySelectorAll('input[data-scope]')) box.disabled = !box.checked && box.dataset.scope === scope;
}

// 길이에 상한이 있는 칸(data-limit)에는, 적는 동안 전해질 글(<칸의 id>-preview)과 남은 글자 수(<칸의 id>-count)를 보여 준다.
// 서버가 합치고 세는 것(AnswerText, AnalysisRecord)과 같아야 한다. 받을지는 서버가 정하므로 이것이 없어도 된다.
// 붙여 넣은 글이 말없이 잘리지 않게 maxlength는 쓰지 않는다. 넘치면 보내지 않고 얼마나 줄일지 알린다.
function count(form, sends = false) {
  // 손대지 않은 칸은 서버가 보낸 그대로 둔다. 그래야 refresh.js가 화면이 달라졌다고 보지 않는다.
  const touched = 'unsent' in form.dataset || hasChanged(form);
  for (const field of form.querySelectorAll('[data-limit]')) {
    const { written, sent, excess } = 'choice' in field.dataset ? answerOf(field) : instructionOf(field);
    // 꼭 답해야 하는 칸(data-needed)인데 답이 없으면, 보내려고 할 때 서버(InquiryCard)와 같은 말로 알린다.
    const missing = !sends || !('needed' in field.dataset) || sent ? '' : field.form.querySelector(`input[name="${field.dataset.choice}"]:checked`) ? '다른 답을 고르고 답을 적지 않았습니다.' : '답을 고르거나 적어 주세요.';
    field.setCustomValidity(excess > 0 ? `${excess}자를 줄여야 보낼 수 있습니다.` : missing);
    const room = excess === 0 ? '더 적을 수 없습니다.' : `${-excess}자 더 적을 수 있습니다.`;
    write(`${field.id}-count`, touched && excess > 0 ? field.validationMessage : touched && written && excess <= 0 ? room : '');
    write(`${field.id}-preview`, touched ? sent : '');
    // 줄여야 한다고 미리 알린 것(<칸의 id>-excess)은 다 줄이면 거둔다.
    const notice = document.getElementById(`${field.id}-excess`);
    if (notice) notice.hidden = excess <= 0;
  }
}
// 같은 글을 다시 쓰면 화면을 읽어 주는 program이 또 읽는다.
function write(id, text) {
  const output = document.getElementById(id);
  if (output && output.textContent !== text) output.textContent = text;
}
const normalized = text => text.replace(/\r\n?/g, '\n').trim();

// 고른 선택지와 적은 것을 합친 답.
function answerOf(field) {
  const { choice, added, limit } = field.dataset;
  const written = normalized(field.value);
  const chosen = field.form.querySelector(`input[name="${choice}"]:checked`)?.dataset.answer;
  const sent = chosen === undefined ? written : written ? `${chosen}\n${added}${written}` : chosen;
  return { written, sent, excess: sent.length - limit };
}

// 지시와 그 뒤에 붙는 질문과 답. 붙는 글은 지시를 고쳤으면 조금 더 길다. 줄이려면 고쳐야 하므로 넘친 수는 고친 것으로 센다.
function instructionOf(field) {
  const { original, after, afterEdited, limit } = field.dataset;
  const written = normalized(field.value);
  const excess = written.length + Number(afterEdited) - limit;
  const fits = written === normalized(document.getElementById(original).textContent) && written.length + Number(after) <= limit;
  // 고치지 않으면 맡길 수 있지만 고치면 넘치는 때다. 막지도, 더 적을 수 있다고도 하지 않는다.
  return fits && excess > 0 ? { written: '', sent: '', excess: 0 } : { written, sent: '', excess };
}

// 접어 둔 칸에는 초점이 가지 않아, browser가 왜 보내지 않는지 말하지 못한다. 먼저 펼친다.
document.addEventListener('invalid', event => {
  for (let details = event.target.closest('details'); details; details = details.parentElement.closest('details')) details.open = true;
}, true);
