import { ctx, W, H, clamp, eob } from './core/lib.js';
import { L } from './core/timing.js';
import * as K from './core/kit.js';
import { STORYBOARD } from './storyboard.js';

const short = (text, max = 24) => text.length > max ? `${text.slice(0, max - 1)}…` : text;

export function buildShots() {
  const shots = [], cues = [];
  const cue = (t, type, options = {}) => cues.push({ t: +t.toFixed(3), type, ...options });

  STORYBOARD.shots.forEach((story, i) => {
    const at = i === 0 ? 0 : Math.max(0, L(i) - 0.08);
    shots.push({
      id: `S${String(i + 1).padStart(2, '0')}`,
      cam: [540, 900],
      zoom: 0.04,
      at,
      note: story.headline,
      draw(lt, d, t) {
        K.map({
          seed: i + 2,
          highlight: i % 3,
          route: eob(clamp(lt / Math.max(d, 1))),
          labels: [
            [short(story.headline.toUpperCase(), 16), 380, 610],
            [short(story.detail.toUpperCase(), 16), 710, 1030],
          ],
        });
        K.ribbon(short(story.headline.toUpperCase(), 14), 540, 300, eob(clamp(lt / 0.28)), 68);
        K.figure({ x: 540, y: 1450, h: 620, role: story.kind === 'close' ? 'scholar' : 'merchant',
          walk: story.kind === 'process' ? t * 1.7 : 0, arm: story.kind === 'reveal' ? 32 : 8 });
        K.slip(short(story.detail, 30), 540, 1170, eob(clamp(lt / 0.35)), -0.02, 44);
        if (story.kind === 'takeaway' || story.kind === 'close') K.seal(890, 410, eob(clamp(lt / 0.3)), 'S');
      },
    });
    cue(at, i === 0 ? 'pop' : 'whoosh', { gain: 0.45 });
  });
  STORYBOARD.cues.forEach((item) => {
    const start = shots[item.line]?.at;
    if (Number.isFinite(start)) cue(start + 0.12, item.type, { gain: item.gain, dur: item.dur });
  });
  return { shots, cues };
}
