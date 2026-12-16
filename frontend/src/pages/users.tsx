import { Alert, Button, Modal, Pagination, Spin } from 'antd';
import { type FormEvent, useEffect, useState } from 'react';
import {
  type Account, type UserPage, createUser, errorMessage, listUsers, needsSessionCheck,
  setUserEnabled, validPassword, validUsername,
} from '../platform';
import { AccountFields } from './fields';

type Props = {
  token: string;
  onSessionChange: (message: string) => void;
};

export default function Users({ token, onSessionChange }: Props) {
  const [query, setQuery] = useState({ page: 1 });
  const [users, setUsers] = useState<UserPage>();
  const [failed, setFailed] = useState('');
  const [notice, setNotice] = useState('');
  const [dialog, setDialog] = useState<'create' | Account | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    setUsers(undefined);
    setFailed('');
    listUsers(query.page, controller.signal).then(
      (result) => { if (!controller.signal.aborted) setUsers(result); },
      (reason) => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setFailed(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [query, onSessionChange]);

  function open(value: 'create' | Account | null) {
    setError('');
    setNotice('');
    setDialog(value);
  }

  const verb = dialog && dialog !== 'create' && dialog.enabled ? '停用' : '恢复';

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!dialog || busy) return;
    const values = new FormData(event.currentTarget);
    setBusy(true);
    setError('');
    try {
      if (dialog === 'create') {
        const username = String(values.get('username'));
        const pass = String(values.get('initialPassword'));
        if (!validUsername(username)) return setError('请检查登录名格式。');
        if (!validPassword(pass)) return setError('临时密码须为 15–128 个字符。');
        await createUser(token, username, pass);
        setNotice(`已创建账号 ${username.toLowerCase()}。请通过安全渠道将临时密码交给本人。`);
      } else {
        await setUserEnabled(token, dialog.id, !dialog.enabled);
        setNotice(`已${verb}账号 ${dialog.username}。`);
      }
      setDialog(null);
      setQuery({ page: dialog === 'create' ? 1 : query.page });
    } catch (reason) {
      if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
      else setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <div className="heading">
        <div>
          <h1>账号管理</h1>
          <p>管理团队的普通账号。</p>
        </div>
        <Button type="primary" onClick={() => open('create')}>创建账号</Button>
      </div>
      {notice && <Alert showIcon role="status" type="success" title={notice} />}
      <section className="accounts" aria-label="普通账号">
        <div className="section-title">
          <h2>普通账号 {users && <span>{users.total}</span>}</h2>
          <Button size="small" type="text" disabled={!users && !failed}
            onClick={() => { setNotice(''); setQuery({ ...query }); }}>刷新列表</Button>
        </div>
        {failed ? <p role="alert" className="empty">{failed}</p>
          : !users ? <div className="empty"><Spin aria-label="加载账号列表" /></div>
          : !users.list.length ? <p className="empty">暂无普通账号</p> : (
            <>
              <table>
                <thead>
                  <tr><th>登录名</th><th>账号状态</th><th>密码状态</th><th>创建时间</th><th>操作</th></tr>
                </thead>
                <tbody>
                  {users.list.map((account) => (
                    <tr key={account.id}>
                      <th scope="row">{account.username}</th>
                      <td>
                        <span className={account.enabled ? 'enabled' : 'disabled'}>
                          {account.enabled ? '已启用' : '已停用'}
                        </span>
                      </td>
                      <td>{account.mustChangePassword ? '待改密' : '已设置'}</td>
                      <td><time dateTime={account.createdAt}>
                        {new Date(account.createdAt).toLocaleString('zh-CN', {
                          dateStyle: 'medium', timeStyle: 'short',
                        })}
                      </time></td>
                      <td>
                        <Button size="small" type="link" danger={account.enabled}
                          onClick={() => open(account)}>{account.enabled ? '停用' : '恢复'}</Button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
              <Pagination className="pagination" current={users.page} total={users.total}
                pageSize={users.pageSize} hideOnSinglePage showSizeChanger={false}
                responsive onChange={(page) => setQuery({ page })} />
            </>
          )}
      </section>
      {dialog && (
        <Modal open centered footer={null} mask={{ closable: !busy }} keyboard={!busy}
          closable={!busy} onCancel={() => open(null)}
          title={dialog === 'create' ? '创建普通账号' : `${verb}账号`}>
          <form onSubmit={submit} method="post">
            {error && <Alert showIcon type="error" title={error} />}
            {dialog === 'create' ? (
              <>
                <p className="intro">用户首次登录时需要修改临时密码。</p>
                <AccountFields create />
              </>
            ) : (
              <p className="confirm">
                确定{verb}账号 <strong>{dialog.username}</strong> 吗？
                {dialog.enabled ? '停用后，该账号的所有登录都会失效。' : '恢复后，该用户需要重新登录。'}
              </p>
            )}
            <div className="actions">
              <Button disabled={busy} onClick={() => open(null)}>取消</Button>
              <Button htmlType="submit" loading={busy} type="primary"
                danger={dialog !== 'create' && dialog.enabled}>
                {dialog === 'create' ? '创建账号' : `确认${verb}`}
              </Button>
            </div>
          </form>
        </Modal>
      )}
    </>
  );
}
