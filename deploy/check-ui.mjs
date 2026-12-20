// Exercise the packaged site on the disposable GitHub Actions runner only.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { test } from 'node:test';
import { setTimeout as wait } from 'node:timers/promises';

const base = process.argv[2];
assert.equal(process.env.GITHUB_ACTIONS, 'true');
assert.match(base, /^http:\/\/127\.0\.0\.1:\d+$/);
const project = process.argv[3];
assert.match(project, /^solo-check-[a-f0-9]{16}$/);
const initial = randomUUID();

// Exercise the same interactive terminal as the operator. Never log terminal contents.
async function updatePassword(action, username, password) {
  const command = `docker compose --env-file /dev/null -p ${project} -f compose.yml ` +
    'run --rm --no-deps --pull never -e SPRING_PROFILES_ACTIVE=accounts migrate ' +
    `--account.action=${action} --account.username=${username}`;
  const terminal = spawn('script', [
    '--quiet', '--return', '--flush', '--echo', 'never', '--command', command, '/dev/null',
  ], { timeout: 180_000 });
  const prompts = ['Temporary password:', 'Confirm password:'];
  let buffer = '';
  let sent = 0;
  terminal.stderr.resume();
  terminal.stdout.on('data', (chunk) => {
    buffer = (buffer + chunk).slice(-2048);
    if (sent < prompts.length && buffer.includes(prompts[sent])) {
      sent++;
      buffer = '';
      terminal.stdin.write(password + '\n');
    }
  });
  const [code] = await once(terminal, 'close');
  assert.equal(sent, 2, `${action} did not prompt twice`);
  assert.equal(code, 0, `${action} failed`);
}

test('部署者在终端初始化管理员', () => updatePassword('init-admin', 'stageadmin', initial));

test('管理员改密、模型与知识库管理、Agent 配置、私人流式对话、账号管理与部署者重置密码后登录', async (t) => {
  const { HOME, PATH, CHROMEWEBDRIVER } = process.env;
  const executable = CHROMEWEBDRIVER ? `${CHROMEWEBDRIVER}/chromedriver` : 'chromedriver';
  const driver = spawn(executable, ['--port=0'], {
    env: { HOME, PATH, LANG: 'C.UTF-8' },
    stdio: ['ignore', 'pipe', 'ignore'],
    timeout: 120_000,
  });
  await once(driver, 'spawn');
  t.after(() => driver.kill());
  let endpoint;
  for await (const line of createInterface({ input: driver.stdout })) {
    const ready = line.match(/started successfully on port (\d+)/);
    if (ready) {
      endpoint = `http://127.0.0.1:${ready[1]}/session`;
      break;
    }
  }
  assert.ok(endpoint, 'ChromeDriver did not start');

  // Only report the operation and selector. Driver responses can contain form values.
  async function command(path, body, label) {
    const response = await fetch(endpoint + path, {
      method: body ? 'POST' : path === '' ? 'DELETE' : 'GET',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(30_000),
    });
    if (!response.ok) throw new Error(`${label} failed (HTTP ${response.status})`);
    return (await response.json()).value;
  }

  const { sessionId } = await command('', { capabilities: { alwaysMatch: {
    browserName: 'chrome',
    timeouts: { implicit: 15_000, pageLoad: 20_000 },
    'goog:chromeOptions': { args: ['--headless', '--window-size=1366,900'] },
  } } }, 'Start Chrome');
  endpoint += '/' + sessionId;

  async function find(xpath) {
    const element = await command('/element', { using: 'xpath', value: xpath }, xpath);
    return '/element/' + element['element-6066-11e4-a52e-4f735466cecf'];
  }
  async function fill(name, text) {
    const field = await find(`//*[self::input or self::textarea][@name="${name}" and not(@type="hidden") and not(@disabled)]`);
    await command(field + '/value', { text }, name);
  }
  async function click(label, scope = '') {
    const button = await find(`${scope}//button[normalize-space(.)="${label}" and not(@disabled)]`);
    await command(button + '/click', {}, label);
  }
  async function login(username, password) {
    await find('//h1[.="登录"]');
    await fill('username', username);
    await fill('password', password);
    await click('登录');
  }

  // Wait until Ant Design finishes moving the dialog before interacting with it.
  const dialog = '//*[@role="dialog" and not(contains(@class,"ant-zoom-"))]';
  async function choose(value) {
    const label = await find(`${dialog}//label[.//input[@type="radio" and @value="${value}"]]`);
    await command(label + '/click', {}, value);
  }
  async function select(name, label) {
    const option = await find(`//select[@name="${name}"]/option[normalize-space(.)="${label}"]`);
    await command(option + '/click', {}, name);
  }
  async function checkModels() {
    const local = process.env.MODEL_ALLOWED_URLS.split(',')[0];
    assert.match(local, /^http:\/\/(?:10\.|172\.(?:1[6-9]|2\d|3[01])\.|192\.168\.)[\d.]+:\d+\/v1$/);
    const details = '//section[@aria-label="连接详情" and not(//*[@role="dialog"])]';
    await click('模型管理');
    await find('//h1[.="模型管理"]');
    await click('添加连接');
    await find(dialog);
    await fill('name', '内网模拟');
    await fill('baseUrl', local);
    await choose('NONE');
    await click('保存连接', dialog);
    await find(details + '//h2[.="内网模拟"]');

    for (const model of ['test-chat', 'test-vector']) {
      await click('添加模型', details);
      await find(dialog);
      await fill('remoteModel', model);
      if (model === 'test-vector') await choose('EMBEDDING');
      await click('保存模型', dialog);
      const row = `${details}//tr[th="${model}"]`;
      await click('测试连接', row);
      await find(`${dialog}//p[contains(., "计费") and contains(., "${model}")]`);
      await click('确认测试', dialog);
      const result = `//*[contains(text(), "测试成功，${model}") and not(//*[@role="dialog"])]`;
      const usage = model === 'test-vector' ? '输入 1 Token，向量维度 3' : '输入 2 Token，输出 1 Token';
      await find(`${result}[contains(., "尝试 1 次，${usage}")]`);
    }

    const chat = details + '//tr[th="test-chat"]';
    await click('停用', chat);
    await click('确认停用', dialog);
    await find(chat + '[td="已停用"]//button[.="测试连接" and @disabled]');
    await click('恢复', chat);
    await click('确认恢复', dialog);
    await find(chat + '[td="已启用"]//button[.="测试连接" and not(@disabled)]');
    await click('停用连接', details);
    await click('确认停用', dialog);
    await find(chat + '//button[.="测试连接" and @disabled]');
    await click('恢复连接', details);
    await click('确认恢复', dialog);
    await find(chat + '//button[.="测试连接" and not(@disabled)]');

    // Store only temporary credentials. Never call the second address.
    await click('添加连接');
    await find(dialog);
    await fill('name', '换钥测试');
    await fill('baseUrl', 'https://example.invalid/v1');
    await fill('apiKey', randomUUID());
    await click('保存连接', dialog);
    await find(details + '//h2[.="换钥测试"]');
    await click('更换密钥', details);
    await find(dialog);
    await fill('apiKey', randomUUID());
    await click('确认更换', dialog);
    await find('//*[contains(text(), "密钥已更换") and not(//*[@role="dialog"])]');
    await click('账号管理');
    await find('//h1[.="账号管理"]');
  }

  async function checkAgentAndChat() {
    await click('Agent 管理');
    await click('创建 Agent');
    await find(dialog);
    await fill('name', '测试助手');
    await select('providerId', '内网模拟');
    await select('modelId', 'test-chat');
    await fill('systemPrompt', '用于部署检查');
    await click('保存 Agent', dialog);
    const row = '//tr[th="测试助手" and not(//*[@role="dialog"])]';
    await find(row);

    await click('对话');
    await select('agentId', '测试助手');
    await click('新建会话');
    const history = '//aside[@aria-label="历史会话"]//button[.//strong[.="测试助手"]]';
    await find(history);
    await fill('text', '流式测试');
    await click('发送');
    const success = '//article[@data-status="SUCCEEDED"]//p[.="模拟回复🌏<em>纯文本</em>"]';
    await find(success);
    await fill('text', '停止测试');
    await click('发送');
    await find('//article//p[starts-with(., "保留部分回复")]');
    await click('停止生成');
    await find('//button[.="刷新记录" and not(@disabled)]');

    // Leave the conversation, change availability and reopen it from server history.
    await click('Agent 管理');
    await click('停用', row);
    await click('确认停用', dialog);
    await click('恢复', row);
    await click('确认恢复', dialog);
    await find(row + '//button[.="停用"]');
    await click('对话');
    await command(await find(history) + '/click', {}, '历史会话');
    await find(success);
    // Stopping fetch and committing the cancellation happen asynchronously. Only refresh history.
    for (let attempt = 0; attempt < 20; attempt++) {
      await find('//button[.="刷新记录" and not(@disabled)]');
      const turn = await find('//article[p="停止测试"]');
      if (await command(turn + '/attribute/data-status', undefined, '生成状态') !== 'RUNNING') break;
      await wait(250);
      await click('刷新记录');
    }
    await find('//article[@data-status="CANCELLED"]//p[starts-with(., "保留部分回复")]');
    await click('账号管理');
    await find('//h1[.="账号管理"]');
  }

  async function checkKnowledge() {
    const details = '//section[@aria-label="知识库详情" and not(//*[@role="dialog"])]';
    const connection = process.env.MODEL_ALLOWED_URLS.split(',')[0];
    async function chooseModel() {
      await find(dialog);
      await select('providerId', '内网模拟');
      await select('embeddingModelId', 'test-vector');
    }
    async function waitForTask(label) {
      const task = `${details}//li[@data-status and contains(., "${label}")]`;
      for (let attempt = 0; attempt < 40; attempt++) {
        await find(`${details}//button[.="刷新任务" and not(@disabled)]`);
        const state = await command(await find(task) + '/attribute/data-status', undefined, '任务状态');
        if (state === 'SUCCEEDED') {
          // A publish may have committed between the separate library and task reads.
          await click('刷新任务', details);
          await find(task + '[@data-status="SUCCEEDED"]');
          return;
        }
        assert.ok(['UPLOADING', 'QUEUED', 'RUNNING'].includes(state), `${label} failed: ${state}`);
        await wait(250);
        await click('刷新任务', details);
      }
      assert.fail(`${label} did not finish`);
    }
    await click('知识库');
    await click('创建知识库');
    await chooseModel();
    await fill('name', '部署资料');
    await click('保存知识库', dialog);
    await find(details + '//h2[.="部署资料"]');
    await click('上传文档', details);
    await find(`${dialog}//div[contains(., "${connection}") and contains(., "test-vector")]`);
    await fill('file', process.argv[4]);
    await click('提交导入', dialog);
    await waitForTask('导入');
    await find(details + '//tr[th="guide.md" and td="已发布"]');
    await click('停用知识库', details);
    await click('确认停用', dialog);
    await find(details + '//button[.="上传文档" and @disabled]');
    await click('恢复知识库', details);
    await click('确认恢复', dialog);
    await find(details + '//button[.="上传文档" and not(@disabled)]');

    await click('Agent 管理');
    await click('创建 Agent');
    await find(dialog);
    await fill('name', '资料助手');
    await select('providerId', '内网模拟');
    await select('modelId', 'test-chat');
    await select('knowledgeBaseId', '部署资料');
    await fill('systemPrompt', '根据团队资料回答');
    await click('保存 Agent', dialog);
    await find('//tr[th="资料助手" and not(//*[@role="dialog"])]');
    await click('对话');
    await select('agentId', '资料助手');
    await click('新建会话');
    await find('//form//small[contains(., "向量服务") and contains(., "聊天服务")]');
    await fill('text', '服务窗口在哪？');
    await click('发送');
    const source = '//article[@data-status="SUCCEEDED"]//section[@aria-label="参考资料"]//li[normalize-space(.)="guide.md · 第 1 片"]';
    await find(source);
    await fill('text', '没有相关资料');
    await click('发送');
    await find('//article[@data-status="FAILED"]//small[contains(., "未找到可用资料")]');
    await click('知识库');
    await click('重建知识库', details);
    await chooseModel();
    await click('确认重建', dialog);
    await waitForTask('整库重建');
    await click('Agent 管理');
    const agent = '//tr[th="资料助手" and not(//*[@role="dialog"])]';
    await click('编辑', agent);
    await find(dialog + '//option[contains(., "已重建")]');
    await find(dialog + '//button[.="保存 Agent" and @disabled]');
    await select('knowledgeBaseId', '部署资料');
    await click('保存 Agent', dialog);
    await find(agent);
    await click('对话');
    const history = '//aside[@aria-label="历史会话"]//button[.//strong[.="资料助手"]]';
    await command(await find(history) + '/click', {}, '知识库会话历史');
    await find(source);
    await find('//article[@data-status="FAILED"]//small[contains(., "未找到可用资料")]');
    await click('账号管理');
    await find('//h1[.="账号管理"]');
  }

  try {
    const permanent = randomUUID();
    const temporary = randomUUID();
    await command('/url', { url: base }, 'Load site');
    await login('stageadmin', initial);
    await find('//h1[.="修改密码"]');
    await fill('password', initial);
    await fill('newPassword', permanent);
    await fill('confirmPassword', permanent);
    await click('修改密码', '//form');
    await login('stageadmin', permanent);
    await find('//h1[.="账号管理"]');
    await checkModels();
    await checkAgentAndChat();
    await checkKnowledge();
    await click('创建账号');
    await find(dialog);
    await fill('username', 'stageuser');
    await fill('initialPassword', temporary);
    await click('创建账号', dialog);

    const row = '//tr[th="stageuser" and not(//*[@role="dialog"])]';
    await click('停用', row + '[td="已启用"]');
    await click('确认停用', dialog);
    await click('恢复', row + '[td="已停用"]');
    await click('确认恢复', dialog);
    await find(row + '[td="已启用"]');
    await click('退出登录');
    await login('stageuser', temporary);
    await find('//h1[.="修改密码"]');
    await click('退出登录');
    await find('//h1[.="登录"]');
    const reset = randomUUID();
    await updatePassword('reset-password', 'stageuser', reset);
    await login('stageuser', reset);
    await find('//h1[.="修改密码"]');
    await click('退出登录');
    await find('//h1[.="登录"]');
  } finally {
    await command('', undefined, 'Close Chrome');
  }
});
