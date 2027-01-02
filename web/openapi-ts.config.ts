import { defineConfig } from '@hey-api/openapi-ts';

// Types only. The one request is written by hand in src/api/client.ts.
export default defineConfig({
  input: '../contracts/openapi/edge-api.yaml',
  output: 'src/api/gen',
  plugins: ['@hey-api/typescript'],
});
