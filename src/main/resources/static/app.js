/* LedgerFlow console: talks to /api/v1 on the same origin with HTTP Basic auth.
   Pages: / is the landing page, /login.html signs in, /console.html is the
   role based workspace. Roles come from the demo logins: operator runs the
   full operations workspace, auditor is read only, merchant sees one
   merchant portal. The backend stays the enforcement point. */
(function () {
  'use strict';

  var API = '/api/v1';
  var AUTH_KEY = 'lf-auth';
  var USER_KEY = 'lf-user';
  var MERCHANTS_KEY = 'lf-merchants';
  var ASSIGNMENT_KEY = 'lf-merchant-assignment';

  var ROLES = {
    operator: {
      label: 'Operations', banner: '',
      tabs: [
        { id: 'overview', label: 'Overview' },
        { id: 'merchants', label: 'Merchants' },
        { id: 'payments', label: 'Payments' },
        { id: 'ledger', label: 'Ledger' },
        { id: 'settlements', label: 'Settlements' },
        { id: 'reconcile', label: 'Reconcile' },
        { id: 'exceptions', label: 'Exceptions' }
      ]
    },
    auditor: {
      label: 'Auditor', banner: 'You are signed in as auditor. This view is read only.',
      tabs: [
        { id: 'overview', label: 'Overview' },
        { id: 'merchants', label: 'Merchants' },
        { id: 'payments', label: 'Payments' },
        { id: 'ledger', label: 'Ledger' },
        { id: 'settlements', label: 'Settlements' },
        { id: 'exceptions', label: 'Exceptions' }
      ]
    },
    merchant: {
      label: 'Merchant Portal', banner: '',
      tabs: [
        { id: 'overview', label: 'Overview' },
        { id: 'payments', label: 'Transactions' },
        { id: 'settlements', label: 'Settlements' },
        { id: 'ledger', label: 'Ledger statement' }
      ]
    }
  };

  function roleConfig() {
    return ROLES[currentUser()] || ROLES.auditor;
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

  function authHeader() {
    return 'Basic ' + sessionStorage.getItem(AUTH_KEY);
  }

  function currentUser() {
    return sessionStorage.getItem(USER_KEY) || '';
  }

  function canWrite() {
    return currentUser() === 'operator';
  }

  function canResolve() {
    return currentUser() === 'operator';
  }

  function api(path, options) {
    options = options || {};
    var headers = { 'Authorization': authHeader() };
    var body;
    if (options.json !== undefined) {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify(options.json);
    }
    if (options.idempotencyKey) headers['Idempotency-Key'] = options.idempotencyKey;
    return fetch(API + path, {
      method: options.method || 'GET',
      headers: headers,
      body: options.formData || body
    }).then(function (res) {
      if (res.status === 401) {
        var err = new Error('Your login was rejected. Sign in again.');
        err.unauthorized = true;
        throw err;
      }
      return res.text().then(function (text) {
        var data = null;
        try { data = text ? JSON.parse(text) : null; } catch (e) { data = null; }
        if (!res.ok) {
          var message = (data && data.message) || ('Request failed with status ' + res.status);
          var error = new Error(message);
          error.status = res.status;
          throw error;
        }
        return data;
      });
    }).catch(function (err) {
      if (err.unauthorized) signOut('Your login was rejected. Sign in again.');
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
      FAILED: 'chip-red', COMPLETED: 'chip-green', OPEN: 'chip-red', RESOLVED: 'chip-green'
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

  /* ---------- merchant list: API first, localStorage only as a fallback cache ---------- */

  // In-memory copy of the merchant list loaded from GET /api/v1/merchants.
  // Null until the first successful load; while null, the localStorage cache
  // (MERCHANTS_KEY) is the fallback, e.g. offline or against an older build
  // that has no merchant list endpoint.
  var apiMerchants = null;

  function loadMerchants() {
    try { return JSON.parse(localStorage.getItem(MERCHANTS_KEY) || '[]'); } catch (e) { return []; }
  }

  function saveMerchants(list) {
    localStorage.setItem(MERCHANTS_KEY, JSON.stringify(list));
  }

  // Effective merchant list: the API-loaded list when available, otherwise
  // the localStorage fallback cache.
  function merchantList() {
    return apiMerchants || loadMerchants();
  }

  // Loads the merchant list from GET /api/v1/merchants (one page of up to
  // 100) and refreshes the localStorage cache. On failure the promise still
  // resolves, with the fallback cache, so the console keeps working.
  function fetchMerchants() {
    return api('/merchants?page=0&size=100').then(function (page) {
      var list = (page && page.content) || [];
      apiMerchants = list;
      saveMerchants(list);
      return list;
    }).catch(function () {
      return merchantList();
    });
  }

  function addMerchantToIndex(m) {
    var entry = { id: m.id, merchantCode: m.merchantCode, name: m.name };
    if (apiMerchants && !apiMerchants.some(function (x) { return x.id === m.id; })) {
      apiMerchants.unshift(entry);
    }
    var list = loadMerchants();
    if (!list.some(function (x) { return x.id === m.id; })) {
      list.unshift(entry);
      saveMerchants(list);
    }
    return merchantList();
  }

  function merchantName(id) {
    var found = merchantList().find(function (x) { return x.id === id; });
    return found ? found.name : shortId(id);
  }

  function assignedMerchantId() {
    return localStorage.getItem(ASSIGNMENT_KEY) || '';
  }

  function fillMerchantSelects() {
    var list = merchantList();
    if (currentUser() === 'merchant') {
      var assigned = assignedMerchantId();
      list = list.filter(function (m) { return m.id === assigned; });
    }
    var options = list.map(function (m) {
      return '<option value="' + esc(m.id) + '">' + esc(m.name) + ' (' + esc(m.merchantCode) + ')</option>';
    }).join('');
    ['p-merchant', 's-merchant', 'ledger-merchant'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) el.innerHTML = options || '<option value="">No merchants saved yet</option>';
    });
    var filter = document.getElementById('p-filter-merchant');
    if (filter) {
      filter.innerHTML = '<option value="">All merchants</option>' + options;
    }
    var picker = document.getElementById('picker-merchant');
    if (picker) {
      var all = merchantList();
      picker.innerHTML = all.map(function (m) {
        return '<option value="' + esc(m.id) + '">' + esc(m.name) + ' (' + esc(m.merchantCode) + ')</option>';
      }).join('') || '<option value="">No merchants saved yet</option>';
    }
  }

  /* ---------- login ---------- */

  function signOut(message) {
    sessionStorage.removeItem(AUTH_KEY);
    sessionStorage.removeItem(USER_KEY);
    if (isConsolePage()) {
      window.location.href = '/login.html';
    } else {
      var errEl = document.getElementById('login-error');
      if (errEl && message) { errEl.textContent = message; errEl.hidden = false; }
    }
  }

  function tryLogin(user, pass) {
    var btn = document.getElementById('login-btn');
    setBusy(btn, true, 'Signing in…');
    sessionStorage.setItem(AUTH_KEY, btoa(user + ':' + pass));
    sessionStorage.setItem(USER_KEY, user);
    return api('/reconciliation/exceptions?size=1')
      .then(function () {
        window.location.href = '/console.html';
      })
      .catch(function (err) {
        sessionStorage.removeItem(AUTH_KEY);
        sessionStorage.removeItem(USER_KEY);
        var errEl = document.getElementById('login-error');
        if (errEl) {
          errEl.textContent = err.status === 401 ? 'Wrong username or password.' : err.message;
          errEl.hidden = false;
        }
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
    if (sessionStorage.getItem(AUTH_KEY) && sessionStorage.getItem(USER_KEY)) {
      window.location.href = '/console.html';
      return;
    }
    document.getElementById('login-form').addEventListener('submit', function (e) {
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
  }

  /* ---------- console shell ---------- */

  var sectionLoaders = {};
  var currentSection = '';

  function buildTabs() {
    var tabsEl = document.getElementById('tabs');
    if (!tabsEl) return;
    tabsEl.innerHTML = roleConfig().tabs.map(function (tab) {
      var badge = tab.id === 'exceptions' ? ' <span id="exc-badge" class="badge" hidden></span>' : '';
      return '<button type="button" class="tab" data-section="' + tab.id + '">' + esc(tab.label) + badge + '</button>';
    }).join('');
  }

  function showSection(name) {
    var allowed = roleConfig().tabs.some(function (t) { return t.id === name; });
    if (!allowed) name = roleConfig().tabs[0].id;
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

  function showApp() {
    var role = roleConfig();
    document.getElementById('whoami').textContent = 'Signed in as ' + currentUser() + ' (' + role.label.toLowerCase() + ')';
    var badge = document.getElementById('role-badge');
    badge.textContent = role.label;
    badge.hidden = false;
    document.querySelectorAll('.write-only').forEach(function (el) {
      el.hidden = !canWrite();
    });
    updateRoleBanner();
    buildTabs();
    fillMerchantSelects();
    // Load the merchant list from the API; selects and the overview refresh
    // from it once it arrives, and keep the localStorage cache until then.
    fetchMerchants().then(function () {
      fillMerchantSelects();
      updateRoleBanner();
      if (currentSection === 'overview') sectionLoaders.overview();
    });
    refreshExceptionBadge();
    showSection(role.tabs[0].id);
  }

  function updateRoleBanner() {
    var banner = document.getElementById('role-banner');
    if (!banner) return;
    var role = roleConfig();
    if (currentUser() === 'merchant') {
      var assigned = assignedMerchantId();
      if (assigned) {
        banner.innerHTML = 'Merchant Portal — showing data for <strong>' + esc(merchantName(assigned)) +
          '</strong>. <button type="button" class="btn btn-ghost btn-sm" id="switch-merchant">Switch merchant</button>';
        banner.hidden = false;
        return;
      }
      banner.hidden = true;
      return;
    }
    if (role.banner) {
      banner.textContent = role.banner;
      banner.hidden = false;
    } else {
      banner.hidden = true;
    }
  }

  function initConsolePage() {
    if (!sessionStorage.getItem(AUTH_KEY) || !sessionStorage.getItem(USER_KEY)) {
      window.location.href = '/login.html';
      return;
    }
    api('/reconciliation/exceptions?size=1')
      .then(showApp)
      .catch(function () { window.location.href = '/login.html'; });

    document.getElementById('logout-btn').addEventListener('click', function () { signOut(); });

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

    var banner = document.getElementById('role-banner');
    if (banner) {
      banner.addEventListener('click', function (e) {
        if (e.target && e.target.id === 'switch-merchant') {
          localStorage.removeItem(ASSIGNMENT_KEY);
          updateRoleBanner();
          showSection('overview');
        }
      });
    }

    bindSectionForms();
  }

  /* ---------- overview ---------- */

  sectionLoaders.overview = function () {
    var cards = document.getElementById('overview-cards');
    var recent = document.getElementById('overview-recent');
    var picker = document.getElementById('merchant-picker');
    var title = document.getElementById('overview-title');
    if (currentUser() === 'merchant') {
      var assigned = assignedMerchantId();
      if (!assigned) {
        if (picker) picker.hidden = false;
        if (title) title.textContent = 'Overview';
        cards.innerHTML = '';
        recent.innerHTML = '';
        return;
      }
      if (picker) picker.hidden = true;
      if (title) title.textContent = 'Overview — ' + merchantName(assigned);
    } else {
      if (picker) picker.hidden = true;
      if (title) title.textContent = 'Overview';
    }
    cards.innerHTML = '<div class="stat-card"><p class="stat-label">Loading</p><p class="stat-value">…</p></div>';
    recent.innerHTML = '';
    var scoped = currentUser() === 'merchant' && assignedMerchantId();
    var paymentsQuery = scoped
      ? '/payments?merchantId=' + assignedMerchantId() + '&page=0&size=100'
      : '/payments?page=0&size=100';
    Promise.all([
      api(paymentsQuery),
      api('/reconciliation/exceptions?status=OPEN&size=1')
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
          statCard('Merchants', merchantList().length, apiMerchants ? 'loaded from the server' : 'from this browser\'s saved list') +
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

  function statCard(label, value, sub) {
    return '<div class="stat-card"><p class="stat-label">' + esc(label) + '</p><p class="stat-value">' +
      esc(value) + '</p><p class="stat-sub">' + esc(sub) + '</p></div>';
  }

  /* ---------- merchants ---------- */

  sectionLoaders.merchants = function () {
    renderMerchantList();
    // Refresh the list from the API; the cached list above renders first so
    // the section is never blank while the request is in flight.
    fetchMerchants().then(function () {
      renderMerchantList();
      fillMerchantSelects();
    });
  };

  function renderMerchantList() {
    var list = merchantList();
    var box = document.getElementById('merchant-list');
    if (!box) return;
    if (!list.length) {
      box.innerHTML = emptyState('No merchants yet', 'Create one with the form, or register one by ID.');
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
    if (wrap) wrap.hidden = currentUser() === 'merchant';
    var title = document.getElementById('payments-title');
    if (title) title.textContent = currentUser() === 'merchant' ? 'Transactions' : 'Payments';
    loadPayments();
  };

  function loadPayments() {
    var box = document.getElementById('payment-list');
    if (!box) return;
    var status = document.getElementById('p-filter-status').value;
    var merchantId = currentUser() === 'merchant'
      ? assignedMerchantId()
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
    if (canWrite()) {
      if (p.status === 'CREATED') {
        actions += '<button class="btn btn-secondary btn-sm" type="button" data-act="authorize" data-id="' + p.id + '">Authorize</button>';
        actions += '<button class="btn btn-ghost btn-sm" type="button" data-act="void" data-id="' + p.id + '">Void</button>';
      } else if (p.status === 'AUTHORIZED') {
        actions += '<button class="btn btn-primary btn-sm" type="button" data-act="capture" data-id="' + p.id + '" data-amount="' + p.amountPaise + '">Capture</button>';
        actions += '<button class="btn btn-ghost btn-sm" type="button" data-act="void" data-id="' + p.id + '">Void</button>';
      } else if (p.status === 'CAPTURED' || p.status === 'PARTIALLY_REFUNDED') {
        actions += '<button class="btn btn-secondary btn-sm" type="button" data-act="refund" data-id="' + p.id + '" data-amount="' + p.refundablePaise + '">Refund</button>';
      }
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
    if (title) title.textContent = currentUser() === 'merchant' ? 'Ledger statement' : 'Ledger';
    if (currentUser() === 'merchant' && assignedMerchantId()) {
      loadLedger(assignedMerchantId(), document.getElementById('ledger-view'));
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
      '<dt>Period</dt><dd>' + esc(s.periodStart) + ' to ' + esc(s.periodEnd) + '</dd>' +
      '<dt>Gross</dt><dd>' + rupees(s.grossAmountPaise) + '</dd>' +
      '<dt>Fees</dt><dd>' + rupees(s.feeAmountPaise) + '</dd>' +
      '<dt>Refunds</dt><dd>' + rupees(s.refundAmountPaise) + '</dd>' +
      '<dt>Net payable</dt><dd>' + rupees(s.netPayablePaise) + '</dd>' +
      '<dt>Items</dt><dd>' + s.itemCount + '</dd></dl></div>' +
      (items ? tableHtml(['Payment', 'Gross', 'Fee', 'Refund', 'Net'], items) :
        emptyState('No items in this settlement', 'The period had no captured payments waiting to settle.'));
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
            if (canResolve() && ex.status === 'OPEN') {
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

  /* ---------- form bindings (console page only) ---------- */

  function bindSectionForms() {
    var merchantForm = document.getElementById('merchant-form');
    if (merchantForm) merchantForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!canWrite()) { showError('Your login is read only. Sign in as operator to create merchants.'); return; }
      var code = document.getElementById('m-code').value.trim();
      var name = document.getElementById('m-name').value.trim();
      var email = document.getElementById('m-email').value.trim();
      if (!code || !name) { showError('Merchant code and name are required.'); return; }
      var btn = document.getElementById('m-submit');
      setBusy(btn, true, 'Creating…');
      api('/merchants', { method: 'POST', json: { merchantCode: code, name: name, email: email || null } })
        .then(function (m) {
          addMerchantToIndex(m);
          fillMerchantSelects();
          renderMerchantList();
          showNote('Merchant ' + m.name + ' created.');
          e.target.reset();
        })
        .catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });

    var byIdForm = document.getElementById('merchant-by-id-form');
    if (byIdForm) byIdForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var id = document.getElementById('m-by-id').value.trim();
      if (!id) return;
      api('/merchants/' + encodeURIComponent(id))
        .then(function (m) {
          addMerchantToIndex(m);
          fillMerchantSelects();
          renderMerchantList();
          showNote('Merchant ' + m.name + ' added to your saved list.');
          e.target.reset();
        })
        .catch(function (err) { showError(err.message); });
    });

    var merchantList = document.getElementById('merchant-list');
    if (merchantList) merchantList.addEventListener('click', function (e) {
      var btn = e.target.closest('[data-ledger]');
      if (!btn) return;
      loadLedger(btn.dataset.ledger, document.getElementById('merchant-ledger-view'));
    });

    var pickerForm = document.getElementById('merchant-picker-form');
    if (pickerForm) pickerForm.addEventListener('submit', function (e) {
      e.preventDefault();
      var id = document.getElementById('picker-merchant').value;
      if (!id) { showError('Pick a merchant first.'); return; }
      localStorage.setItem(ASSIGNMENT_KEY, id);
      updateRoleBanner();
      showSection('overview');
    });

    var paymentForm = document.getElementById('payment-form');
    if (paymentForm) paymentForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!canWrite()) { showError('Your login is read only. Sign in as operator to create payments.'); return; }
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
        }).catch(function (err) { showError(err.message); })
          .finally(function () { setBusy(btn, false); });
      }
    });

    var ledgerLoad = document.getElementById('ledger-load');
    if (ledgerLoad) ledgerLoad.addEventListener('click', function () {
      var id = document.getElementById('ledger-merchant').value;
      if (!id) { showError('Save a merchant first, then pick it here.'); return; }
      loadLedger(id, document.getElementById('ledger-view'));
    });

    var settlementForm = document.getElementById('settlement-form');
    if (settlementForm) settlementForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!canWrite()) { showError('Your login is read only. Sign in as operator to build settlements.'); return; }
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

    var importForm = document.getElementById('import-form');
    if (importForm) importForm.addEventListener('submit', function (e) {
      e.preventDefault();
      if (!canWrite()) { showError('Your login is read only. Sign in as operator to import statements.'); return; }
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
        json: { resolutionNotes: notes.trim(), assignedTo: currentUser() }
      }).then(function () {
        showNote('Exception resolved.');
        loadExceptions();
        refreshExceptionBadge();
      }).catch(function (err) { showError(err.message); })
        .finally(function () { setBusy(btn, false); });
    });
  }

  /* ---------- boot ---------- */

  if (isLoginPage()) {
    initLoginPage();
  } else if (isConsolePage()) {
    initConsolePage();
  }
})();
