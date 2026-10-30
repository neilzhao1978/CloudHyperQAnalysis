'use strict';
const I18n = (() => {
  const preferred = (navigator.languages?.length ? navigator.languages : [navigator.language])
    .find(language => /^(zh|en)(-|$)/i.test(language || '')) || 'en';
  const chinese = /^zh(-|$)/i.test(preferred);
  const locale = chinese ? 'zh-CN' : 'en';
  const messages = {
    title: ['HyperQ · Upload agent', 'HyperQ · 自动上传'],
    brand: ['/ Upload agent', '/ 自动上传'],
    eyebrow: ['AUTOMATIC UPLOADS', '自动上传'],
    heading: ['Recordings go up on their own.', '心电记录自动上传。'],
    description: ['The agent watches two folders and uploads each correctly named XML (as a ZIP) and source PDF saved today, once its size stops changing.', '程序监视两个文件夹，自动上传当天保存、文件名正确且大小不再变化的 XML（打包为 ZIP）和原始 PDF。'],
    settings: ['Settings', '设置'],
    serverUrl: ['Service address', '服务地址'],
    orgId: ['Organization ID', '机构 ID'],
    orgName: ['Organization name', '机构名称'],
    token: ['API token', 'API 令牌'],
    tokenSaved: ['A token is saved ({hint}). Leave blank to keep it.', '已保存令牌（{hint}）。留空则保持不变。'],
    tokenSavedNoHint: ['A token is saved. Leave blank to keep it.', '已保存令牌。留空则保持不变。'],
    tokenMissing: ['Paste the API token issued by the service administrator.', '请粘贴服务管理员签发的 API 令牌。'],
    folder1: ['Watch folder 1', '监视文件夹 1'],
    folder2: ['Watch folder 2', '监视文件夹 2'],
    subfolders: ['Include subfolders', '包含子文件夹'],
    folderHint: ['XML and PDF files are accepted in either folder. The Windows service account must be able to read them; mapped drive letters are not available to services, so use local or UNC paths.', '两个文件夹均可存放 XML 和 PDF。Windows 服务账户必须有读取权限；服务无法使用映射的网络驱动器盘符，请使用本地路径或 UNC 路径。'],
    save: ['Save', '保存'],
    check: ['Test connection', '测试连接'],
    saving: ['Saving…', '正在保存…'],
    saved: ['Settings saved. Uploads start within a few seconds.', '设置已保存，几秒内开始上传。'],
    checking: ['Testing…', '正在测试…'],
    status: ['Status', '状态'],
    ready: ['Watching', '正在监视'],
    notReady: ['Not configured', '未配置'],
    lastScan: ['Last scan {time}', '最近扫描：{time}'],
    noScan: ['Waiting for the first scan.', '等待首次扫描。'],
    rulesHint: ['Files are named patientName-yyyyMMdd-HHmmss-age岁-gender or patientName-yyyyMMdd-HHmmss-gender-age岁, ending in .xml or .pdf, for example 周海宁-20260930-103307-男-45岁.XML. Matching XML and PDF files must use the same complete filename stem. Only files saved (created or modified) today are uploaded. Each file is uploaded once; a changed file is uploaded again as a new version.', '文件名格式为：姓名-yyyyMMdd-HHmmss-年龄岁-性别 或 姓名-yyyyMMdd-HHmmss-性别-年龄岁，扩展名为 .xml 或 .pdf，例如 周海宁-20260930-103307-男-45岁.XML。配对的 XML 和 PDF 文件主干必须完全相同。只上传当天保存（创建或修改）的文件。每个文件只上传一次；文件内容变化后作为新版本再次上传。'],
    uploads: ['Latest 20 uploads', '最近 20 条上传记录'],
    refresh: ['Refresh', '刷新'],
    skipped: ['Files not uploaded', '未上传的文件'],
    skippedHint: ['XML and PDF files in the watch folders that the agent will not upload as they are.', '监视文件夹中不会按原样上传的 XML 和 PDF 文件。'],
    noUploads: ['No files uploaded yet.', '尚无上传记录。'],
    noSkipped: ['None.', '无。'],
    skippedShown: ['Showing the first {shown} of {total} files.', '仅显示前 {shown} 个，共 {total} 个文件。'],
    countUPLOADED: ['Uploaded', '已上传'],
    countActive: ['Queued or uploading', '排队或上传中'],
    countRETRY: ['Retrying', '等待重试'],
    countProblem: ['Rejected or missing', '被拒绝或文件丢失'],
    statePENDING: ['Queued', '排队中'],
    stateUPLOADING: ['Uploading', '上传中'],
    stateUPLOADED: ['Uploaded', '已上传'],
    stateRETRY: ['Retrying', '等待重试'],
    stateWAITING: ['Waiting', '等待中'],
    stateREJECTED: ['Rejected', '已拒绝'],
    stateMISSING: ['Missing', '文件丢失'],
    kindXML: ['XML → ZIP', 'XML → ZIP'],
    kindPDF: ['PDF', 'PDF'],
    found: ['Found {time}', '发现时间：{time}'],
    uploadedAt: ['Uploaded {time}', '上传时间：{time}'],
    attempts: ['Attempts: {count}', '尝试次数：{count}'],
    nextAttempt: ['Next attempt {time}', '下次尝试：{time}'],
    exam: ['Exam {id}', '检查 {id}'],
    serverStatus: ['Service status: {status}', '服务端状态：{status}'],
    waveforms: ['Waveforms: {files}', '波形文件：{files}'],
    organization: ['Organization: {name}', '机构：{name}'],
    retry: ['Retry', '重试'],
    retryQueued: ['Upload queued again.', '已重新加入上传队列。'],
    footer: ['Upload agent', '自动上传程序'],
    requestFailed: ['Request failed ({status}).', '请求失败（{status}）。'],
    agentOffline: ['The agent is not responding. Check that the HyperQ Upload Agent service is running.', '上传程序未响应，请检查 HyperQ Upload Agent 服务是否正在运行。']
  };
  const errors = {
    'Enter the service address as an http or https URL, such as http://analysis-server:8080.': '请输入以 http 或 https 开头的服务地址，例如 http://analysis-server:8080。',
    'Enter the organization ID shown by the service, such as 5d0f6c1e-8f4b-4a57-b1c3-0e2b9f4d7a21.': '请输入服务中显示的机构 ID，例如 5d0f6c1e-8f4b-4a57-b1c3-0e2b9f4d7a21。',
    'Enter an organization name of at most 150 characters.': '机构名称不能超过 150 个字符。',
    'Enter the API token issued for this organization.': '请输入为该机构签发的 API 令牌。',
    'Enter each watch folder as a full path, such as D:\\Exports\\XML.': '请输入完整的监视文件夹路径，例如 D:\\Exports\\XML。',
    'Enter at least one watch folder.': '请至少输入一个监视文件夹。',
    'Check the settings and try again.': '请检查设置后重试。',
    'Connected. The token is valid for this organization.': '连接成功，令牌对该机构有效。',
    'The service rejected the token.': '服务拒绝了该令牌。',
    'The service rejected the token or organization.': '服务拒绝了该令牌或机构。',
    'The service could not be reached.': '无法连接服务。',
    'The selected organization is not available to this token.': '该令牌无权访问此机构，请检查机构 ID。',
    'Ask the admin for a token assigned to an organization.': '请向管理员申请已分配机构的令牌。',
    'A valid bearer token is required.': '请使用有效的访问令牌。',
    'Upload not found.': '未找到上传记录。',
    'Only uploads that have not succeeded can be retried.': '只能重试未成功的上传。',
    'The agent could not complete the request.': '上传程序未能完成请求。',
    'The name must be patientName-yyyyMMdd-HHmmss-age岁-gender or patientName-yyyyMMdd-HHmmss-gender-age岁, ending in .xml or .pdf and using 男 or 女.': '文件名必须为：姓名-yyyyMMdd-HHmmss-年龄岁-性别 或 姓名-yyyyMMdd-HHmmss-性别-年龄岁，扩展名为 .xml 或 .pdf，性别使用男或女。',
    'The file is empty.': '文件为空。',
    'PDF exceeds 200 MB.': 'PDF 文件超过 200 MB。',
    'ZIP exceeds 200 MB.': 'ZIP 文件超过 200 MB。',
    'Expanded ZIP exceeds the size limit.': 'ZIP 解压后的大小超过限制。',
    'The file is not a PDF.': '该文件不是有效的 PDF。',
    'The file was saved before today; only files saved today are uploaded.': '文件保存日期早于今天；只上传当天保存的文件。',
    'The uploaded file is not a PDF.': '上传的文件不是有效的 PDF。',
    'The folder does not exist or cannot be read by the agent\'s account.': '文件夹不存在，或上传程序的账户无权读取。',
    'The file was moved or deleted before it was uploaded.': '文件在上传前已被移动或删除。',
    'The file changed before it was uploaded; the new version is uploaded separately.': '文件在上传前发生了变化，新版本将单独上传。',
    'The file could not be read; it may still be in use.': '无法读取文件，可能仍被占用。',
    'Waveform references must be relative paths inside the ZIP.': '波形文件引用必须使用 ZIP 内的相对路径。',
    'A referenced waveform is missing or outside the ZIP.': '引用的波形文件缺失或位于 ZIP 外部。',
    'Packages may contain only recording XML and FUL files.': '记录包中只能包含 XML 和 FUL 文件。',
    'The processing queue is full. Try again later.': '处理队列已满，请稍后重试。',
    'The recording XML is malformed or contains external entities.': 'XML 格式不正确或包含外部实体。',
    'XML entities and document types are not allowed.': 'XML 不允许包含实体或文档类型声明。',
    'Each ZIP must contain exactly one recording XML and its associated FUL file, if required.': '每个 ZIP 必须包含一个 XML 记录；如需波形文件，还应包含对应的 FUL 文件。',
    'Selected analysis type does not match the recording XML. Use automatic detection or the correct type.': '所选分析类型与 XML 不匹配。',
    'Use a PDF filename under 256 characters.': 'PDF 文件名必须少于 256 个字符。',
    'Upload exceeds the 200 MB limit.': '上传文件超过 200 MB 限制。',
    'Check the request fields and file.': '请检查上传内容。',
    'The request could not be completed.': '服务未能完成请求，将自动重试。',
    'Request refused.': '请求被拒绝。',
    'Failed to fetch': '无法连接上传程序。',
    'NetworkError when attempting to fetch resource.': '无法连接上传程序。',
    'Load failed': '无法连接上传程序。'
  };
  function t(key, values = {}) {
    const template = messages[key]?.[chinese ? 1 : 0] || key;
    return template.replace(/\{(\w+)\}/g, (match, name) => String(values[name] ?? match));
  }
  function error(message = '') {
    if (!chinese || !message) return message;
    if (errors[message]) return errors[message];
    const waveform = /^Waiting for the referenced waveform file (.+)\.$/.exec(message);
    if (waveform) return `等待引用的波形文件 ${waveform[1]}。`;
    const http = /^The service replied with HTTP (\d+)\.$/.exec(message);
    if (http) return `服务返回 HTTP ${http[1]}。`;
    const name = /^Name the (XML|PDF) patientName-yyyyMMdd-HHmmss-age岁-gender\.(xml|pdf) or patientName-yyyyMMdd-HHmmss-gender-age岁\.\2, using 男 or 女\.$/.exec(message);
    if (name) return `${name[1]} 文件名必须为：姓名-yyyyMMdd-HHmmss-年龄岁-性别.${name[2]} 或 姓名-yyyyMMdd-HHmmss-性别-年龄岁.${name[2]}，性别使用男或女。`;
    return message;
  }
  function apply() {
    document.documentElement.lang = locale;
    document.querySelectorAll('[data-i18n]').forEach(node => { node.textContent = t(node.dataset.i18n); });
  }
  return { t, error, apply, locale };
})();
