// Potvrda u izgledu aplikacije umesto sistemskog confirm(): isti prozor kao
// barkod kartice (.overlay), dugmad kao svuda. Sistemski prozor je odudarao,
// a na iPhone-u ga Safari posle nekoliko puta nudi da utiša (temeljni test
// 11.12.2026). Vraća Promise<boolean>.

import { esc } from './format.js';

function ask(message, { ok = 'U redu', danger = false } = {}) {
  return new Promise(resolve => {
    const before = document.activeElement;
    const overlay = document.createElement('div');
    overlay.className = 'overlay';
    overlay.setAttribute('role', 'alertdialog');
    overlay.setAttribute('aria-modal', 'true');
    overlay.innerHTML = `<div class="card"><p id="ask-text">${esc(message)}</p>
      <div class="btn-row"><button type="button" class="btn" data-answer="no">Odustani</button>
      <button type="button" class="btn ${danger ? 'danger' : 'primary'}" data-answer="yes">${esc(ok)}</button></div></div>`;
    overlay.setAttribute('aria-labelledby', 'ask-text');
    const done = answer => {
      document.removeEventListener('keydown', onKey, true);
      overlay.remove();
      if (before && before.focus) before.focus();
      resolve(answer);
    };
    const onKey = event => {
      if (event.key === 'Escape') { event.preventDefault(); done(false); }
    };
    overlay.addEventListener('click', event => {
      event.stopPropagation();
      const button = event.target.closest('[data-answer]');
      if (button) done(button.dataset.answer === 'yes');
      else if (event.target === overlay) done(false);
    });
    document.addEventListener('keydown', onKey, true);
    document.body.appendChild(overlay);
    overlay.querySelector('[data-answer="yes"]').focus();
  });
}

export { ask };
