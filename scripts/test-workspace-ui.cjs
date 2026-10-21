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
    async function fixture(locale = 'en-US', width = 1240, inputs = true) {
      const context = await browser.newContext({ locale, viewport: { width, height: 1000 } });
      contexts.push(context);
      const page = await context.newPage();
      page.on('pageerror', error => errors.push(error));
      const exam = { id: 'exam-ui', patientName: 'Sample Patient', sex: 'M', ageYears: 43,
        orgId: 'org-ui', examTime: '2026-10-20T08:45:28', type: 'Stress', completedAt: null };
      const state = {
        view: { job: { id: jobId, originalName: 'clinic-upload.zip', analysisType: 'STRESS', requestedType: 'AUTO',
          recordingTime: exam.examTime, status: 'FAILED', attemptCount: 4, analysisDurationMs: 96700,
          errorMessage: 'Report generation failed (exit code -532462766). Check Microsoft Print to PDF and the local report log.' },
          inputs: inputs ? [{ id: 'xml-ui', fileName: filename }, { id: 'pdf-ui', fileName: filename.replace('.xml', '.pdf') }] : [], outputs: [] },
        extraExams: [], historyError: null, recentGate: null, recentEntered: deferred(), retryGate: null, retryEntered: deferred(), retryError: null, retryCount: 0
      };
      await context.route('**/api/**', async route => {
        const request = route.request();
        const url = new URL(request.url()).pathname;
        const reply = (body, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
        if (url === '/api/auth/token') return reply({ accessToken: 'synthetic-ui-token', expiresAt: '2099-01-01T00:00:00Z' });
        assert.equal(request.headers().authorization, 'Bearer synthetic-ui-token');
        if (url === '/api/organizations') return reply([{ id: 'org-ui', name: 'Test Clinic' }]);
        if (url === '/api/tokens') return reply([]);
        if (url === '/api/exams') return reply([exam]);
        if (url === '/api/deliveries') return reply({ enabled: false, waiting: 0, retrying: 0, recent: [] });
        if (url === '/api/exams/history') {
          if (state.historyError) return reply({ message: state.historyError }, 503);
          const pageNumber = Number(new URL(request.url()).searchParams.get('page') || 0);
          const all = [{ exam, recordings: [structuredClone(state.view)] }, ...state.extraExams];
          const snapshot = { items: all.slice(pageNumber * 20, (pageNumber + 1) * 20), page: pageNumber, pageSize: 20, total: all.length };
          state.recentEntered.resolve();
          if (state.recentGate) await state.recentGate.promise;
          return reply(snapshot);
        }
        if (url === `/api/jobs/${jobId}/retry`) {
          assert.equal(request.method(), 'POST');
          state.retryCount++;
          state.retryEntered.resolve();
          if (state.retryGate) await state.retryGate.promise;
          if (state.retryError) return reply({ message: state.retryError }, 409);
          Object.assign(state.view.job, { status: 'QUEUED', attemptCount: 0, analysisDurationMs: null, errorMessage: null });
          return reply(state.view, 202);
        }
        throw new Error(`Unexpected fixture request: ${request.method()} ${url}`);
      });
      await page.goto(`http://127.0.0.1:${server.address().port}`);
      await page.locator('#username').fill('ui-tester');
      await page.locator('#password').fill('synthetic-password-12345');
      await page.locator('#login-button').click();
      await page.locator('.recording .job-state.FAILED').waitFor();
      await page.evaluate(() => clearInterval(refreshTimer));
      state.recentEntered = deferred();
      return { page, state };
    }

    const { page, state } = await fixture();
    state.recentGate = deferred();
    releases.push(state.recentGate);
    await page.evaluate(() => { void refreshWorkspace(); });
    await state.recentEntered.promise;
    await page.getByRole('button', { name: 'Retry analysis', exact: true }).click();
    // The retry response must update the card even while a stale poll is blocked.
    await page.locator('.recording .job-state.QUEUED').waitFor({ timeout: 2500 });
    state.recentGate.resolve();
    await page.waitForFunction(() => !refreshing);
    assert.equal(await page.locator('.recording .job-state').textContent(), 'QUEUED');
    assert.equal(await page.getByRole('button', { name: 'Retry analysis', exact: true }).count(), 0);
    assert.equal(await page.locator('.recording .job-error').count(), 0);
    assert.equal(state.retryCount, 1);
    assert.equal(await page.locator('.job-file').textContent(), `XML file: ${filename}`);
    assert.match(await page.locator('.recording .job-meta').textContent(), /Uploaded package: clinic-upload.zip/);
    console.log('PASS: retry applies its response immediately and a stale poll cannot restore FAILED.');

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
    console.log('PASS: retry progress, duplicate-click guard, inline server error, and error persistence after polling.');

    const chinese = await fixture('zh-CN', 390);
    assert.equal(await chinese.page.locator('.job-file').textContent(), `XML 文件：${filename}`);
    await chinese.page.getByRole('button', { name: '重新分析', exact: true }).click();
    await chinese.page.locator('.recording .job-state.QUEUED').waitFor();
    assert.equal(await chinese.page.locator('.recording .job-state').textContent(), '等待分析');
    assert.equal(await chinese.page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true);
    await chinese.page.locator('.exam').screenshot({ path: path.join(root, 'target/ui-verification/workspace-retry-mobile.png') });
    console.log('PASS: Chinese retry feedback and XML filename on a narrow screen.');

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
    console.log('PASS: all 26 exams reachable in 20-item pages, delivered exam from another uploader visible without file actions, polling keeps selected page.');

    addExamHistory(chinese.state);
    await chinese.page.evaluate(() => refreshWorkspace());
    await chinese.page.getByRole('button', { name: '下一页', exact: true }).click();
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
