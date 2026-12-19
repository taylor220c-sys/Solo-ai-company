import { Alert, Button, Input, Modal, Pagination, Radio, Spin } from 'antd';
import { type FormEvent, useEffect, useState } from 'react';
import { errorMessage, needsSessionCheck } from '../platform';
import {
  changeStatus, createModel, createProvider, listModels, listProviders, type Model, type Page,
  type Provider, replaceCredential, testConnection, type TestResult,
} from '../model';
import './models.css';

type Props = { token: string; onSessionChange: (message: string) => void };
type Dialog =
  | { action: 'provider' | 'credential' | 'model' }
  | { action: 'status'; item: Model | Provider }
  | { action: 'test'; item: Model };

function Status({ enabled }: { enabled: boolean }) {
  return <span className={enabled ? 'enabled' : 'disabled'}>{enabled ? '已启用' : '已停用'}</span>;
}

function ModelList({ provider, open, onSessionChange }: {
  provider: Provider; open: (dialog: Dialog) => void; onSessionChange: Props['onSessionChange'];
}) {
  const [page, setPage] = useState(1);
  const [models, setModels] = useState<Page<Model>>();
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    listModels(provider.id, page, controller.signal).then(
      (data) => { if (!controller.signal.aborted) setModels(data); },
      (reason) => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setError(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [provider.id, page, onSessionChange]);

  if (error) return <p role="alert" className="empty">{error}</p>;
  if (!models) return <div className="empty"><Spin aria-label="加载模型" /></div>;
  if (!models.list.length) return <p className="empty">暂无模型，请添加服务商提供的模型标识。</p>;
  return (
    <>
      <table>
        <thead>
          <tr><th>模型标识</th><th>用途</th><th>模型状态</th><th>操作</th></tr>
        </thead>
        <tbody>
          {models.list.map((model) => (
            <tr key={model.id}>
              <th scope="row">{model.remoteModel}</th>
              <td>{model.kind === 'CHAT' ? '聊天' : '向量'}</td>
              <td><Status enabled={model.enabled} /></td>
              <td>
                <Button type="link" size="small" disabled={!provider.enabled || !model.enabled}
                  onClick={() => open({ action: 'test', item: model })}>测试连接</Button>
                <Button type="link" size="small" danger={model.enabled}
                  onClick={() => open({ action: 'status', item: model })}>{model.enabled ? '停用' : '恢复'}</Button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <Pagination className="pagination" current={page} total={models.total} pageSize={models.pageSize}
        hideOnSinglePage showSizeChanger={false} responsive
        onChange={(next) => { setModels(undefined); setPage(next); }} />
    </>
  );
}

function testSummary(model: Model, result: TestResult) {
  const parts = [`测试成功，${model.remoteModel} 耗时 ${result.durationMs} 毫秒`, `尝试 ${result.attempts} 次`];
  if (result.inputTokens !== null) parts.push(`输入 ${result.inputTokens} Token`);
  if (result.outputTokens !== null) parts.push(`输出 ${result.outputTokens} Token`);
  if (result.dimension !== null) parts.push(`向量维度 ${result.dimension}`);
  return `${parts.join('，')}。`;
}

function ProviderFields() {
  const [auth, setAuth] = useState<Provider['authType']>('BEARER');
  return (
    <>
      <div className="field">
        <label htmlFor="name">连接名称</label>
        <Input name="name" id="name" required placeholder="团队使用的名称" />
      </div>
      <div className="field">
        <label htmlFor="baseUrl">服务地址</label>
        <Input name="baseUrl" id="baseUrl" type="url" required autoCapitalize="none"
          placeholder="https://api.example.com/v1" spellCheck={false} aria-describedby="server-rule" />
        <small id="server-rule">填写部署者批准的完整接口根地址，保存后不可更改。</small>
      </div>
      <div className="model-choice">
        <span id="auth-method">认证方式</span>
        <Radio.Group name="authType" aria-labelledby="auth-method" value={auth}
          onChange={event => setAuth(event.target.value)}>
          <Radio value="BEARER">使用密钥</Radio>
          <Radio value="NONE">无密钥</Radio>
        </Radio.Group>
      </div>
      {auth === 'BEARER' ? <KeyField />
        : <p className="intro">仅限已批准的内网服务，请填写包含 IP 地址和端口的完整服务地址。</p>}
    </>
  );
}

function KeyField() {
  return (
    <div className="field">
      <label htmlFor="apiKey">API 密钥</label>
      <input name="apiKey" id="apiKey" type="password" required autoComplete="off"
        spellCheck={false} aria-describedby="key-rule" />
      <small id="key-rule">仅限 HTTPS 服务。密钥提交后无法查看。</small>
    </div>
  );
}

function ModelFields() {
  return (
    <>
      <div className="field">
        <label htmlFor="remoteModel">模型标识</label>
        <Input name="remoteModel" id="remoteModel" required spellCheck={false} autoCapitalize="none"
          placeholder="填写服务商提供的模型标识" />
      </div>
      <div className="model-choice">
        <span id="model-kind">用途</span>
        <Radio.Group name="kind" defaultValue="CHAT" aria-labelledby="model-kind">
          <Radio value="CHAT">聊天</Radio>
          <Radio value="EMBEDDING">向量</Radio>
        </Radio.Group>
      </div>
    </>
  );
}

export default function Models({ token, onSessionChange }: Props) {
  const [query, setQuery] = useState({ page: 1 });
  const [providers, setProviders] = useState<Page<Provider>>();
  const [selected, setSelected] = useState('');
  const [failed, setFailed] = useState('');
  const [notice, setNotice] = useState('');
  const [dialog, setDialog] = useState<Dialog>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const provider = providers?.list.find(item => item.id === selected) ?? providers?.list[0];

  useEffect(() => {
    const controller = new AbortController();
    listProviders(query.page, controller.signal).then(
      (result) => { if (!controller.signal.aborted) setProviders(result); },
      (reason) => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setFailed(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [query, onSessionChange]);

  function refresh(page: number, id: string) {
    setProviders(undefined);
    setSelected(id);
    setFailed('');
    setQuery({ page });
  }

  function open(next: Dialog) {
    setNotice('');
    setError('');
    setDialog(next);
  }

  const status = dialog?.action === 'status' ? dialog.item : null;
  const verb = status?.enabled ? '停用' : '恢复';
  const title = dialog?.action === 'provider' ? '添加连接'
    : dialog?.action === 'model' ? '添加模型'
    : dialog?.action === 'test' ? '测试连接'
    : status ? verb + ('name' in status ? '连接' : '模型') : '更换密钥';
  const confirm = dialog?.action === 'provider' ? '保存连接'
    : dialog?.action === 'model' ? '保存模型'
    : dialog?.action === 'test' ? '确认测试'
    : status ? `确认${verb}` : '确认更换';

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!dialog || busy) return;
    const form = event.currentTarget;
    const data = new FormData(form);
    const secret = form.elements.namedItem('apiKey');
    if (secret instanceof HTMLInputElement) secret.value = '';
    setBusy(true);
    setError('');
    try {
      if (dialog.action === 'provider') {
        const created = await createProvider(token, String(data.get('name')), String(data.get('baseUrl')),
          data.get('authType') as Provider['authType'], String(data.get('apiKey') ?? ''));
        setNotice('连接已保存，可以添加模型。');
        refresh(1, created.id);
      } else if (provider) {
        switch (dialog.action) {
          case 'model':
            await createModel(token, provider.id, String(data.get('remoteModel')), data.get('kind') as Model['kind']);
            setNotice('模型已保存。');
            break;
          case 'credential':
            await replaceCredential(token, provider, String(data.get('apiKey')));
            setNotice('密钥已更换，新调用将使用新密钥。');
            break;
          case 'status':
            await changeStatus(token, dialog.item);
            setNotice(`已${verb}${'name' in dialog.item ? dialog.item.name : dialog.item.remoteModel}。`);
            break;
          case 'test':
            setNotice(testSummary(dialog.item, await testConnection(token, provider, dialog.item)));
            break;
        }
        if (dialog.action !== 'test') refresh(query.page, provider.id);
      }
      setDialog(undefined);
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
          <h1>模型管理</h1>
          <p>管理团队使用的 OpenAI 兼容服务和模型。</p>
        </div>
        <Button type="primary" onClick={() => open({ action: 'provider' })}>添加连接</Button>
      </div>
      {notice && <Alert role="status" showIcon type="success" title={notice} />}
      <div className="model-layout">
        <section className="accounts" aria-label="服务连接">
          <div className="section-title">
            <h2>服务连接 {providers && <span>{providers.total}</span>}</h2>
            <Button type="text" size="small" disabled={!providers && !failed}
              onClick={() => { setNotice(''); refresh(query.page, selected); }}>刷新列表</Button>
          </div>
          {failed ? <p className="empty" role="alert">{failed}</p>
            : !providers ? <div className="empty"><Spin aria-label="加载连接" /></div>
            : !providers.list.length ? <p className="empty">暂无连接</p> : (
              <>
                <div className="provider-list">
                  {providers.list.map(item => (
                    <button type="button" key={item.id} aria-pressed={provider?.id === item.id}
                      onClick={() => { setSelected(item.id); setNotice(''); }}>
                      <strong>{item.name}</strong>
                      <Status enabled={item.enabled} />
                    </button>
                  ))}
                </div>
                <Pagination className="pagination" current={providers.page} total={providers.total}
                  pageSize={providers.pageSize} simple={{ readOnly: true }} hideOnSinglePage showSizeChanger={false}
                  onChange={page => { setNotice(''); refresh(page, ''); }} />
              </>
            )}
        </section>
        <section className="accounts model-details" aria-label="连接详情">
          {provider ? (
            <>
              <div className="provider-summary">
                <h2>{provider.name}</h2>
                <p>{provider.baseUrl}</p>
                <div className="provider-actions">
                  <Status enabled={provider.enabled} />
                  <small>{provider.hasCredential ? '已设置密钥' : '无密钥'}</small>
                  {provider.authType === 'BEARER' && (
                    <Button size="small" onClick={() => open({ action: 'credential' })}>更换密钥</Button>
                  )}
                  <Button size="small" danger={provider.enabled}
                    onClick={() => open({ action: 'status', item: provider })}>
                    {provider.enabled ? '停用连接' : '恢复连接'}
                  </Button>
                </div>
                {!provider.enabled && <p className="intro">连接已停用，下列模型均无法调用。</p>}
              </div>
              <div className="section-title">
                <h2>模型列表</h2>
                <Button disabled={!provider.enabled} onClick={() => open({ action: 'model' })}>添加模型</Button>
              </div>
              <ModelList key={provider.id} provider={provider} open={open} onSessionChange={onSessionChange} />
            </>
          ) : <p className="empty">{providers ? '添加连接后，即可配置聊天和向量模型。' : '等待加载连接'}</p>}
        </section>
      </div>
      {dialog && (
        <Modal open centered title={title} footer={null} mask={{ closable: !busy }} keyboard={!busy}
          closable={!busy} onCancel={() => setDialog(undefined)}>
          <form onSubmit={submit} method="post" autoComplete="off" className="model-form">
            {dialog.action === 'provider' ? <ProviderFields /> : (
              <>
                <p className="target"><strong>{provider?.name}</strong><br />{provider?.baseUrl}</p>
                {dialog.action === 'credential' && <KeyField />}
                {dialog.action === 'model' && <ModelFields />}
                {dialog.action === 'test' && (
                  <p className="confirm">向 <strong>{dialog.item.remoteModel}</strong> 发送固定短文本以测试连接。
                    供应商可能对此次调用计费。</p>
                )}
                {status && (
                  <p className="confirm">确定{verb} <strong>{'name' in status ? status.name : status.remoteModel}</strong> 吗？
                    {status.enabled && 'name' in status && '该连接下的所有模型都将暂停调用。'}</p>
                )}
              </>
            )}
            {error && <Alert role="alert" showIcon type="error" title={error} />}
            <div className="actions">
              <Button disabled={busy} onClick={() => setDialog(undefined)}>取消</Button>
              <Button htmlType="submit" type="primary" danger={status?.enabled} loading={busy}>{confirm}</Button>
            </div>
          </form>
        </Modal>
      )}
    </>
  );
}
