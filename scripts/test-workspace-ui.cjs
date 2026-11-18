// Run with Node.js and Playwright available on NODE_PATH. Uses synthetic API
// fixtures only: no database, COS, analyzer license, or patient data is accessed.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const http = require('node:http');
const path = require('node:path');
const { chromium } = require('playwright');

const root = path.resolve(__dirname, '..');
const staticDirectory = path.join(root, 'src/main/resources/static');
const jobId = '00000000-0000-0000-0000-000000000010';
const filename = 'Sample Patient-20261020-084528-43岁-男.xml';
const deferred = () => {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
};

async function main() {
  const server = http.createServer(async (request, response) => {
    const name = request.url === '/' ? 'index.html' : request.url.slice(1);
    if (!['index.html', 'app.js', 'i18n.js', 'styles.css', 'token-management.css'].includes(name)) {
      response.writeHead(404).end(); return;
    }
    const file = name === 'app.js' && process.env.UI_APP_SCRIPT ? process.env.UI_APP_SCRIPT : path.join(staticDirectory, name);
    const contents = await fs.readFile(file);
    response.writeHead(200, { 'Content-Type': name.endsWith('.js') ? 'text/javascript; charset=utf-8'
      : name.endsWith('.css') ? 'text/css; charset=utf-8' : 'text/html; charset=utf-8' });
    response.end(contents);
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  let browser;
  const contexts = [];
  const releases = [];
  const errors = [];
  try {
    browser = await chromium.launch({ headless: true, ...(process.env.BROWSER_CHANNEL ? { channel: process.env.BROWSER_CHANNEL } : {}) });
    async function fixture(locale = 'en-US', width = 1240, inputs = true, initialHash = '') {
      const context = await browser.newContext({ locale, reducedMotion: 'reduce', viewport: { width, height: 1000 } });
      contexts.push(context);
      const page = await context.newPage();
      page.on('pageerror', error => errors.push(error));
      const exam = { id: 'exam-ui', patientName: 'Sample Patient', sex: 'M', ageYears: 43,
        orgId: 'org-ui', examTime: '2026-10-20T08:45:28', type: 'Stress', completedAt: null };
      const state = {
        view: { job: { id: jobId, originalName: 'clinic-upload.zip', analysisType: 'STRESS', requestedType: 'AUTO',
          recordingTime: exam.examTime, status: 'FAILED', attemptCount: 4, analysisDurationMs: 96700,
          errorMessage: 'Report generation failed (exit code -532462766). Check Microsoft Print to PDF and the local report log.' },
          inputs: inputs ? [{ id: 'xml-ui', fileName: filename }, { id: 'pdf-ui', fileName: filename.replace('.xml', '.pdf') }] : [], outputs: [], savedZipAvailable: true },
        organizations: [{ id: 'org-ui', name: 'Test Clinic' }], tokens: [], deliveries: [], requests: [], deliveryError: null,
        deliveryGate: null, deliveryEntered: deferred(), redeliveryGate: null, redeliveryEntered: deferred(), redeliveryError: null, redeliveryCount: 0,
        extraExams: [], examDelivery: null, historyError: null, recentGate: null, recentEntered: deferred(), retryGate: null, retryEntered: deferred(), retryError: null, retryCount: 0
      };
      await context.route('**/api/**', async route => {
        const request = route.request();
        const url = new URL(request.url()).pathname;
        state.requests.push(url);
        const reply = (body, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
        if (url === '/api/auth/token') return reply({ accessToken: 'synthetic-ui-token', expiresAt: '2099-01-01T00:00:00Z' });
        assert.equal(request.headers().authorization, 'Bearer synthetic-ui-token');
        if (url === '/api/auth/logout') return reply({});
        if (url === '/api/organizations') {
          if (request.method() === 'POST') {
            const body = request.postDataJSON();
            const org = { id: body.id || 'new-clinic', name: body.name, examCount: 0, tokenCount: 0 };
            state.organizations.push(org);
            return reply(org, 201);
          }
          return reply(state.organizations);
        }
        if (url.startsWith('/api/organizations/')) {
          const id = url.split('/').pop();
          const org = state.organizations.find(item => item.id === id);
          if (request.method() === 'PUT') { Object.assign(org, request.postDataJSON()); return reply(org); }
          assert.equal(request.method(), 'DELETE');
          state.organizations = state.organizations.filter(item => item !== org);
          return reply({});
        }
        if (url === '/api/tokens') {
          if (request.method() === 'POST') {
            const body = request.postDataJSON();
            const entry = { ...body, id: 'new-token', token: 'synthetic-new-token', organizationName: 'Test Clinic' };
            state.tokens.unshift(entry);
            return reply(entry, 201);
          }
          return reply(state.tokens);
        }
        if (url.startsWith('/api/tokens/')) {
          assert.equal(request.method(), 'DELETE');
          state.tokens.find(item => item.id === url.split('/').pop()).revokedAt = '2026-11-17T10:00:00Z';
          return reply({});
        }
        if (url === '/api/exams') return reply([exam]);
        if (url === '/api/pdfs') {
          assert.match(request.postDataBuffer().toString(), /name="orgId"\r\n\r\norg-ui/);
          assert.doesNotMatch(request.postDataBuffer().toString(), /name="type"/);
          return reply({ status: 'WAITING_XML' }, 202);
        }
        if (url === '/api/jobs') {
          assert.match(request.postDataBuffer().toString(), /name="type"\r\n\r\nAUTO/);
          return reply({ job: { status: 'QUEUED' } }, 202);
        }
        if (url === '/api/deliveries') return reply({ enabled: false, waiting: 0, retrying: 0, recent: [] });
        if (url === '/api/deliveries/history') {
          if (state.deliveryError) return reply({ message: state.deliveryError }, 503);
          const params = new URL(request.url()).searchParams;
          const pageNumber = Number(params.get('page') || 0);
          const size = Number(params.get('size') || 20);
          const snapshot = structuredClone({ enabled: true, endpoint: 'https://example.test/exams', waiting: 4, retrying: 2,
            items: state.deliveries.slice(pageNumber * size, (pageNumber + 1) * size), page: pageNumber, pageSize: size, total: state.deliveries.length });
          state.deliveryEntered.resolve();
          if (state.deliveryGate) await state.deliveryGate.promise;
          return reply(snapshot);
        }
        if (/^\/api\/deliveries\/[^/]+\/redeliver$/.test(url)) {
          assert.equal(request.method(), 'POST');
          state.redeliveryCount++;
          state.redeliveryEntered.resolve();
          if (state.redeliveryGate) await state.redeliveryGate.promise;
          if (state.redeliveryError) return reply({ message: state.redeliveryError }, 409);
          const source = state.deliveries.find(item => item.delivery.deliveryId === url.split('/')[3]);
          source.redeliveryRequestedAt = '2026-11-17T11:00:00Z';
          state.deliveries.filter(item => item.examId === source.examId).forEach(item => { item.canRedeliver = false; });
          state.deliveries.unshift({ ...source, redeliveryRequestedAt: null,
            delivery: { status: 'WAITING', attemptCount: 0, queuedAt: source.redeliveryRequestedAt } });
          return reply({ id: 'request-ui', examId: source.examId, previousDeliveryId: source.delivery.deliveryId,
            requestedAt: source.redeliveryRequestedAt, requestedBy: 'ui-tester', queuedAt: source.redeliveryRequestedAt }, 202);
        }
        if (url === '/api/exams/history') {
          if (state.historyError) return reply({ message: state.historyError }, 503);
          const pageNumber = Number(new URL(request.url()).searchParams.get('page') || 0);
          const size = Number(new URL(request.url()).searchParams.get('size') || 20);
          const all = [{ exam, recordings: [structuredClone(state.view)], delivery: state.examDelivery }, ...state.extraExams];
          const snapshot = { items: all.slice(pageNumber * size, (pageNumber + 1) * size), page: pageNumber, pageSize: size, total: all.length };
          state.recentEntered.resolve();
          if (state.recentGate) await state.recentGate.promise;
          return reply(snapshot);
        }
        if (url === `/api/jobs/${jobId}/retry` || url === `/api/jobs/${jobId}/reanalyze`) {
          assert.equal(request.method(), 'POST');
          state.retryCount++;
          state.retryEntered.resolve();
          if (state.retryGate) await state.retryGate.promise;
          if (state.retryError) return reply({ message: state.retryError }, 409);
          if (url.endsWith('/reanalyze')) {
            // Reanalysis never uploads a file; the server uses the saved ZIP or the stored XML.
            assert.equal(request.postDataBuffer()?.length || 0, 0);
            exam.completedAt = null;
            state.examDelivery = null;
          }
          Object.assign(state.view.job, { status: 'QUEUED', attemptCount: 0, analysisDurationMs: null, errorMessage: null });
          return reply(state.view, 202);
        }
        throw new Error(`Unexpected fixture request: ${request.method()} ${url}`);
      });
      await page.goto(`http://127.0.0.1:${server.address().port}${initialHash}`);
      await page.locator('#username').fill('ui-tester');
      await page.locator('#password').fill('synthetic-password-12345');
      await page.locator('#login-button').click();
      if (!initialHash) await page.locator('.recording .job-state.FAILED').waitFor();
      await page.waitForFunction(() => !document.getElementById('workspace').hidden && !document.getElementById('login-button').disabled);
      state.recentEntered = deferred();
      return { page, state, exam };
    }

    const { page, state } = await fixture();
    state.recentGate = deferred();
    releases.push(state.recentGate);
    await page.evaluate(() => { void refreshWorkspace(); });
    await state.recentEntered.promise;
    await page.getByRole('button', { name: 'Retry analysis', exact: true }).click();
    // The retry response must update the card even while an older refresh is blocked.
    await page.locator('.recording .job-state.QUEUED').waitFor({ timeout: 2500 });
    state.recentGate.resolve();
    await page.waitForFunction(() => !refreshing);
    assert.equal(await page.locator('.recording .job-state').textContent(), 'QUEUED');
    assert.equal(await page.getByRole('button', { name: 'Retry analysis', exact: true }).count(), 0);
    assert.equal(await page.locator('.recording .job-error').count(), 0);
    assert.equal(state.retryCount, 1);
    assert.equal(await page.locator('.job-file').textContent(), `XML file: ${filename}`);
    assert.match(await page.locator('.recording .job-meta').textContent(), /Uploaded package: clinic-upload.zip/);
    console.log('PASS: retry applies its response immediately and an older refresh cannot restore FAILED.');

    const failed = await fixture();
    failed.state.retryGate = deferred();
    releases.push(failed.state.retryGate);
    failed.state.retryError = 'Saved ZIP is unavailable. Upload the original ZIP again to retry.';
    await failed.page.getByRole('button', { name: 'Retry analysis', exact: true }).click();
    await failed.state.retryEntered.promise;
    const pending = failed.page.getByRole('button', { name: 'Queuing analysis…', exact: true });
    assert.equal(await pending.isDisabled(), true);
    await failed.page.evaluate(() => refreshWorkspace());
    assert.equal(await pending.isDisabled(), true);
    await pending.dispatchEvent('click');
    assert.equal(failed.state.retryCount, 1);
    failed.state.retryGate.resolve();
    await failed.page.locator('.job-feedback.error').waitFor();
    assert.equal(await failed.page.locator('.job-feedback.error').textContent(), failed.state.retryError);
    assert.equal(await failed.page.getByRole('button', { name: 'Retry analysis', exact: true }).isEnabled(), true);
    await failed.page.evaluate(() => refreshWorkspace());
    assert.equal(await failed.page.locator('.job-feedback.error').textContent(), failed.state.retryError);
    const errorBounds = await failed.page.locator('.job-error').boundingBox();
    const actionBounds = await failed.page.locator('.job-actions').boundingBox();
    assert.ok(actionBounds.y >= errorBounds.y + errorBounds.height, 'The error must not share the action row.');
    await fs.mkdir(path.join(root, 'target/ui-verification'), { recursive: true });
    await failed.page.locator('.exam').screenshot({ path: path.join(root, 'target/ui-verification/workspace-retry.png') });
    console.log('PASS: retry progress, duplicate-click guard, inline server error, and error persistence after refresh.');

    const chinese = await fixture('zh-CN', 390);
    assert.equal(await chinese.page.locator('.job-file').textContent(), `XML 文件：${filename}`);
    await chinese.page.getByRole('button', { name: '重新分析', exact: true }).click();
    await chinese.page.locator('.recording .job-state.QUEUED').waitFor();
    assert.equal(await chinese.page.locator('.recording .job-state').textContent(), '等待分析');
    assert.equal(await chinese.page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true);
    await chinese.page.locator('.exam').screenshot({ path: path.join(root, 'target/ui-verification/workspace-retry-mobile.png') });
    console.log('PASS: Chinese retry feedback and XML filename on a narrow screen.');

    const reanalysis = await fixture();
    Object.assign(reanalysis.state.view.job, { status: 'SUCCEEDED', errorMessage: null });
    reanalysis.exam.completedAt = '2026-10-20T12:47:00Z';
    reanalysis.state.examDelivery = { status: 'DELIVERED', deliveredAt: '2026-10-20T12:48:00Z', attemptCount: 1 };
    reanalysis.state.view.outputs = ['_bsp', '-S.pdf', '-S.xlsx'].map((suffix, index) =>
      ({ id: `output-${index}`, fileName: filename.replace('.xml', suffix) }));
    await reanalysis.page.evaluate(() => refreshWorkspace());
    await reanalysis.page.locator('.exam').screenshot({ path: path.join(root, 'target/ui-verification/workspace-reanalysis.png') });
    assert.equal(await reanalysis.page.locator('.exam-header .exam-badges .retry-analysis').textContent(), 'Reanalyze exam');
    assert.equal(await reanalysis.page.locator('.recording .retry-analysis').count(), 0);
    reanalysis.state.retryGate = deferred();
    releases.push(reanalysis.state.retryGate);
    await reanalysis.page.getByRole('button', { name: 'Reanalyze exam', exact: true }).click();
    await reanalysis.state.retryEntered.promise;
    await reanalysis.page.getByRole('button', { name: 'Queuing analysis…', exact: true }).dispatchEvent('click');
    assert.equal(reanalysis.state.retryCount, 1);
    reanalysis.state.retryGate.resolve();
    await reanalysis.page.locator('.recording .job-state.QUEUED').waitFor();
    assert.match(await reanalysis.page.locator('.job-feedback').textContent(), /delivered again after analysis succeeds/);
    assert.equal(await reanalysis.page.getByRole('button', { name: /^Download .*(_bsp|-S\.pdf|-S\.xlsx)$/ }).count(), 0);
    assert.equal(await reanalysis.page.getByText('Previous results are hidden until the new analysis finishes.', { exact: false }).count(), 1);
    assert.equal(await reanalysis.page.locator('.exam-badges').textContent(), 'StressProcessing');
    assert.equal(await reanalysis.page.locator('.delivery-hint').count(), 0);
    assert.equal(await reanalysis.page.getByRole('button', { name: 'Reanalyze exam', exact: true }).count(), 0);
    console.log('PASS: completed recordings offer Reanalyze exam, prevent duplicate clicks, and explain automatic redelivery.');

    const archived = await fixture('zh-CN', 390);
    Object.assign(archived.state.view.job, { status: 'SUCCEEDED', errorMessage: null });
    archived.exam.completedAt = '2026-10-20T12:47:00Z';
    archived.state.view.savedZipAvailable = false;
    await archived.page.evaluate(() => refreshWorkspace());
    await archived.page.locator('.exam').screenshot({ path: path.join(root, 'target/ui-verification/workspace-reanalysis-mobile.png') });
    assert.equal(await archived.page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true);
    let chooserOpened = false;
    archived.page.on('filechooser', () => { chooserOpened = true; });
    await archived.page.getByRole('button', { name: '重新分析检查', exact: true }).click();
    await archived.page.locator('.recording .job-state.QUEUED').waitFor();
    assert.equal(archived.state.retryCount, 1);
    assert.equal(chooserOpened, false);
    console.log('PASS: Chinese mobile reanalysis queues without asking for a ZIP when no saved package is available.');

    const legacy = await fixture('en-US', 1240, false);
    assert.equal(await legacy.page.locator('.job-file').textContent(), 'File: clinic-upload.zip');
    const addExamHistory = state => {
      state.extraExams = Array.from({ length: 25 }, (_, index) => ({
        exam: { id: `exam-history-${index}`, patientName: `Demo Patient ${index + 2}`, sex: 'F', ageYears: 52,
          orgId: 'org-ui', examTime: '2026-10-16T15:36:26', type: 'Rest', completedAt: '2026-10-20T22:10:00Z' },
        recordings: [],
        delivery: { status: 'DELIVERED', deliveredAt: '2026-10-20T22:10:14Z', attemptCount: 1 }
      }));
    };
    addExamHistory(legacy.state);
    await legacy.page.evaluate(() => refreshWorkspace());
    assert.equal(await legacy.page.locator('#exams .exam').count(), 20);
    assert.equal(await legacy.page.locator('#exams-page').textContent(), 'Page 1 of 2 · 26 exams');
    assert.equal(await legacy.page.locator('#exams-previous').isDisabled(), true);
    legacy.state.historyError = 'Synthetic request failure';
    await legacy.page.locator('#exams-next').click();
    await legacy.page.waitForFunction(() => !refreshing);
    assert.equal(await legacy.page.locator('#exams-page').textContent(), 'Page 1 of 2 · 26 exams');
    assert.equal(await legacy.page.locator('#exams .exam').count(), 20);
    assert.equal(await legacy.page.locator('#exams-status').textContent(), 'Synthetic request failure');
    assert.equal(await legacy.page.locator('#exams-next').isEnabled(), true);
    legacy.state.historyError = null;
    await legacy.page.locator('#exams-next').click();
    await legacy.page.waitForFunction(() => !refreshing);
    assert.equal(await legacy.page.locator('#exams .exam').count(), 6);
    assert.equal(await legacy.page.locator('#exams-page').textContent(), 'Page 2 of 2 · 26 exams');
    assert.equal(await legacy.page.locator('#exams-next').isDisabled(), true);
    assert.match(await legacy.page.locator('#exams .exam').last().textContent(), /Demo Patient 26.*Delivered/s);
    assert.equal(await legacy.page.locator('#exams .recording').count(), 0);
    await legacy.page.evaluate(() => refreshWorkspace());
    assert.equal(await legacy.page.locator('#exams-page').textContent(), 'Page 2 of 2 · 26 exams');
    await legacy.page.locator('#recent-exams').screenshot({ path: path.join(root, 'target/ui-verification/workspace-exam-pages.png') });
    await legacy.page.locator('#exams-previous').click();
    await legacy.page.waitForFunction(() => !refreshing);
    assert.equal(await legacy.page.locator('#exams .exam').count(), 20);
    assert.equal(await legacy.page.locator('#exams-previous').isDisabled(), true);
    console.log('PASS: all 26 exams reachable in 20-item pages, delivered exam from another uploader visible without file actions, refresh keeps selected page.');

    addExamHistory(chinese.state);
    await chinese.page.evaluate(() => refreshWorkspace());
    await chinese.page.locator('#exams-next').click();
    await chinese.page.waitForFunction(() => !refreshing);
    assert.equal(await chinese.page.locator('#exams-page').textContent(), '第 2 / 2 页 · 共 26 次检查');
    assert.equal(await chinese.page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true);
    await chinese.page.locator('#recent-exams').screenshot({ path: path.join(root, 'target/ui-verification/workspace-exam-pages-zh-mobile.png') });
    // A smaller result set must return from an obsolete page to the last valid page.
    chinese.state.extraExams = [];
    await chinese.page.evaluate(() => refreshWorkspace());
    await chinese.page.waitForFunction(() => !refreshing);
    assert.equal(await chinese.page.locator('#exams-page').textContent(), '第 1 / 1 页 · 共 1 次检查');
    assert.equal(await chinese.page.locator('#exams .exam').count(), 1);
    console.log('PASS: Chinese/mobile pagination and return to a valid page after the list shrinks.');

    const redesign = await fixture('en-US', 1440);
    const ui = redesign.page;
    const data = redesign.state;
    const navigate = async name => {
      await ui.locator(`[data-route="${name}"]`).click();
      await ui.locator(`#page-${name}`).waitFor();
      assert.equal(await ui.locator('[data-page]:visible').count(), 1);
      assert.equal(await ui.locator(`[data-route="${name}"]`).getAttribute('aria-current'), 'page');
      assert.equal(await ui.evaluate(() => scrollY), 0, 'Navigation starts at the page heading.');
    };
    addExamHistory(data);
    await ui.evaluate(() => refreshWorkspace());
    await ui.locator('[data-pagination="exams"] select').first().selectOption('10');
    await ui.waitForFunction(() => !refreshing);
    assert.equal(await ui.locator('#exams .exam').count(), 10);
    await ui.locator('#exams-last').click();
    await ui.waitForFunction(() => !refreshing);
    assert.equal(await ui.locator('#exams-page').textContent(), 'Page 3 of 3 · 26 exams');
    assert.equal(await ui.locator('#exams .exam').count(), 6);
    await navigate('upload');
    assert.equal(await ui.locator('#exams').isVisible(), false);
    await ui.locator('#file').setInputFiles({ name: filename.replace('.xml', '.pdf'), mimeType: 'application/pdf', buffer: Buffer.from('%PDF-synthetic') });
    assert.equal(await ui.locator('#type').isDisabled(), true);
    assert.equal(await ui.locator('#exam-select').isEnabled(), true);
    await ui.locator('#exam-select').selectOption('exam-ui');
    assert.equal(await ui.locator('#upload-org').isDisabled(), true);
    await ui.locator('#upload-button').click();
    await ui.waitForFunction(() => !document.getElementById('upload-button').disabled);
    assert.match(await ui.locator('#upload-status').textContent(), /PDF saved/);
    await ui.locator('#file').setInputFiles({ name: 'sample.zip', mimeType: 'application/zip', buffer: Buffer.from('synthetic-zip') });
    assert.equal(await ui.locator('#exam-select').isDisabled(), true);
    assert.equal(await ui.locator('#upload-org').isEnabled(), true);
    await ui.locator('#upload-button').click();
    await ui.waitForFunction(() => !document.getElementById('upload-button').disabled);
    assert.match(await ui.locator('#upload-status').textContent(), /Exams page/);
    await ui.screenshot({ path: path.join(root, 'target/ui-verification/redesign-upload.png'), fullPage: true });
    await ui.goBack();
    await ui.locator('#page-exams').waitFor();
    await ui.waitForFunction(() => !refreshing);
    assert.equal(await ui.locator('#exams-page').textContent(), 'Page 3 of 3 · 26 exams');
    await ui.goForward();
    await ui.locator('#page-upload').waitFor();
    console.log('PASS: isolated pages, browser back/forward, preserved page size, PDF matching, and ZIP upload.');

    data.organizations.push(...Array.from({ length: 24 }, (_, i) => ({ id: `clinic-${i}`, name: `Demo Clinic ${i + 1}`, examCount: i, tokenCount: i })));
    await navigate('organizations');
    await ui.waitForFunction(() => document.getElementById('organizations-page').textContent.includes('25 records'));
    assert.equal(await ui.locator('.organization-row').count(), 20);
    await ui.locator('#organizations-next').click();
    assert.equal(await ui.locator('.organization-row').count(), 5);
    await ui.locator('#organization-search').fill('clinic-23');
    assert.equal(await ui.locator('.organization-row').count(), 1);
    assert.match(await ui.locator('.organization-row').textContent(), /Demo Clinic 24/);
    await ui.locator('#organization-search').fill('no such organization');
    assert.match(await ui.locator('#organizations').textContent(), /No matching records/);
    assert.equal(await ui.locator('#organizations-next').isDisabled(), true);
    await ui.locator('#organization-search').fill('');
    await ui.locator('#organization-create summary').click();
    await ui.locator('#organization-id').fill('new-clinic');
    await ui.locator('#organization-name').fill('New Test Clinic');
    await ui.locator('#create-organization').click();
    await ui.waitForFunction(() => !document.getElementById('create-organization').disabled);
    await ui.locator('#organization-search').fill('new-clinic');
    await ui.locator('.organization-actions').getByRole('button', { name: 'Edit', exact: true }).click();
    await ui.locator('.organization-editor input').last().fill('Renamed Test Clinic');
    await ui.locator('.organization-editor').getByRole('button', { name: 'Save', exact: true }).click();
    await ui.waitForFunction(() => document.getElementById('organization-status').textContent.includes('Updated Renamed'));
    await ui.locator('.organization-actions').getByRole('button', { name: 'Delete', exact: true }).click();
    await ui.locator('.organization-confirmation').getByRole('button', { name: 'Delete organization', exact: true }).click();
    await ui.waitForFunction(() => document.getElementById('organization-status').textContent.includes('Deleted Renamed'));
    await ui.locator('#organization-search').fill('');
    await ui.locator('#organization-create summary').click();
    await ui.screenshot({ path: path.join(root, 'target/ui-verification/redesign-organizations.png'), fullPage: false });

    data.tokens = Array.from({ length: 23 }, (_, i) => ({ id: `token-${i}`, token: `synthetic-token-${i}`, username: `clinic-user-${i}`, organizationName: 'Test Clinic', orgId: 'org-ui', expiresAt: '2099-01-01T00:00:00Z' }));
    await navigate('tokens');
    await ui.waitForFunction(() => document.getElementById('tokens-page').textContent.includes('23 records'));
    await ui.locator('#tokens-next').click();
    assert.equal(await ui.locator('.issued-token').count(), 3);
    await ui.locator('#token-search').fill('clinic-user-22');
    assert.equal(await ui.locator('.issued-token').count(), 1);
    await ui.locator('.token-actions').getByRole('button', { name: 'Show', exact: true }).click();
    assert.equal(await ui.locator('.issued-token input').getAttribute('type'), 'text');
    await ui.locator('.token-actions').getByRole('button', { name: 'Revoke', exact: true }).click();
    await ui.waitForFunction(() => document.querySelector('.token-actions .danger').disabled);
    await ui.locator('#token-search').fill('');
    await ui.locator('#token-create summary').click();
    await ui.locator('#token-user').fill('new-upload-agent');
    await ui.locator('#issue-token-button').click();
    await ui.waitForFunction(() => !document.getElementById('issue-token-button').disabled);
    assert.match(await ui.locator('#issued-token-status').textContent(), /Token created for new-upload-agent/);
    console.log('PASS: organization and token pagination, filtering, empty results, create/edit/delete, and token reveal/revoke.');

    data.deliveries = Array.from({ length: 27 }, (_, i) => ({ examId: `exam-${i}`, patientName: `Demo Patient ${i + 1}`, type: i % 2 ? 'Rest' : 'Stress', orgId: 'org-ui', recordingStem: `Demo Patient-${i}-20261117`, canRedeliver: i % 3 === 0, redeliveryRequestedAt: null, delivery: { deliveryId: i % 3 === 1 ? null : `delivery-${i}`, status: ['DELIVERED', 'WAITING', 'RETRY'][i % 3], attemptCount: 1, queuedAt: '2026-11-17T08:00:00Z', deliveredAt: '2026-11-17T08:01:00Z' } }));
    await navigate('deliveries');
    await ui.waitForFunction(() => !pagination.deliveries.busy);
    assert.equal(await ui.locator('#deliveries .delivery').count(), 20);
    await ui.locator('#deliveries-next').click();
    await ui.waitForFunction(() => !pagination.deliveries.busy);
    assert.equal(await ui.locator('#deliveries .delivery').count(), 7);
    await ui.evaluate(() => refreshDeliveries());
    assert.equal(await ui.locator('#deliveries-page').textContent(), 'Page 2 of 2 · 27 records');
    data.deliveryError = 'Synthetic delivery failure';
    await ui.locator('#deliveries-previous').click();
    await ui.waitForFunction(() => !pagination.deliveries.busy);
    assert.equal(await ui.locator('#deliveries-page').textContent(), 'Page 2 of 2 · 27 records');
    assert.equal(await ui.locator('#deliveries .delivery').count(), 7);
    assert.equal(await ui.locator('#delivery-summary').textContent(), data.deliveryError);
    data.deliveryError = null;
    data.deliveries = data.deliveries.slice(0, 4);
    await ui.evaluate(() => refreshDeliveries());
    await ui.waitForFunction(() => !pagination.deliveries.busy);
    assert.equal(await ui.locator('#deliveries-page').textContent(), 'Page 1 of 1 · 4 records');
    await ui.screenshot({ path: path.join(root, 'target/ui-verification/redesign-deliveries.png'), fullPage: true });
    chinese.state.deliveries = structuredClone(data.deliveries);
    assert.equal(await ui.getByRole('button', { name: 'Redeliver exam', exact: true }).count(), 2);
    data.redeliveryGate = deferred();
    releases.push(data.redeliveryGate);
    data.redeliveryError = 'This exam is not ready for delivery. All analysis outputs and its source PDF must be stored.';
    const sourceRow = ui.locator('[data-delivery-id="delivery-0"]');
    await sourceRow.getByRole('button', { name: 'Redeliver exam', exact: true }).click();
    await data.redeliveryEntered.promise;
    assert.equal(await sourceRow.locator('button').isDisabled(), true);
    await ui.evaluate(() => refreshDeliveries());
    await sourceRow.locator('button').dispatchEvent('click');
    assert.equal(data.redeliveryCount, 1);
    data.redeliveryGate.resolve();
    await sourceRow.locator('.delivery-feedback.error').waitFor();
    assert.equal(await sourceRow.locator('button').isEnabled(), true);
    await ui.evaluate(() => refreshDeliveries());
    assert.equal(await sourceRow.locator('.delivery-feedback.error').textContent(), data.redeliveryError);
    data.redeliveryError = null;
    data.deliveryGate = deferred();
    data.deliveryEntered = deferred();
    releases.push(data.deliveryGate);
    await ui.evaluate(() => { void refreshDeliveries(); });
    await data.deliveryEntered.promise;
    await sourceRow.getByRole('button', { name: 'Redeliver exam', exact: true }).click();
    await sourceRow.getByRole('button', { name: 'Redelivery requested', exact: true }).waitFor();
    assert.equal(await sourceRow.locator('button').isDisabled(), true);
    data.deliveryGate.resolve();
    await ui.waitForFunction(() => !pagination.deliveries.busy);
    assert.equal(await ui.locator('#deliveries .delivery').count(), 5);
    assert.equal(await sourceRow.locator('button').isDisabled(), true);
    assert.equal(await sourceRow.locator('.job-state').textContent(), 'Delivered');
    assert.match(await sourceRow.locator('.delivery-feedback').textContent(), /request saved/);
    assert.equal(data.redeliveryCount, 2);
    await ui.screenshot({ path: path.join(root, 'target/ui-verification/redelivery-requested.png'), fullPage: true });
    const idleAfterRedelivery = data.requests.length;
    await new Promise(resolve => setTimeout(resolve, 6500));
    assert.equal(data.requests.length, idleAfterRedelivery, 'Redelivery must not enable automatic refresh.');
    console.log('PASS: redelivery progress, duplicate-click protection, persistent errors, history preservation, stale refresh protection, and no automatic requests after redelivery.');
    await navigate('exams');
    await ui.waitForFunction(() => !refreshing);
    data.extraExams = data.extraExams.slice(0, 3);
    await ui.evaluate(() => refreshWorkspace());
    await ui.waitForFunction(() => !refreshing);
    await ui.screenshot({ path: path.join(root, 'target/ui-verification/redesign-exams.png'), fullPage: true });
    assert.match(await ui.locator('.exam').first().textContent(), /Needs attention/);
    const requestStart = data.requests.length;
    await ui.evaluate(() => refreshActivePage());
    assert.deepEqual(data.requests.slice(requestStart), ['/api/exams/history']);
    console.log('PASS: delivery history beyond 20 records, refresh persistence, failure recovery, and active-page-only requests.');

    for (const route of ['exams', 'upload', 'deliveries', 'organizations', 'tokens', 'session']) {
      await chinese.page.locator(`[data-route="${route}"]`).click();
      await chinese.page.locator(`#page-${route}`).waitFor();
      await chinese.page.waitForFunction(() => !refreshing && !pagination.deliveries.busy);
      assert.equal(await chinese.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true, `${route} must fit mobile width`);
      assert.equal(await chinese.page.locator('[data-page]:visible').count(), 1);
      if (['organizations', 'tokens'].includes(route)) {
        await chinese.page.locator(`#${route === 'organizations' ? 'organization' : 'token'}-create summary`).click();
        assert.equal(await chinese.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
      }
      if (route === 'exams') await chinese.page.screenshot({ path: path.join(root, 'target/ui-verification/redesign-mobile-zh.png'), fullPage: true });
      if (route === 'deliveries') {
        await chinese.page.getByRole('button', { name: '重新推送检查', exact: true }).first().click();
        await chinese.page.getByRole('button', { name: '已申请重新推送', exact: true }).waitFor();
        await chinese.page.waitForFunction(() => !pagination.deliveries.busy);
        assert.equal(await chinese.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
        await chinese.page.screenshot({ path: path.join(root, 'target/ui-verification/redelivery-mobile-zh.png'), fullPage: true });
      }
    }
    await navigate('session');
    assert.equal(await ui.locator('#token').getAttribute('type'), 'password');
    await ui.locator('#show-token').click();
    assert.equal(await ui.locator('#token').inputValue(), 'synthetic-ui-token');
    await ui.locator('#logout').click();
    await ui.locator('#login-panel').waitFor();
    assert.equal(await ui.locator('#token').inputValue(), '');
    assert.equal(await ui.locator('.issued-token').count(), 0);
    assert.equal(await ui.locator('.exam').count(), 0);
    assert.equal(await ui.locator('#workspace').isVisible(), false);
    await ui.screenshot({ path: path.join(root, 'target/ui-verification/redesign-login.png'), fullPage: true });
    const direct = await fixture('en-US', 1240, true, '#tokens');
    assert.equal(await direct.page.locator('#page-tokens').isVisible(), true);
    assert.equal(await direct.page.locator('#page-heading').textContent(), 'API tokens');
    assert.ok(!direct.state.requests.includes('/api/exams/history'));
    console.log('PASS: all six pages fit Chinese mobile layout, direct links work after login, and logout clears sensitive data.');
    const idlePages = await Promise.all(['exams', 'upload', 'deliveries', 'organizations', 'tokens', 'session'].map(async name => {
      const entry = await fixture('en-US', 1240, true, `#/${name}`);
      return { name, ...entry, requestCount: entry.state.requests.length };
    }));
    // Leave real timers running beyond the former five-second interval. Nothing
    // in the fixture cancels or mocks application timers.
    await new Promise(resolve => setTimeout(resolve, 6500));
    for (const entry of idlePages) {
      assert.equal(entry.state.requests.length, entry.requestCount, `${entry.name} must not send requests while idle`);
      const refresh = { exams: '#refresh', deliveries: '#refresh-deliveries', organizations: '#refresh-organizations', tokens: '#refresh-tokens' }[entry.name];
      if (refresh) {
        const endpoint = { exams: '/api/exams/history', deliveries: '/api/deliveries/history', organizations: '/api/organizations', tokens: '/api/tokens' }[entry.name];
        const response = entry.page.waitForResponse(result => new URL(result.url()).pathname === endpoint);
        await entry.page.locator(refresh).click();
        assert.equal((await response).status(), 200);
        assert.ok(entry.state.requests.slice(entry.requestCount).includes(endpoint), `${entry.name} Refresh button must load data`);
      }
    }
    assert.match(await idlePages[0].page.locator('#exams-status').textContent(), /Automatic refresh is off/);
    assert.match(await chinese.page.locator('#exams-status').textContent(), /自动刷新已关闭/);
    console.log('PASS: all six pages stay idle without automatic requests and all four Refresh buttons still load records.');
    assert.deepEqual(errors, []);
    console.log('PASS: legacy filename fallback and no browser JavaScript errors.');
  } finally {
    releases.forEach(gate => gate.resolve());
    await Promise.all(contexts.map(context => context.close()));
    if (browser) await browser.close();
    await new Promise(resolve => server.close(resolve));
  }
}
main().catch(error => { console.error(error); process.exitCode = 1; });
