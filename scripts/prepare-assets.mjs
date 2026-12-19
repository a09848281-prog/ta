import fs from 'node:fs/promises';
import path from 'node:path';

const root = process.cwd();

async function copySelected(source, destination, predicate) {
  await fs.mkdir(destination, { recursive: true });
  let entries;
  try {
    entries = await fs.readdir(source, { withFileTypes: true });
  } catch (error) {
    throw new Error(`Missing dependency assets: ${source} (${error.message})`);
  }
  for (const entry of entries) {
    const from = path.join(source, entry.name);
    const to = path.join(destination, entry.name);
    if (entry.isDirectory()) {
      await copySelected(from, to, predicate);
    } else if (predicate(entry.name, from)) {
      await fs.copyFile(from, to);
    }
  }
}

// MediaPipe FilesetResolver.forVisionTasks() uses the internal SIMD loader
// on modern browsers. Keep only this pair for the iPad 9 / current Safari target.
const mpSource = path.join(root, 'node_modules/@mediapipe/tasks-vision/wasm');
const mpTarget = path.join(root, 'public/vendor/mediapipe/wasm');
await fs.mkdir(mpTarget, { recursive: true });
for (const name of ['vision_wasm_internal.js', 'vision_wasm_internal.wasm']) {
  await fs.copyFile(path.join(mpSource, name), path.join(mpTarget, name));
}

// ONNX Runtime WASM-only entry is bundled by Vite and emits only its
// required single-threaded/SIMD WASM asset. Do not duplicate it in public/.

// Tesseract: modern iPadOS Safari supports WebAssembly SIMD.
// Keep only the SIMD LSTM core and its worker.
const tessTarget = path.join(root, 'public/vendor/tesseract');
await fs.mkdir(tessTarget, { recursive: true });
await fs.copyFile(
  path.join(root, 'node_modules/tesseract.js/dist/worker.min.js'),
  path.join(tessTarget, 'worker.min.js')
);
const tessCore = path.join(root, 'node_modules/tesseract.js-core');
for (const name of ['tesseract-core-simd-lstm.wasm.js', 'tesseract-core-simd-lstm.wasm']) {
  await fs.copyFile(path.join(tessCore, name), path.join(tessTarget, name));
}

console.log('Selected local runtimes copied: MediaPipe + Tesseract SIMD-LSTM; ONNX Runtime WASM bundled once by Vite.');
