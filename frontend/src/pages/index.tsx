import { Button } from 'antd';
import { useEffect, useState } from 'react';
import { type Health, readHealth } from '../health';
import './index.css';

const labels = {
  loading: '正在检查服务状态',
  ready: '服务运行正常',
  unavailable: '服务暂时不可用',
  unknown: '无法获取服务状态',
};

export default function Home() {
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
    <main className="home">
      <section className="panel" aria-labelledby="brand">
        <h1 id="brand">
          <svg width="38" height="38" viewBox="0 0 40 40" aria-hidden="true">
            <rect width="40" height="40" rx="11" fill="#143c36" />
            <path d="M10 26 20 9h10L20 26Z" fill="#9de7c3" />
            <path d="M10 31 20 14h10L20 31Z" fill="#fff" />
          </svg>
          Solo AI Company
        </h1>
        <div className="health">
          <div role="status">
            <strong><span className={status} />{labels[status]}</strong>
            <p>{status === 'loading' ? '正在连接服务器…' : `上次检查 ${checkedAt}`}</p>
          </div>
          <Button
            loading={status === 'loading'}
            onClick={() => setStatus('loading')}
          >
            重新检查
          </Button>
        </div>
      </section>
    </main>
  );
}
