// 같은 form을 두 번 보내지 않는다. 두 번째 요청은 첫 번째가 바꾼 뒤에 닿아, 된 일을 안 됐다고 보여 준다.
let sending = false;

document.addEventListener('submit', event => {
  if (sending) event.preventDefault();
  sending = true;
});
// 뒤로 가기로 돌아온 화면에서는 다시 보낼 수 있다.
addEventListener('pageshow', () => { sending = false; });
