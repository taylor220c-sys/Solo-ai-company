import { Alert, Button, Input, Spin } from 'antd';
import { type FormEvent, useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { type AgentOption, listAgentOptions } from '../agent';
import {
  type Conversation, createConversation, type HistoryPage, listConversations, listTurns, sendTurn, type Turn,
} from '../conversation';
import { errorMessage, needsSessionCheck, PlatformError } from '../platform';
import Choice from './choice';
import './conversations.css';

type Props = { token: string; onSessionChange: (message: string) => void };

function useHistory<T>(
  read: (cursor: string | null, signal: AbortSignal) => Promise<HistoryPage<T>>,
  onSessionChange: Props['onSessionChange'],
) {
  const [query, setQuery] = useState<{ cursor: string | null }>({ cursor: null });
  const [items, setItems] = useState<T[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    read(query.cursor, controller.signal).then(
      page => {
        if (controller.signal.aborted) return;
        setItems(previous => query.cursor ? previous.concat(page.list) : page.list);
        setNext(page.nextCursor);
        setLoading(false);
      },
      reason => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setError(errorMessage(reason));
        setLoading(false);
      },
    );
    return () => controller.abort();
  }, [query, read, onSessionChange]);

  function load(cursor: string | null = null) {
    setError('');
    setLoading(true);
    setQuery({ cursor });
  }

  return { items, setItems, next, load, loading, error };
}

function Welcome({ active }: { active: boolean }) {
  return (
    <div className="welcome">
      <svg width="92" height="92" viewBox="0 0 92 92" aria-hidden="true">
        <circle cx="46" cy="46" r="44" fill="#eaf7f0" />
        <path d="M42 69 28 79V68Q16 65 16 53V36Q16 23 30 23H54Q68 23 68 36V56Q68 69 54 69Z" fill="#155945" />
        <path d="M31 39H52M31 51H44" stroke="white" strokeWidth="4" strokeLinecap="round" />
        <path d="M64 6Q67 22 82 24Q67 27 64 42Q61 27 46 24Q61 22 64 6Z" fill="#8cdbb4" stroke="white" strokeWidth="3" />
      </svg>
      <h2>{active ? '想聊点什么？' : '开始一段对话'}</h2>
      <p>{active ? '输入你的第一个问题。' : '选择 Agent 新建会话，或打开历史记录。'}</p>
    </div>
  );
}

function Exchange({ question, answer, status, errorCode, remoteUnknown, sources, stopping }: {
  question: string; answer: string | null; status: Turn['status'] | 'UNKNOWN'; errorCode?: number | null;
  remoteUnknown?: boolean; sources?: Turn['sources']; stopping?: boolean;
}) {
  return (
    <article data-status={status}>
      <p className="user-text">{question}</p>
      <div className="reply">
        <svg width="28" height="28" viewBox="0 0 40 40" aria-hidden="true">
          <rect width="40" height="40" rx="11" fill="#143c36" />
          <path d="M10 26 20 9h10L20 26Z" fill="#9de7c3" />
          <path d="M10 31 20 14h10L20 31Z" fill="#fff" />
        </svg>
        <div>
          {answer && <p className="assistant-text">{answer}</p>}
          {status === 'SUCCEEDED' && !!sources?.length && (
            <section className="sources" aria-label="参考资料">
              <strong>参考资料</strong>
              <small>本轮发给模型的片段，回复未必逐一引用。</small>
              <ol>
                {sources.map(item => <li key={item.number}>
                  <bdi>{item.documentName}</bdi> · 第 {item.chunkNo} 片
                </li>)}
              </ol>
            </section>
          )}
          {status === 'RUNNING' && <small role="status">{stopping ? '已请求停止，请刷新记录核对。' : '正在生成…'}</small>}
          {status === 'UNKNOWN' && <small>结果待核对</small>}
          {errorCode && <small className="turn-error">{errorMessage(new PlatformError(errorCode))}
            {remoteUnknown && '模型服务可能已处理或计费，请先核对记录。'}</small>}
        </div>
      </div>
    </article>
  );
}

type Pending = { question: string; answer: string; stopping?: boolean; unknown?: boolean };

function Thread({ conversation, token, onSessionChange, setSending }: Props & {
  conversation: Conversation; setSending: (sending: boolean) => void;
}) {
  const read = useCallback((cursor: string | null, signal: AbortSignal) =>
    listTurns(conversation.id, cursor, signal), [conversation.id]);
  const history = useHistory(read, onSessionChange);
  const [draft, setDraft] = useState('');
  const [error, setError] = useState('');
  const [pending, setPending] = useState<Pending>();
  const [readOnly, setReadOnly] = useState(false);
  const [stoppedId, setStoppedId] = useState('');
  const page = useRef<AbortController>();
  const sending = useRef<AbortController>();
  const feed = useRef<HTMLDivElement>(null);
  const follow = useRef(true);
  const busy = pending && !pending.unknown;
  const locked = !!pending || history.loading || !!history.error || readOnly || history.items[0]?.status === 'RUNNING';

  useEffect(() => {
    const controller = new AbortController();
    page.current = controller;
    feed.current?.closest('.thread')?.scrollIntoView({ block: 'nearest' });
    return () => {
      controller.abort();
      sending.current?.abort();
    };
  }, []);

  useLayoutEffect(() => {
    if (follow.current && feed.current) feed.current.scrollTop = feed.current.scrollHeight;
  });

  function refresh() {
    setError('');
    setPending(undefined);
    follow.current = true;
    history.load();
  }

  async function send(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (locked || sending.current || !draft.trim() || !page.current) return;
    const question = draft;
    const signal = page.current.signal;
    const controller = new AbortController();
    sending.current = controller;
    follow.current = true;
    setDraft('');
    setError('');
    setSending(true);
    setPending({ question, answer: '' });
    let partial = '';
    try {
      const result = await sendTurn(token, conversation.id, crypto.randomUUID(), question,
        controller.signal, signal, answer => {
          partial = answer;
          if (!signal.aborted) setPending(current => current && { ...current, answer });
        });
      if (signal.aborted) return;
      // The server may still be detecting the disconnect. Keep the visible prefix until a refresh.
      if (result.status === 'RUNNING' && partial) result.assistantText = partial;
      if (controller.signal.aborted) setStoppedId(result.turnId);
      history.setItems(previous => [result, ...previous.filter(item => item.turnId !== result.turnId)]);
      setPending(undefined);
      if (result.errorCode && needsSessionCheck(new PlatformError(result.errorCode))) {
        onSessionChange(errorMessage(new PlatformError(result.errorCode)));
      }
    } catch (reason) {
      if (signal.aborted) return;
      if (needsSessionCheck(reason)) return onSessionChange(errorMessage(reason));
      setError(errorMessage(reason));
      if (reason instanceof PlatformError && reason.code === 3005) setReadOnly(true);
      if (reason instanceof PlatformError && ![1099, 4001, 4002].includes(reason.code)) {
        setDraft(question);
        setPending(undefined);
      } else {
        setPending(current => current && { ...current, unknown: true });
      }
    } finally {
      sending.current = undefined;
      if (!signal.aborted) setSending(false);
    }
  }

  return (
    <section className="thread accounts" aria-label="会话内容">
      <div className="section-title">
        <div>
          <h2>{conversation.agentName}</h2>
          <small>创建于 {new Date(conversation.createdAt).toLocaleString('zh-CN')}</small>
        </div>
        <Button size="small" type="text" disabled={history.loading || busy} onClick={refresh}>刷新记录</Button>
      </div>
      <div className="feed" ref={feed} onScroll={event => {
        const box = event.currentTarget;
        follow.current = box.scrollHeight - box.scrollTop - box.clientHeight <= 32;
      }}>
        {history.next && <Button type="link" className="older" disabled={history.loading || busy}
          onClick={() => history.load(history.next)}>查看更早消息</Button>}
        {history.loading && <Spin aria-label="正在加载消息" />}
        {!history.items.length && !pending && !history.loading && !history.error && <Welcome active />}
        {history.items.slice().reverse().map(turn => (
          <Exchange key={turn.turnId} question={turn.userText} answer={turn.assistantText}
            status={turn.status} errorCode={turn.errorCode} remoteUnknown={turn.remoteUnknown}
            sources={turn.sources} stopping={stoppedId === turn.turnId} />
        ))}
        {pending && <Exchange question={pending.question} answer={pending.answer}
          status={pending.unknown ? 'UNKNOWN' : 'RUNNING'} stopping={pending.stopping} />}
      </div>
      {(error || history.error) && (
        <Alert showIcon type="warning" role="alert" title={history.error || error} />
      )}
      <form className="composer" method="post" autoComplete="off" onSubmit={send}>
        <Input.TextArea name="text" aria-label="消息" disabled={locked} value={draft} spellCheck={false}
          autoSize={{ minRows: 2, maxRows: 5 }} placeholder={readOnly ? '会话已只读' : '输入消息…'}
          onChange={e => setDraft(e.target.value)} onKeyDown={e => {
            if (e.key === 'Enter' && (e.ctrlKey || e.metaKey) && !e.nativeEvent.isComposing) {
              e.preventDefault();
              e.currentTarget.form?.requestSubmit();
            }
          }} />
        <div className="send-actions">
          <small>聊天服务会收到问题和部分历史。使用知识库时，向量服务会收到本轮问题，聊天服务还会收到匹配片段。</small>
          {busy ? (
            <Button danger disabled={pending.stopping} onClick={() => {
              setPending({ ...pending, stopping: true });
              sending.current?.abort();
            }}>停止生成</Button>
          ) : (
            <Button htmlType="submit" type="primary" title="Ctrl / ⌘ + Enter" disabled={locked || !draft.trim()}>
              发送
            </Button>
          )}
        </div>
      </form>
    </section>
  );
}

export default function Conversations({ token, onSessionChange }: Props) {
  const history = useHistory(listConversations, onSessionChange);
  const [agent, setAgent] = useState<AgentOption>();
  const [current, setCurrent] = useState<Conversation>();
  const [error, setError] = useState('');
  const [creating, setCreating] = useState(false);
  const [sending, setSending] = useState(false);
  const [selection, setSelection] = useState(0);
  const [generation, setGeneration] = useState(0);
  const disabled = creating || sending;

  function open(item: Conversation) {
    setCurrent(item);
    setSelection(value => value + 1);
    setError('');
  }

  function refresh() {
    setGeneration(value => value + 1);
    setAgent(undefined);
    setError('');
    history.load();
  }

  async function start() {
    if (!agent || disabled || history.loading) return;
    setCreating(true);
    setError('');
    try {
      const item = await createConversation(token, agent);
      history.setItems(previous => [item, ...previous]);
      open(item);
    } catch (reason) {
      if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
      else setError(errorMessage(reason));
    } finally {
      setCreating(false);
    }
  }

  return (
    <div className="conversation-layout">
      <aside className="accounts" aria-label="历史会话">
        <fieldset disabled={disabled}>
          <div className="chat-start">
            <h1>我的对话</h1>
            <Choice key={generation} name="agentId" label="Agent" load={listAgentOptions}
              placeholder="请选择 Agent" empty="暂无可用 Agent" selected={agent} choose={setAgent}
              onSessionChange={onSessionChange} />
            <Button type="primary" block loading={creating} disabled={disabled || !agent || history.loading}
              onClick={start}>新建会话</Button>
          </div>
          {(error || history.error) && <Alert role="alert" type="error" title={error || history.error} />}
          <div className="section-title">
            <h2>历史会话</h2>
            <Button size="small" type="text" onClick={refresh} disabled={disabled || history.loading}>刷新列表</Button>
          </div>
          <div className="history-list">
            {history.items.map(item => (
              <button key={item.id} type="button" aria-pressed={current?.id === item.id}
                onClick={() => open(item)}>
                <strong>{item.agentName}</strong>
                <time dateTime={item.createdAt}>{new Date(item.createdAt).toLocaleString('zh-CN')}</time>
              </button>
            ))}
            {!history.items.length && !history.loading && !history.error && <p>暂无历史会话</p>}
            {history.loading && <Spin aria-label="正在加载会话" />}
            {history.next && <Button type="link" disabled={disabled || history.loading}
              onClick={() => history.load(history.next)}>更早的会话</Button>}
          </div>
        </fieldset>
      </aside>
      {current ? <Thread key={selection} conversation={current} token={token}
        onSessionChange={onSessionChange} setSending={setSending} />
        : <section className="accounts thread"><Welcome active={false} /></section>}
    </div>
  );
}
