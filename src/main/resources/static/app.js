'use strict';
const $ = id => document.getElementById(id);
const t = I18n.t;
I18n.apply();
let token = '';
let refreshing = false;
let workspaceRevision = 0;
let exams = [];
let organizations = [];
let issuedTokens = [];
let deliveryOverview = null;
let activePage = 'exams';
// The search applied to the exam history; the form fields only take effect on Search.
let examSearch = new URLSearchParams();
const pageDefinitions = {
  exams: ['navExams', 'examsDescription', 'workflow'],
  upload: ['navUpload', 'uploadDescription', 'workflow'],
  deliveries: ['navDeliveries', 'deliveriesDescription', 'workflow'],
  organizations: ['manageOrganizations', 'organizationsDescription', 'administration'],
  tokens: ['navTokens', 'tokensDescription', 'administration'],
  session: ['navSession', 'sessionDescription', 'accountSection']
};
const pagination = Object.fromEntries(['exams', 'deliveries', 'organizations', 'tokens'].map(name =>
  [name, { page: 0, displayedPage: 0, size: 20, displayedSize: 20, total: 0, pages: 1, busy: false, loaded: false }]));
const retryingJobs = new Set();
const retryMessages = new Map();
let deliveryRevision = 0;
const redeliveringExams = new Set();
const redeliveryMessages = new Map();
const requestedRedeliveries = new Set();

function initializePagination() {
  document.querySelectorAll('[data-pagination]').forEach((container, index) => {
    const name = container.dataset.pagination;
    container.setAttribute('role', 'navigation');
    container.setAttribute('aria-label', t('paginationFor', { name: t(pageDefinitions[name][0]) }));
    const summary = element('span', 'pagination-summary', '');
    summary.setAttribute('role', 'status');
    const tools = element('div', 'pagination-tools', '');
    const label = element('label', 'page-size', '');
    label.append(element('span', '', t('perPage')));
    const size = document.createElement('select');
    size.setAttribute('aria-label', t('perPage'));
    [10, 20, 50].forEach(value => size.add(new Option(String(value), String(value))));
    size.value = '20';
    size.addEventListener('change', () => changePage(name, 0, Number(size.value)));
    label.append(size);
    const buttons = element('div', 'page-buttons', '');
    for (const [action, key, text] of [['first', 'firstPage', '«'], ['previous', 'previousPage', '‹'],
      ['numbers', '', ''], ['next', 'nextPage', '›'], ['last', 'lastPage', '»']]) {
      if (action === 'numbers') { buttons.append(element('span', 'page-buttons page-numbers', '')); continue; }
      const button = element('button', `secondary ${action === 'first' || action === 'last' ? 'page-edge' : ''}`, text);
      button.type = 'button';
      button.dataset.action = action;
      button.setAttribute('aria-label', t(key));
      button.title = t(key);
      button.addEventListener('click', () => {
        const state = pagination[name];
        changePage(name, { first: 0, previous: state.page - 1, next: state.page + 1, last: state.pages - 1 }[action]);
      });
      if (index % 2 === 0) button.id = `${name}-${action}`;
      buttons.append(button);
    }
    if (index % 2 === 0) summary.id = `${name}-page`;
    tools.append(label, buttons);
    container.append(summary, tools);
  });
  Object.keys(pagination).forEach(updatePagination);
}

function updatePagination(name) {
  const state = pagination[name];
  document.querySelectorAll(`[data-pagination="${name}"]`).forEach(container => {
    container.querySelector('.pagination-summary').textContent = state.loaded
      ? t(name === 'exams' ? 'examPage' : 'listPage', { page: state.displayedPage + 1, pages: state.pages, total: state.total })
      : t('loadingList');
    const size = container.querySelector('select');
    size.value = String(state.size);
    size.disabled = state.busy || !state.loaded;
    container.querySelectorAll('[data-action]').forEach(button => {
      const start = ['first', 'previous'].includes(button.dataset.action);
      button.disabled = state.busy || !state.loaded || (start ? state.page === 0 : state.page >= state.pages - 1);
    });
    const numbers = container.querySelector('.page-numbers');
    // Keep focused controls in place when the same page is refreshed.
    const signature = `${state.displayedPage}/${state.pages}`;
    if (numbers.dataset.signature === signature) {
      numbers.querySelectorAll('button').forEach(button => { button.disabled = state.busy || !state.loaded; });
      return;
    }
    numbers.dataset.signature = signature;
    const first = Math.max(0, Math.min(state.displayedPage - 1, state.pages - 3));
    numbers.replaceChildren(...Array.from({ length: Math.min(3, state.pages) }, (_, offset) => {
      const page = first + offset;
      const button = element('button', page === state.displayedPage ? 'secondary current' : 'quiet', String(page + 1));
      button.type = 'button';
      button.disabled = state.busy || !state.loaded;
      button.setAttribute('aria-label', t('goToPage', { page: page + 1 }));
      if (page === state.displayedPage) button.setAttribute('aria-current', 'page');
      button.addEventListener('click', () => changePage(name, page));
      return button;
    }));
  });
}

function changePage(name, page, size = pagination[name].size) {
  const state = pagination[name];
  if (state.busy || page < 0 || page >= state.pages) return;
  state.page = page;
  state.size = size;
  if (name === 'exams') void refreshWorkspace();
  else if (name === 'deliveries') void refreshDeliveries();
  else if (name === 'organizations') renderOrganizations();
  else renderTokens();
}

function localPage(name, entries) {
  const state = pagination[name];
  state.total = entries.length;
  state.pages = Math.max(1, Math.ceil(state.total / state.size));
  state.page = Math.min(state.page, state.pages - 1);
  state.displayedPage = state.page;
  state.displayedSize = state.size;
  state.loaded = true;
  updatePagination(name);
  return entries.slice(state.page * state.size, (state.page + 1) * state.size);
}

async function refreshActivePage() {
  if (!token) return;
  try {
    if (activePage === 'exams') await refreshWorkspace();
    else if (activePage === 'deliveries') await refreshDeliveries();
    else if (activePage === 'upload') await refreshExams();
    else if (activePage === 'organizations') await refreshOrganizations();
    else if (activePage === 'tokens') await refreshTokens();
  } catch (error) { if (token) $('workspace-status').textContent = I18n.error(error.message); }
}

function showPage(focus = true) {
  if (!token) return;
  const route = location.hash.replace(/^#\/?/, '');
  activePage = Object.hasOwn(pageDefinitions, route) ? route : 'exams';
  if (location.hash !== `#/${activePage}`) history.replaceState(null, '', `#/${activePage}`);
  const [heading, description, category] = pageDefinitions[activePage];
  $('page-heading').textContent = t(heading);
  $('page-description').textContent = t(description);
  $('page-eyebrow').textContent = t(category);
  $('workspace-status').textContent = '';
  document.title = `${t(heading)} · HyperQ`;
  document.querySelectorAll('[data-page]').forEach(page => { page.hidden = page.dataset.page !== activePage; });
  document.querySelectorAll('[data-route]').forEach(link => {
    if (link.dataset.route === activePage) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  });
  if (focus) { $('page-heading').focus({ preventScroll: true }); window.scrollTo(0, 0); }
}

window.addEventListener('hashchange', () => {
  showPage();
  void refreshActivePage();
});
document.querySelector('.skip-link').addEventListener('click', event => {
  event.preventDefault();
  $('page-heading').focus();
});
initializePagination();

async function api(path, options = {}) {
  const requestToken = token;
  const headers = new Headers(options.headers || {});
  if (requestToken) headers.set('Authorization', `Bearer ${requestToken}`);
  const response = await fetch(path, { ...options, headers, cache: 'no-store' });
  const body = await response.json().catch(() => ({}));
  if (!response.ok) {
    if (response.status === 401 && requestToken && requestToken === token) reset(t('sessionExpired'));
    throw new Error(I18n.error(body.message || t('requestFailed', { status: response.status })));
  }
  return body;
}

function reset(message = '') {
  workspaceRevision++;
  deliveryRevision++;
  refreshing = false;
  for (const [name, state] of Object.entries(pagination)) {
    Object.assign(state, { page: 0, displayedPage: 0, size: 20, displayedSize: 20, total: 0, pages: 1, busy: false, loaded: false });
    updatePagination(name);
  }
  retryingJobs.clear();
  retryMessages.clear();
  redeliveringExams.clear();
  redeliveryMessages.clear();
  requestedRedeliveries.clear();
  token = '';
  $('token').value = '';
  $('issued-tokens').replaceChildren();
  $('organizations').replaceChildren();
  $('organization-status').textContent = '';
  $('organization-name').value = '';
  $('organization-id').value = '';
  $('token-org').replaceChildren(new Option(t('selectOrganization'), ''), new Option(t('newOrganization'), '__new__'));
  $('token-org-name').value = '';
  updateOrganizationInput();
  $('issued-token-status').textContent = '';
  $('exams').replaceChildren();
  examSearch = new URLSearchParams();
  $('exam-search').reset();
  $('exam-search-org').replaceChildren(new Option(t('allOrganizations'), ''));
  $('exam-search-org-field').hidden = true;
  $('deliveries').replaceChildren();
  $('delivery-summary').textContent = '';
  ['delivery-enabled', 'delivery-waiting', 'delivery-retrying'].forEach(id => { $(id).textContent = '—'; });
  ['exams', 'deliveries'].forEach(id => { $(id).setAttribute('aria-busy', 'false'); });
  deliveryOverview = null;
  $('file').value = '';
  updateUploadType();
  exams = [];
  organizations = [];
  issuedTokens = [];
  ['login-form', 'upload-form', 'issue-token-form', 'organization-form'].forEach(id => $(id).reset());
  ['organization-search', 'token-search', 'token-user', 'token-expires'].forEach(id => { $(id).value = ''; });
  ['workspace-status', 'upload-status', 'exams-status', 'token-status', 'expiry'].forEach(id => { $(id).textContent = ''; });
  ['organization-create', 'token-create'].forEach(id => { $(id).open = false; });
  document.title = t('title');
  document.querySelector('.skip-link').hidden = true;
  $('account').hidden = true;
  $('account').textContent = '';
  $('exam-select').replaceChildren(new Option(t('matchAutomatically'), ''));
  $('upload-org').replaceChildren(new Option(t('selectOrganization'), ''));
  $('upload-org').disabled = false;
  $('workspace').hidden = true;
  $('logout').hidden = true;
  $('login-panel').hidden = false;
  $('login-error').textContent = message;
  $('password').value = '';
}

$('login-form').addEventListener('submit', async event => {
  event.preventDefault();
  $('login-button').disabled = true;
  $('login-error').textContent = '';
  try {
    const result = await api('/api/auth/token', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ username: $('username').value, password: $('password').value }) });
    token = result.accessToken;
    $('token').value = token;
    $('token').type = 'password';
    $('show-token').textContent = t('show');
    $('token-status').textContent = '';
    $('expiry').textContent = t('tokenExpiry', { time: new Date(result.expiresAt).toLocaleString(I18n.locale) });
    $('account').textContent = $('username').value;
    $('password').value = '';
    $('login-panel').hidden = true;
    $('workspace').hidden = false;
    $('logout').hidden = false;
    $('account').hidden = false;
    document.querySelector('.skip-link').hidden = false;
    showPage();
    updateUploadType();
    setDefaultExpiry();
    try { await refreshOrganizations(); }
    catch (error) { if (token) $('workspace-status').textContent = I18n.error(error.message); }
    await refreshActivePage();
  } catch (error) { $('login-error').textContent = I18n.error(error.message); }
  finally { $('login-button').disabled = false; }
});

$('logout').addEventListener('click', async () => {
  try { await api('/api/auth/logout', { method: 'POST' }); reset(); }
  catch (error) { $('workspace-status').textContent = t('signOutFailed', { message: I18n.error(error.message) }); }
});
$('copy-token').addEventListener('click', async () => {
  try { await navigator.clipboard.writeText(token); $('token-status').textContent = t('tokenCopied'); }
  catch { $('token-status').textContent = t('copyTokenManually'); $('token').type = 'text'; $('token').select(); }
});
$('show-token').addEventListener('click', () => {
  const reveal = $('token').type === 'password';
  $('token').type = reveal ? 'text' : 'password';
  $('show-token').textContent = t(reveal ? 'hide' : 'show');
});

function setDefaultExpiry() {
  const expiry = new Date(Date.now() + 8 * 60 * 60 * 1000);
  $('token-expires').value = new Date(expiry.getTime() - expiry.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
}

function updateOrganizationInput() {
  const creating = $('token-org').value === '__new__';
  $('token-org-name').hidden = !creating;
  $('token-org-name').required = creating;
}

$('token-org').addEventListener('change', updateOrganizationInput);

async function refreshOrganizations(selectedId = '', previousId = '') {
  if (!token) return;
  const activeToken = token;
  const entries = await api('/api/organizations');
  if (activeToken !== token) return;
  organizations = entries;
  renderOrganizations();
  const selected = previousId ? ($('token-org').value === previousId ? selectedId : $('token-org').value)
    : selectedId || $('token-org').value;
  $('token-org').replaceChildren(new Option(t('selectOrganization'), ''),
    ...entries.map(org => new Option(org.name, org.id)),
    new Option(t('newOrganization'), '__new__'));
  $('token-org').value = [...$('token-org').options].some(option => option.value === selected) ? selected : entries.length ? entries[0].id : '__new__';
  const uploadSelected = previousId && $('upload-org').value === previousId ? selectedId : $('upload-org').value;
  $('upload-org').replaceChildren(new Option(t('selectOrganization'), ''),
    ...entries.map(org => new Option(org.name, org.id)));
  $('upload-org').value = entries.some(org => org.id === uploadSelected) ? uploadSelected : entries[0]?.id || '';
  const searchSelected = previousId && $('exam-search-org').value === previousId ? selectedId : $('exam-search-org').value;
  $('exam-search-org').replaceChildren(new Option(t('allOrganizations'), ''),
    ...entries.map(org => new Option(org.name, org.id)));
  $('exam-search-org').value = entries.some(org => org.id === searchSelected) ? searchSelected : '';
  $('exam-search-org-field').hidden = !entries.length;
  if (previousId && examSearch.get('orgId') === previousId) examSearch.set('orgId', selectedId);
  updateUploadOrganization();
  updateOrganizationInput();
}

$('refresh-organizations').addEventListener('click', async () => {
  try { await refreshOrganizations(); await refreshTokens(); await refreshWorkspace(); }
  catch (error) { $('organization-status').textContent = I18n.error(error.message); }
});

$('organization-form').addEventListener('submit', async event => {
  event.preventDefault();
  $('create-organization').disabled = true;
  try {
    const organization = await api('/api/organizations', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: $('organization-id').value.trim() || null, name: $('organization-name').value.trim() }) });
    $('organization-name').value = '';
    $('organization-id').value = '';
    await refreshOrganizations(organization.id);
    $('organization-status').textContent = t('organizationCreated', { name: organization.name });
  } catch (error) { $('organization-status').textContent = I18n.error(error.message); }
  finally { $('create-organization').disabled = false; }
});

function renderOrganizations() {
  const query = $('organization-search').value.trim().toLocaleLowerCase(I18n.locale);
  const entries = organizations.filter(org => `${org.name} ${org.id}`.toLocaleLowerCase(I18n.locale).includes(query));
  const nodes = localPage('organizations', entries).map(org => {
    const row = element('div', 'organization-row', '');
    const info = element('div', 'organization-info', '');
    info.append(element('strong', '', org.name), element('span', 'hint organization-id', t('organizationIdValue', { id: org.id })),
      element('span', 'hint', t('organizationUsage', {
      exams: org.examCount || 0, tokens: org.tokenCount || 0
    })));
    const actions = element('div', 'organization-actions', '');
    const edit = element('button', 'secondary', t('edit'));
    const remove = element('button', 'quiet danger', t('delete'));
    remove.disabled = !!(org.examCount || org.tokenCount);
    if (remove.disabled) remove.title = t('organizationInUse');
    actions.append(edit, remove);
    const editor = element('form', 'organization-editor', '');
    editor.hidden = true;
    const name = document.createElement('input');
    name.value = org.name; name.required = true; name.maxLength = 150;
    name.id = `organization-name-${org.id}`;
    const id = document.createElement('input');
    id.value = org.id; id.required = true; id.maxLength = 36;
    id.pattern = '[A-Za-z0-9][A-Za-z0-9_\\-]{0,35}';
    id.id = `organization-id-${org.id}`;
    const idField = element('div', '', '');
    const idLabel = element('label', '', t('organizationId'));
    idLabel.htmlFor = id.id;
    idField.append(idLabel, id);
    const nameField = element('div', '', '');
    const nameLabel = element('label', '', t('organizationName'));
    nameLabel.htmlFor = name.id;
    nameField.append(nameLabel, name);
    const hint = element('p', 'hint organization-edit-hint', t('organizationIdEditHint'));
    const save = element('button', '', t('save'));
    save.type = 'submit';
    const cancel = element('button', 'quiet', t('cancel'));
    cancel.type = 'button';
    cancel.addEventListener('click', () => { editor.hidden = true; info.hidden = false; actions.hidden = false; });
    editor.append(idField, nameField, save, cancel, hint);
    edit.addEventListener('click', () => {
      id.value = org.id; name.value = org.name;
      editor.hidden = false; info.hidden = true; actions.hidden = true; id.focus();
    });
    editor.addEventListener('submit', async event => {
      event.preventDefault(); save.disabled = true;
      try {
        const updated = await api(`/api/organizations/${org.id}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ id: id.value.trim(), name: name.value.trim() }) });
        await refreshOrganizations(updated.id, org.id); await refreshTokens(); await refreshWorkspace();
        $('organization-status').textContent = t('organizationUpdated', { name: updated.name });
      } catch (error) { $('organization-status').textContent = I18n.error(error.message); }
      finally { save.disabled = false; }
    });
    const confirmation = element('div', 'organization-confirmation', '');
    confirmation.hidden = true;
    const confirm = element('button', 'danger', t('deleteOrganization'));
    const keep = element('button', 'quiet', t('cancel'));
    confirmation.append(element('p', 'hint', t('deleteOrganizationConfirm', { name: org.name })), confirm, keep);
    keep.addEventListener('click', () => { confirmation.hidden = true; });
    remove.addEventListener('click', () => { confirmation.hidden = false; });
    confirm.addEventListener('click', async () => {
      confirm.disabled = true;
      try {
        await api(`/api/organizations/${org.id}`, { method: 'DELETE' });
        await refreshOrganizations();
        $('organization-status').textContent = t('organizationDeleted', { name: org.name });
      } catch (error) { $('organization-status').textContent = I18n.error(error.message); }
      finally { confirm.disabled = false; }
    });
    row.append(info, actions, editor, confirmation);
    return row;
  });
  if (!nodes.length) nodes.push(element('p', 'empty', t(query ? 'noMatches' : 'noOrganizations')));
  $('organizations').replaceChildren(...nodes);
}

$('issue-token-form').addEventListener('submit', async event => {
  event.preventDefault();
  $('issue-token-button').disabled = true;
  $('issued-token-status').textContent = '';
  try {
    const username = $('token-user').value.trim();
    const expiresAt = new Date($('token-expires').value).toISOString();
    const creating = $('token-org').value === '__new__';
    const organization = creating ? { organizationName: $('token-org-name').value.trim() } : { orgId: $('token-org').value };
    const issued = await api('/api/tokens', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ username, expiresAt, ...organization }) });
    pagination.tokens.page = 0;
    $('token-search').value = '';
    $('issued-token-status').textContent = t('tokenCreated', { username });
    $('token-user').value = '';
    $('token-org-name').value = '';
    setDefaultExpiry();
    await refreshOrganizations(issued.orgId);
    await refreshTokens();
  } catch (error) { $('issued-token-status').textContent = I18n.error(error.message); }
  finally { $('issue-token-button').disabled = false; }
});
$('refresh-tokens').addEventListener('click', refreshTokens);

async function refreshTokens() {
  if (!token) return;
  const activeToken = token;
  try {
    const entries = await api('/api/tokens');
    if (activeToken !== token) return;
    issuedTokens = entries;
    renderTokens();
  } catch (error) { if (activeToken === token) $('issued-token-status').textContent = I18n.error(error.message); }
}

function renderTokens() {
  const query = $('token-search').value.trim().toLocaleLowerCase(I18n.locale);
  const entries = issuedTokens.filter(entry => `${entry.username} ${entry.organizationName || ''}`.toLocaleLowerCase(I18n.locale).includes(query));
  const nodes = localPage('tokens', entries).map(entry => {
    const row = element('div', 'issued-token', '');
    const info = element('div', 'issued-token-info', '');
    const state = t(entry.revokedAt ? 'revoked' : new Date(entry.expiresAt) <= new Date() ? 'expired' : 'active');
    info.append(element('strong', '', entry.username), element('span', 'hint', `${entry.organizationName || t('unassigned')} · ${state} · ${new Date(entry.expiresAt).toLocaleString(I18n.locale)}`));
    const value = document.createElement('input');
    value.type = 'password';
    value.readOnly = true;
    value.value = entry.token;
    value.setAttribute('aria-label', t('tokenForUser', { username: entry.username }));
    const actions = element('div', 'token-actions', '');
    const show = element('button', 'quiet', t('show'));
    show.type = 'button';
    show.addEventListener('click', () => {
      value.type = value.type === 'password' ? 'text' : 'password';
      show.textContent = t(value.type === 'password' ? 'show' : 'hide');
    });
    const copy = element('button', 'secondary', t('copy'));
    copy.type = 'button';
    copy.addEventListener('click', async () => {
      try { await navigator.clipboard.writeText(entry.token); $('issued-token-status').textContent = t('userTokenCopied', { username: entry.username }); }
      catch { value.type = 'text'; value.select(); $('issued-token-status').textContent = t('copyTokenManually'); }
    });
    const revoke = element('button', 'quiet danger', t('revoke'));
    revoke.type = 'button';
    revoke.disabled = !!entry.revokedAt;
    revoke.addEventListener('click', async () => {
      try { await api(`/api/tokens/${entry.id}`, { method: 'DELETE' }); $('issued-token-status').textContent = t('userTokenRevoked', { username: entry.username }); await refreshTokens(); }
      catch (error) { $('issued-token-status').textContent = I18n.error(error.message); }
    });
    actions.append(show, copy, revoke);
    row.append(info, value, actions);
    return row;
  });
  if (!nodes.length) nodes.push(element('p', 'empty', t(query ? 'noMatches' : 'noTokens')));
  $('issued-tokens').replaceChildren(...nodes);
}

$('organization-search').addEventListener('input', () => { pagination.organizations.page = 0; renderOrganizations(); });
$('token-search').addEventListener('input', () => { pagination.tokens.page = 0; renderTokens(); });

$('upload-form').addEventListener('submit', async event => {
  event.preventDefault();
  const file = $('file').files[0];
  if (!file || !/\.(zip|pdf)$/i.test(file.name) || !file.size || file.size > 200 * 1024 * 1024) { $('upload-status').textContent = t('invalidUpload'); return; }
  const isPdf = /\.pdf$/i.test(file.name);
  $('upload-button').disabled = true;
  $('upload-status').textContent = t(isPdf ? 'uploadingPdf' : 'uploadingPackage');
  const data = new FormData();
  data.append('file', file);
  if (!isPdf) data.append('type', $('type').value);
  const existingExamId = $('exam-select').value;
  if (existingExamId) data.append('examId', existingExamId);
  data.append('orgId', $('upload-org').value);
  try {
    const result = await api(isPdf ? '/api/pdfs' : '/api/jobs', { method: 'POST', body: data });
    $('upload-status').textContent = isPdf ? ({
      WAITING_XML: t('pdfWaiting'),
      STORED: t('pdfStored', { type: I18n.type(result.analysisType) }),
      RETRY: t('pdfRetry'),
    }[result.status] || t('pdfAccepted')) : ({
      SUCCEEDED: t('recordingAlreadyAnalyzed'),
      RUNNING: t('recordingAlreadyRunning'),
      RETRY: t('recordingAwaitingRetry')
    }[result.job.status] || t('packageAccepted'));
    $('file').value = '';
    updateUploadType();
    await refreshOrganizations();
    await refreshWorkspace();
  } catch (error) { $('upload-status').textContent = I18n.error(error.message); }
  finally { $('upload-button').disabled = false; }
});
$('refresh').addEventListener('click', refreshWorkspace);
$('refresh-deliveries').addEventListener('click', refreshDeliveries);

function updateUploadType() {
  const isPdf = /\.pdf$/i.test($('file').files[0]?.name || '');
  $('type').disabled = isPdf;
  $('type').setAttribute('aria-describedby', isPdf ? 'pdf-hint' : '');
  if (isPdf) $('type').value = 'AUTO';
  $('exam-select').disabled = !isPdf;
  if (!isPdf) $('exam-select').value = '';
  const automatic = $('exam-select').options[0];
  if (automatic) automatic.textContent = t(isPdf ? 'matchAutomatically' : 'newXmlExam');
  updateUploadOrganization();
}

$('file').addEventListener('change', updateUploadType);

function updateUploadOrganization() {
  const selectedExam = exams.find(exam => exam.id === $('exam-select').value);
  $('upload-org').disabled = !!selectedExam?.orgId;
  if (selectedExam?.orgId) $('upload-org').value = selectedExam.orgId;
}

$('exam-select').addEventListener('change', updateUploadOrganization);

async function refreshExams() {
  if (!token) return;
  const activeToken = token;
  const entries = await api('/api/exams');
  if (activeToken !== token) return;
  const selected = $('exam-select').value;
  exams = entries;
  const isPdf = /\.pdf$/i.test($('file').files[0]?.name || '');
  $('exam-select').replaceChildren(new Option(t(isPdf ? 'matchAutomatically' : 'newXmlExam'), ''), ...entries.map(exam => {
    const patient = exam.patientName || exam.patientId || t('unknownPatient');
    const organization = organizations.find(org => org.id === exam.orgId)?.name || t('unassigned');
    const time = exam.examTime ? new Date(exam.examTime).toLocaleString(I18n.locale) : t('unknownTime');
    const age = exam.ageYears == null ? '' : ` · ${t('age', { age: exam.ageYears })}`;
    const type = exam.type ? I18n.type(exam.type) : t('waitingXml');
    return new Option(`${patient}${age} · ${organization} · ${time} · ${type}`, exam.id);
  }));
  $('exam-select').value = entries.some(exam => exam.id === selected) ? selected : '';
  $('exam-select').disabled = !isPdf;
  updateUploadOrganization();
}

function element(tag, className, text) {
  const node = document.createElement(tag);
  node.className = className;
  node.textContent = text;
  return node;
}

function formatDuration(milliseconds) {
  if (milliseconds < 1000) return t('durationMilliseconds', { value: milliseconds });
  const seconds = Math.round(milliseconds / 100) / 10;
  const minutes = Math.floor(seconds / 60);
  const remainder = (seconds % 60).toFixed(1);
  return minutes ? t('durationMinutes', { minutes, seconds: remainder }) : t('durationSeconds', { value: remainder });
}

async function downloadArtifact(path) {
  try {
    const download = await api(path);
    const url = new URL(download.url);
    if (url.protocol !== 'https:') throw new Error(t('invalidDownload'));
    window.location.assign(url.href);
  } catch (error) { $('exams-status').textContent = I18n.error(error.message); }
}

function renderRecording(view, examView, headerActions) {
  const job = view.job;
  const row = element('div', 'recording', '');
  const header = element('div', 'recording-header', '');
  const info = element('div', '', '');
  const type = I18n.type(job.analysisType || job.requestedType);
  const time = job.recordingTime ? ` · ${new Date(job.recordingTime).toLocaleTimeString(I18n.locale)}` : '';
  const duration = job.analysisDurationMs == null ? '' : ` · ${t('analysisDuration', { duration: formatDuration(job.analysisDurationMs) })}`;
  const attempts = job.attemptCount ? ` · ${t('analysisAttempts', { count: job.attemptCount })}` : '';
  const xml = view.inputs.find(input => /\.xml$/i.test(input.fileName));
  info.append(element('div', 'job-name', `${t('recordingHeading', { type })}${time}`),
    element('div', 'job-file', t(xml ? 'xmlFileName' : 'uploadedFileName', { filename: xml?.fileName || job.originalName })),
    element('div', 'job-meta', `${t('uploadedPackageName', { filename: job.originalName })}${duration}${attempts}`));
  header.append(info, element('span', `job-state ${job.status}`, t(`status${job.status}`)));
  const details = element('div', 'job-details', '');
  if (job.errorMessage) details.append(element('p', 'job-error', I18n.error(job.errorMessage)));
  if (!retryingJobs.has(job.id) && !['FAILED', 'SUCCEEDED', 'QUEUED'].includes(job.status)) retryMessages.delete(job.id);
  const message = retryMessages.get(job.id);
  const feedback = element('p', message?.error ? 'job-feedback error' : 'job-feedback hint', message?.text || '');
  feedback.setAttribute('role', 'status');
  feedback.hidden = !message;
  details.append(feedback);
  if (job.status === 'RETRY' && job.retryAt) details.append(element('p', 'hint',
    t('nextRetry', { time: new Date(job.retryAt).toLocaleString(I18n.locale) })));
  const actions = element('div', 'job-actions', '');
  if ((job.status === 'FAILED' || job.status === 'SUCCEEDED') && job.analysisType !== 'CCT' && job.analysisType !== 'SZY') {
    const reanalysis = job.status === 'SUCCEEDED';
    const label = reanalysis ? 'reanalyzeExam' : 'retryAnalysis';
    const retry = element('button', 'secondary', t(retryingJobs.has(job.id) ? 'queuingAnalysis' : label));
    retry.type = 'button';
    retry.disabled = retryingJobs.has(job.id);
    if (reanalysis) retry.title = t('reanalysisHint');
    retry.dataset.retryJob = job.id;
    // Reanalysis needs no file: the server uses the retained ZIP or the stored recording XML.
    retry.addEventListener('click', () => void queueAnalysis());
    async function queueAnalysis() {
      if (retryingJobs.has(job.id)) return;
      const activeToken = token;
      retryingJobs.add(job.id);
      retryMessages.delete(job.id);
      retry.disabled = true;
      retry.textContent = t('queuingAnalysis');
      feedback.hidden = false;
      feedback.className = 'job-feedback hint';
      feedback.textContent = t('queuingAnalysis');
      try {
        const updated = await api(`/api/jobs/${job.id}/${reanalysis ? 'reanalyze' : 'retry'}`, { method: 'POST' });
        if (activeToken !== token) return;
        // Apply the server's response immediately. A poll already in flight must
        // not replace it with a snapshot captured before this retry.
        workspaceRevision++;
        retryingJobs.delete(job.id);
        const queuedMessage = t(reanalysis ? 'reanalysisQueued' : 'analysisRetryQueued');
        retryMessages.set(job.id, { text: queuedMessage, error: false });
        const current = document.querySelector(`[data-job-id="${job.id}"]`);
        if (current && examView) current.closest('.exam').replaceWith(renderExam({
          ...examView, exam: { ...examView.exam, completedAt: null }, delivery: null,
          recordings: examView.recordings.map(recording => recording.job.id === job.id ? updated : recording)
        }));
        else if (current) current.replaceWith(renderRecording(updated));
        $('exams-status').textContent = queuedMessage;
      } catch (error) {
        if (activeToken !== token) return;
        const message = I18n.error(error.message);
        retryMessages.set(job.id, { text: message, error: true });
        // A poll may have replaced this row while the request was pending.
        const current = document.querySelector(`[data-job-id="${job.id}"] .job-feedback`);
        if (current) { current.textContent = message; current.className = 'job-feedback error'; current.hidden = false; }
        $('exams-status').textContent = message;
      } finally {
        if (activeToken === token) {
          retryingJobs.delete(job.id);
          const current = document.querySelector(`.retry-analysis[data-retry-job="${job.id}"]`);
          if (current) { current.disabled = false; current.textContent = t(label); }
        }
      }
    }
    retry.classList.add('retry-analysis');
    // The exam header hosts Reanalyze exam; Retry analysis stays with the failed recording.
    if (reanalysis && headerActions) headerActions.append(retry);
    else actions.append(retry);
  }
  for (const input of view.inputs) {
    const isXml = /\.xml$/i.test(input.fileName);
    const isDirect = job.analysisType === 'CCT' || job.analysisType === 'SZY';
    const label = isXml ? t('downloadXml') : isDirect ? t('downloadFile', { filename: input.fileName }) : t('downloadSourcePdf');
    const button = element('button', 'secondary', label);
    button.type = 'button';
    button.addEventListener('click', () => downloadArtifact(`/api/jobs/${job.id}/inputs/${input.id}/download`));
    actions.append(button);
  }
  // While a reanalysis is pending, the stored outputs are the previous results; hide them so
  // they are not mistaken for the new ones. They return if the new attempts all fail.
  const pending = ['QUEUED', 'RUNNING', 'RETRY'].includes(job.status);
  if (pending && view.outputs.length) details.append(element('p', 'hint', t('previousResultsHidden')));
  for (const output of pending ? [] : view.outputs) {
    const button = element('button', 'secondary', t('downloadFile', { filename: output.fileName }));
    button.type = 'button';
    button.addEventListener('click', () => downloadArtifact(`/api/jobs/${job.id}/outputs/${output.id}/download`));
    actions.append(button);
  }
  details.append(actions);
  row.dataset.jobId = job.id;
  row.append(header, details);
  return row;
}

function renderExam(view) {
  const exam = view.exam;
  const card = element('article', 'exam', '');
  const header = element('div', 'exam-header', '');
  const info = element('div', '', '');
  const patient = exam.patientName || exam.patientId || t('examId', { id: exam.id.slice(0, 8) });
  const age = exam.ageYears == null ? '' : ` · ${t('age', { age: exam.ageYears })}`;
  const gender = exam.sex === 'M' ? t('male') : exam.sex === 'F' ? t('female') : '';
  const organization = organizations.find(org => org.id === exam.orgId)?.name || t('unassigned');
  const time = exam.examTime ? new Date(exam.examTime).toLocaleString(I18n.locale) : t('unknownTime');
  info.append(element('div', 'job-name', `${patient}${age}${gender ? ` · ${gender}` : ''}`),
    element('div', 'job-meta', `${organization} · ${time}`));
  const type = exam.type ? I18n.type(exam.type) : t('waitingXml');
  const failed = view.recordings.some(recording => recording.job.status === 'FAILED');
  const state = exam.completedAt ? t('examFinished') : failed ? t('examFailed')
    : view.recordings.some(recording => recording.job.status === 'SUCCEEDED')
      ? t('waitingSourcePdf') : t(exam.type ? 'examProcessing' : 'waitingXml');
  const badges = element('div', 'exam-badges', '');
  const headerActions = element('div', 'exam-actions', '');
  badges.append(headerActions, element('span', 'pill', type), element('span', `pill ${exam.completedAt ? 'complete' : failed ? 'attention' : ''}`, state));
  header.append(info, badges);
  card.append(header);
  if (view.delivery) card.append(element('p', 'hint delivery-hint', t('deliveryLine', {
    status: t(`delivery${view.delivery.status}`), details: deliveryDetails(view.delivery)
  })));
  const recordings = element('div', 'recordings', '');
  for (const recording of view.recordings) recordings.append(renderRecording(recording, view, headerActions));
  if (!view.recordings.length) recordings.append(element('p', 'hint', exam.type
    ? t('noAccessibleRecordings') : t('waitingRecording')));
  card.append(recordings);
  return card;
}

function deliveryDetails(state) {
  const time = value => new Date(value).toLocaleString(I18n.locale);
  const parts = [];
  if (state.status === 'DELIVERED') parts.push(t('deliveredAt', { time: time(state.deliveredAt) }));
  else if (state.queuedAt) parts.push(t('deliveryQueuedAt', { time: time(state.queuedAt) }));
  if (state.attemptCount) parts.push(t('deliveryAttempts', { count: state.attemptCount }));
  if (state.status !== 'DELIVERED' && state.errorMessage) parts.push(t('deliveryLastError', {
    message: I18n.error(state.errorMessage) + (state.httpStatus ? ` (HTTP ${state.httpStatus})` : '')
  }));
  if (state.status === 'RETRY' && state.nextAttemptAt) parts.push(t('deliveryNextAttempt', { time: time(state.nextAttemptAt) }));
  if (state.status === 'WITHDRAWN') parts.push(t('deliveryWithdrawnHint'));
  if (state.status === 'WAITING' && deliveryOverview && !deliveryOverview.enabled) parts.push(t('deliveryNotConfigured'));
  return parts.join(' · ');
}

function renderDelivery(record) {
  const row = element('div', 'delivery', '');
  const deliveryId = record.delivery.deliveryId;
  row.dataset.deliveryId = deliveryId || '';
  const info = element('div', '', '');
  const patient = record.patientName || t('examId', { id: record.examId.slice(0, 8) });
  const type = record.type ? I18n.type(record.type) : t('recording');
  const organization = organizations.find(org => org.id === record.orgId)?.name || t('unassigned');
  info.append(element('div', 'job-name', `${patient} · ${type}`),
    element('div', 'job-meta', `${record.recordingStem || record.examId} · ${organization}`),
    element('div', 'job-meta', deliveryDetails(record.delivery)));
  const message = redeliveryMessages.get(deliveryId);
  if (message) {
    const feedback = element('p', `delivery-feedback ${message.error ? 'error' : 'hint'}`, message.text);
    feedback.setAttribute('role', 'status');
    info.append(feedback);
  }
  const actions = element('div', 'delivery-actions', '');
  actions.append(element('span', `job-state ${record.delivery.status}`, t(`delivery${record.delivery.status}`)));
  if (record.delivery.status === 'DELIVERED' && deliveryId) {
    const requested = record.redeliveryRequestedAt || requestedRedeliveries.has(deliveryId);
    const pending = redeliveringExams.has(record.examId);
    const button = element('button', 'secondary redeliver-exam', t(requested ? 'redeliveryRequested' : pending ? 'queuingRedelivery' : 'redeliverExam'));
    button.type = 'button';
    button.disabled = !!requested || pending || !record.canRedeliver;
    if (!requested && !pending && !record.canRedeliver) button.title = t('redeliveryAlreadyQueued');
    button.addEventListener('click', () => redeliverExam(record));
    actions.append(button);
  }
  row.append(info, actions);
  return row;
}

function renderDeliveryRows() {
  if (!deliveryOverview) return;
  const nodes = deliveryOverview.items.map(renderDelivery);
  if (!nodes.length) nodes.push(element('p', 'empty', t('noDeliveries')));
  $('deliveries').replaceChildren(...nodes);
}

async function redeliverExam(record) {
  const id = record.delivery.deliveryId;
  if (!token || !record.canRedeliver || record.redeliveryRequestedAt || requestedRedeliveries.has(id) || redeliveringExams.has(record.examId)) return;
  const activeToken = token;
  redeliveringExams.add(record.examId);
  redeliveryMessages.delete(id);
  renderDeliveryRows();
  try {
    await api(`/api/deliveries/${encodeURIComponent(id)}/redeliver`, { method: 'POST' });
    if (activeToken !== token) return;
    deliveryRevision++;
    requestedRedeliveries.add(id);
    redeliveryMessages.set(id, { text: t('redeliverySaved'), error: false });
    deliveryOverview?.items.filter(item => item.examId === record.examId).forEach(item => { item.canRedeliver = false; });
    // One refresh follows this explicit action. An older request refreshes again when it finishes.
    if (!pagination.deliveries.busy) void refreshDeliveries();
  } catch (error) {
    if (activeToken === token) redeliveryMessages.set(id, { text: I18n.error(error.message), error: true });
  } finally {
    if (activeToken === token) {
      redeliveringExams.delete(record.examId);
      renderDeliveryRows();
    }
  }
}

async function refreshDeliveries() {
  const state = pagination.deliveries;
  if (!token || state.busy) return;
  const activeToken = token;
  const revision = deliveryRevision;
  state.busy = true;
  updatePagination('deliveries');
  $('deliveries').setAttribute('aria-busy', 'true');
  let reloadPage = false;
  try {
    const overview = await api(`/api/deliveries/history?page=${state.page}&size=${state.size}`);
    if (activeToken !== token) return;
    if (revision !== deliveryRevision) { reloadPage = true; return; }
    deliveryOverview = overview;
    state.total = overview.total;
    state.pages = Math.max(1, Math.ceil(state.total / overview.pageSize));
    if (state.page >= state.pages) {
      state.page = state.pages - 1;
      reloadPage = true;
      return;
    }
    state.displayedPage = state.page;
    state.displayedSize = state.size;
    state.loaded = true;
    $('delivery-enabled').textContent = t(overview.enabled ? 'enabled' : 'disabled');
    $('delivery-waiting').textContent = overview.waiting.toLocaleString(I18n.locale);
    $('delivery-retrying').textContent = overview.retrying.toLocaleString(I18n.locale);
    $('delivery-summary').textContent = overview.enabled
      ? t('deliveryEnabledSummary', { endpoint: overview.endpoint, waiting: overview.waiting, retrying: overview.retrying })
      : t('deliveryDisabledSummary', { waiting: overview.waiting });
    renderDeliveryRows();
  } catch (error) {
    if (activeToken === token) {
      if (revision !== deliveryRevision) { reloadPage = true; return; }
      state.page = state.displayedPage;
      state.size = state.displayedSize;
      $('delivery-summary').textContent = I18n.error(error.message);
    }
  } finally {
    if (activeToken === token) {
      state.busy = false;
      $('deliveries').setAttribute('aria-busy', 'false');
      updatePagination('deliveries');
      if (reloadPage) void refreshDeliveries();
    }
  }
}

function applyExamSearch(search) {
  examSearch = search;
  pagination.exams.page = 0;
  // An in-flight request for the previous search reloads with this one when it returns.
  workspaceRevision++;
  void refreshWorkspace();
}

$('exam-search').addEventListener('submit', event => {
  event.preventDefault();
  const search = new URLSearchParams();
  const fields = { q: $('exam-search-q').value.trim(), orgId: $('exam-search-org').value, type: $('exam-search-type').value,
    from: $('exam-search-from').value, to: $('exam-search-to').value };
  if (fields.from && fields.to && fields.from > fields.to) {
    $('exams-status').textContent = t('examSearchDateOrder');
    return;
  }
  for (const [name, value] of Object.entries(fields)) if (value) search.set(name, value);
  applyExamSearch(search);
});

$('exam-search-clear').addEventListener('click', () => {
  $('exam-search').reset();
  applyExamSearch(new URLSearchParams());
});

async function refreshWorkspace() {
  if (!token || refreshing) return;
  refreshing = true;
  const state = pagination.exams;
  state.busy = true;
  updatePagination('exams');
  $('exams').setAttribute('aria-busy', 'true');
  const activeToken = token;
  const revision = workspaceRevision;
  let reloadPage = false;
  try {
    const query = new URLSearchParams(examSearch);
    query.set('page', state.page);
    query.set('size', state.size);
    const recent = await api(`/api/exams/history?${query}`);
    if (activeToken !== token) return;
    if (revision !== workspaceRevision) {
      reloadPage = true;
      return;
    }
    state.total = recent.total;
    state.pages = Math.max(1, Math.ceil(recent.total / recent.pageSize));
    if (state.page >= state.pages) {
      state.page = state.pages - 1;
      reloadPage = true;
      return;
    }
    state.displayedPage = state.page;
    state.displayedSize = state.size;
    state.loaded = true;
    const searching = [...examSearch.keys()].length > 0;
    $('exams-status').textContent = t(searching ? 'examSearchActive' : 'recentHint');
    const nodes = recent.items.map(renderExam);
    if (!nodes.length) nodes.push(element('p', 'empty', t(searching ? 'noMatchingExams' : 'noExams')));
    $('exams').replaceChildren(...nodes);
  } catch (error) {
    if (activeToken === token && revision !== workspaceRevision) reloadPage = true;
    else if (activeToken === token) {
      state.page = state.displayedPage;
      state.size = state.displayedSize;
      $('exams-status').textContent = I18n.error(error.message);
    }
  } finally {
    if (activeToken === token) {
      refreshing = false;
      state.busy = false;
      $('exams').setAttribute('aria-busy', 'false');
      updatePagination('exams');
      if (reloadPage) void refreshWorkspace();
    }
  }
}
