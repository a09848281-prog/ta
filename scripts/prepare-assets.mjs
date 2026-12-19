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

// MediaPipe requires the matching .mjs + .wasm runtime pair(s).
await copySelected(
  path.join(root, 'node_modules/@mediapipe/tasks-vision/wasm'),
  path.join(root, 'public/vendor/mediapipe/wasm'),
  name => name.endsWith('.wasm') || name.endsWith('.mjs')
);

// ONNX Runtime: browser build is the JSEP variant selected by the package's
// ESM entry. Keep only its module and matching WASM binary.
const ortSource = path.join(root, 'node_modules/onnxruntime-web/dist');
const ortTarget = path.join(root, 'public/vendor/ort');
await fs.mkdir(ortTarget, { recursive: true });
for (const name of ['ort-wasm-simd-threaded.jsep.mjs', 'ort-wasm-simd-threaded.jsep.wasm']) {
  await fs.copyFile(path.join(ortSource, name), path.join(ortTarget, name));
}

// Tesseract: the app targets modern iOS/iPadOS Safari with WebAssembly SIMD.
// Keep only the SIMD LSTM core and its worker; do not ship six duplicate cores.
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

console.log('Selected local runtimes copied: MediaPipe, ONNX Runtime WASM JSEP, Tesseract SIMD-LSTM.');
