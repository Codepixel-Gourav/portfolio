import * as THREE from 'three';
import { W, H, clamp, eio, eob } from './core/lib.js';
import { L } from './core/timing.js';
import { camera } from './core/engine.js';
import { Human } from './core/human.js';
import * as SETS from './core/sets.js';
import { label, pill, warning } from './core/look2d.js';
import { STORYBOARD } from './storyboard.js';

const V3 = (x, y, z) => new THREE.Vector3(x, y, z);
const lerpV = (a, b, k) => a.clone().lerp(b, k);
const short = (text, max = 24) => text.length > max ? `${text.slice(0, max - 1)}…` : text;

export function buildShots(E) {
  const shots = [], cues = [];
  const cue = (t, type, options = {}) => cues.push({ t: +t.toFixed(3), type, ...options });
  const kitchen = SETS.kitchen(E);
  const hero = new Human({ shirt: '#4C79A8', pants: '#34445A' });
  hero.group.position.set(0.1, 0, -0.6);
  kitchen.scene.add(hero.group);
  const xray = SETS.xrayStage(E);
  const xrayHero = new Human({});
  const xrayMaterial = SETS.xrayMaterial();
  xrayHero.setBodyMaterial(xrayMaterial);
  xray.scene.add(xrayHero.group);
  const cam = camera(34);
  const reset = () => {
    hero.pose({});
    xrayHero.pose({});
    xrayMaterial.uniforms.uCol.value.set('#4FD1E8');
  };

  STORYBOARD.shots.forEach((story, i) => {
    const at = i === 0 ? 0 : Math.max(0, L(i) - 0.08);
    shots.push({
      id: `S${String(i + 1).padStart(2, '0')}`,
      at,
      note: story.headline,
      draw(lt, d, t, blit) {
        reset();
        const internal = story.kind === 'evidence' || story.kind === 'reveal' || i % 3 === 1;
        const scene = internal ? xray.scene : kitchen.scene;
        const actor = internal ? xrayHero : hero;
        actor.pose({ head: [Math.sin(t * 1.2) * 3, 0, 0], spine: [Math.sin(t * 1.5) * 1.5, 0, 0] });
        const focus = internal ? V3(0, 1.3, 0) : V3(0.1, 1.35, -0.6);
        cam.position.copy(lerpV(V3(0.35, 1.65, 1.7), V3(0.18, 1.5, 1.0), eio(clamp(lt / Math.max(d, 1)))));
        cam.lookAt(focus);
        E.render(scene, cam, {
          aperture: internal ? 0.0015 : 0.003, maxblur: 0.01,
          bloom: internal ? 0.5 : 0.2, bloomThreshold: 0.45, vignette: 0.4,
          focus: cam.position.distanceTo(focus),
        });
        blit();
        pill(short(story.headline.toUpperCase(), 20), 540, 390, eob(clamp(lt / 0.35)), '#FFD43B');
        label(short(story.detail.toUpperCase(), 18), 540, 1120, 540, 900, eob(clamp(lt / 0.45)));
        if (story.kind === 'contrast' || story.kind === 'reveal') warning(540, 760, eob(clamp(lt / 0.3)));
        else pill(short(story.accent.toUpperCase(), 18), 540, 1290, eob(clamp(lt / 0.3)), '#4FD1E8');
      },
    });
    cue(at, i === 0 ? 'inhale' : 'whoosh', { gain: 0.45 });
  });
  STORYBOARD.cues.forEach((item) => {
    const start = shots[item.line]?.at;
    if (Number.isFinite(start)) cue(start + 0.12, item.type, { gain: item.gain, dur: item.dur });
  });
  return { shots, cues };
}
