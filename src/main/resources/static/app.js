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
      return me.platformRoles.join(', ');
    }
    var labels = {
      TENANT_OWNER: 'Tenant Owner', TENANT_ADMIN: 'Tenant Admin',
      OPERATIONS_MANAGER: 'Operations Manager', OPERATIONS_OPERATOR: 'Operations Operator',
      RECONCILIATION_OPERATOR: 'Reconciliation Operator',
      AUDITOR: 'Auditor', MERCHANT_VIEWER: 'Merchant Portal'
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

  function rupees(paise) {
    var n = Number(paise || 0) / 100;
    return '₹' + n.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  }

  function toPaise(rupeesValue) {
    return Math.round(Number(rupeesValue) * 100);
  }

  function shortId(id) {
    if (!id) return '';
    return String(id).slice(0, 8);
  }

  function globalErrorEl() { return document.getElementById('global-error'); }
  function globalNoteEl() { return document.getElementById('global-note'); }

  function showError(message) {
    var el = globalErrorEl();
    if (!el) return;
    el.textContent = message;
    el.hidden = false;
    var note = globalNoteEl();
    if (note) note.hidden = true;
    el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }

  function showNote(message) {
    var note = globalNoteEl();
    if (!note) return;
    note.textContent = message;
    note.hidden = false;
    var err = globalErrorEl();
    if (err) err.hidden = true;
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
      if (res.status === 401) {
        var err = new Error('Your session ended. Sign in again.');
        err.unauthorized = true;
        throw err;
      }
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
      ACTIVE: 'chip-green', SUSPENDED: 'chip-amber', DISABLED: 'chip-gray', REVOKED: 'chip-gray'
    };
    return '<span class="chip ' + (map[status] || 'chip-gray') + '">' + esc(status) + '</span>';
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
      headers.map(function (h) { return '<th>' + esc(h) + '</th>'; }).join('') +
      '</tr></thead><tbody>' + rows + '</tbody></table></div>';
  }

  function statCard(label, value, sub) {
    return '<div class="stat-card"><p class="stat-label">' + esc(label) + '</p><p class="stat-value">' +
      esc(value) + '</p><p class="stat-sub">' + esc(sub) + '</p></div>';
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
    return found ? found.name : shortId(id);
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
    setBusy(btn, true, 'Signing in…');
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
        var demoBox = document.querySelector('.demo-logins');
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
        errEl.textContent = err.status === 401 ? 'Wrong username or password.' : err.message;
        errEl.hidden = false;
      }
    }).finally(function () { setBusy(btn, false); });
  }

  /* ---------- MFA challenge / enrolment on the login page  ---------- */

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
    if (!/^\d{6}$/.test(code)) { showMfaLoginError('Enter the 6-digit code from your authenticator app.'); return; }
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
      if (errEl) { errEl.textContent = 'Enter the 6-digit code from your authenticator app.'; errEl.hidden = false; }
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

  function initLoginPage() {
    var params = new URLSearchParams(window.location.search);
    var preset = params.get('user');
    if (preset) {
      var userInput = document.getElementById('login-user');
      var passInput = document.getElementById('login-pass');
      if (userInput) userInput.value = preset;
      if (passInput) passInput.value = preset;
    }
    // Reset-password flow: /login.html?token=<reset token>
    var resetToken = params.get('token');
    var resetBox = document.getElementById('reset-box');
    if (resetToken && resetBox) {
      resetBox.hidden = false;
      document.getElementById('login-form').hidden = true;
      var demoBox = document.querySelector('.demo-logins');
      if (demoBox) demoBox.hidden = true;
    }
    // Invitation flow: /login.html?invite=<invitation token>
    var inviteToken = params.get('invite');
    var inviteBox = document.getElementById('invite-box');
    if (inviteToken && inviteBox) {
      inviteBox.hidden = false;
      document.getElementById('login-form').hidden = true;
      var demoBox2 = document.querySelector('.demo-logins');
      if (demoBox2) demoBox2.hidden = true;
    }
    var loginForm = document.getElementById('login-form');
    if (loginForm) loginForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var user = document.getElementById('login-user').value.trim();
      var pass = document.getElementById('login-pass').value;
      if (!user || !pass) {
        var errEl = document.getElementById('login-error');
        errEl.textContent = 'Enter a username and a password.';
        errEl.hidden = false;
        return;
      }
      tryLogin(user, pass);
    });
    document.querySelectorAll('.chip-btn').forEach(function (btn) {
      btn.addEventListener('click', function () {
        document.getElementById('login-user').value = btn.dataset.user;
        document.getElementById('login-pass').value = btn.dataset.pass;
        tryLogin(btn.dataset.user, btn.dataset.pass);
      });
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
    });
    var forgotForm = document.getElementById('forgot-form');
    if (forgotForm) forgotForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var email = document.getElementById('forgot-email').value.trim();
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
      var pw = document.getElementById('reset-pass').value;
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
      var pw = document.getElementById('invite-pass').value;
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
    if (hasPerm('payments.read')) tabs.push({ id: 'overview', label: 'Overview' });
    if (hasPerm('merchants.read')) tabs.push({ id: 'merchants', label: 'Merchants' });
    if (hasPerm('payments.read')) tabs.push({ id: 'payments', label: isMerchantViewer() ? 'Transactions' : 'Payments' });
    if (hasPerm('ledger.read')) tabs.push({ id: 'ledger', label: isMerchantViewer() ? 'Ledger statement' : 'Ledger' });
    if (hasPerm('settlements.read')) tabs.push({ id: 'settlements', label: 'Settlements' });
    if (hasPerm('reconciliation.read')) tabs.push({ id: 'reconcile', label: 'Reconcile' });
    if (hasPerm('exceptions.read')) tabs.push({ id: 'exceptions', label: 'Exceptions' });
    if (hasPerm('refunds.read') || hasPerm('adjustments.propose')) tabs.push({ id: 'approvals', label: 'Approvals' });
    if (hasPerm('members.read') || hasPerm('api_credentials.manage') || hasPerm('plan.read') || hasPerm('tenant.read')) tabs.push({ id: 'admin', label: 'Administration' });
    if (hasPerm('reports.read')) tabs.push({ id: 'reports', label: 'Reports' });
    if (hasPerm('audit.read')) tabs.push({ id: 'audit', label: 'Audit Log' });
    if (me && me.platformRoles && me.platformRoles.length) tabs.push({ id: 'platform', label: 'Platform Console' });
    // Security is per-user, not per-permission: every
    // signed-in user gets it, including a platform admin with no tenant
    // membership. That moves the operator tab count from 11 to 12.
    tabs.push({ id: 'security', label: 'Security' });
    return tabs;
  }

  function buildTabs() {
    var tabsEl = document.getElementById('tabs');
    if (!tabsEl) return;
    tabsEl.innerHTML = tabsForMe().map(function (tab) {
      var badge = tab.id === 'exceptions' ? ' <span id="exc-badge" class="badge" hidden></span>' : '';
      return '<button type="button" class="tab" data-section="' + tab.id + '">' + esc(tab.label) + badge + '</button>';
    }).join('');
  }

  function showSection(name) {
    var allowed = tabsForMe().some(function (t) { return t.id === name; });
    var tabs = tabsForMe();
    if (!allowed) name = tabs.length ? tabs[0].id : '';
    if (!name) return;
    currentSection = name;
    document.querySelectorAll('#tabs .tab').forEach(function (tab) {
      tab.classList.toggle('is-active', tab.dataset.section === name);
    });
    document.querySelectorAll('.panel-section').forEach(function (section) {
      section.hidden = section.id !== 'section-' + name;
    });
    clearMessages();
    if (sectionLoaders[name]) sectionLoaders[name]();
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
      return '<option value="' + esc(w.tenantId) + '">' + esc(w.tenantName) + ' (' + esc(w.role) + ')</option>';
    }).join('');
    sel.value = me.currentTenantId || '';
  }

  function showApp() {
    document.getElementById('whoami').textContent =
      'Signed in as ' + me.username + ' (' + roleLabel().toLowerCase() + ')';
    var badge = document.getElementById('role-badge');
    badge.textContent = roleLabel();
    badge.hidden = false;
    var banner = document.getElementById('role-banner');
    if (banner) {
      if (isMerchantViewer()) {
        var assigned = assignedMerchantIds();
        banner.innerHTML = assigned.length
          ? 'Merchant Portal — the server shows you only your assigned merchant(s). Pick one below to view it.'
          : 'Merchant Portal — no merchants are assigned to you yet. Ask your workspace admin to assign one.';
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
    });
    if (hasPerm('exceptions.read')) refreshExceptionBadge();
    showSection(tabsForMe().length ? tabsForMe()[0].id : 'overview');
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
    api('/me')
      .then(function (data) {
        me = data;
        showApp();
      })
      .catch(function () { window.location.href = '/login.html'; });

    document.getElementById('logout-btn').addEventListener('click', signOut);

    var wsSel = document.getElementById('workspace-select');
    if (wsSel) wsSel.addEventListener('change', function () {
      if (wsSel.value) switchWorkspace(wsSel.value);
    });

    document.getElementById('tabs').addEventListener('click', function (e) {
      var tab = e.target.closest('.tab');
      if (tab) showSection(tab.dataset.section);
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
          ? 'Two-factor authentication is ON for your sign-in.'
          : 'Two-factor authentication is OFF for your sign-in.');
        if (status.mfaRequired) {
          lines.push('Your platform-admin role requires two-factor authentication: '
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
          showNote('Add the account to your authenticator app, then enter the 6-digit code to finish.');
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(startBtn, false); });
    });

    var setupForm = document.getElementById('mfa-setup-form');
    if (setupForm) setupForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var code = document.getElementById('mfa-setup-code').value.trim();
      if (!/^\d{6}$/.test(code)) { showError('Enter the 6-digit code from your authenticator app.'); return; }
      var btn = document.getElementById('mfa-setup-verify');
      setBusy(btn, true, 'Verifying…');
      api('/auth/mfa/verify', { method: 'POST', json: { code: code } })
        .then(function (data) {
          var list = document.getElementById('mfa-setup-codes');
          if (list) list.textContent = (data.recoveryCodes || []).join('\n');
          document.getElementById('mfa-setup-codes-box').hidden = false;
          document.getElementById('mfa-setup').hidden = true;
          showNote('Two-factor authentication is on. Save the recovery codes above — they are shown only once.');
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
      if (!password || !/^\d{6}$/.test(code)) {
        showError('Enter your password and the current 6-digit code.');
        return;
      }
      var btn = document.getElementById('mfa-disable-btn');
      setBusy(btn, true, 'Disabling…');
      api('/auth/mfa/disable', { method: 'POST', json: { password: password, code: code } })
        .then(function () {
          e.target.reset();
          showNote('Two-factor authentication is off.');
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
    var picker = document.getElementById('merchant-picker');
    var title = document.getElementById('overview-title');
    if (isMerchantViewer()) {
      var assigned = assignedMerchantIds();
      if (!assigned.length) {
        if (picker) picker.hidden = true;
        cards.innerHTML = emptyState('No merchants assigned', 'Ask your workspace admin to assign a merchant to you.');
        recent.innerHTML = '';
        return;
      }
      if (assigned.length > 1 && !viewedMerchantId) {
        if (picker) picker.hidden = false;
        if (title) title.textContent = 'Overview';
        cards.innerHTML = '';
        recent.innerHTML = '';
        return;
      }
      if (picker) picker.hidden = true;
      if (title) title.textContent = 'Overview — ' + merchantName(viewedMerchantId);
    } else {
      if (picker) picker.hidden = true;
      if (title) title.textContent = 'Overview';
    }
    cards.innerHTML = '<div class="stat-card"><p class="stat-label">Loading</p><p class="stat-value">…</p></div>';
    recent.innerHTML = '';
    var scoped = isMerchantViewer() && viewedMerchantId;
    var paymentsQuery = scoped
      ? '/payments?merchantId=' + viewedMerchantId + '&page=0&size=100'
      : '/payments?page=0&size=100';
    Promise.all([
      api(paymentsQuery),
      hasPerm('exceptions.read') ? api('/reconciliation/exceptions?status=OPEN&size=1') : Promise.resolve({ totalElements: 0 })
    ]).then(function (results) {
      var payments = results[0].content || [];
      var openTotal = results[1].totalElements || 0;
      var settled = payments.filter(function (p) {
        return ['CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED'].indexOf(p.status) !== -1;
      });
      var captured = settled.reduce(function (sum, p) { return sum + (p.capturedPaise || 0); }, 0);
      var refunded = payments.reduce(function (sum, p) { return sum + (p.refundedPaise || 0); }, 0);
      var payable = settled.reduce(function (sum, p) { return sum + (p.netPayablePaise || 0); }, 0);
      if (scoped) {
        cards.innerHTML =
          statCard('Captured amount', rupees(captured), settled.length + ' captured payments') +
          statCard('Refunded amount', rupees(refunded), 'refunded in total') +
          statCard('Net payable', rupees(payable), 'owed to this merchant') +
          statCard('Payments', payments.length, 'in total');
      } else {
        cards.innerHTML =
          statCard('Merchants', merchantList().length, 'loaded from the server') +
          statCard('Payments', payments.length, settled.length + ' captured or refunded') +
          statCard('Captured volume', rupees(captured), 'gross, all payments') +
          statCard('Merchant payable', rupees(payable), openTotal + ' open exceptions');
      }
      if (!payments.length) {
        recent.innerHTML = emptyState('No payments yet', 'Create a payment in the Payments section to see it here.');
        return;
      }
      recent.innerHTML = tableHtml(
        ['Reference', 'Merchant', 'Status', 'Amount', 'Captured', 'Fee'],
        payments.slice(0, 8).map(function (p) {
          return '<tr><td class="mono">' + esc(p.merchantReference) + '</td><td>' + esc(merchantName(p.merchantId)) +
            '</td><td>' + statusChip(p.status) + '</td><td class="num">' + rupees(p.amountPaise) +
            '</td><td class="num">' + rupees(p.capturedPaise) + '</td><td class="num">' + rupees(p.feePaise) + '</td></tr>';
        }).join('')
      );
    }).catch(function (err) { showError(err.message); });
  };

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
    box.innerHTML = tableHtml(
      ['Name', 'Code', 'ID', ''],
      list.map(function (m) {
        return '<tr><td>' + esc(m.name) + '</td><td class="mono">' + esc(m.merchantCode) +
          '</td><td class="mono">' + esc(shortId(m.id)) + '…</td>' +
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
        box.innerHTML = tableHtml(
          ['Reference', 'Merchant', 'Status', 'Amount', 'Captured', 'Refunded', 'Fee', 'Net payable', 'Actions'],
          list.map(paymentRow).join('')
        );
      })
      .catch(function (err) { showError(err.message); });
  }

  function paymentRow(p) {
    var actions = '';
    if (p.status === 'CREATED' && hasPerm('payments.authorize')) {
      actions += '<button class="btn btn-secondary btn-sm" type="button" data-act="authorize" data-id="' + p.id + '">Authorize</button>';
    }
    if (p.status === 'CREATED' && hasPerm('payments.void')) {
      actions += '<button class="btn btn-ghost btn-sm" type="button" data-act="void" data-id="' + p.id + '">Void</button>';
    }
    if (p.status === 'AUTHORIZED' && hasPerm('payments.capture')) {
      actions += '<button class="btn btn-primary btn-sm" type="button" data-act="capture" data-id="' + p.id + '" data-amount="' + p.amountPaise + '">Capture</button>';
    }
    if (p.status === 'AUTHORIZED' && hasPerm('payments.void')) {
      actions += '<button class="btn btn-ghost btn-sm" type="button" data-act="void" data-id="' + p.id + '">Void</button>';
    }
    if ((p.status === 'CAPTURED' || p.status === 'PARTIALLY_REFUNDED') && hasPerm('refunds.request')) {
      actions += '<button class="btn btn-secondary btn-sm" type="button" data-act="refund" data-id="' + p.id + '" data-amount="' + p.refundablePaise + '">Refund</button>';
    }
    return '<tr><td class="mono">' + esc(p.merchantReference) + '</td><td>' + esc(merchantName(p.merchantId)) +
      '</td><td>' + statusChip(p.status) + '</td><td class="num">' + rupees(p.amountPaise) +
      '</td><td class="num">' + rupees(p.capturedPaise) + '</td><td class="num">' + rupees(p.refundedPaise) +
      '</td><td class="num">' + rupees(p.feePaise) + '</td><td class="num">' + rupees(p.netPayablePaise) +
      '</td><td><div class="row-actions">' + (actions || '<span class="caption-2 muted">No actions</span>') + '</div></td></tr>';
  }

  /* ---------- ledger ---------- */

  sectionLoaders.ledger = function () {
    fillMerchantSelects();
    var title = document.getElementById('ledger-title');
    if (title) title.textContent = isMerchantViewer() ? 'Ledger statement' : 'Ledger';
    if (isMerchantViewer() && viewedMerchantId) {
      loadLedger(viewedMerchantId, document.getElementById('ledger-view'));
    }
  };

  function loadLedger(merchantId, box) {
    if (!box) return;
    box.innerHTML = '<div class="empty"><p class="caption-2">Loading ledger…</p></div>';
    api('/merchants/' + encodeURIComponent(merchantId) + '/ledger')
      .then(function (ledger) {
        var entries = ledger.entries || [];
        var head = '<div class="stat-grid space-bottom">' +
          statCard('Merchant payable', rupees(ledger.merchantPayableBalancePaise), esc(merchantName(merchantId))) +
          statCard('Journal entries', entries.length, 'posted for this merchant') +
          '</div>';
        if (!entries.length) {
          box.innerHTML = head + emptyState('No journal entries yet', 'Capture a payment for this merchant to post the first entry.');
          return;
        }
        var rows = entries.map(function (en) {
          var lines = (en.lines || []).map(function (line) {
            return '<tr><td class="mono">' + esc(line.accountCode) + ' ' + esc(line.accountName) +
              '</td><td class="num">' + (line.debitPaise ? rupees(line.debitPaise) : '—') +
              '</td><td class="num">' + (line.creditPaise ? rupees(line.creditPaise) : '—') + '</td></tr>';
          }).join('');
          return '<tr><td class="mono">' + esc(en.entryRef) + '</td><td>' + esc(en.description || en.businessType) +
            '</td><td class="num">' + rupees(en.totalDebitsPaise) + '</td><td class="num">' + rupees(en.totalCreditsPaise) +
            '</td></tr>' +
            (lines ? '<tr><td></td><td colspan="3"><div class="table-wrap">' +
              tableHtml(['Account', 'Debit', 'Credit'], lines) + '</div></td></tr>' : '');
        }).join('');
        box.innerHTML = head + tableHtml(['Entry', 'Description', 'Total debits', 'Total credits'], rows);
      })
      .catch(function (err) { showError(err.message); });
  }

  /* ---------- settlements ---------- */

  sectionLoaders.settlements = function () {
    fillMerchantSelects();
    var form = document.querySelector('#section-settlements .write-only');
    if (form) form.hidden = !hasPerm('settlements.create');
  };

  function renderSettlement(s) {
    var box = document.getElementById('settlement-view');
    if (!box) return;
    var items = (s.items || []).map(function (item) {
      return '<tr><td class="mono">' + esc(item.merchantReference) + '</td><td class="num">' + rupees(item.grossAmountPaise) +
        '</td><td class="num">' + rupees(item.feeAmountPaise) + '</td><td class="num">' + rupees(item.refundAmountPaise) +
        '</td><td class="num">' + rupees(item.netPayablePaise) + '</td></tr>';
    }).join('');
    box.innerHTML = '<div class="card space-bottom"><h3 class="title-2">Settlement ' + esc(s.batchRef) + ' ' + statusChip(s.status) + '</h3>' +
      '<dl class="kv"><dt>Merchant</dt><dd>' + esc(merchantName(s.merchantId)) + '</dd>' +
      '<dt>Batch ID</dt><dd class="mono">' + esc(s.id) + '</dd>' +
      '<dt>Period</dt><dd>' + esc(s.periodStart) + ' to ' + esc(s.periodEnd) + '</dd>' +
      '<dt>Gross</dt><dd>' + rupees(s.grossAmountPaise) + '</dd>' +
      '<dt>Fees</dt><dd>' + rupees(s.feeAmountPaise) + '</dd>' +
      '<dt>Refunds</dt><dd>' + rupees(s.refundAmountPaise) + '</dd>' +
      '<dt>Net payable</dt><dd>' + rupees(s.netPayablePaise) + '</dd>' +
      '<dt>Items</dt><dd>' + s.itemCount + '</dd></dl></div>' +
      (items ? tableHtml(['Payment', 'Gross', 'Fee', 'Refund', 'Net'], items) :
        emptyState('No items in this settlement', 'The period had no captured payments waiting to settle.')) +
      '<div id="payout-view"></div>';
    loadPayouts(s);
  }

  function renderPreview(p) {
    var box = document.getElementById('preview-view');
    if (!box) return;
    var items = (p.items || []).map(function (item) {
      return '<tr><td class="mono">' + esc(item.merchantReference) + '</td><td class="num">' + rupees(item.grossAmountPaise) +
        '</td><td class="num">' + rupees(item.feeAmountPaise) + '</td><td class="num">' + rupees(item.refundAmountPaise) +
        '</td><td class="num">' + rupees(item.netPayablePaise) + '</td></tr>';
    }).join('');
    box.innerHTML = '<div class="card space-bottom"><h3 class="title-2">Settlement preview — nothing created</h3>' +
      '<dl class="kv"><dt>Merchant</dt><dd>' + esc(merchantName(p.merchantId)) + '</dd>' +
      '<dt>Period</dt><dd>' + esc(p.periodStart) + ' to ' + esc(p.periodEnd) + '</dd>' +
      '<dt>Cutoff</dt><dd>' + esc(p.cutoffAt) + ' (' + esc(p.cutoffTimezone) + ', ' + esc(p.cutoffPolicy) + ')</dd>' +
      '<dt>Gross</dt><dd>' + rupees(p.grossAmountPaise) + '</dd>' +
      '<dt>Fees</dt><dd>' + rupees(p.feeAmountPaise) + '</dd>' +
      '<dt>Refunds</dt><dd>' + rupees(p.refundAmountPaise) + '</dd>' +
      '<dt>Net payable</dt><dd>' + rupees(p.netPayablePaise) + '</dd>' +
      '<dt>Items</dt><dd>' + p.itemCount + '</dd></dl></div>' +
      (items ? tableHtml(['Payment', 'Gross', 'Fee', 'Refund', 'Net'], items) :
        emptyState('Nothing would settle in this period', 'No captured payments are waiting to settle for this merchant in the period.'));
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
            '</td><td>' + esc(a.createdAt || '') + '</td></tr>';
        }).join('');
        var table = list.length ? tableHtml(['Attempt', 'Status', 'Amount', 'Failure reason', 'Created'], rows)
          : emptyState('No payout attempts yet', 'Trigger a payout attempt below to pay this settlement out.');
        var actions = '';
        if (batch.status === 'COMPLETED' && hasPerm('settlements.process')) {
          actions = '<div class="card space-top"><h3 class="title-2">Trigger a payout attempt</h3>' +
            '<p class="body-3 muted">Payouts are simulated: no real money moves. A succeeded attempt posts the payout once; a failed attempt can be retried with a new attempt.</p>' +
            '<form id="payout-form" novalidate>' +
            '<label class="field-inline"><input type="checkbox" id="payout-simulate-failure"> ' +
            'Simulate failure (test only — the simulated processor fails this attempt)</label>' +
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
          setBusy(btn, true, 'Triggering…');
          api('/settlements/' + encodeURIComponent(batch.id) + '/payouts', {
            method: 'POST',
            idempotencyKey: randomKey('payout-'),
            json: { simulateFailure: simulate }
          }).then(function (a) {
            showNote('Payout attempt ' + a.attemptNumber + ' ' + a.status.toLowerCase() + ' (' + rupees(a.amountPaise) + ').');
            return api('/settlements/' + encodeURIComponent(batch.id));
          }).then(renderSettlement)
            .catch(function (err) { showError(err.message); })
            .finally(function () { setBusy(btn, false); });
        });
        var abandonBtn = document.getElementById('payout-abandon-btn');
        if (abandonBtn) abandonBtn.addEventListener('click', function () {
          if (!hasPerm('settlements.cancel')) { showError('Your role cannot abandon payouts.'); return; }
          if (!confirm('Abandon the payout for this settlement? The settlement becomes FAILED and no further payout attempts are accepted.')) return;
          setBusy(abandonBtn, true, 'Abandoning…');
          api('/settlements/' + encodeURIComponent(batch.id) + '/payouts/abandon', { method: 'POST', json: {} })
            .then(function (s) {
              showNote('Settlement ' + s.batchRef + ' marked FAILED.');
              renderSettlement(s);
            })
            .catch(function (err) { showError(err.message); })
            .finally(function () { setBusy(abandonBtn, false); });
        });
      })
      .catch(function (err) { showError(err.message); });
  }

  /* ---------- reconcile ---------- */

  function renderImport(imp) {
    var box = document.getElementById('import-view');
    if (!box) return;
    box.innerHTML = '<div class="card"><h3 class="title-2">Import ' + esc(shortId(imp.id)) + '…</h3>' +
      '<dl class="kv"><dt>File</dt><dd>' + esc(imp.fileName) + '</dd>' +
      '<dt>Status</dt><dd>' + esc(imp.status) + '</dd>' +
      '<dt>Total rows</dt><dd>' + imp.totalRows + '</dd>' +
      '<dt>Matched</dt><dd>' + imp.matchedCount + '</dd>' +
      '<dt>Exceptions</dt><dd>' + imp.exceptionCount + '</dd>' +
      '<dt>Replayed</dt><dd>' + (imp.replayed ? 'Yes, same file imported before' : 'No') + '</dd></dl>' +
      (imp.exceptionCount ? '<button class="btn btn-secondary" type="button" id="goto-exceptions">View exceptions</button>' : '') +
      '</div>';
    var gotoBtn = document.getElementById('goto-exceptions');
    if (gotoBtn) gotoBtn.addEventListener('click', function () { showSection('exceptions'); });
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
        box.innerHTML = tableHtml(
          ['Type', 'Severity', 'Status', 'Description', 'Notes', 'Actions'],
          list.map(function (ex) {
            var resolve = '';
            if (hasPerm('exceptions.approve_resolution') && ex.status === 'OPEN') {
              resolve = '<button class="btn btn-secondary btn-sm" type="button" data-resolve="' + ex.id + '">Resolve</button>';
            }
            return '<tr><td>' + esc(ex.type) + '</td><td>' + esc(ex.severity) + '</td><td>' + statusChip(ex.status) +
              '</td><td>' + esc(ex.description || '') + '</td><td>' + esc(ex.resolutionNotes || '—') +
              '</td><td><div class="row-actions">' + (resolve || '<span class="caption-2 muted">—</span>') + '</div></td></tr>';
          }).join('')
        );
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
        refundBox.innerHTML = tableHtml(['Payment', 'Amount', 'Requested by', 'Status', 'Actions'],
          list.map(function (a) {
            var decide = '';
            if (hasPerm('refunds.approve')) {
              decide = '<button class="btn btn-primary btn-sm" type="button" data-refund-approve="' + a.id + '">Approve</button>' +
                ' <button class="btn btn-ghost btn-sm" type="button" data-refund-reject="' + a.id + '">Reject</button>';
            }
            return '<tr><td class="mono">' + esc(shortId(a.paymentId)) + '…</td><td class="num">' + rupees(a.amountPaise) +
              '</td><td>' + esc(a.requestedByEmail || '') + '</td><td>' + statusChip(a.status) +
              '</td><td><div class="row-actions">' + (decide || '<span class="caption-2 muted">Awaiting a manager</span>') + '</div></td></tr>';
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
        adjBox.innerHTML = tableHtml(['Merchant', 'Amount', 'Direction', 'Reason', 'Proposed by', 'Status', 'Actions'],
          list.map(function (a) {
            var decide = '';
            if (hasPerm('adjustments.approve')) {
              decide = '<button class="btn btn-primary btn-sm" type="button" data-adj-approve="' + a.id + '">Approve</button>' +
                ' <button class="btn btn-ghost btn-sm" type="button" data-adj-reject="' + a.id + '">Reject</button>';
            }
            return '<tr><td>' + esc(merchantName(a.merchantId)) + '</td><td class="num">' + rupees(a.amountPaise) +
              '</td><td>' + esc(a.direction) + '</td><td>' + esc(a.reason) + '</td><td>' + esc(a.proposedByEmail || '') +
              '</td><td>' + statusChip(a.status) +
              '</td><td><div class="row-actions">' + (decide || '<span class="caption-2 muted">Awaiting a manager</span>') + '</div></td></tr>';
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
    loadMembers(tenantId);
    loadInvitations(tenantId);
    loadApiCredentials(tenantId);
    loadPlan(tenantId);
    loadTenantSettings(tenantId);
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
      box.innerHTML = tableHtml(['User', 'Role', 'Status', 'Assigned merchants', 'Actions'],
        list.map(function (m) {
          var actions = '';
          if (hasPerm('members.update_role')) {
            actions += '<select class="member-role" data-membership="' + m.membershipId + '">' +
              ['TENANT_OWNER', 'TENANT_ADMIN', 'OPERATIONS_MANAGER', 'OPERATIONS_OPERATOR',
               'RECONCILIATION_OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER'].map(function (r) {
                return '<option' + (r === m.role ? ' selected' : '') + '>' + r + '</option>';
              }).join('') + '</select> ';
          }
          if (hasPerm('members.disable')) {
            actions += '<button class="btn btn-ghost btn-sm" type="button" data-member-disable="' + m.membershipId + '" data-status="' + m.status + '">' +
              (m.status === 'ACTIVE' ? 'Disable' : 'Enable') + '</button> ';
          }
          if (hasPerm('members.disable')) {
            actions += '<button class="btn btn-ghost btn-sm" type="button" data-member-revoke="' + m.membershipId + '">Revoke</button>';
          }
          return '<tr><td>' + esc(m.displayName || m.username) + '<br><span class="caption-2 muted">' + esc(m.email) + '</span></td>' +
            '<td>' + esc(m.role) + '</td><td>' + statusChip(m.status) + '</td>' +
            '<td>' + (m.assignedMerchantIds || []).map(function (id) { return esc(merchantName(id)); }).join(', ') + '</td>' +
            '<td><div class="row-actions">' + (actions || '<span class="caption-2 muted">—</span>') + '</div></td></tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  function loadInvitations(tenantId) {
    var box = document.getElementById('invitation-list');
    if (!box) return;
    api('/tenants/' + tenantId + '/invitations').then(function (list) {
      if (!list.length) { box.innerHTML = emptyState('No invitations', 'Pending invitations show up here.'); return; }
      box.innerHTML = tableHtml(['Email', 'Role', 'Status', 'Expires', 'Actions'],
        list.map(function (inv) {
          var resend = '';
          if (hasPerm('members.invite') && inv.status === 'PENDING') {
            resend = '<button class="btn btn-secondary btn-sm" type="button" data-invite-resend="' + inv.id + '">Resend</button>';
          }
          return '<tr><td>' + esc(inv.email) + '</td><td>' + esc(inv.role) + '</td><td>' + statusChip(inv.status) +
            '</td><td class="mono">' + esc(inv.expiresAt || '') + '</td><td>' + (resend || '—') + '</td></tr>';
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
      box.innerHTML = tableHtml(['Name', 'Public ID', 'Scopes', 'Status', 'Last used', 'Actions'],
        list.map(function (c) {
          return '<tr><td>' + esc(c.name) + '</td><td class="mono">' + esc(c.publicId) + '</td><td>' + esc(c.scopes || '') +
            '</td><td>' + statusChip(c.status) + '</td><td>' + esc(c.lastUsedAt || '—') +
            '</td><td><button class="btn btn-ghost btn-sm" type="button" data-cred-revoke="' + c.id + '">Revoke</button></td></tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  function loadPlan(tenantId) {
    var box = document.getElementById('plan-view');
    if (!box) return;
    api('/tenants/' + tenantId + '/plan').then(function (plan) {
      box.innerHTML = '<dl class="kv"><dt>Plan</dt><dd>' + esc(plan.planCode) + '</dd>' +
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
      box.innerHTML = '<div class="stat-grid">' +
        statCard('Captured gross', rupees(r.capturedGrossPaise), r.paymentsCount + ' payments') +
        statCard('Fees', rupees(r.feePaise), '2 percent on captures') +
        statCard('Merchant payable', rupees(r.merchantPayablePaise), r.merchantsCount + ' merchants') +
        statCard('Open exceptions', String(r.openExceptions), 'need attention') +
        statCard('Settled', rupees(r.settlementsCompletedPaise), 'completed settlements') +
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
      box.innerHTML = tableHtml(['When', 'Actor', 'Action', 'Entity', 'Outcome', 'Details'],
        list.map(function (e) {
          return '<tr><td class="mono">' + esc(e.createdAt || '') + '</td><td>' + esc(e.actor || '') +
            '</td><td>' + esc(e.action) + '</td><td>' + esc(e.entityType || '') + ' ' + esc(shortId(e.entityId)) +
            '</td><td>' + statusChip(e.outcome) + '</td><td>' + esc(e.details || '') + '</td></tr>';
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
      box.innerHTML = tableHtml(['Tenant', 'Slug', 'Status', 'Threshold', 'Actions'],
        list.map(function (t) {
          var toggle = '';
          if (hasPerm('platform.tenants.manage')) {
            toggle = '<button class="btn btn-ghost btn-sm" type="button" data-platform-status="' + t.id +
              '" data-status="' + t.status + '">' + (t.status === 'ACTIVE' ? 'Suspend' : 'Activate') + '</button>';
          }
          return '<tr><td>' + esc(t.name) + '</td><td class="mono">' + esc(t.slug) + '</td><td>' + statusChip(t.status) +
            '</td><td class="num">' + rupees(t.refundApprovalThresholdPaise) + '</td><td>' + (toggle || '—') + '</td></tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  function loadPlatformHealth() {
    var box = document.getElementById('platform-health');
    if (!box) return;
    api('/platform/health').then(function (h) {
      box.innerHTML = '<dl class="kv">' + Object.keys(h).map(function (k) {
        return '<dt>' + esc(k) + '</dt><dd>' + esc(typeof h[k] === 'object' ? JSON.stringify(h[k]) : String(h[k])) + '</dd>';
      }).join('') + '</dl>';
    }).catch(function (err) { showError(err.message); });
  }

  function loadPlatformAudit() {
    var box = document.getElementById('platform-audit-list');
    if (!box) return;
    api('/platform/audit?page=0&size=20').then(function (page) {
      var list = page.content || [];
      if (!list.length) { box.innerHTML = emptyState('No platform audit events', ''); return; }
      box.innerHTML = tableHtml(['When', 'Actor', 'Action', 'Outcome', 'Details'],
        list.map(function (e) {
          return '<tr><td class="mono">' + esc(e.createdAt || '') + '</td><td>' + esc(e.actor || '') +
            '</td><td>' + esc(e.action) + '</td><td>' + statusChip(e.outcome) + '</td><td>' + esc(e.details || '') + '</td></tr>';
        }).join(''));
    }).catch(function (err) { showError(err.message); });
  }

  /* ---------- form bindings (console page only) ---------- */

  function bindSectionForms() {
    var merchantForm = document.getElementById('merchant-form');
    if (merchantForm) merchantForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('merchants.create')) { showError('Your role cannot create merchants.'); return; }
      var code = document.getElementById('m-code').value.trim();
      var name = document.getElementById('m-name').value.trim();
      var email = document.getElementById('m-email').value.trim();
      if (!code || !name) { showError('Merchant code and name are required.'); return; }
      var btn = document.getElementById('m-submit');
      setBusy(btn, true, 'Creating…');
      api('/merchants', { method: 'POST', json: { merchantCode: code, name: name, email: email || null } })
        .then(function (m) {
          apiMerchants = null;
          return fetchMerchants().then(function () {
            fillMerchantSelects();
            renderMerchantList();
            showNote('Merchant ' + m.name + ' created.');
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
      loadLedger(btn.dataset.ledger, document.getElementById('merchant-ledger-view'));
    });

    var pickerForm = document.getElementById('merchant-picker-form');
    if (pickerForm) pickerForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var id = document.getElementById('picker-merchant').value;
      if (!id) { showError('Pick a merchant first.'); return; }
      viewedMerchantId = id;
      updateMerchantBanner();
      showSection('overview');
    });

    function updateMerchantBanner() {
      var banner = document.getElementById('role-banner');
      if (!banner || !isMerchantViewer()) return;
      banner.innerHTML = 'Merchant Portal — showing data for <strong>' + esc(merchantName(viewedMerchantId)) +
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
      var merchantId = document.getElementById('p-merchant').value;
      var ref = document.getElementById('p-ref').value.trim();
      var amount = document.getElementById('p-amount').value;
      if (!merchantId || !ref || !amount) { showError('Pick a merchant, a reference and an amount.'); return; }
      var btn = document.getElementById('p-submit');
      setBusy(btn, true, 'Creating…');
      api('/payments', {
        method: 'POST',
        idempotencyKey: randomKey('pay'),
        json: { merchantId: merchantId, merchantReference: ref, amountPaise: toPaise(amount), currency: 'INR' }
      }).then(function (p) {
        showNote('Payment ' + p.merchantReference + ' created. Authorize it from the list below.');
        e.target.reset();
        loadPayments();
      }).catch(function (err) { showError(err.message); })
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
          .then(function () { showNote('Payment authorized.'); loadPayments(); })
          .catch(function (err) { showError(err.message); })
          .finally(function () { setBusy(btn, false); });
      } else if (act === 'void') {
        if (!confirm('Void this payment? It cannot be captured after this.')) return;
        setBusy(btn, true, 'Voiding…');
        api('/payments/' + id + '/void', { method: 'POST', json: {} })
          .then(function () { showNote('Payment voided.'); loadPayments(); })
          .catch(function (err) { showError(err.message); })
          .finally(function () { setBusy(btn, false); });
      } else if (act === 'capture') {
        var full = Number(btn.dataset.amount);
        var input = prompt('Capture amount in rupees (full amount is ' + (full / 100) + '):', String(full / 100));
        if (input === null) return;
        var paise = toPaise(input);
        if (!paise || paise <= 0 || paise > full) { showError('Enter an amount between 0 and the full amount.'); return; }
        setBusy(btn, true, 'Capturing…');
        api('/payments/' + id + '/capture', {
          method: 'POST',
          idempotencyKey: 'capture-' + id,
          json: { amountPaise: paise }
        }).then(function (p) {
          showNote('Captured ' + rupees(p.capturedPaise) + '. Fee ' + rupees(p.feePaise) + ', net payable ' + rupees(p.netPayablePaise) + '.');
          loadPayments();
        }).catch(function (err) { showError(err.message); })
          .finally(function () { setBusy(btn, false); });
      } else if (act === 'refund') {
        var max = Number(btn.dataset.amount);
        var amount = prompt('Refund amount in rupees (refundable is ' + (max / 100) + '):', String(max / 100));
        if (amount === null) return;
        var refundPaise = toPaise(amount);
        if (!refundPaise || refundPaise <= 0 || refundPaise > max) { showError('Enter an amount between 0 and the refundable amount.'); return; }
        setBusy(btn, true, 'Refunding…');
        api('/payments/' + id + '/refund', {
          method: 'POST',
          idempotencyKey: 'refund-' + id + '-' + refundPaise,
          json: { amountPaise: refundPaise }
        }).then(function (p) {
          showNote('Refunded ' + rupees(p.refundedPaise) + ' in total on this payment.');
          loadPayments();
        }).catch(function (err) {
          // 202: the refund is above the approval threshold and waits for
          // a second manager. That is a normal outcome, not an error.
          if (err.status === 202) { showNote(err.message); loadPayments(); }
          else { showError(err.message); }
        }).finally(function () { setBusy(btn, false); });
      }
    });

    var ledgerLoad = document.getElementById('ledger-load');
    if (ledgerLoad) ledgerLoad.addEventListener('click', function () {
      var id = document.getElementById('ledger-merchant').value;
      if (!id) { showError('Pick a merchant first.'); return; }
      loadLedger(id, document.getElementById('ledger-view'));
    });

    var settlementForm = document.getElementById('settlement-form');
    if (settlementForm) settlementForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('settlements.create')) { showError('Your role cannot build settlements.'); return; }
      var merchantId = document.getElementById('s-merchant').value;
      var start = document.getElementById('s-start').value;
      var end = document.getElementById('s-end').value;
      if (!merchantId || !start || !end) { showError('Pick a merchant and a period.'); return; }
      var btn = document.getElementById('s-submit');
      setBusy(btn, true, 'Building…');
      api('/settlements', {
        method: 'POST',
        idempotencyKey: 'settle-' + merchantId + '-' + start + '-' + end,
        json: { merchantId: merchantId, periodStart: start, periodEnd: end }
      }).then(function (s) {
        renderSettlement(s);
        showNote('Settlement ' + s.batchRef + ' completed. Net payable ' + rupees(s.netPayablePaise) + '.');
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var settlementById = document.getElementById('settlement-by-id-form');
    if (settlementById) settlementById.addEventListener('submit', function (e) {
      e.preventDefault();
      var id = document.getElementById('s-by-id').value.trim();
      if (!id) return;
      api('/settlements/' + encodeURIComponent(id))
        .then(renderSettlement)
        .catch(function (err) { showError(err.message); });
    });

    var previewForm = document.getElementById('settlement-preview-form');
    if (previewForm) previewForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('settlements.read')) { showError('Your role cannot preview settlements.'); return; }
      var merchantId = document.getElementById('s-preview-merchant').value;
      var start = document.getElementById('s-preview-start').value;
      var end = document.getElementById('s-preview-end').value;
      if (!merchantId || !start || !end) { showError('Pick a merchant and a period.'); return; }
      var btn = document.getElementById('s-preview-submit');
      setBusy(btn, true, 'Previewing…');
      api('/settlements/preview', {
        method: 'POST',
        json: { merchantId: merchantId, periodStart: start, periodEnd: end }
      }).then(function (p) {
        renderPreview(p);
        showNote('Preview ready: ' + p.itemCount + ' item(s), net payable ' + rupees(p.netPayablePaise) + '. Nothing was created.');
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var importForm = document.getElementById('import-form');
    if (importForm) importForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('reconciliation.import')) { showError('Your role cannot import statements.'); return; }
      var file = document.getElementById('import-file').files[0];
      if (!file) { showError('Choose a CSV file first.'); return; }
      var btn = document.getElementById('import-submit');
      setBusy(btn, true, 'Importing…');
      var form = new FormData();
      form.append('file', file);
      api('/reconciliation/imports', { method: 'POST', formData: form })
        .then(function (imp) {
          renderImport(imp);
          showNote(imp.replayed
            ? 'This file was imported before. Replayed with no duplicates.'
            : 'Imported ' + imp.totalRows + ' rows: ' + imp.matchedCount + ' matched, ' + imp.exceptionCount + ' exceptions.');
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var importById = document.getElementById('import-by-id-form');
    if (importById) importById.addEventListener('submit', function (e) {
      e.preventDefault();
      var id = document.getElementById('import-by-id').value.trim();
      if (!id) return;
      api('/reconciliation/imports/' + encodeURIComponent(id))
        .then(renderImport)
        .catch(function (err) { showError(err.message); });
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
      var notes = prompt('Resolution notes (required):');
      if (notes === null || !notes.trim()) { showError('Notes are required to resolve an exception.'); return; }
      setBusy(btn, true, 'Resolving…');
      api('/reconciliation/exceptions/' + btn.dataset.resolve + '/resolve', {
        method: 'POST',
        json: { resolutionNotes: notes.trim(), assignedTo: me.username }
      }).then(function () {
        showNote('Exception resolved.');
        loadExceptions();
        refreshExceptionBadge();
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    /* ---- approvals ---- */
    var approvalsBox = document.getElementById('section-approvals');
    if (approvalsBox) approvalsBox.addEventListener('click', function (e) {
      var approveBtn = e.target.closest('[data-refund-approve],[data-adj-approve]');
      var rejectBtn = e.target.closest('[data-refund-reject],[data-adj-reject]');
      var btn = approveBtn || rejectBtn;
      if (!btn) return;
      var reason = prompt('Reason (required):');
      if (reason === null || !reason.trim()) { showError('A reason is required.'); return; }
      var isRefund = !!btn.dataset.refundApprove || !!btn.dataset.refundReject;
      var id = btn.dataset.refundApprove || btn.dataset.refundReject || btn.dataset.adjApprove || btn.dataset.adjReject;
      var path = isRefund
        ? '/refunds/approvals/' + id + (approveBtn ? '/approve' : '/reject')
        : '/adjustments/' + id + (approveBtn ? '/approve' : '/reject');
      setBusy(btn, true, 'Working…');
      api(path, { method: 'POST', json: { reason: reason.trim() } })
        .then(function () {
          showNote(approveBtn ? 'Approved.' : 'Rejected.');
          loadApprovals();
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var adjForm = document.getElementById('adjustment-form');
    if (adjForm) adjForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!hasPerm('adjustments.propose')) { showError('Your role cannot propose adjustments.'); return; }
      var merchantId = document.getElementById('adj-merchant').value;
      var amount = document.getElementById('adj-amount').value;
      var direction = document.getElementById('adj-direction').value;
      var reason = document.getElementById('adj-reason').value.trim();
      if (!merchantId || !amount || !reason) { showError('Merchant, amount and reason are required.'); return; }
      var btn = document.getElementById('adj-submit');
      setBusy(btn, true, 'Proposing…');
      api('/adjustments', {
        method: 'POST',
        json: { merchantId: merchantId, amountPaise: toPaise(amount), direction: direction, reason: reason }
      }).then(function () {
        showNote('Adjustment proposed. A different manager must approve it before it posts.');
        e.target.reset();
        loadApprovals();
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    /* ---- administration ---- */
    var inviteForm = document.getElementById('invite-form');
    if (inviteForm) inviteForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var email = document.getElementById('invite-email').value.trim();
      var role = document.getElementById('invite-role').value;
      var merchantIds = Array.from(document.querySelectorAll('#invite-merchants input:checked'))
        .map(function (cb) { return cb.value; });
      if (!email || !role) { showError('Email and role are required.'); return; }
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
            box.innerHTML = 'Accept link (demo only — normally emailed): <a href="' + esc(created.acceptUrl) + '">' + esc(created.acceptUrl) + '</a>';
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
        api('/tenants/' + me.currentTenantId + '/members/' + sel.dataset.membership, {
          method: 'PATCH',
          json: { role: sel.value }
        }).then(function () {
          showNote('Role updated.');
          loadMembers(me.currentTenantId);
        }).catch(function (err) { showError(err.message); loadMembers(me.currentTenantId); });
      });
      memberList.addEventListener('click', function (e) {
        var disableBtn = e.target.closest('[data-member-disable]');
        var revokeBtn = e.target.closest('[data-member-revoke]');
        if (disableBtn) {
          var next = disableBtn.dataset.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
          api('/tenants/' + me.currentTenantId + '/members/' + disableBtn.dataset.memberDisable, {
            method: 'PATCH',
            json: { status: next }
          }).then(function () {
            showNote(next === 'DISABLED' ? 'Member disabled. Their sessions were revoked.' : 'Member enabled.');
            loadMembers(me.currentTenantId);
          }).catch(function (err) { showError(err.message); });
        }
        if (revokeBtn) {
          if (!confirm('Revoke this membership? The user loses access to this workspace.')) return;
          api('/tenants/' + me.currentTenantId + '/members/' + revokeBtn.dataset.memberRevoke, { method: 'DELETE' })
            .then(function () {
              showNote('Membership revoked.');
              loadMembers(me.currentTenantId);
            })
            .catch(function (err) { showError(err.message); });
        }
      });
    }

    var credForm = document.getElementById('credential-form');
    if (credForm) credForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var merchantId = document.getElementById('cred-merchant').value;
      var name = document.getElementById('cred-name').value.trim();
      var scopes = document.getElementById('cred-scopes').value.trim();
      if (!merchantId || !name) { showError('Merchant and name are required.'); return; }
      var btn = document.getElementById('cred-submit');
      setBusy(btn, true, 'Creating…');
      api('/tenants/' + me.currentTenantId + '/api-credentials', {
        method: 'POST',
        json: { merchantId: merchantId, name: name, scopes: scopes || null }
      }).then(function (created) {
        var box = document.getElementById('credential-secret');
        if (box) {
          box.innerHTML = 'Secret (shown once — copy it now): <code>' + esc(created.secret) + '</code><br>Use it as the Basic-auth password with username <code>' + esc(created.credential.publicId) + '</code>.';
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
      if (!confirm('Revoke this API credential? Calls using it will start failing.')) return;
      api('/tenants/' + me.currentTenantId + '/api-credentials/' + btn.dataset.credRevoke, { method: 'DELETE' })
        .then(function () { showNote('Credential revoked.'); loadApiCredentials(me.currentTenantId); })
        .catch(function (err) { showError(err.message); });
    });

    var tenantForm = document.getElementById('tenant-settings-form');
    if (tenantForm) tenantForm.addEventListener('submit', function (e) {
      e.preventDefault();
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
      api('/platform/tenants/' + btn.dataset.platformStatus + '/status', {
        method: 'PATCH',
        json: { status: next }
      }).then(function () {
        showNote('Tenant ' + next.toLowerCase() + '.');
        loadPlatformTenants();
      }).catch(function (err) { showError(err.message); });
    });
  }

  /* ---------- boot ---------- */

  if (isLoginPage()) {
    initLoginPage();
  } else if (isConsolePage()) {
    initConsolePage();
  }
})();
