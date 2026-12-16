import { defineConfig, loadEnv } from 'vite';

export default defineConfig(({ mode }) => {
  const { BACKEND_URL } = loadEnv(mode, '.', 'BACKEND_URL');
  const backend = BACKEND_URL || 'http://localhost:8080';
  return {
    server: {
      host: '127.0.0.1',
      proxy: {
        '^/actuator/health$': backend,
        '/api/v1/': backend,
      },
    },
  };
});
