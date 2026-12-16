import { createRoot } from 'react-dom/client';
import Home from './pages/index';

const root = document.getElementById('root');
if (!root) throw new Error('缺少页面挂载节点');
createRoot(root).render(<Home />);
