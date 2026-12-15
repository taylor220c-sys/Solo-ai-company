import { defineConfig } from 'umi';

export default defineConfig({
  title: 'Solo AI Company',
  routes: [{ path: '/', component: '@/pages/index' }],
  publicPath: '/assets/',
  outputPath: 'dist/assets',
  hash: true,
  proxy: {
    '/actuator/health': process.env.BACKEND_URL || 'http://localhost:8080',
  },
});
