// 같은 form을 두 번 보내지 않는다. 두 번째 요청은 첫 번째가 바꾼 뒤에 닿아, 된 일을 안 됐다고 보여 준다.
let sending = false;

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
  // 보내면 화면을 새로 연다. 다른 form에 적은 것은 사라진다. data-unsent는 거절되어 다시 보여 준 것이다.
  const losing = [...document.forms].some(form => form !== event.target && (hasChanged(form) || 'unsent' in form.dataset));
  if (sending || (losing && !confirm('다른 칸에 적거나 고른 것이 사라집니다. 계속할까요?'))) {
    event.preventDefault();
    return;
  }
  sending = true;
});
// link를 누르거나 닫아도 적은 것이 사라진다. browser가 묻는다. 목록을 거르는 칸(GET)은 잃을 것이 없다.
// form.method는 쓰지 않는다. 이름이 method인 칸이 있으면 그 칸이다.
addEventListener('beforeunload', event => {
  if (!sending && [...document.forms].some(form => form.getAttribute('method')?.toLowerCase() === 'post' && (hasChanged(form) || 'unsent' in form.dataset))) event.preventDefault();
});
// 뒤로 가기로 돌아온 화면에서는 다시 보낼 수 있다. browser가 적던 것을 되살렸을 수 있다.
addEventListener('pageshow', () => {
  sending = false;
  for (const form of document.forms) label(form);
});

// 되돌릴 수 없는 form은 Enter로 보내지 않는다. 버튼을 눌러야 한다.
document.addEventListener('keydown', event => {
  if (event.key === 'Enter' && !event.isComposing && event.target.matches('form[data-permanent] input')) event.preventDefault();
});

// 고친 것이 있으면 버튼에 그렇게 적는다. 고치는 칸을 접어도 고친 것은 그대로 보내진다.
document.addEventListener('input', event => { if (event.target.form) label(event.target.form); });
function label(form) {
  const button = [...form.elements].find(it => it.dataset.edited);
  if (!button) return;
  button.dataset.original ??= button.textContent;
  button.textContent = hasChanged(form.querySelector('details')) ? button.dataset.edited : button.dataset.original;
}
