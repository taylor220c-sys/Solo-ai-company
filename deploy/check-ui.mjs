// Exercise the packaged site on the disposable GitHub Actions runner only.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { test } from 'node:test';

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

test('网页改密、创建账号、停用、恢复、退出及部署者重置密码后登录', async (t) => {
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
      method: body ? 'POST' : 'DELETE',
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
    const field = await find(`//input[@name="${name}" and not(@type="hidden")]`);
    await command(field + '/value', { text }, name);
  }
  async function click(label, scope = '') {
    const button = await find(`${scope}//button[normalize-space(.)="${label}"]`);
    await command(button + '/click', {}, label);
  }
  async function login(username, password) {
    await find('//h1[.="登录"]');
    await fill('username', username);
    await fill('password', password);
    await click('登录');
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
    // Wait until Ant Design finishes moving the dialog before interacting with it.
    const dialog = '//*[@role="dialog" and not(contains(@class,"ant-zoom-"))]';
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
