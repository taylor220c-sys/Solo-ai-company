import { Pagination } from 'antd';
import { useEffect, useState } from 'react';
import type { Page } from '../model';
import { errorMessage, needsSessionCheck } from '../platform';

type Item = { id: string; name: string; enabled?: boolean };

export default function Choice<T extends Item>({ name, label, load, placeholder, empty, selected,
  choose, onSessionChange, optional = false }: {
  name: string; label: string; placeholder: string; empty: string; optional?: boolean;
  load: (page: number, signal: AbortSignal) => Promise<Page<T>>;
  selected?: T; choose: (item?: T) => void; onSessionChange: (message: string) => void;
}) {
  const [page, setPage] = useState(1);
  const [result, setResult] = useState<Page<T>>();
  const [failure, setFailure] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    load(page, controller.signal).then(
      data => { if (!controller.signal.aborted) setResult(data); },
      reason => {
        if (controller.signal.aborted) return;
        if (needsSessionCheck(reason)) onSessionChange(errorMessage(reason));
        else setFailure(errorMessage(reason));
      },
    );
    return () => controller.abort();
  }, [load, page, onSessionChange]);

  const available = result?.list.some(item => item.enabled !== false);
  return (
    <div className="field">
      <label htmlFor={name}>{label}</label>
      <select className="choice" name={name} id={name} value={selected?.id ?? ''} required={!optional}
        disabled={!available} onChange={event => choose(result?.list.find(item => item.id === event.target.value))}>
        <option value="">{failure ? '加载失败' : !result ? '加载中…' : available || optional ? placeholder : empty}</option>
        {result?.list.map(item => (
          <option key={item.id} value={item.id} disabled={item.enabled === false}>
            {item.name}{item.enabled === false && '（已停用）'}
          </option>
        ))}
      </select>
      {failure && <p role="alert">{failure}</p>}
      {result && (
        <Pagination simple={{ readOnly: true }} pageSize={result.pageSize} total={result.total} current={page}
          hideOnSinglePage showSizeChanger={false}
          onChange={next => { choose(); setResult(undefined); setPage(next); }} />
      )}
    </div>
  );
}
