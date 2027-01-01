/* LedgerFlow console (SAAS-6): talks to /api/v1 on the same origin with a
   server-side cookie session (LF_SESSION, HttpOnly) and a CSRF token kept
   only in memory. No credentials, tokens or Basic auth ever live in
   sessionStorage or localStorage. Pages: / is the landing page,
   /login.html signs in, /console.html is the workspace. What the user can
   see and do comes from GET /me (permissions + workspace role + assigned
   merchants for MERCHANT_VIEWER), never from the username. The backend
   stays the enforcement point: the UI only hides what the server would
   reject anyway, and the merchant picker lists only the merchants the
   server assigned to this user — it is not the access control. */
(function () {
  'use strict';

  var API = '/api/v1';

  /* ---------- session state (in memory only) ---------- */

  var me = null;            // MeResponse from GET /me
  var csrfToken = null;     // from POST /auth/login; never persisted
  var csrfPromise = null;   // in-flight GET /auth/csrf, shared by concurrent writes
  var mfaChallengeToken = null; // from POST /auth/login when MFA is required; never persisted
  var apiMerchants = null;  // merchant list from GET /merchants
  var currentSection = '';
  var sectionLoaders = {};

  function currentWorkspace() {
    if (!me || !me.currentTenantId) return null;
    var found = null;
    (me.memberships || []).forEach(function (w) {
      if (w.tenantId === me.currentTenantId) found = w;
    });
    return found || ((me.memberships || [])[0] || null);
  }

  function currentRole() {
    var w = currentWorkspace();
    return w ? w.role : '';
  }

  function roleLabel() {
    if (me && me.platformRoles && me.platformRoles.length) {
      return me.platformRoles.map(labelFor).join(', ');
    }
    var labels = {
      TENANT_OWNER: 'Tenant owner', TENANT_ADMIN: 'Tenant admin',
      OPERATIONS_MANAGER: 'Operations manager', OPERATIONS_OPERATOR: 'Operations operator',
      RECONCILIATION_OPERATOR: 'Reconciliation operator',
      AUDITOR: 'Auditor', MERCHANT_VIEWER: 'Merchant portal'
    };
    return labels[currentRole()] || currentRole() || 'Signed in';
  }

  function hasPerm(code) {
    return !!(me && me.permissions && me.permissions.indexOf(code) !== -1);
  }

  function isMerchantViewer() {
    return currentRole() === 'MERCHANT_VIEWER';
  }

  /* Merchants the server assigned to this viewer (empty list = none). */
  function assignedMerchantIds() {
    var w = currentWorkspace();
    return (w && w.assignedMerchantIds) || [];
  }

  function isLoginPage() {
    return !!document.getElementById('login-form');
  }

  function isConsolePage() {
    return !!document.getElementById('app');
  }

  /* ---------- helpers ---------- */

  function esc(value) {
    return String(value == null ? '' : value)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }

  var inrFormat = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });
  function rupees(paise) {
    var n = Number(paise || 0) / 100;
    // Indian grouping (lakh/crore), paise always shown, true minus sign
    // (U+2212) before the symbol on negatives.
    return inrFormat.format(n).replace('-', '−');
  }

  /* Money-action failure copy answers "did money move?" first.
     A 4xx (except 409) means the server rejected the request, so
     nothing posted. A 409 can mean the original request already
     posted and this was a conflicting replay. No response / 5xx is
     genuinely ambiguous: say so and point at the state check instead
     of inviting a blind retry that could double-post. */
  function moneyError(err, checkHint) {
    var detail = (err && err.message) || 'Request failed.';
    if (err && err.status === 409) {
      showError('This may already have posted, so nothing new was added. ' + detail +
        ' Check the current state before retrying. ' + (checkHint || ''));
    } else if (err && err.status && err.status < 500) {
      showError('No money moved and nothing posted. ' + detail);
    } else {
      showError('The result is unknown: the request may or may not have posted. ' +
        'Do not retry blindly. Check the current state first. ' + (checkHint || '') +
        ' (' + detail + ')');
    }
  }

  function toPaise(rupeesValue) {
    return Math.round(Number(rupeesValue) * 100);
  }

  function shortId(id) {
    if (!id) return '';
    return String(id).slice(0, 8);
  }

  /* Human labels for server enums. Raw values stay in requests and
     option values; only what the reader sees changes. */
  var LABELS = {
    CREATED: 'Created', AUTHORIZED: 'Authorized', CAPTURED: 'Captured',
    PARTIALLY_REFUNDED: 'Partially refunded', REFUNDED: 'Refunded', VOIDED: 'Voided',
    FAILED: 'Failed', COMPLETED: 'Completed', OPEN: 'Open', RESOLVED: 'Resolved',
    PENDING: 'Pending', SUCCEEDED: 'Succeeded', APPROVED: 'Approved', REJECTED: 'Rejected',
    IN_PROGRESS: 'In progress', PROCESSED: 'Processed', NONE: 'None',
    ACTIVE: 'Active', SUSPENDED: 'Suspended', DISABLED: 'Disabled', REVOKED: 'Revoked',
    TENANT_OWNER: 'Tenant owner', TENANT_ADMIN: 'Tenant admin',
    OPERATIONS_MANAGER: 'Operations manager', OPERATIONS_OPERATOR: 'Operations operator',
    RECONCILIATION_OPERATOR: 'Reconciliation operator', AUDITOR: 'Auditor',
    MERCHANT_VIEWER: 'Merchant portal', PLATFORM_ADMIN: 'Platform admin',
    PLATFORM_SUPPORT: 'Platform support', CREDIT: 'Credit, increases payable',
    DEBIT: 'Debit, decreases payable', CREDIT_MERCHANT: 'Credit, increases payable',
    DEBIT_MERCHANT: 'Debit, decreases payable', HIGH: 'High', MEDIUM: 'Medium', LOW: 'Low',
    CRITICAL: 'Critical', SUCCESS: 'Success', DENIED: 'Denied', ALLOWED: 'Allowed',
    PERIOD_END_23_59_59_ASIA_KOLKATA: 'period end 23:59:59 Asia/Kolkata',
    LEGACY_UTC_PERIOD_END: 'legacy UTC period end'
  };
  function labelFor(value) {
    if (value == null || value === '') return '';
    var raw = String(value);
    if (LABELS[raw]) return LABELS[raw];
    return raw.toLowerCase().replace(/_/g, ' ').replace(/^./, function (c) { return c.toUpperCase(); });
  }
  function fmtDate(value) {
    if (!value) return '—';
    var d = new Date(String(value).length === 10 ? value + 'T00:00:00' : value);
    if (isNaN(d.getTime())) return String(value);
    return d.toLocaleDateString('en-IN', { day: 'numeric', month: 'short', year: 'numeric' });
  }
  function fmtDateTime(value) {
    if (!value) return '—';
    var d = new Date(value);
    if (isNaN(d.getTime())) return String(value);
    return d.toLocaleString('en-IN', { day: 'numeric', month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit' });
  }
  /* Same rule as the server Money.feeFor: 2% rounded half up to the paise. */
  function feeForPaise(amountPaise) {
    return Math.floor((Number(amountPaise || 0) * 2 + 50) / 100);
  }
  /* Full reference with a copy button. Short forms cannot be pasted back
     into lookup, so the full value is always present in title and copy. */
  function refHtml(value, display) {
    if (!value) return '—';
    var text = display || value;
    return '<span class="ref" title="' + esc(value) + '">' + esc(text) + '</span>' +
      '<button type="button" class="copy-btn" data-copy="' + esc(value) + '" aria-label="Copy ' + esc(value) + '">Copy</button>';
  }
  function bindCopyButtons() {
    document.addEventListener('click', function (e) {
      var btn = e.target.closest ? e.target.closest('[data-copy]') : null;
      if (!btn) return;
      var value = btn.dataset.copy;
      function done() {
        var old = btn.textContent;
        btn.textContent = 'Copied';
        setTimeout(function () { btn.textContent = old; }, 1600);
      }
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(value).then(done).catch(function () { fallbackCopy(value); done(); });
      } else { fallbackCopy(value); done(); }
    });
    document.addEventListener('input', function (e) {
      if (e.target && e.target.id) clearFieldError(e.target);
    });
  }
  function fallbackCopy(value) {
    var ta = document.createElement('textarea');
    ta.value = value;
    ta.setAttribute('readonly', '');
    ta.style.position = 'absolute';
    ta.style.left = '-9999px';
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand('copy'); } catch (err) { /* clipboard unavailable */ }
    document.body.removeChild(ta);
  }
  function fieldError(input, message) {
    if (!input) return false;
    clearFieldError(input);
    input.setAttribute('aria-invalid', 'true');
    var err = document.createElement('p');
    err.className = 'field-error';
    err.id = (input.id || 'field') + '-error';
    err.textContent = message;
    input.setAttribute('aria-describedby', err.id);
    var wrap = input.closest ? input.closest('.field') : null;
    (wrap || input.parentNode).appendChild(err);
    input.focus();
    return false;
  }
  function clearFieldError(input) {
    if (!input || !input.id) return;
    input.removeAttribute('aria-invalid');
    input.removeAttribute('aria-describedby');
    var err = document.getElementById(input.id + '-error');
    if (err) err.remove();
  }
  /* Cold start: after 1.5s show the waking panel with elapsed seconds.
     Returns a stop function. The request itself is never retried here. */
  function startWaking(panelId, secondsId) {
    var started = Date.now();
    var panel = document.getElementById(panelId);
    var seconds = document.getElementById(secondsId);
    var showTimer = setTimeout(function () { if (panel) panel.hidden = false; }, 1500);
    var tick = setInterval(function () {
      if (seconds) seconds.textContent = String(Math.floor((Date.now() - started) / 1000));
    }, 500);
    return function stop() {
      clearTimeout(showTimer);
      clearInterval(tick);
      if (panel) panel.hidden = true;
    };
  }

  /* Confirm with consequence panel. Replaces native dialogs for money
     and admin actions: shows what will happen, an optional required
     input, and a live preview. Resolves { value } or null on cancel. */
  var confirmResolver = null;
  var confirmLastFocus = null;
  var confirmOpts = null;
  function openConfirm(opts) {
    var overlay = document.getElementById('confirm-overlay');
    if (!overlay) return Promise.resolve(null);
    confirmOpts = opts;
    confirmLastFocus = document.activeElement;
    document.getElementById('confirm-title').textContent = opts.title || 'Confirm';
    document.getElementById('confirm-body').textContent = opts.body || '';
    var ok = document.getElementById('confirm-ok');
    ok.textContent = opts.confirmLabel || 'Confirm';
    ok.className = 'btn ' + (opts.danger ? 'btn-danger' : 'btn-primary');
    var wrap = document.getElementById('confirm-field-wrap');
    var input = document.getElementById('confirm-input');
    if (opts.input) {
      wrap.hidden = false;
      document.getElementById('confirm-field-label').textContent = opts.input.label || 'Value';
      input.type = opts.input.type || 'text';
      input.value = opts.input.value != null ? opts.input.value : '';
      if (opts.input.min != null) input.min = opts.input.min; else input.removeAttribute('min');
      if (opts.input.max != null) input.max = opts.input.max; else input.removeAttribute('max');
      if (opts.input.step != null) input.step = opts.input.step; else input.removeAttribute('step');
      input.placeholder = opts.input.placeholder || '';
    } else {
      wrap.hidden = true;
      input.value = '';
    }
    var err = document.getElementById('confirm-error');
    err.hidden = true;
    updateConfirmPreview();
    overlay.hidden = false;
    (opts.input ? input : ok).focus();
    if (opts.input) input.select();
    return new Promise(function (resolve) { confirmResolver = resolve; });
  }
  function updateConfirmPreview() {
    var box = document.getElementById('confirm-preview');
    if (!box || !confirmOpts) return;
    var html = '';
    if (confirmOpts.previewFor) {
      html = confirmOpts.previewFor(document.getElementById('confirm-input').value) || '';
    } else if (confirmOpts.previewHtml) {
      html = confirmOpts.previewHtml;
    }
    box.innerHTML = html;
    box.hidden = !html;
    // Money CTAs name the action and the amount, live as it is typed:
    // "Capture ₹980.00", never a bare "Capture" / "Confirm".
    if (confirmOpts.confirmLabelFor) {
      var label = confirmOpts.confirmLabelFor(document.getElementById('confirm-input').value);
      if (label) document.getElementById('confirm-ok').textContent = label;
    }
  }
  function closeConfirm(result) {
    var overlay = document.getElementById('confirm-overlay');
    if (overlay) overlay.hidden = true;
    var resolve = confirmResolver;
    confirmResolver = null;
    confirmOpts = null;
    if (confirmLastFocus && confirmLastFocus.focus) confirmLastFocus.focus();
    confirmLastFocus = null;
    if (resolve) resolve(result);
  }
  function bindConfirmPanel() {
    var overlay = document.getElementById('confirm-overlay');
    if (!overlay) return;
    document.getElementById('confirm-cancel').addEventListener('click', function () { closeConfirm(null); });
    overlay.addEventListener('click', function (e) { if (e.target === overlay) closeConfirm(null); });
    document.getElementById('confirm-input').addEventListener('input', updateConfirmPreview);
    document.getElementById('confirm-form').addEventListener('submit', function (e) {
      e.preventDefault();
      var input = document.getElementById('confirm-input');
      var value = confirmOpts && confirmOpts.input ? input.value.trim() : null;
      if (confirmOpts && confirmOpts.input && confirmOpts.input.required && !value) {
        var err = document.getElementById('confirm-error');
        err.textContent = confirmOpts.input.requiredMessage || 'This field is required.';
        err.hidden = false;
        input.focus();
        return;
      }
      if (confirmOpts && confirmOpts.validate) {
        var problem = confirmOpts.validate(value);
        if (problem) {
          var err2 = document.getElementById('confirm-error');
          err2.textContent = problem;
          err2.hidden = false;
          input.focus();
          return;
        }
      }
      closeConfirm({ value: value });
    });
    overlay.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') { e.preventDefault(); closeConfirm(null); return; }
      if (e.key !== 'Tab') return;
      var focusable = Array.from(overlay.querySelectorAll('button, input')).filter(function (el) {
        return !el.disabled && el.offsetParent !== null;
      });
      if (!focusable.length) return;
      var first = focusable[0];
      var last = focusable[focusable.length - 1];
      if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus(); }
      else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
    });
  }

  function globalErrorEl() { return document.getElementById('global-error'); }
  function globalNoteEl() { return document.getElementById('global-note'); }

  function showError(message, anchor) {
    var el = globalErrorEl();
    if (!el) return;
    el.textContent = message;
    el.hidden = false;
    var note = globalNoteEl();
    if (note) note.hidden = true;
    (anchor || el).scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }

  function showNote(message, anchor) {
    var note = globalNoteEl();
    if (!note) return;
    note.textContent = message;
    note.hidden = false;
    var err = globalErrorEl();
    if (err) err.hidden = true;
    if (anchor) anchor.scrollIntoView({ behavior: 'smooth', block: 'start' });
  }

  function clearMessages() {
    var err = globalErrorEl();
    var note = globalNoteEl();
    if (err) err.hidden = true;
    if (note) note.hidden = true;
  }

  /**
   * Fetch a fresh CSRF token for the current session (GET /auth/csrf
   * rotates it server-side and returns the raw token). Called lazily
   * before a write when this page has no token — which is every
   * console load after the login redirect wiped the in-memory
   * variable (Bug 1: without this, every console write 403s). A
   * failed refresh is non-fatal and resolves null: the MFA challenge
   * paths run without a session (the challenge token is the
   * credential) and must keep working token-less; a genuinely dead
   * session still 401s on the real request and redirects as before.
   * Concurrent writes share one in-flight refresh.
   */
  function ensureCsrfToken() {
    if (csrfToken) return Promise.resolve(csrfToken);
    if (!csrfPromise) csrfPromise = fetch(API + '/auth/csrf', {credentials: 'same-origin'})
      .then(function (res) {
        if (!res.ok) return null;
        return res.json().then(function (data) {
          csrfToken = (data && data.csrfToken) || null;
          return csrfToken;
        });
      })
      .catch(function () { return null; })
      .then(function (token) { csrfPromise = null; return token; });
    return csrfPromise;
  }

  function api(path, options) {
    options = options || {};
    var method = options.method || 'GET';
    // Writes need a CSRF token. The login flow sets it in memory, but
    // the redirect to /console.html is a full page load that wipes it,
    // so fetch a fresh one first (see ensureCsrfToken).
    var ready = method === 'GET' ? Promise.resolve()
      : ensureCsrfToken().then(function () {});
    return ready.then(function () { return apiOnce(path, options, 0); });
  }

  function apiOnce(path, options, attempt) {
    var headers = {};
    var body;
    if (options.json !== undefined) {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify(options.json);
    }
    if (options.idempotencyKey) headers['Idempotency-Key'] = options.idempotencyKey;
    var method = options.method || 'GET';
    if (method !== 'GET' && csrfToken) headers['X-CSRF-Token'] = csrfToken;
    return fetch(API + path, {
      method: method,
      headers: headers,
      credentials: 'same-origin',
      body: options.formData || body
    }).then(function (res) {
      if (res.status === 401 && !options.credentialCheck) {
        var err = new Error('Your session ended. Sign in again.');
        err.unauthorized = true;
        throw err;
      }
      // A 401 from a credential check (wrong TOTP code or password on
      // MFA verify/disable) is not a dead session: fall through to the
      // normal error path so the server message shows inline and the
      // session is retained.
      return res.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
        if (data && typeof data === 'object') data._status = res.status;
        if (!res.ok) {
          var message = (data && data.message) || ('Request failed with status ' + res.status);
          // The token can go stale if another tab rotated it: fetch a
          // fresh one and retry the write once.
          if (res.status === 403 && attempt === 0 && /csrf/i.test(message)) {
            csrfToken = null;
            return ensureCsrfToken().then(function () {
              return apiOnce(path, options, 1);
            });
          }
          var error = new Error(message);
          error.status = res.status;
          // Keep the server correlation ID visible: it is the reference
          // an operator quotes when tracing this exact failure.
          if (data && data.correlationId) {
            error.correlationId = data.correlationId;
            error.message = message + ' (Reference ' + data.correlationId + ')';
          }
          throw error;
        }
        return data;
      });
    }).catch(function (err) {
      if (err.unauthorized && isConsolePage()) window.location.href = '/login.html';
      throw err;
    });
  }

  function randomKey(prefix) {
    return prefix + '-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8);
  }

  function statusChip(status) {
    var map = {
      CREATED: 'chip-gray', AUTHORIZED: 'chip-blue', CAPTURED: 'chip-green',
      PARTIALLY_REFUNDED: 'chip-amber', REFUNDED: 'chip-purple', VOIDED: 'chip-gray',
      FAILED: 'chip-red', COMPLETED: 'chip-green', OPEN: 'chip-red', RESOLVED: 'chip-green',
      PENDING: 'chip-amber', SUCCEEDED: 'chip-green', APPROVED: 'chip-green', REJECTED: 'chip-red',
      IN_PROGRESS: 'chip-amber', PROCESSED: 'chip-blue', NONE: 'chip-gray',
      ACTIVE: 'chip-green', SUSPENDED: 'chip-amber', DISABLED: 'chip-gray', REVOKED: 'chip-gray'
    };
    return '<span class="chip ' + (map[status] || 'chip-gray') + '">' + esc(labelFor(status)) + '</span>';
  }

  function emptyState(title, hint) {
    return '<div class="empty"><p class="title-2">' + esc(title) + '</p><p class="caption-2">' + esc(hint) + '</p></div>';
  }

  function setBusy(button, busy, label) {
    if (!button) return;
    button.disabled = busy;
    if (busy) {
      button.dataset.label = button.textContent;
      button.textContent = label || 'Working…';
    } else if (button.dataset.label) {
      button.textContent = button.dataset.label;
    }
  }

  function tableHtml(headers, rows) {
    return '<div class="table-wrap"><table><thead><tr>' +
      headers.map(function (h) { return '<th scope="col"' + (h === 'Amount' || h === 'Gross' || h === 'Fee' || h === 'Refund' || h === 'Net' || h === 'Debit' || h === 'Credit' || h === 'Captured' || h === 'Refunded' || h === 'Net payable' || h === 'Threshold' || h === 'Items' || h === 'Rows' || h === 'Matched' || h === 'Exceptions' || h === 'Suppressed' || h === 'Payments' ? ' class="num"' : '') + '>' + esc(h) + '</th>'; }).join('') +
      '</tr></thead><tbody>' + rows + '</tbody></table></div>';
  }

  function statCard(label, value, sub) {
    return '<div class="stat-card"><p class="stat-label">' + esc(label) + '</p><p class="stat-value">' +
      esc(value) + '</p><p class="stat-sub">' + esc(sub) + '</p></div>';
  }

  /* List/aggregate endpoints may not exist on an older backend.
     A 404 there is a capability signal, not a failure to alarm about:
     fall back to the previous behaviour and label it honestly. Any
     other error is a real failure and gets did-money-move copy. */
  function isNotFound(err) {
    return !!(err && err.status === 404);
  }

  /* Loading placeholder in the same language as the boot skeleton. */
  function skeletonHtml(label) {
    return '<div class="skeleton list-skeleton" role="status" aria-label="' + esc(label) + '">' +
      '<div class="skeleton-bar short" aria-hidden="true"></div>' +
      '<div class="ruled" aria-hidden="true"><div></div><div></div><div></div><div></div></div>' +
      '<p class="caption-2 muted">' + esc(label) + '</p></div>';
  }

  /* Wrap a promise so parallel loads can fail independently: one
     endpoint being absent must not blank the rest of the section. */
  function settle(promise) {
    return promise.then(function (value) { return { ok: true, value: value }; })
      .catch(function (err) { return { ok: false, error: err }; });
  }

  /* ---------- merchants: API only, server-scoped ---------- */

  function merchantList() {
    return apiMerchants || [];
  }

  function fetchMerchants() {
    return api('/merchants?page=0&size=100').then(function (page) {
      apiMerchants = (page && page.content) || [];
      return apiMerchants;
    }).catch(function () {
      return merchantList();
    });
  }

  function merchantName(id) {
    var found = merchantList().find(function (x) { return x.id === id; });
    return found ? found.name : 'Merchant ' + shortId(id);
  }

  /* For a merchant viewer, the merchant currently being viewed. The picker
     only ever offers merchants the server assigned; the server enforces
     the scope on every request regardless of what is picked here. */
  var viewedMerchantId = '';

  function fillMerchantSelects() {
    var list = merchantList();
    if (isMerchantViewer()) {
      var assigned = assignedMerchantIds();
      list = list.filter(function (m) { return assigned.indexOf(m.id) !== -1; });
      if (!viewedMerchantId && assigned.length === 1) viewedMerchantId = assigned[0];
      if (viewedMerchantId && assigned.indexOf(viewedMerchantId) === -1) viewedMerchantId = '';
    }
    var options = list.map(function (m) {
      return '<option value="' + esc(m.id) + '">' + esc(m.name) + ' (' + esc(m.merchantCode) + ')</option>';
    }).join('');
    ['p-merchant', 's-merchant', 's-preview-merchant', 'ledger-merchant'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.innerHTML = options || '<option value="">No merchants available</option>';
    });
    var filter = document.getElementById('p-filter-merchant');
    if (filter) {
      filter.innerHTML = '<option value="">All merchants</option>' + options;
    }
    var settlementFilter = document.getElementById('s-filter-merchant');
    if (settlementFilter) {
      var previous = settlementFilter.value;
      settlementFilter.innerHTML = '<option value="">All merchants</option>' + options;
      if (previous) settlementFilter.value = previous;
    }
    var picker = document.getElementById('picker-merchant');
    if (picker) {
      picker.innerHTML = list.map(function (m) {
        return '<option value="' + esc(m.id) + '">' + esc(m.name) + ' (' + esc(m.merchantCode) + ')</option>';
      }).join('') || '<option value="">No merchants assigned to you yet</option>';
      if (viewedMerchantId) picker.value = viewedMerchantId;
    }
  }

  /* ---------- login / forgot password / reset / invitation ---------- */

  function signOut() {
    api('/auth/logout', { method: 'POST', json: {} })
      .catch(function () { /* session may already be gone */ })
      .finally(function () {
        me = null;
        csrfToken = null;
        window.location.href = '/login.html';
      });
  }

  function tryLogin(user, pass) {
    var btn = document.getElementById('login-btn');
    var errEl0 = document.getElementById('login-error');
    if (errEl0) errEl0.hidden = true;
    var retryRow0 = document.getElementById('login-retry-row');
    if (retryRow0) retryRow0.hidden = true;
    setBusy(btn, true, 'Signing in…');
    var stopWaking = startWaking('login-waking', 'login-waking-seconds');
    return fetch(API + '/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'same-origin',
      body: JSON.stringify({ emailOrUsername: user, password: pass })
    }).then(function (res) {
      return res.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
        if (!res.ok) {
          var error = new Error((data && data.message) || 'Sign in failed.');
          error.status = res.status;
          throw error;
        }
        return data;
      });
    }).then(function (data) {
      // MFA gate: the password was right, but the
      // server issued no session — a second factor is still required.
      // Demo users have MFA off, so their flow is unchanged.
      if (data && data.mfaRequired) {
        mfaChallengeToken = data.challengeToken || null;
        document.getElementById('login-form').hidden = true;
        var demoBox = document.querySelector('.demo-sandbox');
        if (demoBox) demoBox.hidden = true;
        if (data.enrolmentRequired) {
          document.getElementById('mfa-enroll-box').hidden = false;
          startMfaEnrol();
        } else {
          document.getElementById('mfa-box').hidden = false;
          var codeInput = document.getElementById('mfa-code');
          if (codeInput) codeInput.focus();
        }
        return;
      }
      csrfToken = data.csrfToken || null;
      me = data.me || null;
      window.location.href = '/console.html';
    }).catch(function (err) {
      var errEl = document.getElementById('login-error');
      if (errEl) {
        errEl.textContent = err.status === 401
          ? 'Wrong username or password. Check both and try again.'
          : (err.message || 'Sign in failed. The server may still be waking, so try again.');
        errEl.hidden = false;
      }
      var retryRow = document.getElementById('login-retry-row');
      if (retryRow && err.status !== 401) retryRow.hidden = false;
    }).finally(function () { stopWaking(); setBusy(btn, false); });
  }

  /* ---------- MFA challenge / enrolment on the login page ---------- */

  function mfaPost(path, json) {
    return fetch(API + path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'same-origin',
      body: JSON.stringify(json)
    }).then(function (res) {
      return res.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
        if (!res.ok) {
          var error = new Error((data && data.message) || 'Request failed.');
          error.status = res.status;
          throw error;
        }
        return data;
      });
    });
  }

  function showMfaLoginError(message) {
    var errEl = document.getElementById('mfa-error');
    if (errEl) {
      // The server answers a wrong/expired challenge with the same
      // generic message as a bad password; keep it verbatim.
      errEl.textContent = message;
      errEl.hidden = false;
    }
  }

  function finishMfaLogin(data) {
    csrfToken = data.csrfToken || null;
    me = data.me || null;
    window.location.href = '/console.html';
  }

  function submitMfaChallenge() {
    var code = document.getElementById('mfa-code').value.trim();
    if (!/^\d{6}$/.test(code)) { showMfaLoginError('Enter the 6 digit code from your authenticator app.'); return; }
    var btn = document.getElementById('mfa-btn');
    setBusy(btn, true, 'Verifying…');
    mfaPost('/auth/mfa/challenge', { challengeToken: mfaChallengeToken, code: code })
      .then(finishMfaLogin)
      .catch(function (err) { showMfaLoginError(err.message); })
      .finally(function () { setBusy(btn, false); });
  }

  function submitMfaRecovery() {
    var code = document.getElementById('mfa-recovery-code').value.trim().toUpperCase();
    if (!code) { showMfaLoginError('Enter a recovery code.'); return; }
    var btn = document.getElementById('mfa-recovery-btn');
    setBusy(btn, true, 'Verifying…');
    mfaPost('/auth/mfa/recover', { challengeToken: mfaChallengeToken, recoveryCode: code })
      .then(function (data) {
        // A recovery login clears the TOTP enrolment: the console
        // Security tab will ask for re-enrolment afterwards.
        finishMfaLogin(data);
      })
      .catch(function (err) { showMfaLoginError(err.message); })
      .finally(function () { setBusy(btn, false); });
  }

  function startMfaEnrol() {
    var note = document.getElementById('mfa-enroll-note');
    mfaPost('/auth/mfa/enroll', { challengeToken: mfaChallengeToken })
      .then(function (data) {
        var uriEl = document.getElementById('mfa-enroll-uri');
        var secretEl = document.getElementById('mfa-enroll-secret');
        if (uriEl) uriEl.value = data.otpauthUri || '';
        if (secretEl) secretEl.value = data.secret || '';
        if (note) note.hidden = true;
        var codeInput = document.getElementById('mfa-enroll-code');
        if (codeInput) codeInput.focus();
      })
      .catch(function (err) {
        if (note) {
          note.textContent = err.message;
          note.hidden = false;
        }
      });
  }

  function submitMfaEnrolVerify() {
    var code = document.getElementById('mfa-enroll-code').value.trim();
    var errEl = document.getElementById('mfa-enroll-error');
    if (!/^\d{6}$/.test(code)) {
      if (errEl) { errEl.textContent = 'Enter the 6 digit code from your authenticator app.'; errEl.hidden = false; }
      return;
    }
    var btn = document.getElementById('mfa-enroll-btn');
    setBusy(btn, true, 'Verifying…');
    mfaPost('/auth/mfa/verify', { challengeToken: mfaChallengeToken, code: code })
      .then(function (data) {
        csrfToken = data.csrfToken || null;
        me = data.me || null;
        // Enrolment is complete: show the recovery codes once, then
        // continue. The codes are never shown again.
        document.getElementById('mfa-enroll-box').hidden = true;
        var list = document.getElementById('mfa-recovery-codes');
        if (list) list.textContent = (data.recoveryCodes || []).join('\n');
        document.getElementById('mfa-recovery-codes-box').hidden = false;
      })
      .catch(function (err) {
        if (errEl) { errEl.textContent = err.message; errEl.hidden = false; }
      })
      .finally(function () { setBusy(btn, false); });
  }

  /* ---------- demo sandbox (V10) ---------- */

  /* "Try the demo" creates a private per-visitor sandbox tenant
     seeded with sample data and signs the visitor into it. There is
     no demo username or password anywhere in this flow: the server
     issues the same session cookie + CSRF token as a login. The
     sandbox expires after 24 hours. */
  function tryDemoSandbox(btn) {
    document.querySelectorAll('[data-demo-error]').forEach(function (el) {
      el.hidden = true;
    });
    setBusy(btn, true, 'Creating your sandbox…');
    var stopWaking = startWaking('login-waking', 'login-waking-seconds');
    return fetch(API + '/demo/sandbox', {
      method: 'POST',
      credentials: 'same-origin'
    }).then(function (res) {
      return res.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
        if (!res.ok) {
          var error = new Error((data && data.message) || 'The demo sandbox could not be created.');
          error.status = res.status;
          throw error;
        }
        return data;
      });
    }).then(function (data) {
      csrfToken = data.csrfToken || null;
      me = data.me || null;
      window.location.href = '/console.html';
    }).catch(function (err) {
      var message = err.status === 429
        ? 'Too many demo sandboxes from this address. Wait a while, then try again.'
        : 'The demo sandbox could not be created, so nothing was changed. '
          + 'The server may still be waking; wait a moment and try again.';
      document.querySelectorAll('[data-demo-error]').forEach(function (el) {
        el.textContent = message;
        el.hidden = false;
      });
    }).finally(function () { stopWaking(); setBusy(btn, false); });
  }

  function initDemoButtons() {
    document.querySelectorAll('[data-demo-sandbox]').forEach(function (btn) {
      btn.addEventListener('click', function () { tryDemoSandbox(btn); });
    });
  }

  function initLoginPage() {
    var params = new URLSearchParams(window.location.search);
    // Reset-password flow: /login.html?token=<reset token>
    var resetToken = params.get('token');
    var resetBox = document.getElementById('reset-box');
    if (resetToken && resetBox) {
      resetBox.hidden = false;
      document.getElementById('login-form').hidden = true;
      var demoBox = document.querySelector('.demo-sandbox');
      if (demoBox) demoBox.hidden = true;
    }
    // Invitation flow: /login.html?invite=<invitation token>
    var inviteToken = params.get('invite');
    var inviteBox = document.getElementById('invite-box');
    if (inviteToken && inviteBox) {
      inviteBox.hidden = false;
      document.getElementById('login-form').hidden = true;
      var demoBox2 = document.querySelector('.demo-sandbox');
      if (demoBox2) demoBox2.hidden = true;
    }
    bindCopyButtons();
    document.querySelectorAll('[data-exit-to-login]').forEach(function (link) {
      link.addEventListener('click', function (e) {
        e.preventDefault();
        ['forgot-box', 'mfa-box', 'mfa-enroll-box'].forEach(function (id) {
          var box = document.getElementById(id);
          if (box) box.hidden = true;
        });
        mfaChallengeToken = null;
        document.getElementById('login-form').hidden = false;
        var demo = document.querySelector('.demo-sandbox');
        if (demo) demo.hidden = false;
        document.getElementById('login-user').focus();
      });
    });
    var retryBtn = document.getElementById('login-retry');
    if (retryBtn) retryBtn.addEventListener('click', function () {
      tryLogin(document.getElementById('login-user').value.trim(), document.getElementById('login-pass').value);
    });
    var loginForm = document.getElementById('login-form');
    if (loginForm) loginForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var userInput = document.getElementById('login-user');
      var passInput = document.getElementById('login-pass');
      if (!userInput.value.trim()) { fieldError(userInput, 'Enter your username.'); return; }
      if (!passInput.value) { fieldError(passInput, 'Enter your password.'); return; }
      tryLogin(userInput.value.trim(), passInput.value);
    });
    // MFA challenge step: shown only when the login
    // answer says a second factor is required.
    var mfaForm = document.getElementById('mfa-form');
    if (mfaForm) mfaForm.addEventListener('submit', function (e) {
      e.preventDefault();
      submitMfaChallenge();
    });
    var mfaRecoveryLink = document.getElementById('mfa-recovery-link');
    if (mfaRecoveryLink) mfaRecoveryLink.addEventListener('click', function (e) {
      e.preventDefault();
      document.getElementById('mfa-recovery-form').hidden = false;
      mfaRecoveryLink.hidden = true;
    });
    var mfaRecoveryForm = document.getElementById('mfa-recovery-form');
    if (mfaRecoveryForm) mfaRecoveryForm.addEventListener('submit', function (e) {
      e.preventDefault();
      submitMfaRecovery();
    });
    var mfaEnrollForm = document.getElementById('mfa-enroll-form');
    if (mfaEnrollForm) mfaEnrollForm.addEventListener('submit', function (e) {
      e.preventDefault();
      submitMfaEnrolVerify();
    });
    var mfaCodesDone = document.getElementById('mfa-codes-done');
    if (mfaCodesDone) mfaCodesDone.addEventListener('click', function () {
      window.location.href = '/console.html';
    });
    var forgotLink = document.getElementById('forgot-link');
    var forgotBox = document.getElementById('forgot-box');
    if (forgotLink && forgotBox) forgotLink.addEventListener('click', function (e) {
      e.preventDefault();
      forgotBox.hidden = !forgotBox.hidden;
      if (!forgotBox.hidden) document.getElementById('forgot-email').focus();
    });
    var forgotForm = document.getElementById('forgot-form');
    if (forgotForm) forgotForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var emailInput = document.getElementById('forgot-email');
      var email = emailInput.value.trim();
      if (!/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email)) { fieldError(emailInput, 'Enter a valid email address.'); return; }
      var note = document.getElementById('forgot-note');
      fetch(API + '/auth/forgot-password', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'same-origin',
        body: JSON.stringify({ email: email })
      }).then(function () {
        if (note) {
          note.textContent = 'If an account exists for that email, a reset link was issued.';
          note.hidden = false;
        }
      });
    });
    var resetForm = document.getElementById('reset-form');
    if (resetForm) resetForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var pwInput = document.getElementById('reset-pass');
      var pw = pwInput.value;
      if (pw.length < 8) { fieldError(pwInput, 'Use at least 8 characters.'); return; }
      var errEl = document.getElementById('reset-error');
      var note = document.getElementById('reset-note');
      fetch(API + '/auth/reset-password', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'same-origin',
        body: JSON.stringify({ token: resetToken, newPassword: pw })
      }).then(function (res) {
        if (!res.ok) throw new Error('That reset link is invalid or expired.');
        if (note) {
          note.textContent = 'Password updated. Sign in with your new password.';
          note.hidden = false;
        }
        resetBox.hidden = true;
        document.getElementById('login-form').hidden = false;
      }).catch(function (err) {
        if (errEl) { errEl.textContent = err.message; errEl.hidden = false; }
      });
    });
    var inviteForm = document.getElementById('invite-form');
    if (inviteForm) inviteForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var pwInput2 = document.getElementById('invite-pass');
      var pw = pwInput2.value;
      if (pw.length < 8) { fieldError(pwInput2, 'Use at least 8 characters.'); return; }
      var name = document.getElementById('invite-name').value.trim();
      var errEl = document.getElementById('invite-error');
      var note = document.getElementById('invite-note');
      fetch(API + '/invitations/' + encodeURIComponent(inviteToken) + '/accept', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'same-origin',
        body: JSON.stringify({ password: pw, displayName: name || null })
      }).then(function (res) {
        if (!res.ok) throw new Error('That invitation is invalid or expired.');
        if (note) {
          note.textContent = 'Invitation accepted. Sign in with your new password.';
          note.hidden = false;
        }
        inviteBox.hidden = true;
        document.getElementById('login-form').hidden = false;
      }).catch(function (err) {
        if (errEl) { errEl.textContent = err.message; errEl.hidden = false; }
      });
    });
  }

  /* ---------- console shell: tabs from /me permissions ---------- */

  function tabsForMe() {
    var tabs = [];
    if (hasPerm('payments.read')) tabs.push({ id: 'overview', label: 'Overview', group: 'Operate' });
    if (hasPerm('merchants.read')) tabs.push({ id: 'merchants', label: 'Merchants', group: 'Operate' });
    if (hasPerm('payments.read')) tabs.push({ id: 'payments', label: isMerchantViewer() ? 'Transactions' : 'Payments', group: 'Operate' });
    if (hasPerm('ledger.read')) tabs.push({ id: 'ledger', label: isMerchantViewer() ? 'Ledger statement' : 'Ledger', group: 'Money' });
    if (hasPerm('settlements.read')) tabs.push({ id: 'settlements', label: 'Settlements', group: 'Money' });
    if (hasPerm('reconciliation.read')) tabs.push({ id: 'reconcile', label: 'Reconcile', group: 'Money' });
    if (hasPerm('exceptions.read')) tabs.push({ id: 'exceptions', label: 'Exceptions', group: 'Money' });
    if (hasPerm('refunds.read') || hasPerm('adjustments.propose')) tabs.push({ id: 'approvals', label: 'Approvals', group: 'Govern' });
    if (hasPerm('members.read') || hasPerm('api_credentials.manage') || hasPerm('plan.read')) tabs.push({ id: 'admin', label: 'Administration', group: 'Govern' });
    if (hasPerm('reports.read')) tabs.push({ id: 'reports', label: 'Reports', group: 'Govern' });
    if (hasPerm('audit.read')) tabs.push({ id: 'audit', label: 'Audit log', group: 'Govern' });
    if (me && me.platformRoles && me.platformRoles.length) tabs.push({ id: 'platform', label: 'Platform console', group: 'Govern' });
    tabs.push({ id: 'security', label: 'Security', group: 'Govern' });
    return tabs;
  }

  function buildTabs() {
    var tabsEl = document.getElementById('tabs');
    if (!tabsEl) return;
    var groups = ['Operate', 'Money', 'Govern'];
    tabsEl.innerHTML = groups.map(function (group) {
      var items = tabsForMe().filter(function (t) { return t.group === group; });
      if (!items.length) return '';
      return '<div><p class="nav-group-label">' + group + '</p><div class="nav-group">' +
        items.map(function (tab) {
          var badge = tab.id === 'exceptions' ? ' <span id="exc-badge" class="badge" hidden></span>' : '';
          return '<button type="button" class="tab" data-section="' + tab.id + '">' +
            '<span>' + esc(tab.label) + '</span>' + badge + '</button>';
        }).join('') + '</div></div>';
    }).join('');
  }

  function showSection(name, opts) {
    opts = opts || {};
    var tabs = tabsForMe();
    var allowed = tabs.some(function (t) { return t.id === name; });
    if (!allowed) name = tabs.length ? tabs[0].id : '';
    if (!name) return;
    currentSection = name;
    document.querySelectorAll('#tabs .tab').forEach(function (tab) {
      var active = tab.dataset.section === name;
      tab.classList.toggle('is-active', active);
      if (active) tab.setAttribute('aria-current', 'page');
      else tab.removeAttribute('aria-current');
    });
    document.querySelectorAll('.panel-section').forEach(function (section) {
      section.hidden = section.id !== 'section-' + name;
    });
    var sidebar = document.getElementById('sidebar');
    if (sidebar) sidebar.classList.remove('is-open');
    var menuBtn = document.getElementById('menu-btn');
    if (menuBtn) menuBtn.setAttribute('aria-expanded', 'false');
    if (!opts.fromHash && window.location.hash !== '#' + name) {
      history.pushState(null, '', '#' + name);
    }
    clearMessages();
    if (sectionLoaders[name]) sectionLoaders[name]();
    if (opts.focus) {
      var heading = document.querySelector('#section-' + name + ' .heading-5');
      if (heading) heading.focus();
    }
  }

  function buildWorkspaceSelector() {
    var sel = document.getElementById('workspace-select');
    if (!sel) return;
    var memberships = (me && me.memberships) || [];
    if (memberships.length <= 1) { sel.hidden = true; return; }
    sel.hidden = false;
    var label = document.getElementById('workspace-label');
    if (label) label.hidden = false;
    sel.innerHTML = memberships.map(function (w) {
      return '<option value="' + esc(w.tenantId) + '">' + esc(w.tenantName) + ' (' + esc(labelFor(w.role)) + ')</option>';
    }).join('');
    sel.value = me.currentTenantId || '';
  }

  function showApp() {
    document.body.classList.remove('booting');
    var boot = document.getElementById('boot-skeleton');
    if (boot) boot.hidden = true;
    document.getElementById('whoami').textContent = me.username;
    var badge = document.getElementById('role-badge');
    badge.textContent = roleLabel();
    badge.hidden = false;
    var banner = document.getElementById('role-banner');
    if (banner) {
      if (isMerchantViewer()) {
        var assigned = assignedMerchantIds();
        banner.innerHTML = assigned.length
          ? 'Merchant portal. The server shows you only your assigned merchants. Pick one below to view it.'
          : 'Merchant portal. No merchants are assigned to you yet. Ask your workspace admin to assign one.';
        banner.hidden = false;
      } else if (currentRole() === 'AUDITOR') {
        banner.textContent = 'You are signed in as auditor. This view is read only.';
        banner.hidden = false;
      } else {
        banner.hidden = true;
      }
    }
    buildWorkspaceSelector();
    buildTabs();
    fillMerchantSelects();
    fetchMerchants().then(function () {
      fillMerchantSelects();
      if (currentSection === 'overview') sectionLoaders.overview();
      if (currentSection === 'ledger') sectionLoaders.ledger();
    });
    if (hasPerm('exceptions.read')) refreshExceptionBadge();
    var fromHash = window.location.hash.replace('#', '');
    showSection(fromHash || (tabsForMe().length ? tabsForMe()[0].id : 'overview'), { fromHash: !!fromHash });
  }

  function switchWorkspace(tenantId) {
    api('/auth/workspace', { method: 'POST', json: { tenantId: tenantId } })
      .then(function (freshMe) {
        me = freshMe;
        viewedMerchantId = '';
        apiMerchants = null;
        showApp();
        showNote('Switched workspace.');
      })
      .catch(function (err) { showError(err.message); });
  }

  function initConsolePage() {
    bindCopyButtons();
    bindConfirmPanel();
    var stopBootWaking = startWaking('boot-waking', 'boot-waking-seconds');
    api('/me')
      .then(function (data) {
        me = data;
        showApp();
      })
      .catch(function () { window.location.href = '/login.html'; })
      .finally(function () { stopBootWaking(); });
    var menuBtn = document.getElementById('menu-btn');
    if (menuBtn) menuBtn.addEventListener('click', function () {
      var sidebar = document.getElementById('sidebar');
      var open = sidebar.classList.toggle('is-open');
      menuBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
    });
    window.addEventListener('hashchange', function () {
      var name = window.location.hash.replace('#', '');
      if (name && name !== currentSection && me) showSection(name, { fromHash: true, focus: true });
    });

    document.getElementById('logout-btn').addEventListener('click', signOut);

    var wsSel = document.getElementById('workspace-select');
    if (wsSel) wsSel.addEventListener('change', function () {
      if (wsSel.value) switchWorkspace(wsSel.value);
    });

    document.getElementById('tabs').addEventListener('click', function (e) {
      var tab = e.target.closest('.tab');
      if (tab) showSection(tab.dataset.section, { focus: true });
    });

    document.querySelectorAll('[data-refresh]').forEach(function (btn) {
      btn.addEventListener('click', function () {
        clearMessages();
        if (sectionLoaders[btn.dataset.refresh]) sectionLoaders[btn.dataset.refresh]();
      });
    });

    bindSectionForms();
    bindMfaForms();
  }

  /* ---------- security: MFA ---------- */

  sectionLoaders.security = function () {
    var statusEl = document.getElementById('mfa-status');
    if (!statusEl) return;
    api('/auth/mfa/status')
      .then(function (status) {
        var lines = [];
        lines.push(status.mfaEnabled
          ? 'Two factor authentication is on for your sign-in.'
          : 'Two factor authentication is off for your sign-in.');
        if (status.mfaRequired) {
          lines.push('Your platform-admin role requires two factor authentication: '
            + (status.mfaEnabled ? 'you meet that requirement.' : 'turn it on below.'));
        }
        if (status.mfaEnabled) {
          lines.push('Unused recovery codes: ' + status.recoveryCodesRemaining
            + '. A recovery code works once; using one signs you in and clears '
            + 'your authenticator, so you must set it up again afterwards.');
        }
        statusEl.innerHTML = lines.map(function (l) { return '<p class="body-3">' + esc(l) + '</p>'; }).join('');
        var enrollCard = document.getElementById('mfa-enroll-card');
        var disableCard = document.getElementById('mfa-disable-card');
        if (enrollCard) enrollCard.hidden = status.mfaEnabled;
        if (disableCard) disableCard.hidden = !status.mfaEnabled;
        if (status.mfaEnabled) {
          var setup = document.getElementById('mfa-setup');
          if (setup) setup.hidden = true;
        }
      })
      .catch(function (err) { showError(err.message); });
  };

  function bindMfaForms() {
    var startBtn = document.getElementById('mfa-start-btn');
    if (startBtn) startBtn.addEventListener('click', function () {
      setBusy(startBtn, true, 'Starting…');
      api('/auth/mfa/enroll', { method: 'POST', json: {} })
        .then(function (data) {
          var uriEl = document.getElementById('mfa-uri');
          var secretEl = document.getElementById('mfa-secret');
          if (uriEl) uriEl.value = data.otpauthUri || '';
          if (secretEl) secretEl.value = data.secret || '';
          document.getElementById('mfa-setup').hidden = false;
          startBtn.hidden = true;
          showNote('Add the account to your authenticator app, then enter the 6 digit code to finish.');
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(startBtn, false); });
    });

    var setupForm = document.getElementById('mfa-setup-form');
    if (setupForm) setupForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var code = document.getElementById('mfa-setup-code').value.trim();
      if (!/^\d{6}$/.test(code)) { showError('Enter the 6 digit code from your authenticator app.'); return; }
      var btn = document.getElementById('mfa-setup-verify');
      setBusy(btn, true, 'Verifying…');
      api('/auth/mfa/verify', { method: 'POST', json: { code: code }, credentialCheck: true })
        .then(function (data) {
          var list = document.getElementById('mfa-setup-codes');
          if (list) list.textContent = (data.recoveryCodes || []).join('\n');
          document.getElementById('mfa-setup-codes-box').hidden = false;
          document.getElementById('mfa-setup').hidden = true;
          showNote('Two factor authentication is on. Save the recovery codes above, they are shown only once.', document.getElementById('mfa-setup-codes-box'));
          sectionLoaders.security();
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var disableForm = document.getElementById('mfa-disable-form');
    if (disableForm) disableForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var password = document.getElementById('mfa-disable-pass').value;
      var code = document.getElementById('mfa-disable-code').value.trim();
      if (!password) { fieldError(document.getElementById('mfa-disable-pass'), 'Enter your password.'); return; }
      if (!/^\d{6}$/.test(code)) { fieldError(document.getElementById('mfa-disable-code'), 'Enter the current 6 digit code.'); return; }
      var btn = document.getElementById('mfa-disable-btn');
      setBusy(btn, true, 'Disabling…');
      api('/auth/mfa/disable', { method: 'POST', json: { password: password, code: code }, credentialCheck: true })
        .then(function () {
          e.target.reset();
          showNote('Two factor authentication is off.', document.getElementById('mfa-status'));
          sectionLoaders.security();
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });
  }

  /* ---------- overview ---------- */

  sectionLoaders.overview = function () {
    var cards = document.getElementById('overview-cards');
    var recent = document.getElementById('overview-recent');
    var queue = document.getElementById('overview-queue');
    var asOf = document.getElementById('overview-asof');
    var breakdown = document.getElementById('overview-breakdown');
    var picker = document.getElementById('merchant-picker');
    var title = document.getElementById('overview-title');
    if (isMerchantViewer()) {
      var assigned = assignedMerchantIds();
      if (!assigned.length) {
        if (picker) picker.hidden = true;
        if (asOf) asOf.textContent = '';
        if (queue) queue.innerHTML = '';
        if (breakdown) breakdown.innerHTML = '';
        cards.innerHTML = emptyState('No merchants assigned', 'Ask your workspace admin to assign a merchant to you.');
        recent.innerHTML = '';
        return;
      }
      if (assigned.length > 1 && !viewedMerchantId) {
        if (picker) picker.hidden = false;
        if (title) title.textContent = 'Overview';
        if (asOf) asOf.textContent = '';
        if (queue) queue.innerHTML = '';
        if (breakdown) breakdown.innerHTML = '';
        cards.innerHTML = '';
        recent.innerHTML = '';
        return;
      }
      if (picker) picker.hidden = true;
      if (title) title.textContent = 'Overview · ' + merchantName(viewedMerchantId);
    } else {
      if (picker) picker.hidden = true;
      if (title) title.textContent = 'Overview';
    }
    if (asOf) asOf.textContent = '';
    if (queue) queue.innerHTML = skeletonHtml('Loading overview…');
    if (breakdown) breakdown.innerHTML = '';
    cards.innerHTML = '';
    recent.innerHTML = '';
    var scoped = isMerchantViewer() && viewedMerchantId;
    var paymentsQuery = scoped
      ? '/payments?merchantId=' + encodeURIComponent(viewedMerchantId) + '&page=0&size=100'
      : '/payments?page=0&size=100';
    var aggregatesQuery = '/overview/aggregates' +
      (scoped ? '?merchantId=' + encodeURIComponent(viewedMerchantId) : '');
    Promise.all([
      settle(api(aggregatesQuery)),
      settle(api(paymentsQuery)),
      settle(hasPerm('exceptions.read')
        ? api('/reconciliation/exceptions?status=OPEN&size=1')
        : Promise.resolve({ totalElements: 0 }))
    ]).then(function (results) {
      var aggregates = results[0];
      var paymentsResult = results[1];
      var payments = paymentsResult.ok ? (paymentsResult.value.content || []) : null;
      var openTotal = results[2].ok ? (results[2].value.totalElements || 0) : 0;
      if (aggregates.ok && aggregates.value) {
        renderOverviewAggregates(aggregates.value, scoped);
      } else if (payments) {
        renderOverviewFallback(payments, openTotal, scoped);
        if (!isNotFound(aggregates.error)) {
          showError('Server totals could not be loaded, so no server totals are shown. ' +
            'Nothing was changed and no money moved by this read. The figures below cover ' +
            'only the latest 100 loaded payments. (' +
            ((aggregates.error && aggregates.error.message) || 'Request failed.') + ')');
        }
      } else {
        if (queue) queue.innerHTML = '';
        cards.innerHTML = emptyState('Overview could not be loaded',
          'No totals are shown rather than guessed ones. Refresh to try again.');
        showError((paymentsResult.error && paymentsResult.error.message) || 'Overview could not be loaded.');
      }
      renderOverviewRecent(payments, paymentsResult);
    });
  };

  function bindOverviewQueue(queue) {
    if (!queue) return;
    queue.querySelectorAll('[data-goto]').forEach(function (btn) {
      btn.addEventListener('click', function () { showSection(btn.dataset.goto, { focus: true }); });
    });
  }

  /* Server aggregates are the headline numbers: real totals with an
     as-of time, not sums over whichever payments happen to be loaded. */
  function renderOverviewAggregates(agg, scoped) {
    var cards = document.getElementById('overview-cards');
    var queue = document.getElementById('overview-queue');
    var asOf = document.getElementById('overview-asof');
    var breakdown = document.getElementById('overview-breakdown');
    var scopeLabel = agg.merchantId
      ? merchantName(agg.merchantId)
      : (scoped ? merchantName(viewedMerchantId) : 'all merchants in this workspace');
    if (asOf) {
      asOf.textContent = 'As of ' + fmtDateTime(agg.asOf) + ' · Server totals for ' + scopeLabel +
        (agg.currency ? ' · ' + agg.currency : '') + '.';
    }
    var payable = Number(agg.merchantPayableBalancePaise || 0);
    if (queue) {
      queue.innerHTML = '<div class="queue-grid">' +
        '<button type="button" class="queue-card" data-goto="exceptions"><p class="stat-label">Open exceptions</p><p class="stat-value">' + (agg.openExceptions || 0) + '</p><p class="stat-sub">Waiting in Exceptions. Open the queue.</p></button>' +
        '<button type="button" class="queue-card" data-goto="payments"><p class="stat-label">Created or authorized, awaiting capture</p><p class="stat-value">' + ((agg.createdCount || 0) + (agg.authorizedCount || 0)) + '</p><p class="stat-sub">' + (agg.createdCount || 0) + ' created, ' + (agg.authorizedCount || 0) + ' authorized holds. Nothing has posted for these yet; capture posts the entry.</p></button>' +
        '<button type="button" class="queue-card" data-goto="settlements"><p class="stat-label">Captured, ready to settle</p><p class="stat-value">' + (agg.readyToSettleCount || 0) + '</p><p class="stat-sub">Net ' + rupees(agg.readyToSettleNetPayablePaise) + ' after fees and refunds, not in a settlement batch yet. Preview a settlement.</p></button>' +
        '</div>';
      bindOverviewQueue(queue);
    }
    cards.innerHTML =
      statCard('Merchant payable balance', rupees(payable),
        payable < 0
          ? 'Posted ledger balance: refunds and debits exceed credits, so this amount is owed back in the simulation. Payout is separate.'
          : 'Posted ledger balance owed to the merchant in the simulation. Payout is separate.') +
      statCard('Total payments', agg.totalPayments || 0,
        'All payments in scope, by state below') +
      statCard('In completed settlements', rupees(agg.settlementsCompletedNetPaise),
        'Net payable across ' + (agg.settlementsCount || 0) + ' settlement batches. Completed does not mean paid out.') +
      statCard('Statement imports', agg.importsCount || 0,
        (agg.openExceptions || 0) + ' open exceptions from reconciliation');
    if (breakdown) {
      var states = [
        ['Created', agg.createdCount], ['Authorized', agg.authorizedCount], ['Captured', agg.capturedCount],
        ['Partially refunded', agg.partiallyRefundedCount], ['Refunded', agg.refundedCount],
        ['Voided', agg.voidedCount]
      ];
      breakdown.innerHTML = '<h3 class="title-2 section-sub">Payments by state</h3>' +
        '<p class="list-meta">Server counts as of ' + esc(fmtDateTime(agg.asOf)) +
        '. Captured and partially refunded payments have posted to the ledger; authorized ones have not. Settled payments are counted in their payment state, and payout is separate.</p>' +
        tableHtml(['State', 'Payments'], states.map(function (row) {
          return '<tr><td>' + esc(row[0]) + '</td><td class="num">' + (row[1] || 0) + '</td></tr>';
        }).join(''));
    }
  }

  /* Older backend without aggregates: the previous latest-100 sums,
     labelled as exactly that and never presented as account totals. */
  function renderOverviewFallback(payments, openTotal, scoped) {
    var cards = document.getElementById('overview-cards');
    var queue = document.getElementById('overview-queue');
    var asOf = document.getElementById('overview-asof');
    var breakdown = document.getElementById('overview-breakdown');
    if (asOf) {
      asOf.textContent = 'Server totals are unavailable on this backend, so the figures below ' +
        'cover only the latest 100 loaded payments (' + payments.length + ' loaded). They are not account totals.';
    }
    if (breakdown) breakdown.innerHTML = '';
    var settled = payments.filter(function (p) {
      return ['CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED'].indexOf(p.status) !== -1;
    });
    var captured = settled.reduce(function (sum, p) { return sum + (p.capturedPaise || 0); }, 0);
    var refunded = payments.reduce(function (sum, p) { return sum + (p.refundedPaise || 0); }, 0);
    var payable = settled.reduce(function (sum, p) { return sum + (p.netPayablePaise || 0); }, 0);
    var readyToSettle = payments.filter(function (p) {
      return (p.status === 'CAPTURED' || p.status === 'PARTIALLY_REFUNDED') && !p.settlementBatchId;
    }).length;
    var awaiting = payments.filter(function (p) { return p.status === 'CREATED' || p.status === 'AUTHORIZED'; }).length;
    if (queue) {
      queue.innerHTML = '<div class="queue-grid">' +
        '<button type="button" class="queue-card" data-goto="exceptions"><p class="stat-label">Open exceptions</p><p class="stat-value">' + openTotal + '</p><p class="stat-sub">Waiting in Exceptions. Open the queue.</p></button>' +
        '<button type="button" class="queue-card" data-goto="payments"><p class="stat-label">Payments awaiting capture</p><p class="stat-value">' + awaiting + '</p><p class="stat-sub">Created or authorized, in the latest ' + payments.length + ' payments loaded.</p></button>' +
        '<button type="button" class="queue-card" data-goto="settlements"><p class="stat-label">Captured, ready to settle</p><p class="stat-value">' + readyToSettle + '</p><p class="stat-sub">Captured and not in a settlement batch yet, in the latest ' + payments.length + ' payments loaded. Preview a settlement.</p></button>' +
        '</div>';
      bindOverviewQueue(queue);
    }
    if (scoped) {
      cards.innerHTML =
        statCard('Captured amount', rupees(captured), 'In the latest ' + payments.length + ' payments loaded') +
        statCard('Refunded amount', rupees(refunded), 'In the latest ' + payments.length + ' payments loaded') +
        statCard('Net payable in latest payments', rupees(payable), 'After fees and refunds. The ledger statement holds the posted balance.') +
        statCard('Payments loaded', payments.length, 'Latest first, up to 100');
    } else {
      cards.innerHTML =
        statCard('Merchants loaded', merchantList().length, 'Up to 100 loaded from the server') +
        statCard('Payments loaded', payments.length, settled.length + ' captured or refunded among them') +
        statCard('Captured volume', rupees(captured), 'Gross, in the latest ' + payments.length + ' payments') +
        statCard('Net payable in latest payments', rupees(payable), 'After fees and refunds, not a ledger balance. ' + openTotal + ' open exceptions');
    }
  }

  function renderOverviewRecent(payments, paymentsResult) {
    var recent = document.getElementById('overview-recent');
    if (!recent) return;
    if (!payments) {
      recent.innerHTML = emptyState('Latest payments could not be loaded',
        ((paymentsResult && paymentsResult.error && paymentsResult.error.message) || 'Refresh to try again.'));
      return;
    }
    if (!payments.length) {
      recent.innerHTML = emptyState('No payments yet', 'Create a payment in the Payments section to see it here.');
      return;
    }
    recent.innerHTML = '<p class="list-meta">Showing ' + Math.min(8, payments.length) + ' of the latest ' + payments.length + ' payments loaded. These are not account totals.</p>' + tableHtml(
      ['Reference', 'Merchant', 'Status', 'Amount', 'Captured', 'Fee'],
      payments.slice(0, 8).map(function (p) {
        return '<tr><td>' + refHtml(p.merchantReference) + '</td><td>' + esc(merchantName(p.merchantId)) +
          '</td><td>' + statusChip(p.status) + '</td><td class="num">' + rupees(p.amountPaise) +
          '</td><td class="num">' + rupees(p.capturedPaise) + '</td><td class="num">' + rupees(-(p.feePaise || 0)) + '</td></tr>';
      }).join('')
    );
  }

  /* ---------- merchants ---------- */

  sectionLoaders.merchants = function () {
    var form = document.querySelector('#section-merchants .write-only');
    if (form) form.hidden = !hasPerm('merchants.create');
    renderMerchantList();
    fetchMerchants().then(function () {
      renderMerchantList();
      fillMerchantSelects();
    });
  };

  function renderMerchantList() {
    var list = merchantList();
    if (isMerchantViewer()) {
      var assigned = assignedMerchantIds();
      list = list.filter(function (m) { return assigned.indexOf(m.id) !== -1; });
    }
    var box = document.getElementById('merchant-list');
    if (!box) return;
    if (!list.length) {
      box.innerHTML = emptyState('No merchants yet', isMerchantViewer()
        ? 'No merchants are assigned to you yet.'
        : 'Create one with the form above.');
      return;
    }
    box.innerHTML = '<p class="list-meta">Showing ' + list.length + ' merchants' + (list.length >= 100 ? ', the first 100 loaded' : '') + '. Copy the full ID wherever a form asks for it.</p>' + tableHtml(
      ['Name', 'Code', 'Merchant ID', ''],
      list.map(function (m) {
        return '<tr><td>' + esc(m.name) + '</td><td class="mono">' + esc(m.merchantCode) +
          '</td><td>' + refHtml(m.id, shortId(m.id) + '…') + '</td>' +
          '<td><button class="btn btn-secondary btn-sm" type="button" data-ledger="' + esc(m.id) +
          '">View ledger</button></td></tr>';
      }).join('')
    );
  }

  /* ---------- payments ---------- */

  sectionLoaders.payments = function () {
    fillMerchantSelects();
    var wrap = document.getElementById('p-filter-merchant-wrap');
    if (wrap) wrap.hidden = isMerchantViewer();
    var title = document.getElementById('payments-title');
    if (title) title.textContent = isMerchantViewer() ? 'Transactions' : 'Payments';
    var form = document.querySelector('#section-payments .write-only');
    if (form) form.hidden = !hasPerm('payments.create');
    loadPayments();
  };

  function loadPayments() {
    var box = document.getElementById('payment-list');
    if (!box) return;
    var status = document.getElementById('p-filter-status').value;
    var merchantId = isMerchantViewer()
      ? viewedMerchantId
      : document.getElementById('p-filter-merchant').value;
    var query = '?page=0&size=50' + (status ? '&status=' + status : '') + (merchantId ? '&merchantId=' + merchantId : '');
    box.innerHTML = '<div class="empty"><p class="caption-2">Loading payments…</p></div>';
    api('/payments' + query)
      .then(function (page) {
        var list = page.content || [];
        if (!list.length) {
          box.innerHTML = emptyState('No payments match', 'Try a different filter, or create a payment above.');
          return;
        }
        var canAct = hasPerm('payments.authorize') || hasPerm('payments.capture') || hasPerm('payments.void') || hasPerm('refunds.request');
        var headers = ['Reference', 'Merchant', 'Status', 'Amount', 'Captured', 'Refunded', 'Fee', 'Net payable'];
        if (canAct) headers.push('Actions');
        box.innerHTML = '<p class="list-meta">Showing ' + list.length + ' of ' + (page.totalElements != null ? page.totalElements : list.length) + ' payments that match, latest first.</p>' +
          tableHtml(headers, list.map(function (p) { return paymentRow(p, canAct); }).join(''));
      })
      .catch(function (err) { showError(err.message); });
  }

  function paymentRow(p, canAct) {
    var actions = '';
    if (p.status === 'CREATED' && hasPerm('payments.authorize')) {
      actions += '<button class="btn btn-secondary btn-sm" type="button" data-act="authorize" data-id="' + p.id + '" data-ref="' + esc(p.merchantReference) + '" data-amount="' + p.amountPaise + '">Authorize</button>';
    }
    if (p.status === 'AUTHORIZED' && hasPerm('payments.capture')) {
      actions += '<button class="btn btn-primary btn-sm" type="button" data-act="capture" data-id="' + p.id + '" data-ref="' + esc(p.merchantReference) + '" data-amount="' + p.amountPaise + '">Capture</button>';
    }
    if (p.status === 'AUTHORIZED' && hasPerm('payments.void')) {
      actions += '<button class="btn btn-ghost btn-sm" type="button" data-act="void" data-id="' + p.id + '" data-ref="' + esc(p.merchantReference) + '" data-amount="' + p.amountPaise + '">Void</button>';
    }
    if ((p.status === 'CAPTURED' || p.status === 'PARTIALLY_REFUNDED') && hasPerm('refunds.request')) {
      actions += '<button class="btn btn-secondary btn-sm" type="button" data-act="refund" data-id="' + p.id + '" data-ref="' + esc(p.merchantReference) + '" data-amount="' + p.refundablePaise + '">Refund</button>';
    }
    // Pending vs posted vs settled, in words under the chip: a status
    // alone does not say whether money has posted or been paid out.
    var stateDetail = '';
    if (p.status === 'CREATED') stateDetail = 'Not authorized yet. Nothing has posted.';
    else if (p.status === 'AUTHORIZED') stateDetail = 'Authorized' + (p.authorizedAt ? ' ' + fmtDateTime(p.authorizedAt) : '') + '. No ledger entry yet; capture posts it.';
    else if (p.status === 'VOIDED') stateDetail = 'Voided before capture. Nothing posted.';
    else if (p.settlementBatchId) stateDetail = 'Captured' + (p.capturedAt ? ' ' + fmtDateTime(p.capturedAt) : '') + '. In a settlement batch; payout is separate and simulated.';
    else if (p.status === 'CAPTURED' || p.status === 'PARTIALLY_REFUNDED' || p.status === 'REFUNDED') stateDetail = 'Captured' + (p.capturedAt ? ' ' + fmtDateTime(p.capturedAt) : '') + '. Posted to the ledger, not settled yet.';
    return '<tr><td>' + refHtml(p.merchantReference) + '</td><td>' + esc(merchantName(p.merchantId)) +
      '</td><td>' + statusChip(p.status) + (stateDetail ? '<span class="state-detail">' + esc(stateDetail) + '</span>' : '') + '</td><td class="num">' + rupees(p.amountPaise) +
      '</td><td class="num">' + rupees(p.capturedPaise) + '</td><td class="num">' + rupees(p.refundedPaise) +
      '</td><td class="num">' + rupees(p.feePaise) + '</td><td class="num">' + rupees(p.netPayablePaise) + '</td>' +
      (canAct ? '<td><div class="row-actions">' + (actions || '<span class="caption-2 muted">—</span>') + '</div></td>' : '') + '</tr>';
  }

  /* ---------- ledger ---------- */

  sectionLoaders.ledger = function () {
    fillMerchantSelects();
    var title = document.getElementById('ledger-title');
    if (title) title.textContent = isMerchantViewer() ? 'Ledger statement' : 'Ledger';
    var select = document.getElementById('ledger-merchant');
    if (isMerchantViewer() && viewedMerchantId) {
      loadLedger(viewedMerchantId, document.getElementById('ledger-view'));
    } else if (select && select.value) {
      loadLedger(select.value, document.getElementById('ledger-view'));
    }
  };

  function loadLedger(merchantId, box) {
    if (!box) return;
    box.innerHTML = '<div class="empty"><p class="caption-2">Loading ledger…</p></div>';
    api('/merchants/' + encodeURIComponent(merchantId) + '/ledger')
      .then(function (ledger) {
        var entries = ledger.entries || [];
        var payableBalance = Number(ledger.merchantPayableBalancePaise || 0);
        var head = '<div class="stat-grid space-bottom">' +
          statCard('Merchant payable balance', rupees(payableBalance),
            payableBalance < 0
              ? 'Negative: refunds and debits exceed credits for ' + merchantName(merchantId) + ', so the merchant owes this amount back in the simulation.'
              : 'Posted balance owed to ' + merchantName(merchantId) + ' in the simulation. Payout is separate.') +
          statCard('Journal entries', entries.length, 'of ' + (ledger.totalEntries != null ? ledger.totalEntries : entries.length) + ' posted for this merchant') +
          '</div>';
        if (!entries.length) {
          box.innerHTML = head + emptyState('No journal entries yet', 'Capture a payment for this merchant to post the first entry.');
          return;
        }
        box.innerHTML = head + '<p class="list-meta">Showing ' + entries.length + ' journal entries for this merchant. Each card proves its own balance.</p>' +
          entries.map(function (en) {
            var balanced = Number(en.totalDebitsPaise) === Number(en.totalCreditsPaise);
            var lines = (en.lines || []).map(function (line) {
              var side = line.debitPaise ? 'Dr' : 'Cr';
              return '<tr><td class="mono">' + side + '</td><td><span class="mono">' + esc(line.accountCode) + '</span> ' + esc(line.accountName) +
                '</td><td class="num">' + (line.debitPaise ? rupees(line.debitPaise) : '—') +
                '</td><td class="num">' + (line.creditPaise ? rupees(line.creditPaise) : '—') + '</td></tr>';
            }).join('');
            return '<article class="ledger-entry"><div class="ledger-entry-head"><div>' +
              '<h3 class="title-2">' + esc(en.description || labelFor(en.businessType)) + '</h3>' +
              '<p class="caption-2 muted">Entry ' + refHtml(en.entryRef) +
              (en.businessRef ? ' · For ' + refHtml(en.businessRef) : '') +
              (en.postedAt ? ' · Posted ' + esc(fmtDateTime(en.postedAt)) : '') +
              (en.status ? ' · ' + esc(labelFor(en.status)) : '') + '</p></div>' +
              (balanced
                ? '<span class="balanced">Balanced · debits ' + rupees(en.totalDebitsPaise) + ' = credits ' + rupees(en.totalCreditsPaise) + '</span>'
                : '<span class="unbalanced">Not balanced · debits ' + rupees(en.totalDebitsPaise) + ', credits ' + rupees(en.totalCreditsPaise) + '</span>') +
              '</div>' + tableHtml(['Side', 'Account', 'Debit', 'Credit'], lines) + '</article>';
          }).join('');
      })
      .catch(function (err) { showError(err.message); });
  }

  /* ---------- settlements ---------- */

  sectionLoaders.settlements = function () {
    fillMerchantSelects();
    var form = document.querySelector('#section-settlements .write-only');
    if (form) form.hidden = !hasPerm('settlements.create');
    var wrap = document.getElementById('s-filter-merchant-wrap');
    if (wrap) wrap.hidden = isMerchantViewer();
    loadSettlements(true);
  };

  var settlementListState = { items: [], nextCursor: null, loading: false };

  function settlementStateLine(s) {
    if (s.status === 'COMPLETED') return 'Batch built and payments marked settled. Not paid out by this status alone.';
    if (s.status === 'FAILED') return 'Terminal. No payout was made from this batch.';
    return 'Not completed yet. Nothing has been paid out.';
  }

  /* Payout is a separate step from a completed batch, so it gets its
     own words on the row instead of hiding behind the status chip. */
  function payoutLine(s) {
    var attempts = Number(s.payoutAttemptCount || 0);
    var attemptText = attempts ? ' · ' + attempts + (attempts === 1 ? ' attempt' : ' attempts') : '';
    if (!s.payoutStatus || s.payoutStatus === 'NONE') return 'No payout attempt yet';
    if (s.payoutStatus === 'SUCCEEDED') return 'Payout succeeded (simulated)' + attemptText;
    if (s.payoutStatus === 'FAILED') return 'Last payout attempt failed; nothing paid out' + attemptText;
    if (s.payoutStatus === 'PENDING') return 'Payout attempt pending' + attemptText;
    return 'Payout: ' + labelFor(s.payoutStatus).toLowerCase() + attemptText;
  }

  function renderSettlementList() {
    var box = document.getElementById('settlement-list');
    if (!box) return;
    var items = settlementListState.items;
    if (!items.length) {
      var status = document.getElementById('s-filter-status');
      var merchant = document.getElementById('s-filter-merchant');
      var filtered = (status && status.value) || (!isMerchantViewer() && merchant && merchant.value);
      box.innerHTML = emptyState(filtered ? 'No settlements match' : 'No settlements yet',
        filtered
          ? 'Try a different status or merchant filter.'
          : 'Preview a settlement below, then build it. Built batches will appear here, newest first.');
      return;
    }
    box.innerHTML = '<p class="list-meta">Showing ' + items.length + ' settlement' +
      (items.length === 1 ? '' : 's') + ', newest first. Fee and refund lines are signed deductions: gross less fees less refunds is the net payable.</p>' +
      tableHtml(['Batch', 'Status and payout', 'Gross', 'Fee', 'Refund', 'Net payable', 'Items', 'Period', ''],
        items.map(function (s) {
          return '<tr class="row-clickable" data-settlement-row="' + esc(s.id) + '">' +
            '<td>' + refHtml(s.batchRef) +
            '<span class="state-detail">' + esc(merchantName(s.merchantId)) + '</span></td>' +
            '<td>' + statusChip(s.status) + '<span class="state-detail">' + esc(settlementStateLine(s)) + '</span>' +
            '<span class="state-detail">Payout: ' + esc(payoutLine(s)) + '</span></td>' +
            '<td class="num">' + rupees(s.grossAmountPaise) + '</td>' +
            '<td class="num">' + rupees(-(s.feeAmountPaise || 0)) + '</td>' +
            '<td class="num">' + rupees(-(s.refundAmountPaise || 0)) + '</td>' +
            '<td class="num">' + rupees(s.netPayablePaise) + '</td>' +
            '<td class="num">' + (s.itemCount || 0) + '</td>' +
            '<td>' + esc(fmtDate(s.periodStart)) + ' to ' + esc(fmtDate(s.periodEnd)) +
            '<span class="state-detail">Built ' + esc(fmtDateTime(s.createdAt)) + '</span></td>' +
            '<td><button class="btn btn-secondary btn-sm" type="button" data-settlement-open="' + esc(s.id) + '">Open</button></td></tr>';
        }).join('')) +
      (settlementListState.nextCursor
        ? '<div class="load-more-row"><button class="btn btn-secondary" type="button" id="settlement-load-more">Load more settlements</button></div>'
        : '');
    var more = document.getElementById('settlement-load-more');
    if (more) more.addEventListener('click', function () { loadSettlements(false); });
  }

  function loadSettlements(reset) {
    var box = document.getElementById('settlement-list');
    if (!box || settlementListState.loading) return;
    if (reset) {
      settlementListState.items = [];
      settlementListState.nextCursor = null;
      box.innerHTML = skeletonHtml('Loading settlements…');
    }
    var statusEl = document.getElementById('s-filter-status');
    var merchantEl = document.getElementById('s-filter-merchant');
    if (statusEl) statusEl.disabled = false;
    if (merchantEl) merchantEl.disabled = false;
    var params = new URLSearchParams();
    params.set('size', '20');
    if (statusEl && statusEl.value) params.set('status', statusEl.value);
    var merchantId = isMerchantViewer() ? viewedMerchantId : (merchantEl ? merchantEl.value : '');
    if (merchantId) params.set('merchantId', merchantId);
    if (!reset && settlementListState.nextCursor) params.set('cursor', settlementListState.nextCursor);
    var moreBtn = document.getElementById('settlement-load-more');
    if (moreBtn) setBusy(moreBtn, true, 'Loading…');
    settlementListState.loading = true;
    var merchantsReady = apiMerchants ? Promise.resolve() : fetchMerchants();
    Promise.all([settle(api('/settlements?' + params.toString())), merchantsReady])
      .then(function (results) {
        var result = results[0];
        settlementListState.loading = false;
        if (!result.ok) {
          if (isNotFound(result.error)) {
            settlementListState.items = [];
            settlementListState.nextCursor = null;
            if (statusEl) statusEl.disabled = true;
            if (merchantEl) merchantEl.disabled = true;
            box.innerHTML = emptyState('Settlement list unavailable on this backend',
              'This backend has no settlement list yet, so batches cannot be browsed here. ' +
              'Use the reference lookup below with a full settlement ID or batch reference.');
          } else if (reset) {
            box.innerHTML = emptyState('Settlements could not be loaded',
              'No money moved and nothing changed by this read. Refresh to try again, or use the reference lookup below. (' +
              ((result.error && result.error.message) || 'Request failed.') + ')');
            showError('Settlements could not be loaded. No money moved and nothing changed by this read. ' +
              'Refresh to try again, or use the reference lookup below. (' +
              ((result.error && result.error.message) || 'Request failed.') + ')');
          } else {
            renderSettlementList();
            showError('More settlements could not be loaded. The settlements already shown are unchanged and no money moved. (' +
              ((result.error && result.error.message) || 'Request failed.') + ')');
          }
          return;
        }
        var page = result.value || {};
        var content = page.content || [];
        settlementListState.items = reset ? content : settlementListState.items.concat(content);
        settlementListState.nextCursor = page.nextCursor || null;
        renderSettlementList();
      });
  }

  /* One detail path for the list, the lookup form and recovery copy. */
  function lookupSettlement(id) {
    return api('/settlements/' + encodeURIComponent(id))
      .then(function (settlement) {
        renderSettlement(settlement);
        document.getElementById('settlement-view').scrollIntoView({ behavior: 'smooth', block: 'start' });
        return settlement;
      })
      .catch(function (err) { showError(err.message); });
  }

  function waterfallHtml(gross, fees, refunds, net) {
    return '<div class="waterfall">' +
      '<div><span>Gross</span><strong>' + rupees(gross) + '</strong></div>' +
      '<div><span>Less fees at 2%</span><strong>' + rupees(-fees) + '</strong></div>' +
      '<div><span>Less refunds</span><strong>' + rupees(-refunds) + '</strong></div>' +
      '<div><span>Net payable</span><strong>' + rupees(net) + '</strong></div></div>';
  }
  function renderSettlement(s) {
    var box = document.getElementById('settlement-view');
    if (!box) return;
    var items = (s.items || []).map(function (item) {
      return '<tr><td>' + refHtml(item.merchantReference) + '</td><td class="num">' + rupees(item.grossAmountPaise) +
        '</td><td class="num">' + rupees(item.feeAmountPaise) + '</td><td class="num">' + rupees(item.refundAmountPaise) +
        '</td><td class="num">' + rupees(item.netPayablePaise) + '</td></tr>';
    }).join('');
    var stateNote = s.status === 'COMPLETED'
      ? 'Completed means the batch is built and its payments are marked settled. It does not mean paid out: the simulated payout is the separate step below.'
      : 'Failed is terminal: the payout was abandoned, no further attempts are accepted, and no simulated payout was made.';
    box.innerHTML = '<div class="card space-bottom"><h3 class="title-2">Settlement ' + esc(s.batchRef) + ' ' + statusChip(s.status) + '</h3>' +
      '<p class="body-3 muted">' + esc(stateNote) + '</p>' +
      waterfallHtml(s.grossAmountPaise, s.feeAmountPaise, s.refundAmountPaise, s.netPayablePaise) +
      '<dl class="kv"><dt>Merchant</dt><dd>' + esc(merchantName(s.merchantId)) + '</dd>' +
      '<dt>Batch reference</dt><dd>' + refHtml(s.batchRef) + '</dd>' +
      '<dt>Settlement ID</dt><dd>' + refHtml(s.id) + '</dd>' +
      '<dt>Period</dt><dd>' + esc(fmtDate(s.periodStart)) + ' to ' + esc(fmtDate(s.periodEnd)) + '</dd>' +
      (s.createdAt ? '<dt>Built</dt><dd>' + esc(fmtDateTime(s.createdAt)) + '</dd>' : '') +
      (s.cutoffAt ? '<dt>Cutoff</dt><dd>' + esc(fmtDateTime(s.cutoffAt)) + ' (' + esc(s.cutoffTimezone || '') + ')</dd>' : '') +
      '<dt>Items</dt><dd>' + s.itemCount + '</dd></dl></div>' +
      (items ? '<p class="list-meta">Showing all ' + (s.items || []).length + ' items in this settlement.</p>' + tableHtml(['Payment', 'Gross', 'Fee', 'Refund', 'Net'], items) :
        emptyState('No items in this settlement', 'The period had no captured payments waiting to settle.')) +
      '<div id="payout-view"></div>';
    loadPayouts(s);
  }

  function renderPreview(p) {
    var box = document.getElementById('preview-view');
    if (!box) return;
    var items = (p.items || []).map(function (item) {
      return '<tr><td>' + refHtml(item.merchantReference) + '</td><td class="num">' + rupees(item.grossAmountPaise) +
        '</td><td class="num">' + rupees(item.feeAmountPaise) + '</td><td class="num">' + rupees(item.refundAmountPaise) +
        '</td><td class="num">' + rupees(item.netPayablePaise) + '</td></tr>';
    }).join('');
    var canBuild = hasPerm('settlements.create');
    box.innerHTML = '<div class="card space-bottom"><h3 class="title-2">Settlement preview, nothing created</h3>' +
      waterfallHtml(p.grossAmountPaise, p.feeAmountPaise, p.refundAmountPaise, p.netPayablePaise) +
      '<dl class="kv"><dt>Merchant</dt><dd>' + esc(merchantName(p.merchantId)) + '</dd>' +
      '<dt>Period</dt><dd>' + esc(fmtDate(p.periodStart)) + ' to ' + esc(fmtDate(p.periodEnd)) + '</dd>' +
      '<dt>Cutoff</dt><dd>' + esc(fmtDateTime(p.cutoffAt)) + ' (' + esc(p.cutoffTimezone || '') + ', ' + esc(labelFor(p.cutoffPolicy)) + ')</dd>' +
      '<dt>Items</dt><dd>' + p.itemCount + '</dd></dl>' +
      (canBuild ? '<button class="btn btn-primary" type="button" id="preview-to-build">Use these inputs to build</button>' : '') +
      '</div>' +
      (items ? '<p class="list-meta">Showing all ' + (p.items || []).length + ' items the settlement would include.</p>' + tableHtml(['Payment', 'Gross', 'Fee', 'Refund', 'Net'], items) :
        emptyState('Nothing would settle in this period', 'No captured payments are waiting to settle for this merchant in the period.'));
    var toBuild = document.getElementById('preview-to-build');
    if (toBuild) toBuild.addEventListener('click', function () {
      carryPreviewToBuild(p);
      document.getElementById('settlement-form').scrollIntoView({ behavior: 'smooth', block: 'start' });
      document.getElementById('s-submit').focus();
    });
  }
  function carryPreviewToBuild(p) {
    var merchant = document.getElementById('s-merchant');
    var start = document.getElementById('s-start');
    var end = document.getElementById('s-end');
    if (merchant && p.merchantId) merchant.value = p.merchantId;
    if (start && p.periodStart) start.value = String(p.periodStart).slice(0, 10);
    if (end && p.periodEnd) end.value = String(p.periodEnd).slice(0, 10);
  }

  /* Payout attempts for a settlement, oldest first. The list is readable
     by every role that can read settlements; triggering an attempt needs
     settlements.process and abandoning one needs settlements.cancel —
     the server enforces both, the UI only hides what it would reject. */
  function loadPayouts(batch) {
    var box = document.getElementById('payout-view');
    if (!box) return;
    box.innerHTML = '<div class="empty"><p class="caption-2">Loading payout attempts…</p></div>';
    api('/settlements/' + encodeURIComponent(batch.id) + '/payouts')
      .then(function (attempts) {
        var list = attempts || [];
        var rows = list.map(function (a) {
          return '<tr><td>' + a.attemptNumber + '</td><td>' + statusChip(a.status) +
            '</td><td class="num">' + rupees(a.amountPaise) + '</td><td>' + esc(a.failureReason || '—') +
            '</td><td>' + esc(fmtDateTime(a.createdAt)) + '</td></tr>';
        }).join('');
        var table = list.length ? tableHtml(['Attempt', 'Status', 'Amount', 'Failure reason', 'Created'], rows)
          : emptyState('No payout attempts yet', 'Trigger a payout attempt below to pay this settlement out.');
        var actions = '';
        if (batch.status === 'COMPLETED' && hasPerm('settlements.process')) {
          actions = '<div class="card space-top"><h3 class="title-2">Trigger a payout attempt</h3>' +
            '<p class="body-3 muted">Payouts are simulated: no real money moves. A succeeded attempt posts the payout once; a failed attempt can be retried with a new attempt.</p>' +
            '<form id="payout-form" novalidate>' +
            '<div class="quarantine"><p class="caption-2"><strong>Test control, kept apart from the payout action.</strong></p>' +
            '<label class="check-row"><input type="checkbox" id="payout-simulate-failure"> ' +
            '<span>Simulate failure. The simulated processor fails this attempt on purpose so retry and abandon can be tested.</span></label></div>' +
            '<button class="btn btn-primary" type="submit" id="payout-submit">Trigger payout attempt</button></form></div>';
        }
        var succeeded = list.some(function (a) { return a.status === 'SUCCEEDED'; });
        var failed = list.some(function (a) { return a.status === 'FAILED'; });
        if (batch.status === 'COMPLETED' && failed && !succeeded && hasPerm('settlements.cancel')) {
          actions += '<div class="card space-top"><h3 class="title-2">Abandon payout</h3>' +
            '<p class="body-3 muted">Marks the settlement FAILED. Only possible after a failed attempt and with no succeeded attempt; FAILED is terminal.</p>' +
            '<button class="btn btn-ghost" type="button" id="payout-abandon-btn">Abandon payout</button></div>';
        }
        box.innerHTML = '<h3 class="title-2 section-sub">Payout attempts</h3>' + table + actions;
        var payoutForm = document.getElementById('payout-form');
        if (payoutForm) payoutForm.addEventListener('submit', function (e) {
          e.preventDefault();
          if (!hasPerm('settlements.process')) { showError('Your role cannot trigger payout attempts.'); return; }
          var btn = document.getElementById('payout-submit');
          var simulate = !!document.getElementById('payout-simulate-failure').checked;
          var proceed = simulate
            ? openConfirm({ title: 'Simulate a failed payout?', body: 'This test control makes the simulated processor fail the attempt for settlement ' + batch.batchRef + ' (' + rupees(batch.netPayablePaise) + '). No payout posts. The settlement stays completed and a new attempt can be triggered afterwards.', confirmLabel: 'Simulate failed payout of ' + rupees(batch.netPayablePaise), danger: true })
            : openConfirm({ title: 'Trigger simulated payout?', body: 'This attempts the simulated payout of ' + rupees(batch.netPayablePaise) + ' for settlement ' + batch.batchRef + '. No real money moves. A succeeded attempt posts the payout once and cannot be undone here; a failed attempt posts nothing and can be retried.', confirmLabel: 'Pay out ' + rupees(batch.netPayablePaise) + ' (simulated)' });
          proceed.then(function (choice) {
            if (!choice) return;
            setBusy(btn, true, 'Triggering…');
          api('/settlements/' + encodeURIComponent(batch.id) + '/payouts', {
            method: 'POST',
            idempotencyKey: randomKey('payout-'),
            json: { simulateFailure: simulate }
          }).then(function (a) {
            showNote(a.status === 'SUCCEEDED'
              ? 'Simulated payout succeeded: ' + rupees(a.amountPaise) + ' posted once for this settlement. No real money moved.'
              : 'Simulated payout attempt ' + a.attemptNumber + ' failed, so no payout posted and no money moved. The settlement stays completed; trigger a new attempt to retry.',
              document.getElementById('settlement-view'));
            return api('/settlements/' + encodeURIComponent(batch.id));
          }).then(function (settlement) {
            renderSettlement(settlement);
            loadSettlements(true);
          })
            .catch(function (err) { moneyError(err, 'Check the settlements list above for this batch payout status, then open it from the list and check the payout attempts before triggering another attempt.'); loadSettlements(true); })
            .finally(function () { setBusy(btn, false); });
          });
        });
        var abandonBtn = document.getElementById('payout-abandon-btn');
        if (abandonBtn) abandonBtn.addEventListener('click', function () {
          if (!hasPerm('settlements.cancel')) { showError('Your role cannot abandon payouts.'); return; }
          openConfirm({
            title: 'Abandon this payout?',
            body: 'Settlement ' + batch.batchRef + ' becomes failed and no further payout attempts are accepted. Failed is terminal and cannot be undone. The ' + rupees(batch.netPayablePaise) + ' net payable will not be paid out by this batch.',
            confirmLabel: 'Abandon payout of ' + rupees(batch.netPayablePaise), danger: true
          }).then(function (choice) {
            if (!choice) return;
            setBusy(abandonBtn, true, 'Abandoning…');
            api('/settlements/' + encodeURIComponent(batch.id) + '/payouts/abandon', { method: 'POST', json: {} })
              .then(function (s) {
                renderSettlement(s);
                loadSettlements(true);
                showNote('Payout abandoned. Settlement ' + s.batchRef + ' is failed and terminal; no simulated payout was made and no further attempts are accepted.', document.getElementById('settlement-view'));
              })
              .catch(function (err) { moneyError(err, 'Check the settlements list above: if this batch now shows Failed, the abandon recorded and no payout was made.'); loadSettlements(true); })
              .finally(function () { setBusy(abandonBtn, false); });
          });
        });
      })
      .catch(function (err) { showError(err.message); });
  }

  /* ---------- reconcile ---------- */

  sectionLoaders.reconcile = function () {
    var form = document.querySelector('#section-reconcile .write-only');
    if (form) form.hidden = !hasPerm('reconciliation.import');
    loadImports(true);
  };

  var importListState = { items: [], nextCursor: null, loading: false };

  function importStateLine(imp) {
    if (imp.status === 'COMPLETED') return 'Matching finished. Importing posted no entries.';
    if (imp.status === 'IN_PROGRESS') return 'Still processing; counts may change. Nothing has posted.';
    if (imp.status === 'FAILED') return 'Import did not finish. Importing posts no entries.';
    return 'Importing posts no entries and moves no money.';
  }

  function renderImportList() {
    var box = document.getElementById('import-list');
    if (!box) return;
    var items = importListState.items;
    if (!items.length) {
      var status = document.getElementById('imp-filter-status');
      var filtered = status && status.value;
      box.innerHTML = emptyState(filtered ? 'No imports match' : 'No statement imports yet',
        filtered
          ? 'Try a different status filter.'
          : 'Import a bank statement below. Imports will appear here, newest first.');
      return;
    }
    box.innerHTML = '<p class="list-meta">Showing ' + items.length + ' import' +
      (items.length === 1 ? '' : 's') + ', newest first. Matched rows need no action; exceptions wait in the Exceptions queue.</p>' +
      tableHtml(['File', 'Status', 'Rows', 'Matched', 'Exceptions', 'Suppressed', 'Imported', ''],
        items.map(function (imp) {
          var rows = imp.processedRows != null
            ? imp.processedRows + ' of ' + (imp.totalRows || 0)
            : String(imp.totalRows || 0);
          return '<tr class="row-clickable" data-import-row="' + esc(imp.id) + '">' +
            '<td>' + esc(imp.fileName || 'Statement file') +
            '<span class="state-detail">Import ' + refHtml(imp.id, shortId(imp.id) + '…') + '</span>' +
            (imp.replayed ? '<span class="state-detail">Replayed file; no duplicates were added.</span>' : '') + '</td>' +
            '<td>' + statusChip(imp.status) + '<span class="state-detail">' + esc(importStateLine(imp)) + '</span></td>' +
            '<td class="num">' + esc(rows) + '</td>' +
            '<td class="num">' + (imp.matchedCount || 0) + '</td>' +
            '<td class="num">' + (imp.exceptionCount || 0) + '</td>' +
            '<td class="num">' + (imp.suppressedExceptionCount || 0) + '</td>' +
            '<td>' + esc(fmtDateTime(imp.createdAt)) + '</td>' +
            '<td><button class="btn btn-secondary btn-sm" type="button" data-import-open="' + esc(imp.id) + '">Open</button></td></tr>';
        }).join('')) +
      (importListState.nextCursor
        ? '<div class="load-more-row"><button class="btn btn-secondary" type="button" id="import-load-more">Load more imports</button></div>'
        : '');
    var more = document.getElementById('import-load-more');
    if (more) more.addEventListener('click', function () { loadImports(false); });
  }

  function loadImports(reset) {
    var box = document.getElementById('import-list');
    if (!box || importListState.loading) return;
    if (reset) {
      importListState.items = [];
      importListState.nextCursor = null;
      box.innerHTML = skeletonHtml('Loading imports…');
    }
    var statusEl = document.getElementById('imp-filter-status');
    if (statusEl) statusEl.disabled = false;
    var params = new URLSearchParams();
    params.set('size', '20');
    if (statusEl && statusEl.value) params.set('status', statusEl.value);
    if (!reset && importListState.nextCursor) params.set('cursor', importListState.nextCursor);
    var moreBtn = document.getElementById('import-load-more');
    if (moreBtn) setBusy(moreBtn, true, 'Loading…');
    importListState.loading = true;
    api('/reconciliation/imports?' + params.toString())
      .then(function (page) {
        importListState.loading = false;
        var content = (page && page.content) || [];
        importListState.items = reset ? content : importListState.items.concat(content);
        importListState.nextCursor = (page && page.nextCursor) || null;
        renderImportList();
      })
      .catch(function (err) {
        importListState.loading = false;
        if (isNotFound(err)) {
          importListState.items = [];
          importListState.nextCursor = null;
          if (statusEl) statusEl.disabled = true;
          box.innerHTML = emptyState('Import list unavailable on this backend',
            'This backend has no import list yet, so imports cannot be browsed here. ' +
            'Use the import ID lookup below with a full import ID.');
        } else if (reset) {
          box.innerHTML = emptyState('Imports could not be loaded',
            'No money moved and nothing changed by this read. Refresh to try again, or use the import ID lookup below. (' +
            ((err && err.message) || 'Request failed.') + ')');
          showError('Imports could not be loaded. No money moved and nothing changed by this read. ' +
            'Refresh to try again, or use the import ID lookup below. (' +
            ((err && err.message) || 'Request failed.') + ')');
        } else {
          renderImportList();
          showError('More imports could not be loaded. The imports already shown are unchanged and no money moved. (' +
            ((err && err.message) || 'Request failed.') + ')');
        }
      });
  }

  /* One detail path for the list and the lookup form. */
  function lookupImport(id) {
    return api('/reconciliation/imports/' + encodeURIComponent(id))
      .then(function (imp) {
        renderImport(imp);
        document.getElementById('import-view').scrollIntoView({ behavior: 'smooth', block: 'start' });
        return imp;
      })
      .catch(function (err) { showError(err.message); });
  }

  function renderImport(imp) {
    var box = document.getElementById('import-view');
    if (!box) return;
    box.innerHTML = '<div class="card"><h3 class="title-2">Import ' + esc(shortId(imp.id)) + '… ' + statusChip(imp.status) + '</h3>' +
      '<dl class="kv"><dt>Import ID</dt><dd>' + refHtml(imp.id) + '</dd>' +
      '<dt>File</dt><dd>' + esc(imp.fileName) + '</dd>' +
      (imp.fileHash ? '<dt>File hash</dt><dd>' + refHtml(imp.fileHash, shortId(imp.fileHash) + '…') + '</dd>' : '') +
      '<dt>Total rows</dt><dd>' + imp.totalRows + '</dd>' +
      (imp.processedRows != null ? '<dt>Processed rows</dt><dd>' + imp.processedRows + ' of ' + imp.totalRows + '</dd>' : '') +
      '<dt>Matched</dt><dd>' + imp.matchedCount + '</dd>' +
      '<dt>Exceptions</dt><dd>' + imp.exceptionCount + '</dd>' +
      '<dt>Replayed</dt><dd>' + (imp.replayed ? 'Yes, same file imported before; no duplicates were added' : 'No') + '</dd>' +
      (imp.createdAt ? '<dt>Imported</dt><dd>' + esc(fmtDateTime(imp.createdAt)) + '</dd>' : '') +
      (imp.suppressedExceptionCount ? '<dt>Suppressed exceptions</dt><dd>' + imp.suppressedExceptionCount + ' already known, not raised again</dd>' : '') +
      '</dl><p class="body-3 muted">Importing matches statement rows and raises exceptions. It posts no journal entries and moves no money; corrections are separate entries.</p>' +
      (imp.exceptionCount ? '<button class="btn btn-secondary" type="button" id="goto-exceptions">View exceptions</button>' : '') +
      '</div>';
    var gotoBtn = document.getElementById('goto-exceptions');
    if (gotoBtn) gotoBtn.addEventListener('click', function () { showSection('exceptions', { focus: true }); });
  }

  /* ---------- exceptions ---------- */

  sectionLoaders.exceptions = function () {
    loadExceptions();
  };

  function loadExceptions() {
    var box = document.getElementById('exception-list');
    if (!box) return;
    var status = document.getElementById('exc-filter-status').value;
    var query = '?page=0&size=50' + (status ? '&status=' + status : '');
    box.innerHTML = '<div class="empty"><p class="caption-2">Loading exceptions…</p></div>';
    api('/reconciliation/exceptions' + query)
      .then(function (page) {
        var list = page.content || [];
        if (!list.length) {
          box.innerHTML = emptyState('No exceptions here', 'Clean statements raise none. Mismatched or unknown rows show up here.');
          return;
        }
        var canResolve = hasPerm('exceptions.approve_resolution');
        var headers = ['Type', 'Severity', 'Status', 'Description', 'Context', 'Resolution'];
        if (canResolve) headers.push('Actions');
        box.innerHTML = '<p class="list-meta">Showing ' + list.length + ' of ' + (page.totalElements != null ? page.totalElements : list.length) + ' exceptions that match, latest first.</p>' +
          tableHtml(headers, list.map(function (ex) {
            var resolve = '';
            if (canResolve && ex.status === 'OPEN') {
              resolve = '<button class="btn btn-secondary btn-sm" type="button" data-resolve="' + ex.id + '" data-desc="' + esc(ex.description || labelFor(ex.type)) + '">Resolve</button>';
            }
            var context = (ex.paymentId ? 'Payment ' + refHtml(ex.paymentId, shortId(ex.paymentId) + '…') : 'No payment matched') +
              (ex.createdAt ? '<span class="state-detail">Raised ' + esc(fmtDateTime(ex.createdAt)) + '</span>' : '') +
              (ex.assignedTo ? '<span class="state-detail">Assigned to ' + esc(ex.assignedTo) + '</span>' : '');
            var resolution = esc(ex.resolutionNotes || '—') +
              (ex.resolvedBy ? '<span class="state-detail">Resolved by ' + esc(ex.resolvedBy) + (ex.resolvedAt ? ', ' + esc(fmtDateTime(ex.resolvedAt)) : '') + '</span>' : '');
            return '<tr><td>' + esc(labelFor(ex.type)) + '</td><td>' + esc(labelFor(ex.severity)) + '</td><td>' + statusChip(ex.status) +
              '</td><td>' + esc(ex.description || '') + '</td><td>' + context + '</td><td>' + resolution + '</td>' +
              (canResolve ? '<td><div class="row-actions">' + (resolve || '<span class="caption-2 muted">—</span>') + '</div></td>' : '') + '</tr>';
          }).join(''));
      })
      .catch(function (err) { showError(err.message); });
  }

  function refreshExceptionBadge() {
    var badge = document.getElementById('exc-badge');
    if (!badge) return;
    api('/reconciliation/exceptions?status=OPEN&size=1')
      .then(function (page) {
        var total = page.totalElements || 0;
        badge.textContent = total;
        badge.hidden = total === 0;
      })
      .catch(function () { badge.hidden = true; });
  }

  /* ---------- approvals (maker-checker) ---------- */

  sectionLoaders.approvals = function () {
    // The adjustment merchant select lives here, not only in
    // Administration: fill it from the merchant list this role can read.
    fillAdminSelects();
    fetchMerchants().then(fillAdminSelects);
    loadApprovals();
    var propose = document.getElementById('adjustment-propose-card');
    if (propose) propose.hidden = !hasPerm('adjustments.propose');
  };

  function loadApprovals() {
    var refundBox = document.getElementById('refund-approvals');
    var adjBox = document.getElementById('adjustment-list');
    if (refundBox) {
      refundBox.innerHTML = '<div class="empty"><p class="caption-2">Loading…</p></div>';
      api('/refunds/approvals?status=PENDING').then(function (list) {
        if (!list.length) {
          refundBox.innerHTML = emptyState('No pending refund approvals', 'Refunds above the tenant threshold wait here for a second manager.');
          return;
        }
        var canDecideRefund = hasPerm('refunds.approve');
        var refundHeaders = ['Payment ID', 'Merchant', 'Amount', 'Requested by', 'Requested', 'Status'];
        if (canDecideRefund) refundHeaders.push('Actions');
        refundBox.innerHTML = '<p class="list-meta">Showing all ' + list.length + ' pending refund approvals.</p>' + tableHtml(refundHeaders,
          list.map(function (a) {
            var decide = '';
            if (hasPerm('refunds.approve')) {
              decide = '<button class="btn btn-primary btn-sm" type="button" data-refund-approve="' + a.id + '" data-amount="' + a.amountPaise + '">Approve</button>' +
                ' <button class="btn btn-ghost btn-sm" type="button" data-refund-reject="' + a.id + '" data-amount="' + a.amountPaise + '">Reject</button>';
            }
            return '<tr><td>' + refHtml(a.paymentId, shortId(a.paymentId) + '…') + '</td><td>' + esc(merchantName(a.merchantId)) +
              '</td><td class="num">' + rupees(a.amountPaise) +
              '</td><td>' + esc(a.requestedByEmail || '') + '</td><td>' + esc(fmtDateTime(a.createdAt)) + '</td><td>' + statusChip(a.status) +
              '<span class="state-detail">Not posted yet. Approval posts it.</span></td>' +
              (canDecideRefund ? '<td><div class="row-actions">' + decide + '</div></td>' : '') + '</tr>';
          }).join(''));
      }).catch(function (err) { showError(err.message); });
    }
    if (adjBox) {
      adjBox.innerHTML = '<div class="empty"><p class="caption-2">Loading…</p></div>';
      api('/adjustments?status=PENDING').then(function (list) {
        if (!list.length) {
          adjBox.innerHTML = emptyState('No pending adjustments', 'Propose an adjustment below; a different manager approves it.');
          return;
        }
        var canDecideAdj = hasPerm('adjustments.approve');
        var adjHeaders = ['Merchant', 'Amount', 'Direction', 'Reason', 'Proposed by', 'Proposed', 'Status'];
        if (canDecideAdj) adjHeaders.push('Actions');
        adjBox.innerHTML = '<p class="list-meta">Showing all ' + list.length + ' pending adjustments.</p>' + tableHtml(adjHeaders,
          list.map(function (a) {
            var decide = '';
            if (hasPerm('adjustments.approve')) {
              decide = '<button class="btn btn-primary btn-sm" type="button" data-adj-approve="' + a.id + '" data-amount="' + a.amountPaise + '">Approve</button>' +
                ' <button class="btn btn-ghost btn-sm" type="button" data-adj-reject="' + a.id + '" data-amount="' + a.amountPaise + '">Reject</button>';
            }
            return '<tr><td>' + esc(merchantName(a.merchantId)) + '</td><td class="num">' + rupees(a.amountPaise) +
              '</td><td>' + esc(labelFor(a.direction)) + '</td><td>' + esc(a.reason) + '</td><td>' + esc(a.proposedByEmail || '') +
              '</td><td>' + esc(fmtDateTime(a.createdAt)) + '</td><td>' + statusChip(a.status) +
              '<span class="state-detail">Not posted yet. Approval posts it.</span></td>' +
              (canDecideAdj ? '<td><div class="row-actions">' + decide + '</div></td>' : '') + '</tr>';
          }).join(''));
      }).catch(function (err) { showError(err.message); });
    }
  }

  /* ---------- administration ---------- */

  function fillAdminSelects() {
    var options = merchantList().map(function (m) {
      return '<option value="' + esc(m.id) + '">' + esc(m.name) + ' (' + esc(m.merchantCode) + ')</option>';
    }).join('');
    ['cred-merchant', 'adj-merchant'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.innerHTML = options || '<option value="">No merchants available</option>';
    });
    var inviteBox = document.getElementById('invite-merchants');
    if (inviteBox) {
      inviteBox.innerHTML = merchantList().map(function (m) {
        return '<label class="field-inline"><input type="checkbox" value="' + esc(m.id) + '"> ' +
          esc(m.name) + ' (' + esc(m.merchantCode) + ')</label>';
      }).join(' ') || '<span class="caption-2 muted">No merchants yet.</span>';
    }
  }

  sectionLoaders.admin = function () {
    var tenantId = me.currentTenantId;
    if (!tenantId) return;
    fillAdminSelects();
    fetchMerchants().then(fillAdminSelects);
    ['member-list', 'invitation-list'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.hidden = !hasPerm('members.read');
    });
    var credList = document.getElementById('credential-list');
    if (credList) credList.hidden = !hasPerm('api_credentials.manage');
    if (hasPerm('members.read')) { loadMembers(tenantId); loadInvitations(tenantId); }
    if (hasPerm('api_credentials.manage')) loadApiCredentials(tenantId);
    if (hasPerm('plan.read')) loadPlan(tenantId);
    if (hasPerm('tenant.read')) loadTenantSettings(tenantId);
    var inviteCard = document.getElementById('admin-invite-card');
    if (inviteCard) inviteCard.hidden = !hasPerm('members.invite');
    var credCard = document.getElementById('admin-credentials-card');
    if (credCard) credCard.hidden = !hasPerm('api_credentials.manage');
  };

  function loadMembers(tenantId) {
    var box = document.getElementById('member-list');
    if (!box) return;
    api('/tenants/' + tenantId + '/members').then(function (list) {
      if (!list.length) {
        box.innerHTML = emptyState('No members yet', 'Invite someone to join this workspace.');
        return;
      }
      var canActMembers = hasPerm('members.update_role') || hasPerm('members.disable');
      var memberHeaders = ['User', 'Role', 'Status', 'Assigned merchants'];
      if (canActMembers) memberHeaders.push('Actions');
      box.innerHTML = '<p class="list-meta">Showing all ' + list.length + ' members.</p>' + tableHtml(memberHeaders,
        list.map(function (m) {
          var actions = '';
          if (hasPerm('members.update_role')) {
            actions += '<select class="member-role" data-membership="' + m.membershipId + '" data-current="' + esc(m.role) + '" data-user="' + esc(m.displayName || m.username) + '" aria-label="Role for ' + esc(m.displayName || m.username) + '">' +
              ['TENANT_OWNER', 'TENANT_ADMIN', 'OPERATIONS_MANAGER', 'OPERATIONS_OPERATOR',
               'RECONCILIATION_OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER'].map(function (r) {
                return '<option value="' + r + '"' + (r === m.role ? ' selected' : '') + '>' + esc(labelFor(r)) + '</option>';
              }).join('') + '</select> ';
          }
          if (hasPerm('members.disable')) {
            actions += '<button class="btn btn-ghost btn-sm" type="button" data-member-disable="' + m.membershipId + '" data-status="' + m.status + '" data-user="' + esc(m.displayName || m.username) + '">' +
              (m.status === 'ACTIVE' ? 'Disable' : 'Enable') + '</button> ';
          }
          if (hasPerm('members.disable')) {
            actions += '<button class="btn btn-ghost btn-sm" type="button" data-member-revoke="' + m.membershipId + '" data-user="' + esc(m.displayName || m.username) + '">Revoke</button>';
          }
          return '<tr><td>' + esc(m.displayName || m.username) + '<br><span class="caption-2 muted">' + esc(m.email) + '</span></td>' +
            '<td>' + esc(labelFor(m.role)) + '</td><td>' + statusChip(m.status) + '</td>' +
            '<td>' + ((m.assignedMerchantIds || []).map(function (id) { return esc(merchantName(id)); }).join(', ') || '—') + '</td>' +
            (canActMembers ? '<td><div class="row-actions">' + actions + '</div></td>' : '') + '</tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  function loadInvitations(tenantId) {
    var box = document.getElementById('invitation-list');
    if (!box) return;
    api('/tenants/' + tenantId + '/invitations').then(function (list) {
      if (!list.length) { box.innerHTML = emptyState('No invitations', 'Pending invitations show up here.'); return; }
      var canResend = hasPerm('members.invite');
      var invHeaders = ['Email', 'Role', 'Status', 'Expires'];
      if (canResend) invHeaders.push('Actions');
      box.innerHTML = '<p class="list-meta">Showing all ' + list.length + ' invitations.</p>' + tableHtml(invHeaders,
        list.map(function (inv) {
          var resend = '';
          if (hasPerm('members.invite') && inv.status === 'PENDING') {
            resend = '<button class="btn btn-secondary btn-sm" type="button" data-invite-resend="' + inv.id + '">Resend</button>';
          }
          return '<tr><td>' + esc(inv.email) + '</td><td>' + esc(labelFor(inv.role)) + '</td><td>' + statusChip(inv.status) +
            '</td><td>' + esc(fmtDateTime(inv.expiresAt)) + '</td>' + (canResend ? '<td>' + (resend || '—') + '</td>' : '') + '</tr>';
        }).join(''));
    }).catch(function () { /* invitations list is admin-only; ignore */ });
  }

  function loadApiCredentials(tenantId) {
    var box = document.getElementById('credential-list');
    if (!box) return;
    api('/tenants/' + tenantId + '/api-credentials').then(function (list) {
      if (!list.length) {
        box.innerHTML = emptyState('No API credentials', 'Create one to let a merchant system call the API with Basic auth.');
        return;
      }
      var canRevokeCred = hasPerm('api_credentials.manage');
      var credHeaders = ['Name', 'Public ID', 'Scopes', 'Status', 'Last used'];
      if (canRevokeCred) credHeaders.push('Actions');
      box.innerHTML = '<p class="list-meta">Showing all ' + list.length + ' API credentials.</p>' + tableHtml(credHeaders,
        list.map(function (c) {
          return '<tr><td>' + esc(c.name) + '</td><td>' + refHtml(c.publicId) + '</td><td>' + esc(c.scopes || '') +
            '</td><td>' + statusChip(c.status) + '</td><td>' + esc(c.lastUsedAt ? fmtDateTime(c.lastUsedAt) : 'Never') + '</td>' +
            (canRevokeCred ? '<td><button class="btn btn-ghost btn-sm" type="button" data-cred-revoke="' + c.id + '" data-name="' + esc(c.name) + '">Revoke</button></td>' : '') + '</tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  function loadPlan(tenantId) {
    var box = document.getElementById('plan-view');
    if (!box) return;
    api('/tenants/' + tenantId + '/plan').then(function (plan) {
      box.innerHTML = '<dl class="kv"><dt>Plan</dt><dd>' + esc(labelFor(plan.planCode)) + '</dd>' +
        '<dt>Merchants</dt><dd>' + plan.merchantCount + ' of ' + (plan.maxMerchants || '—') + '</dd>' +
        '<dt>Users</dt><dd>' + plan.userCount + ' of ' + (plan.maxUsers || '—') + '</dd>' +
        '<dt>Max import rows</dt><dd>' + (plan.maxImportRows || '—') + '</dd>' +
        '<dt>Monthly transaction limit</dt><dd>' + (plan.monthlyTransactionLimit || '—') + '</dd></dl>' +
        '<p class="caption-2 muted">No billing in this version. Plan limits are metadata only.</p>';
    }).catch(function (err) { showError(err.message); });
  }

  function loadTenantSettings(tenantId) {
    api('/tenants/' + tenantId).then(function (t) {
      var name = document.getElementById('tenant-name');
      var tz = document.getElementById('tenant-timezone');
      var email = document.getElementById('tenant-email');
      var threshold = document.getElementById('tenant-threshold');
      if (name) name.value = t.name || '';
      if (tz) tz.value = t.timezone || '';
      if (email) email.value = t.contactEmail || '';
      if (threshold) threshold.value = (t.refundApprovalThresholdPaise || 0) / 100;
      var form = document.getElementById('tenant-settings-form');
      if (form) form.hidden = !hasPerm('tenant.update');
    }).catch(function () { /* settings are admin-only */ });
  }

  /* ---------- reports ---------- */

  sectionLoaders.reports = function () {
    var box = document.getElementById('report-summary');
    if (!box) return;
    api('/tenants/' + me.currentTenantId + '/reports/summary').then(function (r) {
      box.innerHTML = '<p class="list-meta">Tenant totals as of ' + esc(fmtDateTime(r.generatedAt)) + '. Simulated money; no real funds move.</p>' +
        '<div class="stat-grid">' +
        statCard('Captured gross', rupees(r.capturedGrossPaise), r.paymentsCount + ' captured or refunded payments') +
        statCard('Fees', rupees(r.feePaise), '2% on captures, before refund fee returns') +
        statCard('Net payable on captures', rupees(r.merchantPayablePaise), 'After fees and refunds across ' + r.merchantsCount + ' merchants. Not a ledger balance.') +
        statCard('Open exceptions', String(r.openExceptions), 'need attention') +
        statCard('In completed settlements', rupees(r.settlementsCompletedPaise), 'Net payable assigned to completed batches. Payout attempts are separate.') +
        '</div>';
    }).catch(function (err) { showError(err.message); });
  };

  /* ---------- audit log ---------- */

  sectionLoaders.audit = function () {
    loadAuditLog();
  };

  function loadAuditLog() {
    var box = document.getElementById('audit-list');
    if (!box) return;
    // CSV export is gated on the audit.export permission, exactly like
    // the server-side endpoint; the button is hidden, not just disabled,
    // for roles without it (the server still enforces it).
    var exportBtn = document.getElementById('audit-export-btn');
    if (exportBtn) {
      exportBtn.hidden = !hasPerm('audit.export');
      exportBtn.onclick = function () {
        window.location.href = '/api/v1/tenants/' + me.currentTenantId + '/audit-events.csv';
      };
    }
    api('/tenants/' + me.currentTenantId + '/audit-events?page=0&size=50').then(function (page) {
      var list = page.content || [];
      if (!list.length) {
        box.innerHTML = emptyState('No audit events yet', 'Role changes, invitations, approvals and denied access attempts are recorded here.');
        return;
      }
      box.innerHTML = '<p class="list-meta">Showing the latest ' + list.length + ' of ' + (page.totalElements != null ? page.totalElements : list.length) + ' audit events.</p>' +
        tableHtml(['When', 'Actor', 'Action', 'Entity', 'Outcome', 'Reason', 'Details'],
        list.map(function (e) {
          return '<tr><td>' + esc(fmtDateTime(e.createdAt)) + '</td><td>' + esc(e.actor || '') +
            '</td><td>' + esc(labelFor(e.action)) + '</td><td>' + esc(labelFor(e.entityType)) + ' ' + (e.entityId ? refHtml(e.entityId, shortId(e.entityId) + '…') : '') +
            '</td><td>' + statusChip(e.outcome) + '</td><td>' + esc(e.reasonCode ? labelFor(e.reasonCode) : '—') + '</td><td>' + esc(e.details || '') + '</td></tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  /* ---------- platform console ---------- */

  sectionLoaders.platform = function () {
    loadPlatformTenants();
    loadPlatformHealth();
    loadPlatformAudit();
  };

  function loadPlatformTenants() {
    var box = document.getElementById('platform-tenant-list');
    if (!box) return;
    api('/platform/tenants').then(function (list) {
      if (!list.length) { box.innerHTML = emptyState('No tenants', ''); return; }
      var canManageTenants = hasPerm('platform.tenants.manage');
      var tenantHeaders = ['Tenant', 'Slug', 'Status', 'Threshold'];
      if (canManageTenants) tenantHeaders.push('Actions');
      box.innerHTML = '<p class="list-meta">Showing all ' + list.length + ' tenants.</p>' + tableHtml(tenantHeaders,
        list.map(function (t) {
          var toggle = '';
          if (hasPerm('platform.tenants.manage')) {
            toggle = '<button class="btn btn-ghost btn-sm" type="button" data-platform-status="' + t.id +
              '" data-status="' + t.status + '" data-name="' + esc(t.name) + '">' + (t.status === 'ACTIVE' ? 'Suspend' : 'Activate') + '</button>';
          }
          return '<tr><td>' + esc(t.name) + '</td><td class="mono">' + esc(t.slug) + '</td><td>' + statusChip(t.status) +
            '</td><td class="num">' + rupees(t.refundApprovalThresholdPaise) + '</td>' + (canManageTenants ? '<td>' + toggle + '</td>' : '') + '</tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  function loadPlatformHealth() {
    var box = document.getElementById('platform-health');
    if (!box) return;
    api('/platform/health').then(function (h) {
      box.innerHTML = '<dl class="kv">' + Object.keys(h).map(function (k) {
        return '<dt>' + esc(labelFor(k.replace(/([A-Z])/g, '_$1').toUpperCase())) + '</dt><dd>' + esc(typeof h[k] === 'object' ? JSON.stringify(h[k]) : labelFor(String(h[k]))) + '</dd>';
      }).join('') + '</dl>';
    }).catch(function (err) { showError(err.message); });
  }

  function loadPlatformAudit() {
    var box = document.getElementById('platform-audit-list');
    if (!box) return;
    api('/platform/audit?page=0&size=20').then(function (page) {
      var list = page.content || [];
      if (!list.length) { box.innerHTML = emptyState('No platform audit events', ''); return; }
      box.innerHTML = '<p class="list-meta">Showing the latest ' + list.length + ' platform audit events.</p>' +
        tableHtml(['When', 'Actor', 'Action', 'Outcome', 'Details'],
        list.map(function (e) {
          return '<tr><td>' + esc(fmtDateTime(e.createdAt)) + '</td><td>' + esc(e.actor || '') +
            '</td><td>' + esc(labelFor(e.action)) + '</td><td>' + statusChip(e.outcome) + '</td><td>' + esc(e.details || '') + '</td></tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  /* ---------- form bindings (console page only) ---------- */

  function bindSectionForms() {
    var merchantForm = document.getElementById('merchant-form');
    if (merchantForm) merchantForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('merchants.create')) { showError('Your role cannot create merchants.'); return; }
      var codeInput = document.getElementById('m-code');
      var nameInput = document.getElementById('m-name');
      var emailInput = document.getElementById('m-email');
      var code = codeInput.value.trim();
      var name = nameInput.value.trim();
      var email = emailInput.value.trim();
      if (!code) { fieldError(codeInput, 'Enter a merchant code.'); return; }
      if (!name) { fieldError(nameInput, 'Enter the merchant name.'); return; }
      if (email && !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email)) { fieldError(emailInput, 'Enter a valid email address, or leave it blank.'); return; }
      var btn = document.getElementById('m-submit');
      setBusy(btn, true, 'Creating…');
      api('/merchants', { method: 'POST', json: { merchantCode: code, name: name, email: email || null } })
        .then(function (m) {
          apiMerchants = null;
          return fetchMerchants().then(function () {
            fillMerchantSelects();
            renderMerchantList();
            showNote('Merchant ' + m.name + ' created.', document.getElementById('merchant-list'));
            e.target.reset();
          });
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var merchantListEl = document.getElementById('merchant-list');
    if (merchantListEl) merchantListEl.addEventListener('click', function (e) {
      var btn = e.target.closest('[data-ledger]');
      if (!btn) return;
      var view = document.getElementById('merchant-ledger-view');
      loadLedger(btn.dataset.ledger, view);
      view.scrollIntoView({ behavior: 'smooth', block: 'start' });
    });

    var pickerForm = document.getElementById('merchant-picker-form');
    if (pickerForm) pickerForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var id = document.getElementById('picker-merchant').value;
      if (!id) { fieldError(document.getElementById('picker-merchant'), 'Pick a merchant first.'); return; }
      viewedMerchantId = id;
      updateMerchantBanner();
      showSection('overview');
    });

    function updateMerchantBanner() {
      var banner = document.getElementById('role-banner');
      if (!banner || !isMerchantViewer()) return;
      banner.innerHTML = 'Merchant portal, showing data for <strong>' + esc(merchantName(viewedMerchantId)) +
        '</strong>. <button type="button" class="btn btn-ghost btn-sm" id="switch-merchant">Switch merchant</button>';
      banner.hidden = false;
    }

    var banner = document.getElementById('role-banner');
    if (banner) {
      banner.addEventListener('click', function (e) {
        if (e.target && e.target.id === 'switch-merchant') {
          viewedMerchantId = '';
          showSection('overview');
        }
      });
    }

    var paymentForm = document.getElementById('payment-form');
    if (paymentForm) paymentForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('payments.create')) { showError('Your role cannot create payments.'); return; }
      var merchantInput = document.getElementById('p-merchant');
      var refInput = document.getElementById('p-ref');
      var amountInput = document.getElementById('p-amount');
      var merchantId = merchantInput.value;
      var ref = refInput.value.trim();
      var amount = amountInput.value;
      if (!merchantId) { fieldError(merchantInput, 'Pick a merchant.'); return; }
      if (!ref) { fieldError(refInput, 'Enter a payment reference.'); return; }
      if (!amount || Number(amount) <= 0) { fieldError(amountInput, 'Enter an amount above zero.'); return; }
      var btn = document.getElementById('p-submit');
      setBusy(btn, true, 'Creating…');
      api('/payments', {
        method: 'POST',
        idempotencyKey: randomKey('pay'),
        json: { merchantId: merchantId, merchantReference: ref, amountPaise: toPaise(amount), currency: 'INR' }
      }).then(function (p) {
        showNote('Payment ' + p.merchantReference + ' created for ' + rupees(p.amountPaise) + '. No money has moved and nothing has posted; authorize it from the list below.', document.getElementById('payment-list'));
        e.target.reset();
        loadPayments();
      }).catch(function (err) { moneyError(err, 'Refresh the payments list and look for reference ' + ref + ' before creating it again.'); })
        .finally(function () { setBusy(btn, false); });
    });

    var statusFilter = document.getElementById('p-filter-status');
    if (statusFilter) statusFilter.addEventListener('change', loadPayments);
    var merchantFilter = document.getElementById('p-filter-merchant');
    if (merchantFilter) merchantFilter.addEventListener('change', loadPayments);

    var paymentList = document.getElementById('payment-list');
    if (paymentList) paymentList.addEventListener('click', function (e) {
      var btn = e.target.closest('[data-act]');
      if (!btn) return;
      var act = btn.dataset.act;
      var id = btn.dataset.id;
      if (act === 'authorize') {
        setBusy(btn, true, 'Authorizing…');
        api('/payments/' + id + '/authorize', { method: 'POST', json: {} })
          .then(function () { showNote('Payment ' + (btn.dataset.ref || '') + ' authorized for ' + rupees(Number(btn.dataset.amount)) + '. This is a simulated hold only: no ledger entry has posted and no money has moved. Capture posts the entry.', document.getElementById('payment-list')); loadPayments(); })
          .catch(function (err) { moneyError(err, 'Refresh the payments list to see whether it is authorized.'); loadPayments(); })
          .finally(function () { setBusy(btn, false); });
      } else if (act === 'void') {
        openConfirm({
          title: 'Void this payment?',
          body: 'Payment ' + (btn.dataset.ref || '') + ' (' + rupees(Number(btn.dataset.amount)) + ') will be voided and cannot be captured after this. No ledger entry has posted, so voiding releases the simulated hold and moves no money.',
          confirmLabel: 'Void ' + rupees(Number(btn.dataset.amount)) + ' payment', danger: true
        }).then(function (choice) {
          if (!choice) return;
          setBusy(btn, true, 'Voiding…');
          api('/payments/' + id + '/void', { method: 'POST', json: {} })
            .then(function () { showNote('Payment ' + (btn.dataset.ref || '') + ' voided. Nothing posted and no money moved.', document.getElementById('payment-list')); loadPayments(); })
            .catch(function (err) { moneyError(err, 'Refresh the payments list to see whether it is voided.'); loadPayments(); })
            .finally(function () { setBusy(btn, false); });
        });
      } else if (act === 'capture') {
        var full = Number(btn.dataset.amount);
        openConfirm({
          title: 'Capture payment ' + (btn.dataset.ref || ''),
          body: 'Capturing posts a balanced journal entry at once in the simulation. The fee is 2% of the captured amount, rounded half up to the paise. Net payable is owed to the merchant; it is not paid out until a settlement payout succeeds.',
          confirmLabel: 'Capture ' + rupees(full),
          confirmLabelFor: function (value) { var v = toPaise(value); return v > 0 ? 'Capture ' + rupees(v) : 'Capture'; },
          input: { label: 'Capture amount in rupees, full amount is ' + rupees(full), type: 'number', value: String(full / 100), min: '0.01', step: '0.01', required: true, requiredMessage: 'Enter a capture amount.' },
          previewFor: function (value) {
            var paise = toPaise(value);
            if (!paise || paise <= 0) return '<p class="caption-2 muted">Enter an amount to see the fee and net payable.</p>';
            var fee = feeForPaise(paise);
            return '<dl class="kv"><dt>Capture</dt><dd>' + rupees(paise) + '</dd><dt>Less fee at 2%</dt><dd>' + rupees(-fee) + '</dd><dt>Net payable</dt><dd>' + rupees(paise - fee) + '</dd></dl>';
          },
          validate: function (value) {
            var paise = toPaise(value);
            if (!paise || paise <= 0 || paise > full) return 'Enter an amount above zero and no more than ' + rupees(full) + '.';
            return '';
          }
        }).then(function (choice) {
          if (!choice) return;
          var paise = toPaise(choice.value);
          setBusy(btn, true, 'Capturing…');
          api('/payments/' + id + '/capture', {
            method: 'POST',
            idempotencyKey: 'capture-' + id,
            json: { amountPaise: paise }
          }).then(function (p) {
            showNote('Captured ' + rupees(p.capturedPaise) + ' and posted the balanced entry. Fee ' + rupees(p.feePaise) + ', net payable ' + rupees(p.netPayablePaise) + ' owed to the merchant, not paid out yet.', document.getElementById('payment-list'));
            loadPayments();
          }).catch(function (err) { moneyError(err, 'Refresh the payments list: if it shows Captured, the entry posted and retrying the same capture replays safely.'); loadPayments(); })
            .finally(function () { setBusy(btn, false); });
        });
      } else if (act === 'refund') {
        var max = Number(btn.dataset.amount);
        openConfirm({
          title: 'Refund payment ' + (btn.dataset.ref || ''),
          body: 'Refunding posts a reversing entry in the simulation. The 2% fee on the refunded part is returned, so merchant payable falls by the net amount. Refunds above the tenant threshold post nothing yet: they wait for a second manager.',
          confirmLabel: 'Refund ' + rupees(max),
          confirmLabelFor: function (value) { var v = toPaise(value); return v > 0 ? 'Refund ' + rupees(v) : 'Refund'; },
          input: { label: 'Refund amount in rupees, refundable is ' + rupees(max), type: 'number', value: String(max / 100), min: '0.01', step: '0.01', required: true, requiredMessage: 'Enter a refund amount.' },
          previewFor: function (value) {
            var paise = toPaise(value);
            if (!paise || paise <= 0) return '<p class="caption-2 muted">Enter an amount to see the fee returned and the net reduction.</p>';
            var fee = feeForPaise(paise);
            return '<dl class="kv"><dt>Refund</dt><dd>' + rupees(paise) + '</dd><dt>Less fee returned at 2%</dt><dd>' + rupees(-fee) + '</dd><dt>Payable reduction</dt><dd>' + rupees(paise - fee) + '</dd></dl>';
          },
          validate: function (value) {
            var paise = toPaise(value);
            if (!paise || paise <= 0 || paise > max) return 'Enter an amount above zero and no more than ' + rupees(max) + '.';
            return '';
          }
        }).then(function (choice) {
          if (!choice) return;
          var refundPaise = toPaise(choice.value);
          setBusy(btn, true, 'Refunding…');
          api('/payments/' + id + '/refund', {
            method: 'POST',
            idempotencyKey: 'refund-' + id + '-' + refundPaise,
            json: { amountPaise: refundPaise }
          }).then(function (p) {
            showNote('Refund posted. ' + rupees(p.refundedPaise) + ' refunded in total on this payment; merchant payable now reflects the fee returned on the refunded part.', document.getElementById('payment-list'));
            loadPayments();
          }).catch(function (err) {
            if (err.status === 202) { showNote('No refund has posted yet. This refund is above the approval threshold and is waiting for a second manager in Approvals. (' + err.message + ')', document.getElementById('payment-list')); loadPayments(); }
            else { moneyError(err, 'Refresh the payments list and check the Refunded amount before retrying.'); loadPayments(); }
          }).finally(function () { setBusy(btn, false); });
        });
      }
    });

    var ledgerLoad = document.getElementById('ledger-load');
    if (ledgerLoad) ledgerLoad.addEventListener('click', function () {
      var select = document.getElementById('ledger-merchant');
      if (!select.value) { fieldError(select, 'Pick a merchant first.'); return; }
      loadLedger(select.value, document.getElementById('ledger-view'));
    });

    var settlementForm = document.getElementById('settlement-form');
    if (settlementForm) settlementForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('settlements.create')) { showError('Your role cannot build settlements.'); return; }
      var merchantInput = document.getElementById('s-merchant');
      var startInput = document.getElementById('s-start');
      var endInput = document.getElementById('s-end');
      var merchantId = merchantInput.value;
      var start = startInput.value;
      var end = endInput.value;
      if (!merchantId) { fieldError(merchantInput, 'Pick a merchant.'); return; }
      if (!start) { fieldError(startInput, 'Pick a period start date.'); return; }
      if (!end) { fieldError(endInput, 'Pick a period end date.'); return; }
      if (end < start) { fieldError(endInput, 'Period end must be on or after period start.'); return; }
      var btn = document.getElementById('s-submit');
      setBusy(btn, true, 'Checking…');
      api('/settlements/preview', {
        method: 'POST',
        json: { merchantId: merchantId, periodStart: start, periodEnd: end }
      }).then(function (preview) {
        setBusy(btn, false);
        return openConfirm({
          title: 'Build this settlement?',
          body: 'For ' + merchantName(merchantId) + ', ' + fmtDate(start) + ' to ' + fmtDate(end) + '. Building completes the batch in the same step and marks its payments settled. It does not pay out: the simulated payout is a separate step after building, and no real money moves.',
          confirmLabel: 'Build settlement, net ' + rupees(preview.netPayablePaise),
          previewHtml: '<dl class="kv"><dt>Gross</dt><dd>' + rupees(preview.grossAmountPaise) + '</dd>' +
            '<dt>Less fees at 2%</dt><dd>' + rupees(-preview.feeAmountPaise) + '</dd>' +
            '<dt>Less refunds</dt><dd>' + rupees(-preview.refundAmountPaise) + '</dd>' +
            '<dt>Net payable</dt><dd>' + rupees(preview.netPayablePaise) + '</dd>' +
            '<dt>Items</dt><dd>' + preview.itemCount + '</dd></dl>'
        }).then(function (choice) {
          if (!choice) return null;
          setBusy(btn, true, 'Building…');
          return api('/settlements', {
            method: 'POST',
            idempotencyKey: 'settle-' + merchantId + '-' + start + '-' + end,
            json: { merchantId: merchantId, periodStart: start, periodEnd: end }
          });
        });
      }).then(function (settlement) {
        if (!settlement) return;
        renderSettlement(settlement);
        loadSettlements(true);
        showNote('Settlement ' + settlement.batchRef + ' built and completed. Net payable ' + rupees(settlement.netPayablePaise) + '. Nothing has been paid out yet; trigger the simulated payout below when ready.', document.getElementById('settlement-view'));
      }).catch(function (err) { moneyError(err, 'Check the settlements list above for a new batch for this merchant and period before building again; if it is there, open it from the list. Previewing again also shows whether its payments are already in a batch.'); loadSettlements(true);; })
        .finally(function () { setBusy(btn, false); });
    });

    var settlementListEl = document.getElementById('settlement-list');
    if (settlementListEl) settlementListEl.addEventListener('click', function (e) {
      if (e.target.closest('[data-copy]')) return;
      var open = e.target.closest('[data-settlement-open]');
      var row = e.target.closest('[data-settlement-row]');
      var id = open ? open.dataset.settlementOpen : (row ? row.dataset.settlementRow : '');
      if (id) lookupSettlement(id);
    });
    var settlementStatusFilter = document.getElementById('s-filter-status');
    if (settlementStatusFilter) settlementStatusFilter.addEventListener('change', function () { loadSettlements(true); });
    var settlementMerchantFilter = document.getElementById('s-filter-merchant');
    if (settlementMerchantFilter) settlementMerchantFilter.addEventListener('change', function () { loadSettlements(true); });

    var settlementById = document.getElementById('settlement-by-id-form');
    if (settlementById) settlementById.addEventListener('submit', function (e) {
      e.preventDefault();
      var input = document.getElementById('s-by-id');
      var id = input.value.trim();
      if (!id) { fieldError(input, 'Paste a settlement ID or batch reference. Copy buttons in results give the full value.'); return; }
      lookupSettlement(id);
    });

    var previewForm = document.getElementById('settlement-preview-form');
    if (previewForm) previewForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('settlements.read')) { showError('Your role cannot preview settlements.'); return; }
      var merchantInput = document.getElementById('s-preview-merchant');
      var startInput = document.getElementById('s-preview-start');
      var endInput = document.getElementById('s-preview-end');
      var merchantId = merchantInput.value;
      var start = startInput.value;
      var end = endInput.value;
      if (!merchantId) { fieldError(merchantInput, 'Pick a merchant.'); return; }
      if (!start) { fieldError(startInput, 'Pick a period start date.'); return; }
      if (!end) { fieldError(endInput, 'Pick a period end date.'); return; }
      if (end < start) { fieldError(endInput, 'Period end must be on or after period start.'); return; }
      var btn = document.getElementById('s-preview-submit');
      setBusy(btn, true, 'Previewing…');
      api('/settlements/preview', {
        method: 'POST',
        json: { merchantId: merchantId, periodStart: start, periodEnd: end }
      }).then(function (p) {
        carryPreviewToBuild(p);
        renderPreview(p);
        showNote('Preview ready: ' + p.itemCount + ' items, net payable ' + rupees(p.netPayablePaise) + '. Nothing was created. Inputs carried into the build form.', document.getElementById('preview-view'));
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var importForm = document.getElementById('import-form');
    if (importForm) importForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('reconciliation.import')) { showError('Your role cannot import statements.'); return; }
      var fileInput = document.getElementById('import-file');
      var file = fileInput.files[0];
      if (!file) { fieldError(fileInput, 'Choose a CSV file first.'); return; }
      var btn = document.getElementById('import-submit');
      setBusy(btn, true, 'Importing…');
      var form = new FormData();
      form.append('file', file);
      api('/reconciliation/imports', { method: 'POST', formData: form })
        .then(function (imp) {
          renderImport(imp);
          loadImports(true);
          showNote(imp.replayed
            ? 'This file was imported before, so it replayed with no duplicates and no new exceptions. Importing posts no entries and moves no money.'
            : 'Imported ' + imp.totalRows + ' rows: ' + imp.matchedCount + ' matched, ' + imp.exceptionCount + ' exceptions raised. Importing posts no entries and moves no money.',
            document.getElementById('import-view'));
        })
        .catch(function (err) { moneyError(err, 'Check the imports list above for this file before importing again; reimporting the same file replays safely with no duplicates.'); loadImports(true);; })
        .finally(function () { setBusy(btn, false); });
    });

    var importListEl = document.getElementById('import-list');
    if (importListEl) importListEl.addEventListener('click', function (e) {
      if (e.target.closest('[data-copy]')) return;
      var open = e.target.closest('[data-import-open]');
      var row = e.target.closest('[data-import-row]');
      var id = open ? open.dataset.importOpen : (row ? row.dataset.importRow : '');
      if (id) lookupImport(id);
    });
    var importStatusFilter = document.getElementById('imp-filter-status');
    if (importStatusFilter) importStatusFilter.addEventListener('change', function () { loadImports(true); });

    var importById = document.getElementById('import-by-id-form');
    if (importById) importById.addEventListener('submit', function (e) {
      e.preventDefault();
      var input = document.getElementById('import-by-id');
      var id = input.value.trim();
      if (!id) { fieldError(input, 'Paste an import ID. Copy buttons in results give the full value.'); return; }
      lookupImport(id);
    });

    var sampleBtn = document.getElementById('sample-csv-btn');
    if (sampleBtn) sampleBtn.addEventListener('click', function () {
      var today = new Date().toISOString().slice(0, 10);
      var csv = 'statement_ref,payment_ref,amount_paise,currency,value_date\n' +
        'STMT-SAMPLE-1,PAY-001,10000,INR,' + today + '\n' +
        'STMT-SAMPLE-2,PAY-999,9999,INR,' + today + '\n';
      var blob = new Blob([csv], { type: 'text/csv' });
      var a = document.createElement('a');
      a.href = URL.createObjectURL(blob);
      a.download = 'statement-sample.csv';
      a.click();
      URL.revokeObjectURL(a.href);
    });

    var excFilter = document.getElementById('exc-filter-status');
    if (excFilter) excFilter.addEventListener('change', loadExceptions);

    var exceptionList = document.getElementById('exception-list');
    if (exceptionList) exceptionList.addEventListener('click', function (e) {
      var btn = e.target.closest('[data-resolve]');
      if (!btn) return;
      openConfirm({
        title: 'Resolve this exception?',
        body: (btn.dataset.desc || 'This exception') + ' Resolving records your notes and closes the exception. It moves no money and posts no entry; any correction is a separate adjustment or entry.',
        confirmLabel: 'Resolve exception',
        input: { label: 'Resolution notes, required', type: 'text', placeholder: 'What you checked and what you decided', required: true, requiredMessage: 'Notes are required to resolve an exception.' }
      }).then(function (choice) {
        if (!choice) return;
        setBusy(btn, true, 'Resolving…');
        api('/reconciliation/exceptions/' + btn.dataset.resolve + '/resolve', {
          method: 'POST',
          json: { resolutionNotes: choice.value, assignedTo: me.username }
        }).then(function () {
          showNote('Exception resolved and closed. No money moved and no entry posted; your notes are in the resolution trail.', document.getElementById('exception-list'));
          loadExceptions();
          refreshExceptionBadge();
        }).catch(function (err) { showError(err.message); })
          .finally(function () { setBusy(btn, false); });
      });
    });

    /* ---- approvals ---- */
    var approvalsBox = document.getElementById('section-approvals');
    if (approvalsBox) approvalsBox.addEventListener('click', function (e) {
      var approveBtn = e.target.closest('[data-refund-approve],[data-adj-approve]');
      var rejectBtn = e.target.closest('[data-refund-reject],[data-adj-reject]');
      var btn = approveBtn || rejectBtn;
      if (!btn) return;
      var isRefund = !!btn.dataset.refundApprove || !!btn.dataset.refundReject;
      var id = btn.dataset.refundApprove || btn.dataset.refundReject || btn.dataset.adjApprove || btn.dataset.adjReject;
      var amount = btn.dataset.amount ? rupees(Number(btn.dataset.amount)) : '';
      var verb = approveBtn ? 'Approve' : 'Reject';
      var noun = isRefund ? 'refund' : 'adjustment';
      openConfirm({
        title: verb + ' this ' + noun + '?',
        body: (approveBtn
          ? 'Approving executes the ' + noun + (amount ? ' of ' + amount : '') + ' and posts its journal entry. Maker checker means the requester cannot do this step.'
          : 'Rejecting closes the ' + noun + (amount ? ' of ' + amount : '') + ' without posting anything.'),
        confirmLabel: verb + ' ' + noun,
        danger: !approveBtn,
        input: { label: 'Reason, required and recorded', type: 'text', placeholder: 'Why this decision is correct', required: true, requiredMessage: 'A reason is required.' }
      }).then(function (choice) {
        if (!choice) return;
        var path = isRefund
          ? '/refunds/approvals/' + id + (approveBtn ? '/approve' : '/reject')
          : '/adjustments/' + id + (approveBtn ? '/approve' : '/reject');
        setBusy(btn, true, 'Working…');
        api(path, { method: 'POST', json: { reason: choice.value } })
          .then(function () {
            showNote(approveBtn
              ? 'Approved: the ' + noun + (amount ? ' of ' + amount : '') + ' has executed and posted its journal entry. Your reason is recorded.'
              : 'Rejected: the ' + noun + (amount ? ' of ' + amount : '') + ' is closed and nothing posted. Your reason is recorded.',
              document.getElementById('section-approvals'));
            loadApprovals();
          })
          .catch(function (err) { moneyError(err, 'Reload Approvals: if the item is gone from Pending, the decision already recorded.'); loadApprovals(); })
          .finally(function () { setBusy(btn, false); });
      });
    });

    var adjForm = document.getElementById('adjustment-form');
    if (adjForm) adjForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('adjustments.propose')) { showError('Your role cannot propose adjustments.'); return; }
      var merchantInput = document.getElementById('adj-merchant');
      var amountInput = document.getElementById('adj-amount');
      var reasonInput = document.getElementById('adj-reason');
      var merchantId = merchantInput.value;
      var amount = amountInput.value;
      var direction = document.getElementById('adj-direction').value;
      var reason = reasonInput.value.trim();
      if (!merchantId) { fieldError(merchantInput, 'Pick a merchant.'); return; }
      if (!amount || Number(amount) <= 0) { fieldError(amountInput, 'Enter an amount above zero.'); return; }
      if (!reason) { fieldError(reasonInput, 'Give a reason. A second manager reads it before approving.'); return; }
      var btn = document.getElementById('adj-submit');
      setBusy(btn, true, 'Proposing…');
      api('/adjustments', {
        method: 'POST',
        json: { merchantId: merchantId, amountPaise: toPaise(amount), direction: direction, reason: reason }
      }).then(function () {
        showNote('Adjustment proposed: ' + rupees(toPaise(amount)) + ', ' + labelFor(direction).toLowerCase() + '. Nothing has posted. A different manager must approve it before it posts.');
        e.target.reset();
        loadApprovals();
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    /* ---- administration ---- */
    var inviteForm = document.getElementById('invite-form');
    if (inviteForm) inviteForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var emailInput = document.getElementById('invite-email');
      var email = emailInput.value.trim();
      var role = document.getElementById('invite-role').value;
      if (!/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email)) { fieldError(emailInput, 'Enter a valid email address.'); return; }
      var merchantIds = Array.from(document.querySelectorAll('#invite-merchants input:checked'))
        .map(function (cb) { return cb.value; });
      if (!role) { showError('Pick a role.'); return; }
      var btn = document.getElementById('invite-submit');
      setBusy(btn, true, 'Inviting…');
      api('/tenants/' + me.currentTenantId + '/invitations', {
        method: 'POST',
        json: { email: email, role: role, merchantIds: merchantIds }
      }).then(function (created) {
        showNote('Invitation sent to ' + email + '.');
        if (created.acceptUrl) {
          var box = document.getElementById('invite-accept-url');
          if (box) {
            box.innerHTML = 'Accept link, demo only and normally emailed: <a href="' + esc(created.acceptUrl) + '">' + esc(created.acceptUrl) + '</a>';
            box.hidden = false;
          }
        }
        e.target.reset();
        loadInvitations(me.currentTenantId);
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var memberList = document.getElementById('member-list');
    if (memberList) {
      memberList.addEventListener('change', function (e) {
        var sel = e.target.closest('.member-role');
        if (!sel) return;
        var nextRole = sel.value;
        var currentRoleValue = sel.dataset.current;
        if (nextRole === currentRoleValue) return;
        openConfirm({
          title: 'Change role for ' + (sel.dataset.user || 'this member') + '?',
          body: 'Their role changes from ' + labelFor(currentRoleValue) + ' to ' + labelFor(nextRole) + '. What they can see and do changes at once.',
          confirmLabel: 'Change role'
        }).then(function (choice) {
          if (!choice) { loadMembers(me.currentTenantId); return; }
          api('/tenants/' + me.currentTenantId + '/members/' + sel.dataset.membership, {
            method: 'PATCH',
            json: { role: nextRole }
          }).then(function () {
            showNote('Role updated to ' + labelFor(nextRole) + '.', document.getElementById('member-list'));
            loadMembers(me.currentTenantId);
          }).catch(function (err) { showError(err.message); loadMembers(me.currentTenantId); });
        });
      });
      memberList.addEventListener('click', function (e) {
        var disableBtn = e.target.closest('[data-member-disable]');
        var revokeBtn = e.target.closest('[data-member-revoke]');
        if (disableBtn) {
          var next = disableBtn.dataset.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
          var disabling = next === 'DISABLED';
          openConfirm({
            title: (disabling ? 'Disable ' : 'Enable ') + (disableBtn.dataset.user || 'this member') + '?',
            body: disabling
              ? 'They lose access to this workspace and their sessions are revoked. Their records stay for audit.'
              : 'They regain access to this workspace with their existing role.',
            confirmLabel: disabling ? 'Disable member' : 'Enable member',
            danger: disabling
          }).then(function (choice) {
            if (!choice) return;
            api('/tenants/' + me.currentTenantId + '/members/' + disableBtn.dataset.memberDisable, {
              method: 'PATCH',
              json: { status: next }
            }).then(function () {
              showNote(disabling ? 'Member disabled. Their sessions were revoked.' : 'Member enabled.', document.getElementById('member-list'));
              loadMembers(me.currentTenantId);
            }).catch(function (err) { showError(err.message); });
          });
        }
        if (revokeBtn) {
          openConfirm({
            title: 'Revoke membership for ' + (revokeBtn.dataset.user || 'this member') + '?',
            body: 'The user loses access to this workspace. This removes the membership, not their account or the audit history.',
            confirmLabel: 'Revoke membership', danger: true
          }).then(function (choice) {
            if (!choice) return;
            api('/tenants/' + me.currentTenantId + '/members/' + revokeBtn.dataset.memberRevoke, { method: 'DELETE' })
              .then(function () {
                showNote('Membership revoked.', document.getElementById('member-list'));
                loadMembers(me.currentTenantId);
              })
              .catch(function (err) { showError(err.message); });
          });
        }
      });
    }

    var credForm = document.getElementById('credential-form');
    if (credForm) credForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var merchantInput = document.getElementById('cred-merchant');
      var nameInput = document.getElementById('cred-name');
      var merchantId = merchantInput.value;
      var name = nameInput.value.trim();
      var scopes = document.getElementById('cred-scopes').value.trim();
      if (!merchantId) { fieldError(merchantInput, 'Pick a merchant.'); return; }
      if (!name) { fieldError(nameInput, 'Name the credential so it can be recognised later.'); return; }
      var btn = document.getElementById('cred-submit');
      setBusy(btn, true, 'Creating…');
      api('/tenants/' + me.currentTenantId + '/api-credentials', {
        method: 'POST',
        json: { merchantId: merchantId, name: name, scopes: scopes || null }
      }).then(function (created) {
        var box = document.getElementById('credential-secret');
        if (box) {
          box.innerHTML = 'Secret, shown once so copy it now: <code>' + esc(created.secret) + '</code><br>Use it as the Basic auth password with username <code>' + esc(created.credential.publicId) + '</code>.';
          box.hidden = false;
        }
        showNote('API credential created for ' + created.credential.name + '.');
        e.target.reset();
        loadApiCredentials(me.currentTenantId);
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var credList = document.getElementById('credential-list');
    if (credList) credList.addEventListener('click', function (e) {
      var btn = e.target.closest('[data-cred-revoke]');
      if (!btn) return;
      openConfirm({
        title: 'Revoke credential ' + (btn.dataset.name || '') + '?',
        body: 'Calls using this credential will start failing at once. A new credential can be created, but this secret cannot be restored.',
        confirmLabel: 'Revoke credential', danger: true
      }).then(function (choice) {
        if (!choice) return;
        api('/tenants/' + me.currentTenantId + '/api-credentials/' + btn.dataset.credRevoke, { method: 'DELETE' })
          .then(function () { showNote('Credential revoked.', document.getElementById('credential-list')); loadApiCredentials(me.currentTenantId); })
          .catch(function (err) { showError(err.message); });
      });
    });

    var tenantForm = document.getElementById('tenant-settings-form');
    if (tenantForm) tenantForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var nameInput = document.getElementById('tenant-name');
      var emailInput = document.getElementById('tenant-email');
      if (!nameInput.value.trim()) { fieldError(nameInput, 'Enter the workspace name.'); return; }
      if (emailInput.value.trim() && !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(emailInput.value.trim())) { fieldError(emailInput, 'Enter a valid email address, or leave it blank.'); return; }
      var btn = document.getElementById('tenant-save');
      setBusy(btn, true, 'Saving…');
      api('/tenants/' + me.currentTenantId, {
        method: 'PATCH',
        json: {
          name: document.getElementById('tenant-name').value.trim(),
          timezone: document.getElementById('tenant-timezone').value.trim() || null,
          contactEmail: document.getElementById('tenant-email').value.trim() || null,
          refundApprovalThresholdPaise: toPaise(document.getElementById('tenant-threshold').value || '0')
        }
      }).then(function () { showNote('Tenant settings saved.'); })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var platformList = document.getElementById('platform-tenant-list');
    if (platformList) platformList.addEventListener('click', function (e) {
      var btn = e.target.closest('[data-platform-status]');
      if (!btn) return;
      var next = btn.dataset.status === 'ACTIVE' ? 'SUSPENDED' : 'ACTIVE';
      var suspending = next === 'SUSPENDED';
      openConfirm({
        title: (suspending ? 'Suspend tenant ' : 'Activate tenant ') + (btn.dataset.name || '') + '?',
        body: suspending
          ? 'The tenant workspace is suspended. Its members cannot work in it until it is activated again. Financial records are kept.'
          : 'The tenant workspace becomes active again and its members can work in it.',
        confirmLabel: suspending ? 'Suspend tenant' : 'Activate tenant',
        danger: suspending
      }).then(function (choice) {
        if (!choice) return;
        api('/platform/tenants/' + btn.dataset.platformStatus + '/status', {
          method: 'PATCH',
          json: { status: next }
        }).then(function () {
          showNote('Tenant ' + labelFor(next).toLowerCase() + '.', document.getElementById('platform-tenant-list'));
          loadPlatformTenants();
        }).catch(function (err) { showError(err.message); });
      });
    });
  }

  /* ---------- boot ---------- */

  initDemoButtons();
  if (isLoginPage()) {
    initLoginPage();
  } else if (isConsolePage()) {
    initConsolePage();
  }
})();
