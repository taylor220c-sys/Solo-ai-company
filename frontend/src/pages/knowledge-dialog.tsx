import { Alert, Button, Input, Modal } from 'antd';
import { type FormEvent, useCallback, useState } from 'react';
import {
  createBase, embeddingChoices, type KnowledgeBase, type KnowledgeDocument, rebuildBase, removeDocument,
  retryDocument, toggleBase, uploadDocument,
} from '../knowledge';
import { listProviders, type Provider } from '../model';
import { errorMessage, needsSessionCheck } from '../platform';
import Choice from './choice';

export type Dialog = { action: 'create' }
  | { action: 'status' | 'upload' | 'rebuild'; base: KnowledgeBase }
  | { action: 'retry' | 'remove'; base: KnowledgeBase; doc: KnowledgeDocument };
export type Target = { id: string; name: string; provider: string; url: string };

export default function KnowledgeDialog({ dialog, token, known, close, onSessionChange }: {
  dialog: Dialog; token: string; known?: Target;
  close: (message?: string, id?: string, target?: Target) => void;
  onSessionChange: (message: string) => void;
}) {
  const [provider, setProvider] = useState<Provider>();
  const [model, setModel] = useState<{ id: string; name: string }>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const { action } = dialog;
  const base = 'base' in dialog ? dialog.base : undefined;
  const bound = action === 'upload' || action === 'retry' ? base?.embeddingModelId : undefined;
  const confirm = {
    create: '保存知识库', status: base?.enabled ? '确认停用' : '确认恢复', rebuild: '确认重建',
    upload: '提交导入', retry: '确认重试', remove: '确认移除',
  }[action];
  const title = {
    create: '创建知识库', status: base?.enabled ? '停用知识库' : '恢复知识库', rebuild: '重建知识库',
    upload: '上传文档', retry: '重试导入', remove: '移除文档',
  }[action];
  const needsModel = action !== 'status' && action !== 'remove';
  const reuse = known && known.id === bound ? known : undefined;
  const target = reuse ?? (model && provider && (!bound || model.id === bound)
    ? { ...model, provider: provider.name, url: provider.baseUrl } : undefined);
  const choices = useCallback((page: number, signal: AbortSignal) =>
    embeddingChoices(provider?.id ?? '', page, signal, bound), [provider, bound]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || (needsModel && !target)) return;
    setBusy(true);
    setError('');
    const fields = new FormData(event.currentTarget);
    try {
      switch (dialog.action) {
        case 'create': {
          const created = await createBase(token, String(fields.get('name')), target?.id ?? '');
          close('知识库已创建，可以上传团队文档。', created.id, target);
          break;
        }
        case 'status':
          await toggleBase(token, dialog.base);
          close(dialog.base.enabled ? '知识库已停用。' : '知识库已恢复启用。', dialog.base.id);
          break;
        case 'remove':
          await removeDocument(token, dialog.base, dialog.doc);
          close('已移除文档，后续检索与重建将跳过它。', dialog.base.id);
          break;
        case 'rebuild':
          await rebuildBase(token, dialog.base, target?.id ?? '');
          close('重建任务已受理。成功后请在 Agent 管理中重新绑定此库。', dialog.base.id, target);
          break;
        case 'retry':
        case 'upload':
          if (dialog.action === 'retry') await retryDocument(token, dialog.base, dialog.doc);
          else await uploadDocument(token, dialog.base, fields.get('file') as File);
          close('导入任务已受理。请刷新任务查看结果，导入成功后才能检索。', dialog.base.id, target);
          break;
      }
    } catch (reason) {
      if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
      else setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal open centered title={title} footer={null} closable={!busy} keyboard={!busy}
      mask={{ closable: !busy }} onCancel={() => close()}>
      <form method="post" autoComplete="off" className="knowledge-form" onSubmit={submit}>
        {base ? <p className="confirm"><strong>{base.name}</strong></p> : (
          <div className="field">
            <label htmlFor="name">知识库名称</label>
            <Input name="name" id="name" required placeholder="例如，员工手册" />
          </div>
        )}
        {action === 'status' && <p className="confirm">{base?.enabled
          ? '停用后，绑定此库的 Agent 暂时无法继续对话。' : '恢复后，绑定此库当前版本的 Agent 可以检索已发布资料。'}</p>}
        {'doc' in dialog && <p className="confirm">文档 <strong><bdi>{dialog.doc.fileName}</bdi></strong></p>}
        {action === 'remove' && <p className="confirm">移除后无法通过页面恢复。原件仍占用磁盘，历史回复和出处保留，已发送给模型的内容无法撤回。</p>}
        {action === 'rebuild' && <p className="confirm">重建期间此库暂停检索。将向所选模型重新发送所有已发布且未移除的文档，可能重复计费。成功后需重新绑定 Agent，旧会话将变为只读。重建不会启用已停用的库。</p>}
        {action === 'retry' && <p className="confirm">将从头处理原件，可能重复计费。请先核对上次的任务结果。</p>}
        {needsModel && !reuse && (
          <>
            {bound && <p className="intro">请选择此库对应的连接，核对已绑定的向量模型。这里只能选择原模型。</p>}
            <Choice name="providerId" label="服务连接" load={listProviders} selected={provider}
              placeholder="请选择服务连接" empty="请先在模型管理中添加可用连接"
              onSessionChange={onSessionChange} choose={next => { setProvider(next); setModel(undefined); }} />
            {provider && <Choice key={provider.id} name="embeddingModelId" label="向量模型" selected={model}
              load={choices} placeholder="请选择向量模型" onSessionChange={onSessionChange} choose={setModel}
              empty={bound ? '本页没有绑定的模型，请检查连接或换页' : '本页暂无可用向量模型'} />}
          </>
        )}
        {target && <div className="destination">
          <strong>向量模型 · {target.name}</strong><br />{target.provider} · {target.url}
        </div>}
        {action === 'upload' && <div className="field">
          <label htmlFor="file">选择文档</label>
          <input id="file" name="file" type="file" accept=".txt,.md" required disabled={!target} />
          <small>单个 UTF-8 编码的 .txt 或 .md 文件。默认限 1 MiB，Markdown 按纯文字处理。</small>
        </div>}
        {needsModel && action !== 'create' && <p className="intro">仅提交可供全员使用的资料。文档片段会发送至向量服务，匹配片段会发给绑定 Agent 的聊天服务，模型可能复述原文。</p>}
        {error && <Alert role="alert" showIcon type="error" title={error} />}
        <div className="actions">
          <Button disabled={busy} onClick={() => close()}>取消</Button>
          <Button type="primary" htmlType="submit" loading={busy} disabled={needsModel && !target}
            danger={action === 'remove' || (action === 'status' && base?.enabled)}>{confirm}</Button>
        </div>
      </form>
    </Modal>
  );
}
