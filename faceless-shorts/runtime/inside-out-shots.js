import { ctx, C, W, H, clamp, eob } from './core/lib.js';
import { L } from './core/timing.js';
import * as K from './core/kit.js';
import { STORYBOARD } from './storyboard.js';

export function buildShots() {
  const shots = [], cues = [];
  const cue = (t, type, options = {}) => cues.push({ t: +t.toFixed(3), type, ...options });
  const lines = STORYBOARD.script.lines;

  STORYBOARD.shots.forEach((story, i) => {
    const at = i === 0 ? 0 : Math.max(0, L(i) - 0.08);
    shots.push({
      id: `S${String(i + 1).padStart(2, '0')}`,
      at,
      cam: [540, 860],
      zoom: 0.04,
      note: story.headline,
      draw(lt, d, t) {
        ctx.fillStyle = C.bg;
        ctx.fillRect(-300, -300, W + 600, H + 600);
        if (i % 3 === 1) K.xray(t);
        else K.room();
        const mood = story.kind === 'reveal' || story.kind === 'contrast' ? 'wide' : 'n';
        K.man({
          x: 540 + Math.sin(lt * 1.8) * 10,
          y: 1120,
          s: 1.25,
          arm: K.ARM.down,
          eyes: mood,
          mouth: story.kind === 'close' ? 'smirk' : 'flat',
          brow: mood === 'wide' ? 0.8 : 0,
          xray: i % 3 === 1,
        });
        K.pill(story.headline.toUpperCase(), 540, 420, 58, C.ink, C.white, eob(clamp(lt / 0.25)));
        K.pill(story.detail.toUpperCase(), 540, 580, 40, '#FFD43B', C.ink, eob(clamp(lt / 0.35)));
        if (story.kind === 'diagram' || story.kind === 'process') {
          const progress = clamp(lt / Math.max(0.5, d));
          K.arrow(250 + progress * 80, 850, 150, 0, 0.85);
          K.arrow(680 + progress * 80, 850, 150, 0, 0.85);
        } else if (story.kind === 'reveal' || story.kind === 'contrast') {
          K.redX(850, 950, eob(clamp(lt / 0.35)) * 0.7, 0.85);
        } else {
          K.pill(story.accent.toUpperCase(), 540, 820, 42, C.yellow, C.ink, 1);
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
