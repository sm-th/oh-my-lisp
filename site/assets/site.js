const menu = document.querySelector('.menu');
const nav = document.querySelector('nav');

function setMenu(open) {
  nav.classList.toggle('open', open);
  menu.setAttribute('aria-expanded', String(open));
}

menu.addEventListener('click', () => setMenu(!nav.classList.contains('open')));
document.addEventListener('click', event => {
  if (!menu.contains(event.target)) setMenu(false);
});
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && nav.classList.contains('open')) {
    setMenu(false);
    menu.focus();
  }
});

const steps = document.querySelectorAll('.steps button');
function showStep(selected) {
  for (const step of steps) {
    const panel = document.getElementById(step.getAttribute('aria-controls'));
    panel.hidden = step !== selected;
    step.setAttribute('aria-pressed', String(step === selected));
  }
}

for (const step of steps) step.addEventListener('click', () => showStep(step));
showStep(steps[0]);

const statusText = document.getElementById('copy-status');
for (const command of document.querySelectorAll('.command')) {
  const button = document.getElementById('copy-button').content.firstElementChild.cloneNode(true);
  const icon = button.firstElementChild;
  const code = command.querySelector('code');
  let reset;
  button.addEventListener('click', async () => {
    try {
      await navigator.clipboard.writeText(code.textContent);
      statusText.textContent = 'Command copied.';
      button.textContent = '✓';
    } catch {
      const range = document.createRange();
      range.selectNodeContents(code);
      const selection = window.getSelection();
      selection.removeAllRanges();
      selection.addRange(range);
      statusText.textContent = 'Command selected. Use your keyboard to copy it.';
    }
    clearTimeout(reset);
    reset = setTimeout(() => {
      button.replaceChildren(icon);
      statusText.textContent = '';
    }, 2000);
  });
  command.append(button);
}
