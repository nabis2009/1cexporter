/**
 * Minimal dialog (modal) manager.
 *
 * HTML contract:
 *   <div class="dialog-backdrop" id="myDialog">
 *     <div class="dialog">
 *       <div class="dialog-header">
 *         <span class="dialog-header__title">Title</span>
 *         <button class="dialog-header__close" data-dialog-close>
 *           <span class="material-symbols-sharp">close</span>
 *         </button>
 *       </div>
 *       <div class="dialog-body">…</div>
 *       <div class="dialog-footer">
 *         <button class="btn btn-outline" data-dialog-close>Отмена</button>
 *         <button class="btn btn-primary">OK</button>
 *       </div>
 *     </div>
 *   </div>
 *
 * Open:  Dialogs.open('myDialog')   or  data-dialog-open="myDialog"
 * Close: Dialogs.close('myDialog')  or  data-dialog-close (inside dialog)
 */
const Dialogs = (() => {
  function open(id) {
    const el = document.getElementById(id);
    if (!el) return;
    el.classList.add('dialog-backdrop--open');
    document.body.style.overflow = 'hidden';
    el.addEventListener('keydown', _handleEsc);
  }

  function close(id) {
    const el = document.getElementById(id);
    if (!el) return;
    el.classList.remove('dialog-backdrop--open');
    document.body.style.overflow = '';
    el.removeEventListener('keydown', _handleEsc);
  }

  function _handleEsc(e) {
    if (e.key === 'Escape') {
      const backdrop = e.currentTarget;
      close(backdrop.id);
    }
  }

  function _init() {
    document.addEventListener('click', (e) => {
      // data-dialog-open="dialogId"
      const opener = e.target.closest('[data-dialog-open]');
      if (opener) {
        e.preventDefault();
        open(opener.dataset.dialogOpen);
        return;
      }

      // data-dialog-close (inside a dialog)
      const closer = e.target.closest('[data-dialog-close]');
      if (closer) {
        e.preventDefault();
        const backdrop = closer.closest('.dialog-backdrop');
        if (backdrop) close(backdrop.id);
        return;
      }

      // click on backdrop itself closes
      if (e.target.classList.contains('dialog-backdrop') &&
          e.target.classList.contains('dialog-backdrop--open')) {
        close(e.target.id);
      }
    });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', _init);
  } else {
    _init();
  }

  return { open, close };
})();
