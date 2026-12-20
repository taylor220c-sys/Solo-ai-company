import { Alert, Button, ConfigProvider, Spin } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import { type FormEvent, lazy, Suspense, useCallback, useEffect, useState } from 'react';
import { type Health, readHealth } from '../health';
import {
  changePassword, errorMessage, login, logout, needsSessionCheck, readSession,
  type Session, validPassword, validUsername,
} from '../platform';
import { AccountFields, PasswordField } from './fields';
import './index.css';

const Users = lazy(() => import('./users'));
const Models = lazy(() => import('./models'));
const Knowledge = lazy(() => import('./knowledge'));
const Agents = lazy(() => import('./agents'));
const Conversations = lazy(() => import('./conversations'));
const sections = ['账号管理', '模型管理', '知识库', 'Agent 管理', '对话'] as const;

const labels = {
  loading: '正在检查服务状态',
  ready: '服务运行正常',
  unavailable: '服务暂时不可用',
  unknown: '无法获取服务状态',
};

function HealthStatus() {
  const [status, setStatus] = useState<Health | 'loading'>('loading');
  const [checkedAt, setCheckedAt] = useState('');
  useEffect(() => {
    if (status !== 'loading') return;
    const controller = new AbortController();
    readHealth(controller.signal)
      .catch(() => 'unknown' as const)
      .then((result) => {
        if (controller.signal.aborted) return;
        setStatus(result);
        setCheckedAt(new Date().toLocaleTimeString('zh-CN'));
      });
    return () => controller.abort();
  }, [status]);

  return (
    <div className="health">
      <div role="status">
        <strong><span className={status} />{labels[status]}</strong>
        {checkedAt && <small>上次检查 {checkedAt}</small>}
      </div>
      <Button type="text" size="small" loading={status === 'loading'}
        onClick={() => setStatus('loading')}>重新检查</Button>
    </div>
  );
}

export default function Home() {
  const [session, setSession] = useState<Session>();
  const [editing, setEditing] = useState(false);
  const [section, setSection] = useState<typeof sections[number]>('账号管理');
  const [showAccount, setShowAccount] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const user = session?.user;
  const changing = editing || user?.mustChangePassword;
  const managing = user?.role === 'ADMIN' && !changing;
  const chatting = !managing || section === '对话';

  const refresh = useCallback((message = '') => {
    setSession(undefined);
    setEditing(false);
    setSection('账号管理');
    setShowAccount(false);
    setNotice(message);
    setError('');
  }, []);

  useEffect(() => {
    if (session || error) return;
    const controller = new AbortController();
    readSession(controller.signal).then(
      (result) => { if (!controller.signal.aborted) setSession(result); },
      (reason) => { if (!controller.signal.aborted) setError(errorMessage(reason)); },
    );
    return () => controller.abort();
  }, [session, error]);

  async function submit(action: () => Promise<unknown>, message = '') {
    if (busy) return;
    setBusy(true);
    setNotice('');
    setError('');
    try {
      await action();
      refresh(message);
    } catch (reason) {
      if (needsSessionCheck(reason)) refresh(errorMessage(reason));
      else setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  }

  function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!session) return;
    setNotice('');
    const values = new FormData(event.currentTarget);
    const password = String(values.get('password'));
    if (!user) {
      const username = String(values.get('username'));
      if (!validUsername(username)) return setError('请输入有效的登录名。');
      return submit(() => login(session.token, username, password));
    }
    const next = String(values.get('newPassword'));
    if (!validPassword(next)) return setError('新密码须为 15–128 个字符。');
    if (password === next) return setError('新密码不能与当前密码相同。');
    if (next !== values.get('confirmPassword')) return setError('两次输入的新密码不一致。');
    return submit(() => changePassword(session.token, password, next), '密码已修改，请重新登录。');
  }

  function editPassword(value: boolean) {
    setEditing(value);
    setNotice('');
    setError('');
  }

  const feedback = error
    ? <Alert showIcon type="error" title={error} />
    : notice && <Alert role="status" showIcon type="info" title={notice} />;

  return (
    <ConfigProvider locale={zhCN} button={{ autoInsertSpace: false }} theme={{
      token: {
        colorPrimary: '#12614e', colorText: '#152f2b', colorBorder: '#ccd9d5',
        borderRadius: 9, controlHeight: 38, controlHeightLG: 44, fontFamily: 'inherit',
      },
    }}>
      <header className="masthead">
        <div className="brand">
          <svg width="36" height="36" viewBox="0 0 40 40" aria-hidden="true">
            <rect width="40" height="40" rx="11" fill="#143c36" />
            <path d="M10 26 20 9h10L20 26Z" fill="#9de7c3" />
            <path d="M10 31 20 14h10L20 31Z" fill="#fff" />
          </svg>
          Solo AI Company
        </div>
        <HealthStatus />
        {session && user && (
          <nav aria-label="当前账号">
            <span className="username">{user.username}</span>
            {managing && <Button disabled={busy} onClick={() => editPassword(true)}>修改密码</Button>}
            {!managing && !changing && (
              <Button disabled={busy} onClick={() => setShowAccount(!showAccount)}>
                {showAccount ? '返回对话' : '我的账号'}
              </Button>
            )}
            <Button type="text" disabled={busy} onClick={() => submit(() => logout(session.token))}>
              退出登录
            </Button>
          </nav>
        )}
      </header>
      {!session ? (
        <main className="center">
          {error ? <div className="retry">{feedback}<Button onClick={() => refresh()}>重试</Button></div>
            : <Spin aria-label="正在检查登录状态" />}
        </main>
      ) : user && !changing && !showAccount ? (
        <main className={chatting ? 'management chat-page' : 'management'}>
          {managing && (
            <fieldset className="management-nav" aria-label="团队管理">
              {sections.map(label => (
                <button key={label} type="button" aria-pressed={section === label}
                  onClick={() => setSection(label)}>{label}</button>
              ))}
            </fieldset>
          )}
          {feedback}
          <Suspense fallback={<Spin aria-label="正在加载页面" />}>
            {chatting ? <Conversations token={session.token} onSessionChange={refresh} />
              : section === 'Agent 管理' ? <Agents token={session.token} onSessionChange={refresh} />
              : section === '模型管理' ? <Models token={session.token} onSessionChange={refresh} />
              : section === '知识库' ? <Knowledge token={session.token} onSessionChange={refresh} />
              : <Users token={session.token} onSessionChange={refresh} />}
          </Suspense>
        </main>
      ) : (
        <main className="center">
          <section className="auth">
            <div className="art" aria-hidden="true">
              <svg viewBox="0 0 320 320">
                <title>Solo AI Company</title>
                <g fill="none" stroke="#b2f8de" strokeOpacity=".36">
                  <circle cx="160" cy="160" r="140" strokeDasharray="2 6" />
                  <circle cx="160" cy="160" r="102" />
                  <ellipse cx="160" cy="160" rx="186" ry="64" transform="rotate(-35 160 160)" />
                </g>
                <g fill="#9de7c3">
                  <circle cx="258" cy="60" r="5" />
                  <circle cx="61" cy="253" r="3" />
                  <path d="M101 194 160 94h59l-59 100Z" />
                </g>
                <path fill="#fff" d="M101 226 160 126h59l-59 100Z" />
              </svg>
            </div>
            <div className="auth-body">
              <h1>{!user ? '登录' : changing ? '修改密码' : '我的账号'}</h1>
              {!user || changing ? (
                <form onSubmit={handleSubmit} method="post">
                  <p className="intro">
                    {!user ? '请使用管理员分配的账号登录。'
                      : user.mustChangePassword ? '请先修改临时密码，再使用新密码登录。'
                      : '密码修改后，所有设备都需要重新登录。'}
                  </p>
                  {feedback}
                  {!user ? <AccountFields /> : (
                    <>
                      <input type="hidden" name="username" autoComplete="username" value={user.username} />
                      <PasswordField name="password" label={user.mustChangePassword ? '临时密码' : '当前密码'} />
                      <PasswordField name="newPassword" label="新密码" hint />
                      <PasswordField name="confirmPassword" label="确认新密码" />
                    </>
                  )}
                  <div className="actions">
                    {editing && <Button size="large" disabled={busy} onClick={() => editPassword(false)}>取消</Button>}
                    <Button size="large" type="primary" htmlType="submit" block loading={busy}>
                      {user ? '修改密码' : '登录'}
                    </Button>
                  </div>
                  {!user && <p className="help">忘记密码？请联系部署者在本机重置。</p>}
                </form>
              ) : (
                <>
                  {feedback}
                  <dl>
                    <dt>登录名</dt><dd>{user.username}</dd>
                    <dt>身份</dt><dd>普通用户</dd>
                  </dl>
                  <Button block type="primary" size="large" disabled={busy}
                    onClick={() => editPassword(true)}>修改密码</Button>
                </>
              )}
            </div>
          </section>
        </main>
      )}
    </ConfigProvider>
  );
}
