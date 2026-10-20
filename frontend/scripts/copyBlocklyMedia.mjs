import { cp, copyFile, mkdir } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
const target = new URL('../public/blockly-media/', import.meta.url);
await mkdir(target, { recursive: true });
await cp(new URL('../node_modules/blockly/media/', import.meta.url), target, { recursive: true });
await copyFile(new URL('../node_modules/blockly/LICENSE', import.meta.url), new URL('LICENSE.txt', target));
console.log(`Blockly media ready: ${fileURLToPath(target)}`);
