import { defineConfig } from 'vite'
import solid from 'vite-plugin-solid'

export default defineConfig({
  plugins: [solid()],
  server: {
    allowedHosts: ['devngho-fedora-nb1.tail372bfc.ts.net', 'devngho-fedora-pc1.tail372bfc.ts.net'],
    proxy: {
      '/api': {
        // seoah's core sets this when it starts the engine itself, on a port it picks
        target: process.env.GOMOKU_ENGINE_URL ?? 'http://localhost:8090',
      },
    },
  }
})
