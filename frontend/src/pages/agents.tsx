import { Alert, Button, Input, Modal, Pagination, Spin } from 'antd';
import { type FormEvent, useCallback, useEffect, useState } from 'react';
import { type Agent, type AgentDetail, listAgents, loadAgent, saveAgent, toggleAgent } from '../agent';
import { type KnowledgeBase, listBases } from '../knowledge';
import { listModels, listProviders, type Page, type Provider } from '../model';
import { errorMessage, needsSessionCheck } from '../platform';
import Choice from './choice';

type Props = { token: string; onSessionChange: (message: string) => void };
type Dialog = { action: 'create' } | { action: 'edit' | 'status'; agent: Agent };

function AgentDialog({ dialog, token, onSessionChange, close }: Props & {
  dialog: Dialog; close: (message?: string) => void;
}) {
  const [detail, setDetail] = useState<AgentDetail>();
  const [provider, setProvider] = useState<Provider>();
  const [model, setModel] = useState<{ id: string; name: string }>();
  const [binding, setBinding] = useState<KnowledgeBase | null>();
  const [original, setOriginal] = useState<KnowledgeBase>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const editing = dialog.action === 'edit';
  const status = dialog.action === 'status' ? dialog.agent : null;
  const action = status ? status.enabled ? '停用' : '恢复' : editing ? '编辑' : '创建';

  useEffect(() => {
    if (dialog.action !== 'edit') return;
    const controller = new AbortController();
    loadAgent(dialog.agent.id, controller.signal).then(
      data => { if (!controller.signal.aborted) setDetail(data); },
      reason => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setError(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [dialog, onSessionChange]);

  const chatModels = useCallback(async (page: number, signal: AbortSignal) => {
    const data = await listModels(provider?.id ?? '', page, signal);
    const list = data.list.filter(item => item.kind === 'CHAT').map(item => ({
      id: item.id, name: item.remoteModel, enabled: item.enabled,
    }));
    return { ...data, list };
  }, [provider]);

  const bases = useCallback(async (page: number, signal: AbortSignal) => {
    const data = await listBases(page, signal);
    const current = data.list.find(base => base.id === detail?.knowledgeBaseId);
    if (current && !signal.aborted) setOriginal(current);
    const list = data.list.filter(base => base.enabled && base.state === 'READY');
    return { ...data, list };
  }, [detail?.knowledgeBaseId]);

  const needsRebind = binding === undefined && original && original.spaceId !== detail?.knowledgeSpaceId;
  const modelId = provider ? model?.id : detail?.modelId;
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || needsRebind) return;
    setError('');
    setBusy(true);
    try {
      if (status) {
        await toggleAgent(token, status);
        close(`已${action} ${status.name}。`);
      } else if (modelId) {
        const fields = new FormData(event.currentTarget);
        await saveAgent(token, String(fields.get('name')), modelId, String(fields.get('systemPrompt')), detail, binding);
        close('Agent 已保存。');
      }
    } catch (reason) {
      if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
      else setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal open centered title={`${action} Agent`} footer={null} closable={!busy} keyboard={!busy}
      mask={{ closable: !busy }} onCancel={() => close()}>
      <form onSubmit={submit} method="post" autoComplete="off">
        {status ? (
          <p className="confirm">确认{action} <strong>{status.name}</strong> 吗？
            {status.enabled && '停用后不能继续发送消息，历史会话仍可查看。'}</p>
        ) : editing && !detail ? !error && <Spin aria-label="正在加载配置" /> : (
          <>
            <div className="field">
              <label htmlFor="name">Agent 名称</label>
              <Input name="name" id="name" required defaultValue={detail?.name} placeholder="团队成员看到的名称" />
            </div>
            <Choice name="providerId" label="服务连接" load={listProviders} selected={provider}
              placeholder={editing ? '保留当前模型，选择连接可更换' : '请选择服务连接'}
              empty="暂无可用连接" optional={editing} onSessionChange={onSessionChange}
              choose={next => { setProvider(next); setModel(undefined); }} />
            {provider ? (
              <Choice key={provider.id} name="modelId" label="聊天模型" load={chatModels} selected={model}
                placeholder="请选择聊天模型" empty="本页暂无可用的聊天模型" onSessionChange={onSessionChange}
                choose={setModel} />
            ) : detail && <p className="intro">当前模型 ID 为 {detail.modelId}</p>}
            <Choice name="knowledgeBaseId" label="团队知识库（可选）" load={bases} selected={binding ?? undefined}
              placeholder={needsRebind ? '知识库已重建，请重新选择'
                : detail?.knowledgeBaseId && binding !== null ? '保留原绑定' : '不使用知识库'}
              optional empty="本页暂无可用知识库" onSessionChange={onSessionChange} choose={setBinding} />
            {detail?.knowledgeBaseId && !binding && (
              <p className="intro">
                {binding === null ? '保存后解除绑定。'
                  : original ? <>原绑定为 <bdi>{original.name}</bdi>。</> : <>原知识库 ID 为 {detail.knowledgeBaseId}。</>}
                <Button type="link" size="small" onClick={() => setBinding(binding === null ? undefined : null)}>
                  {binding === null ? '保留原绑定' : '解除绑定'}
                </Button>
              </p>
            )}
            {(binding || (binding === undefined && detail?.knowledgeBaseId)) && (
              <p className="intro">所有成员都能通过此 Agent 使用资料。问题将发送至向量服务，匹配片段将发送至聊天服务。</p>
            )}
            <div className="field">
              <label htmlFor="systemPrompt">系统提示词</label>
              <Input.TextArea id="systemPrompt" name="systemPrompt" rows={5} required spellCheck={false}
                defaultValue={detail?.systemPrompt} placeholder="说明 Agent 的任务和回答要求" />
              <small>模型可能复述提示词，请勿填写密钥或私人信息。</small>
            </div>
            {editing && <p className="intro">更换模型、修改系统提示词或知识库绑定后，原有会话将变为只读。</p>}
          </>
        )}
        {error && <Alert role="alert" showIcon type="error" title={error} />}
        <div className="actions">
          <Button disabled={busy} onClick={() => close()}>取消</Button>
          <Button type="primary" htmlType="submit" danger={status?.enabled} loading={busy}
            disabled={(!status && !modelId) || needsRebind}>{status ? `确认${action}` : '保存 Agent'}</Button>
        </div>
      </form>
    </Modal>
  );
}

export default function Agents({ token, onSessionChange }: Props) {
  const [query, setQuery] = useState({ page: 1 });
  const [agents, setAgents] = useState<Page<Agent>>();
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [dialog, setDialog] = useState<Dialog>();

  useEffect(() => {
    const controller = new AbortController();
    listAgents(query.page, controller.signal).then(
      data => { if (!controller.signal.aborted) setAgents(data); },
      reason => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setError(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [query, onSessionChange]);

  function refresh(page: number, message = '') {
    setAgents(undefined);
    setNotice(message);
    setError('');
    setQuery({ page });
  }

  return (
    <>
      <div className="heading">
        <div>
          <h1>Agent 管理</h1>
          <p>为团队配置聊天模型、知识库和系统提示词。</p>
        </div>
        <Button type="primary" onClick={() => setDialog({ action: 'create' })}>创建 Agent</Button>
      </div>
      {notice && <Alert role="status" showIcon type="success" title={notice} />}
      <section className="accounts agents" aria-label="团队 Agent">
        <div className="section-title">
          <h2>团队 Agent {agents && <span>{agents.total}</span>}</h2>
          <Button type="text" size="small" disabled={!agents && !error}
            onClick={() => refresh(query.page)}>刷新列表</Button>
        </div>
        {error ? <p role="alert" className="empty">{error}</p>
          : !agents ? <div className="empty"><Spin aria-label="正在加载 Agent" /></div>
          : !agents.list.length ? <p className="empty">暂无 Agent，请先在模型管理中准备聊天模型。</p> : (
            <>
              <table>
                <thead><tr><th>名称</th><th>状态</th><th>创建时间</th><th>操作</th></tr></thead>
                <tbody>
                  {agents.list.map(agent => (
                    <tr key={agent.id}>
                      <th scope="row">{agent.name}</th>
                      <td><span className={agent.enabled ? 'enabled' : 'disabled'}>
                        {agent.enabled ? '已启用' : '已停用'}
                      </span></td>
                      <td><time dateTime={agent.createdAt}>{new Date(agent.createdAt).toLocaleString('zh-CN')}</time></td>
                      <td>
                        <Button type="link" size="small"
                          onClick={() => setDialog({ action: 'edit', agent })}>编辑</Button>
                        <Button type="link" size="small" danger={agent.enabled}
                          onClick={() => setDialog({ action: 'status', agent })}>{agent.enabled ? '停用' : '恢复'}</Button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
              <Pagination className="pagination" current={agents.page} total={agents.total} pageSize={agents.pageSize}
                hideOnSinglePage showSizeChanger={false} responsive onChange={page => refresh(page)} />
            </>
          )}
      </section>
      {dialog && <AgentDialog token={token} onSessionChange={onSessionChange} dialog={dialog}
        close={message => {
          if (message) refresh(dialog.action === 'create' ? 1 : query.page, message);
          setDialog(undefined);
        }} />}
    </>
  );
}
