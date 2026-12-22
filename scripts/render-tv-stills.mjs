// Draws the still picture of each TV effect that the web UI's effects page shows, with the
// page's own preview engine in a headless browser. Run it after extract-tv-shaders.py whenever
// an effect is added or its look changes.
//
// Usage: node scripts/render-tv-stills.mjs [ID,ID…]   (default: every effect)
// Needs Playwright with Chromium: npx playwright install chromium

import { mkdir, readFile, readdir, unlink, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { execSync } from 'node:child_process';

let chromium;
try {
    ({ chromium } = await import('playwright'));
} catch {
    // A global install, which plain imports do not look in.
    const root = execSync('npm root -g').toString().trim();
    ({ chromium } = createRequire(import.meta.url)(`${root}/playwright`));
}

const FRONTEND = new URL('../frontend/', import.meta.url);
const OUT = new URL('src/lib/tv-stills/', FRONTEND);
const data = JSON.parse(await readFile(new URL('static/tv-shaders.json', FRONTEND), 'utf8'));
for (const e of data.effects) if (!e.body) e.body = `#define VARIANT ${e.variant}\n` + data.bodies[e.src];
const engine = (await readFile(new URL('src/lib/tvPreview.js', FRONTEND), 'utf8')).replace(/^export /gm, '');
const wanted = process.argv[2]?.split(',') ?? data.effects.map((e) => e.id);

await mkdir(OUT, { recursive: true });
const browser = await chromium.launch({ args: ['--use-gl=angle', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
const failed = [];

async function worker(ids) {
    const page = await browser.newPage();
    await page.addScriptTag({ content: engine + '\nwindow.Engine = TvPreviewEngine;' });
    await page.evaluate((d) => {
        window.engine = new Engine(d);
        window.engine.ensureRunning = () => {};
    }, data);
    for (let id; (id = ids.shift());) {
        const picture = await page.evaluate((id) => {
            const eng = window.engine;
            const canvas = document.createElement('canvas');
            canvas.width = 800;
            canvas.height = 450;
            let error = null;
            eng.register(canvas, id, (e) => (error = e));
            const target = [...eng.targets].pop();
            target.visible = true;
            for (let i = 0; i < 200 && eng.program(id).pending; i++) eng.pump();
            const small = document.createElement('canvas');
            small.width = 400;
            small.height = 225;
            const ctx = small.getContext('2d', { willReadFrequently: true });
            ctx.imageSmoothingQuality = 'high';
            let best = null;
            // Of a few moments in the simulated song, the one with the most going on in it.
            for (const at of [3.1, 6.7, 11.2, 15.6, 21.2]) {
                const feedback = eng.byId[id].feedback;
                if (at === 3.1) eng.sim.t = feedback ? 0 : 2;
                while (eng.sim.t < at) {
                    eng.step(1 / 30);
                    if (feedback && at - eng.sim.t < 1.5) eng.draw(target);
                }
                eng.draw(target);
                ctx.drawImage(canvas, 0, 0, 400, 225);
                const px = ctx.getImageData(0, 0, 400, 225).data;
                let sum = 0, squares = 0, blown = 0;
                for (let i = 0; i < px.length; i += 16) {
                    const l = (px[i] + px[i + 1] + px[i + 2]) / 765;
                    sum += l;
                    squares += l * l;
                    if (l > 0.93) blown++;
                }
                const n = px.length / 16;
                const score = Math.sqrt(squares / n - (sum / n) ** 2) - blown / n;
                if (!best || score > best.score) best = { score, url: small.toDataURL('image/webp', 0.75) };
            }
            eng.freeFeedback(target);
            eng.targets.delete(target);
            return error ? { error } : best;
        }, id);
        if (picture.error) failed.push(`${id}: ${picture.error}`);
        else await writeFile(new URL(`${id}.webp`, OUT), Buffer.from(picture.url.split(',')[1], 'base64'));
    }
}

const queue = [...wanted];
await Promise.all([worker(queue), worker(queue), worker(queue)]);
await browser.close();

// Pictures of effects that are gone.
const known = new Set(data.effects.map((e) => `${e.id}.webp`));
for (const f of await readdir(OUT)) if (!known.has(f)) await unlink(new URL(f, OUT));

console.log(`${wanted.length - failed.length} stills written`);
if (failed.length) {
    console.error(failed.join('\n'));
    process.exit(1);
}
