import { Alert, Button, Pagination, Spin } from 'antd';
import { useEffect, useState } from 'react';
import type { HistoryPage } from '../conversation';
import {
  type KnowledgeBase, type KnowledgeDocument, type KnowledgeTask, listBases, listDocuments, listTasks,
} from '../knowledge';
import type { Page } from '../model';
import { errorMessage, needsSessionCheck, PlatformError } from '../platform';
import KnowledgeDialog, { type Dialog, type Target } from './knowledge-dialog';
import './models.css';
import './knowledge.css';

type Props = { token: string; onSessionChange: (message: string) => void };
const docState = { UPLOADING: '上传中', PENDING: '待发布', READY: '已发布', FAILED: '失败', INTERRUPTED: '中断' };
const taskState = {
  UPLOADING: '上传中', QUEUED: '排队中', RUNNING: '处理中', SUCCEEDED: '成功',
  FAILED: '失败', INTERRUPTED: '已中断', TIMED_OUT: '已超时',
};

function usable(base: KnowledgeBase) {
  return base.enabled && base.state === 'READY';
}

function Status({ base }: { base: KnowledgeBase }) {
  return <span className={usable(base) ? 'enabled' : 'disabled'}>
    {base.state === 'REBUILDING' ? '重建中' : base.state === 'BLOCKED' ? '重建未完成' : base.enabled ? '已启用' : '已停用'}
  </span>;
}

function Task({ task, fileName }: { task: KnowledgeTask; fileName?: string }) {
  return (
    <li data-status={task.status} className="knowledge-task">
      <div>
        <strong>{task.kind === 'REBUILD' ? '整库重建' : <>导入 <bdi>{fileName ?? task.documentId}</bdi></>}</strong>
        <span className={task.status === 'SUCCEEDED' ? 'enabled' : 'disabled'}>{taskState[task.status]}</span>
      </div>
      <small>
        {new Date(task.createdAt).toLocaleString('zh-CN')} · 已处理 {task.documentCount} 份文档，{task.chunkCount} 片
        {task.durationMs !== null && ` · ${task.durationMs} 毫秒`}
        {task.inputTokens !== null && ` · 输入 ${task.inputTokens} Token`}
      </small>
      {task.errorCode && <p>{errorMessage(new PlatformError(task.errorCode))}</p>}
      {task.remoteUnknown && <p>服务可能已处理或计费，请先核对用量。</p>}
    </li>
  );
}

function Contents({ base, refresh, open, onSessionChange, target }: {
  base: KnowledgeBase; refresh: () => void; open: (dialog: Dialog) => void;
  onSessionChange: Props['onSessionChange']; target?: Target;
}) {
  const [page, setPage] = useState(1);
  const [documents, setDocuments] = useState<Page<KnowledgeDocument>>();
  const [cursor, setCursor] = useState<string | null>(null);
  const [tasks, setTasks] = useState<HistoryPage<KnowledgeTask>>();
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    listDocuments(base.id, page, controller.signal).then(
      result => { if (!controller.signal.aborted) setDocuments(result); },
      reason => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setError(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [base.id, page, onSessionChange]);

  useEffect(() => {
    const controller = new AbortController();
    listTasks(base.id, cursor, controller.signal).then(
      result => {
        if (controller.signal.aborted) return;
        setTasks(previous => previous && cursor ? { ...result, list: previous.list.concat(result.list) } : result);
      },
      reason => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setError(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [base.id, cursor, onSessionChange]);

  const busy = !documents || !tasks || !!error || base.state === 'REBUILDING'
    || tasks.list.some(t => ['UPLOADING', 'QUEUED', 'RUNNING'].includes(t.status))
    || documents.list.some(doc => ['UPLOADING', 'PENDING'].includes(doc.state));
  const names = new Map(documents?.list.map(doc => [doc.id, doc.fileName]));
  return (
    <>
      <div className="provider-summary">
        <h2>{base.name}</h2>
        <p>{target ? `向量模型 · ${target.name}（${target.provider}）` : `向量模型 ID · ${base.embeddingModelId}`}</p>
        <div className="provider-actions">
          <Status base={base} />
          {!base.enabled && base.state !== 'READY' && <span className="disabled">已停用</span>}
          <small>{base.dimension === null ? '维度待确定' : `${base.dimension} 维`} · 余弦距离</small>
          <div className="knowledge-controls">
            <Button size="small" danger={base.enabled} disabled={busy} onClick={() => open({ action: 'status', base })}>
              {base.enabled ? '停用知识库' : '恢复知识库'}
            </Button>
            <Button size="small" disabled={busy} onClick={() => open({ action: 'rebuild', base })}>重建知识库</Button>
          </div>
        </div>
        {base.state === 'BLOCKED' && <p className="intro">当前无法检索。请核对失败原因，必要时移除有问题的文档后重新发起重建。</p>}
        {base.state === 'REBUILDING' && <p className="intro">此库已暂停检索。重建完成后，请为相关 Agent 重新选择此库。</p>}
      </div>
      <div className="section-title">
        <h2>团队文档 {documents && <span>{documents.total}</span>}</h2>
        <Button disabled={busy || !usable(base)} onClick={() => open({ action: 'upload', base })}>上传文档</Button>
      </div>
      {error ? <p role="alert" className="empty">{error}</p>
        : !documents ? <div className="empty"><Spin aria-label="加载文档" /></div>
        : !documents.list.length ? <p className="empty">暂无文档，上传并发布后可供 Agent 检索。</p> : (
          <>
            <table>
              <thead><tr><th>文件名</th><th>状态</th><th>上传时间</th><th>操作</th></tr></thead>
              <tbody>
                {documents.list.map(doc => (
                  <tr key={doc.id}>
                    <th scope="row"><bdi>{doc.fileName}</bdi></th>
                    <td><span className={doc.state === 'READY' ? 'enabled' : 'disabled'}>{docState[doc.state]}</span></td>
                    <td><time dateTime={doc.createdAt}>{new Date(doc.createdAt).toLocaleString('zh-CN')}</time></td>
                    <td>
                      {(doc.state === 'FAILED' || doc.state === 'INTERRUPTED') && (doc.byteCount === null
                        ? <small>需重新上传</small>
                        : <Button type="link" size="small" disabled={busy || !usable(base)}
                          onClick={() => open({ action: 'retry', base, doc })}>重试</Button>)}
                      <Button type="link" size="small" danger disabled={busy}
                        onClick={() => open({ action: 'remove', base, doc })}>移除</Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
            <Pagination className="pagination" current={page} total={documents.total} pageSize={documents.pageSize}
              hideOnSinglePage showSizeChanger={false} responsive onChange={next => { setDocuments(undefined); setPage(next); }} />
          </>
        )}
      <div className="section-title my-tasks">
        <h2>我的任务</h2>
        <Button type="text" size="small" disabled={!error && (!tasks || !documents)} onClick={refresh}>刷新任务</Button>
      </div>
      {tasks && (tasks.list.length ? (
        <>
          <ul className="knowledge-tasks">
            {tasks.list.map(task => <Task key={task.id} task={task} fileName={names.get(task.documentId ?? '')} />)}
          </ul>
          {tasks.nextCursor && <Button type="text" block disabled={cursor === tasks.nextCursor}
            onClick={() => setCursor(tasks.nextCursor)}>查看更早任务</Button>}
        </>
      ) : <p className="empty">暂无任务</p>)}
    </>
  );
}

export default function Knowledge({ token, onSessionChange }: Props) {
  const [query, setQuery] = useState({ page: 1 });
  const [selected, setSelected] = useState('');
  const [bases, setBases] = useState<Page<KnowledgeBase>>();
  const [dialog, setDialog] = useState<Dialog>();
  const [known, setKnown] = useState<Target>();
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  const base = bases?.list.find(item => item.id === selected) ?? bases?.list[0];

  useEffect(() => {
    const controller = new AbortController();
    listBases(query.page, controller.signal).then(
      data => { if (!controller.signal.aborted) setBases(data); },
      reason => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setError(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [query, onSessionChange]);

  function refresh(page: number, id = '', message = '') {
    setError('');
    setNotice(message);
    setBases(undefined);
    setSelected(id);
    setQuery({ page });
  }

  return (
    <>
      <div className="heading">
        <div>
          <h1>知识库</h1>
          <p>导入可供全员使用的文档，再到 Agent 管理中绑定知识库。</p>
        </div>
        <Button type="primary" onClick={() => setDialog({ action: 'create' })}>创建知识库</Button>
      </div>
      {notice && <Alert role="status" showIcon type="success" title={notice} />}
      <div className="model-layout">
        <section className="accounts" aria-label="团队知识库">
          <div className="section-title">
            <h2>团队知识库 {bases && <span>{bases.total}</span>}</h2>
            <Button type="text" size="small" disabled={!bases && !error}
              onClick={() => refresh(query.page, base?.id)}>刷新列表</Button>
          </div>
          {error ? <p className="empty" role="alert">{error}</p>
            : !bases ? <div className="empty"><Spin aria-label="加载知识库" /></div>
            : !bases.list.length ? <p className="empty">暂无知识库</p> : (
              <>
                <div className="provider-list">
                  {bases.list.map(item => (
                    <button type="button" key={item.id} aria-pressed={base?.id === item.id}
                      onClick={() => { setSelected(item.id); setNotice(''); }}>
                      <strong>{item.name}</strong>
                      <Status base={item} />
                    </button>
                  ))}
                </div>
                <Pagination className="pagination" current={bases.page} total={bases.total}
                  pageSize={bases.pageSize} simple={{ readOnly: true }} hideOnSinglePage showSizeChanger={false}
                  onChange={page => refresh(page)} />
              </>
            )}
        </section>
        <section className="accounts model-details knowledge" aria-label="知识库详情">
          {base ? <Contents base={base} key={base.id} refresh={() => refresh(query.page, base.id)}
            open={setDialog} onSessionChange={onSessionChange} target={known?.id === base.embeddingModelId ? known : undefined} />
            : <p className="empty">{bases ? '准备好向量模型后，创建第一个知识库。' : '等待加载知识库'}</p>}
        </section>
      </div>
      {dialog && <KnowledgeDialog dialog={dialog} token={token} known={known} onSessionChange={onSessionChange}
        close={(message, id, target) => {
          setDialog(undefined);
          if (target) setKnown(target);
          if (message) refresh(dialog.action === 'create' ? 1 : query.page, id, message);
        }} />}
    </>
  );
}
