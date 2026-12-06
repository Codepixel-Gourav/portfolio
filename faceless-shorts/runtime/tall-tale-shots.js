import * as THREE from 'three';
import { clamp, eio } from './core/lib.js';
import { L } from './core/timing.js';
import { camera } from './core/engine.js';
import * as WD from './core/world.js';
import { Toon } from './core/toon.js';
import { STORYBOARD } from './storyboard.js';

const V3 = (x, y, z) => new THREE.Vector3(x, y, z);
const short = (text, max = 22) => text.length > max ? `${text.slice(0, max - 1)}…` : text;

export function buildShots(E) {
  const shots = [], cues = [];
  const cue = (t, type, options = {}) => cues.push({ t: +t.toFixed(3), type, ...options });
  const town = WD.mainStreet(E, {
    shops: [['SYSTEMCRAFT', '#C9603F', 'brick', '#D8343F'], ['IDEA LAB', '#6FA35A', 'wood', '#3C6FB6'],
      ['WORKFLOW', '#E3C16F', 'brick', '#2E4E8A']],
  });
  const actor = new Toon({ body: '#7FC8E8', pattern: 'plain', hat: 'cap', hatCol: '#D8343F', neck: 'collar' });
  town.scene.add(actor.group);
  const cam = camera(42);

  STORYBOARD.shots.forEach((story, i) => {
    const at = i === 0 ? 0 : Math.max(0, L(i) - 0.08);
    shots.push({
      id: `S${String(i + 1).padStart(2, '0')}`,
      at,
      note: story.headline,
      draw(lt, d, t, blit) {
        actor.at(-0.2 + Math.sin(lt * 0.7) * 0.12, 0.18, -0.5);
        actor.set({
          mood: story.kind === 'reveal' || story.kind === 'contrast' ? 'shock' : story.kind === 'close' ? 'happy' : 'neutral',
          look: [0, 0], blink: t % 3.2 < 0.12 ? 1 : 0,
          talk: 0.25 + 0.75 * Math.abs(Math.sin(t * 11)),
          legs: story.kind === 'process' ? 'walk' : 'stand', phase: t * 4,
        });
        const k = eio(clamp(lt / Math.max(d, 1)));
        cam.position.copy(V3(0.2 + k * 0.15, 2.4 + k * 0.1, 6 - k * 0.6));
        cam.lookAt(0, 1.25, 0);
        actor.face(cam);
        E.render(town.scene, cam, { bloom: 0.2, aperture: 0.0012, maxblur: 0.008,
          focus: cam.position.distanceTo(V3(0, 1.2, 0)) });
        blit();
        const ctx = document.getElementById('cv').getContext('2d');
        ctx.save();
        ctx.fillStyle = 'rgba(25, 20, 35, 0.82)';
        ctx.beginPath();
        ctx.roundRect(90, 300, 900, 270, 34);
        ctx.fill();
        ctx.textAlign = 'center';
        ctx.textBaseline = 'middle';
        ctx.font = '900 64px Inter';
        ctx.fillStyle = '#FFFFFF';
        ctx.fillText(short(story.headline.toUpperCase(), 24), 540, 390, 820);
        ctx.font = '700 42px Inter';
        ctx.fillStyle = '#F2C230';
        ctx.fillText(short(story.detail, 30), 540, 485, 820);
        ctx.restore();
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
