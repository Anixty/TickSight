import adapter from '@sveltejs/adapter-static';
import { vitePreprocess } from '@sveltejs/vite-plugin-svelte';
import { readFileSync } from 'node:fs';

const properties = readFileSync(new URL('../gradle.properties', import.meta.url), 'utf8');
const webVersion = /^mod_version[ \t]*=([^\r\n]+)$/m.exec(properties)?.[1].trim();
if (!webVersion || !/^[0-9A-Za-z.+_-]+$/.test(webVersion)) {
  throw new Error('Invalid mod_version in gradle.properties');
}
process.env.PUBLIC_TICKSIGHT_WEB_VERSION = webVersion;

/** @type {import('@sveltejs/kit').Config} */
const config = {
  preprocess: vitePreprocess(),

  kit: {
    adapter: adapter({ pages: 'public', assets: 'public', fallback: 'index.html' })
  }
};

export default config;
