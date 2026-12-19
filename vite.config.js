import { defineConfig } from 'vite';

const runtimeManifest = {
  name: 'typing-vision-runtime-assets',
  generateBundle(_options, bundle) {
    const assets = Object.keys(bundle).filter(file => file.endsWith('.wasm'));
    this.emitFile({
      type: 'asset',
      fileName: 'runtime-assets.json',
      source: JSON.stringify({ assets }, null, 2)
    });
  }
};

export default defineConfig({
  plugins: [runtimeManifest],
  base: '/ta/',
  publicDir: 'public',
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    target: 'es2022',
    assetsInlineLimit: 0,
    sourcemap: false
  }
});
