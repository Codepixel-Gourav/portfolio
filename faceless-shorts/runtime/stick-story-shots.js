import { ctx, W, H, clamp, eob } from './core/lib.js';
import { L } from './core/timing.js';
import * as K from './core/kit.js';
import { STORYBOARD } from './storyboard.js';

export function buildShots() {
  const shots = [], cues = [];
  const cue = (t, type, options = {}) => cues.push({ t: +t.toFixed(3), type, ...options });

  STORYBOARD.shots.forEach((story, i) => {
    const at = i === 0 ? 0 : Math.max(0, L(i) - 0.08);
    shots.push({
      id: `S${String(i + 1).padStart(2, '0')}`,
      at,
      cam: [540, 1000],
      zoom: 0.04,
      note: story.headline,
      draw(lt, d, t) {
        const night = i % 2 === 0;
        K.livingRoom({ night, lampOn: i % 3 !== 1 });
        K.person({
          glow: night,
          x: 390 + Math.sin(lt * 1.4) * 14,
          y: K.GROUND,
          h: 800,
          mood: story.kind === 'reveal' ? 'worried' : story.kind === 'close' ? 'happy' : 'determined',
          look: [0.3, -0.1],
          blink: t % 3 < 0.12 ? 1 : 0,
          arms: story.kind === 'close' ? { L: [50, 20], R: [50, 20] } : undefined,
        });
        K.stepCard(i + 1, story.headline.toUpperCase(), 540, 290, eob(clamp(lt / 0.28)));
        K.counterPill(story.detail.toUpperCase(), 610, 800, eob(clamp(lt / 0.35)));
        if (story.kind === 'contrast') K.cross(820, 1060, eob(clamp(lt / 0.3)));
        if (story.kind === 'takeaway' || story.kind === 'close') K.check(820, 1060, eob(clamp(lt / 0.3)));
        if (story.kind === 'diagram' || story.kind === 'process') {
          const n = Math.min(4, Math.max(2, Math.round(clamp(lt / Math.max(d, 1)) * 3) + 1));
          for (let j = 0; j < n; j++) K.bottle(560 + j * 90, 1180, 0.72);
        }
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
