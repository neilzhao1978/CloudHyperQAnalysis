'use strict';
const $ = id => document.getElementById(id);
const t = I18n.t;
I18n.apply();
let loaded = false;
const retrying = new Set();

async function api(path, options = {}) {
  const headers = { 'Accept': 'application/json' };
  if (options.body) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, { ...options, headers, cache: 'no-store' });
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(body.message || t('requestFailed', { status: response.status }));
  return body;
}

function element(tag, className, text) {
  const node = document.createElement(tag);
  node.className = className;
  node.textContent = text;
  return node;
}

const time = value => new Date(value).toLocaleString(I18n.locale);

function formValues() {
  return {
    serverUrl: $('server-url').value, orgId: $('org-id').value, orgName: $('org-name').value, token: $('token').value,
    folder1: $('folder1').value, folder2: $('folder2').value, includeSubfolders: $('subfolders').checked
  };
}

function fillForm(settings) {
  $('server-url').value = settings.serverUrl || '';
  $('org-id').value = settings.orgId || '';
  $('org-name').value = settings.orgName || '';
  $('folder1').value = settings.folder1 || '';
  $('folder2').value = settings.folder2 || '';
  $('subfolders').checked = settings.includeSubfolders;
  $('token').value = '';
  $('token').required = !settings.tokenSet;
  $('token-hint').textContent = settings.tokenSet
    ? (settings.tokenHint ? t('tokenSaved', { hint: settings.tokenHint }) : t('tokenSavedNoHint')) : t('tokenMissing');
}

$('settings').addEventListener('submit', async event => {
  event.preventDefault();
  $('save').disabled = true;
  $('settings-status').className = 'hint';
  $('settings-status').textContent = t('saving');
  try {
    fillForm(await api('/api/settings', { method: 'PUT', body: JSON.stringify(formValues()) }));
    $('settings-status').className = 'hint ok';
    $('settings-status').textContent = t('saved');
    await refresh();
  } catch (error) {
    $('settings-status').className = 'hint error';
    $('settings-status').textContent = I18n.error(error.message);
  } finally { $('save').disabled = false; }
});

$('check').addEventListener('click', async () => {
  $('check').disabled = true;
  $('settings-status').className = 'hint';
  $('settings-status').textContent = t('checking');
  try {
    const result = await api('/api/check', { method: 'POST', body: JSON.stringify(formValues()) });
    $('settings-status').className = `hint ${result.ok ? 'ok' : 'error'}`;
    $('settings-status').textContent = I18n.error(result.message) + (!result.ok && result.httpStatus ? ` (HTTP ${result.httpStatus})` : '');
  } catch (error) {
    $('settings-status').className = 'hint error';
    $('settings-status').textContent = I18n.error(error.message);
  } finally { $('check').disabled = false; }
});

function renderStatus(status) {
  $('state').textContent = t(status.ready ? 'ready' : 'notReady');
  $('state').className = status.ready ? 'pill' : 'pill warn';
  $('version').textContent = `v${status.version}`;
  const counts = status.counts || {};
  const tiles = [
    ['countUPLOADED', counts.UPLOADED || 0],
    ['countActive', (counts.PENDING || 0) + (counts.UPLOADING || 0) + (counts.WAITING || 0)],
    ['countRETRY', counts.RETRY || 0],
    ['countProblem', (counts.REJECTED || 0) + (counts.MISSING || 0)]
  ].map(([label, value]) => {
    const tile = element('div', 'count', '');
    tile.append(element('strong', '', String(value)), element('span', '', t(label)));
    return tile;
  });
  $('counts').replaceChildren(...tiles);
  $('last-scan').textContent = status.scan.lastScan ? t('lastScan', { time: time(status.scan.lastScan) }) : t('noScan');
  $('problems').replaceChildren(...Object.entries(status.scan.problems || {})
    .map(([folder, problem]) => element('p', 'problem', `${folder}: ${I18n.error(problem)}`)));
  const skipped = (status.scan.skipped || []).map(file => {
    const row = element('div', 'row', '');
    const info = element('div', '', '');
    info.append(element('div', 'name', file.fileName), element('div', 'meta', file.path), element('div', 'meta', I18n.error(file.reason)));
    row.append(info);
    return row;
  });
  if (!skipped.length) skipped.push(element('p', 'empty', t('noSkipped')));
  const total = status.scan.skippedTotal || 0;
  $('skipped-total').textContent = total > skipped.length ? t('skippedShown', { shown: skipped.length, total }) : '';
  $('skipped').replaceChildren(...skipped);
}

function renderUpload(upload) {
  const row = element('div', 'row', '');
  const info = element('div', '', '');
  const details = [upload.uploadedAt ? t('uploadedAt', { time: time(upload.uploadedAt) }) : t('found', { time: time(upload.createdAt) })];
  if (upload.attempts) details.push(t('attempts', { count: upload.attempts }));
  if (upload.examId) details.push(t('exam', { id: upload.examId }));
  if (upload.serverStatus) details.push(t('serverStatus', { status: upload.serverStatus }));
  if (upload.orgName || upload.orgId) details.push(t('organization', { name: upload.orgName || upload.orgId }));
  info.append(element('div', 'name', upload.fileName), element('div', 'meta', upload.path), element('div', 'meta', details.join(' · ')));
  if (upload.waveforms) info.append(element('div', 'meta', t('waveforms', { files: upload.waveforms })));
  if (upload.message) {
    const http = upload.httpStatus && upload.status !== 'UPLOADED' ? ` (HTTP ${upload.httpStatus})` : '';
    const next = upload.status === 'RETRY' || upload.status === 'WAITING' ? ` · ${t('nextAttempt', { time: time(upload.nextAttemptAt) })}` : '';
    info.append(element('div', 'meta error', `${I18n.error(upload.message)}${http}${next}`));
  }
  const side = element('div', 'side', '');
  side.append(element('span', 'state', t(upload.kind === 'XML' ? 'kindXML' : 'kindPDF')),
    element('span', `state ${upload.status}`, t(`state${upload.status}`)));
  if (['RETRY', 'REJECTED', 'WAITING', 'MISSING'].includes(upload.status)) {
    const retry = element('button', 'secondary', t('retry'));
    retry.type = 'button';
    retry.disabled = retrying.has(upload.id);
    retry.addEventListener('click', async () => {
      retrying.add(upload.id);
      retry.disabled = true;
      try {
        await api(`/api/uploads/${upload.id}/retry`, { method: 'POST', body: '{}' });
        $('uploads-status').textContent = t('retryQueued');
        await refresh();
      } catch (error) { $('uploads-status').textContent = I18n.error(error.message); }
      finally { retrying.delete(upload.id); retry.disabled = false; }
    });
    side.append(retry);
  }
  row.append(info, side);
  return row;
}

async function refresh() {
  try {
    const status = await api('/api/status');
    if (!loaded) { fillForm(status.settings); loaded = true; }
    renderStatus(status);
    const uploads = await api('/api/uploads');
    const rows = uploads.map(renderUpload);
    if (!rows.length) rows.push(element('p', 'empty', t('noUploads')));
    $('uploads').replaceChildren(...rows);
    if ($('uploads-status').textContent === t('agentOffline')) $('uploads-status').textContent = '';
  } catch (error) {
    $('uploads-status').textContent = t('agentOffline');
  }
}

$('refresh').addEventListener('click', refresh);
refresh();
setInterval(refresh, 5000);
