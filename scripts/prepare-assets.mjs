import fs from 'node:fs/promises';
import path from 'node:path';

const root = process.cwd();
async function copyDir(source, destination, filter = () => true) {
  await fs.mkdir(destination, { recursive: true });
  let entries;
  try { entries = await fs.readdir(source, { withFileTypes: true }); }
  catch (error) { throw new Error(`Missing dependency asset directory: ${source} (${error.message})`); }
  for (const entry of entries) {
    const from = path.join(source, entry.name);
    const to = path.join(destination, entry.name);
    if (entry.isDirectory()) {
      await copyDir(from, to, filter);
    } else if (filter(entry.name)) {
      await fs.copyFile(from, to);
    }
  }
}
const mpSource = path.join(root, 'node_modules/@mediapipe/tasks-vision/wasm');
const ortSource = path.join(root, 'node_modules/onnxruntime-web/dist');
const tessWorker = path.join(root, 'node_modules/tesseract.js/dist/worker.min.js');
const tessCore = path.join(root, 'node_modules/tesseract.js-core');

await copyDir(mpSource, path.join(root, 'public/vendor/mediapipe/wasm'));
await copyDir(ortSource, path.join(root, 'public/vendor/ort'),
  name => name.endsWith('.wasm') || name.endsWith('.mjs'));
await fs.mkdir(path.join(root, 'public/vendor/tesseract'), { recursive: true });
await fs.copyFile(tessWorker, path.join(root, 'public/vendor/tesseract/worker.min.js'));
await copyDir(tessCore, path.join(root, 'public/vendor/tesseract'),
  name => name.endsWith('.wasm') || name.endsWith('.js'));
console.log('Local MediaPipe, ONNX Runtime and Tesseract assets copied.');
