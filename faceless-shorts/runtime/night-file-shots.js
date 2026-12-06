import * as THREE from 'three';
import { ctx, clamp, eio, eob } from './core/lib.js';
import { L } from './core/timing.js';
import { camera } from './core/engine.js';
import { Human } from './core/human.js';
import * as SETS from './core/sets3d.js';
import * as K from './core/kit.js';
import { STORYBOARD } from './storyboard.js';

const V3 = (x, y, z) => new THREE.Vector3(x, y, z);
const short = (text, max = 22) => text.length > max ? `${text.slice(0, max - 1)}…` : text;

export function buildShots(E) {
  const shots = [], cues = [];
  const cue = (t, type, options = {}) => cues.push({ t: +t.toFixed(3), type, ...options });
  const room = SETS.corridor();
  const subject = new Human({ face: false });
  subject.setAllMaterial(SETS.subjectMat());
  room.scene.add(subject.group);
  const cam = camera(44);

  STORYBOARD.shots.forEach((story, i) => {
    const at = i === 0 ? 0 : Math.max(0, L(i) - 0.08);
    shots.push({
      id: `S${String(i + 1).padStart(2, '0')}`,
      at,
      note: story.headline,
      draw(lt, d, t, blit) {
        room.update(t);
        subject.group.visible = story.kind !== 'diagram';
        subject.group.position.set(Math.sin(lt * 0.7) * 0.12, 0, -5.3 - Math.sin(lt / Math.max(d, 1) * Math.PI) * 0.8);
        subject.walk(t * 1.2, story.kind === 'process' ? 0.28 : 0.05);
        cam.position.copy(V3(0.2 + Math.sin(lt * 0.18) * 0.12, 1.52, 1.2 - eio(clamp(lt / Math.max(d, 1))) * 0.35));
        cam.lookAt(0, 1.08, -7.5);
        E.render(room.scene, cam, {
          exposure: 1.2, bloom: 0.72, bloomThreshold: 0.55, vignette: 0.62, grain: 0.04, warm: 0,
          focus: cam.position.distanceTo(V3(0, 1.1, -6)), aperture: 0.0014,
        });
        blit();
        K.dateStamp(short(story.headline.toUpperCase(), 18), short(story.detail.toUpperCase(), 20),
          eob(clamp(lt / 0.35)), 80, 340);
        K.caseFile(540, 1060, 0.86, short(story.detail.toUpperCase(), 20),
          story.kind === 'reveal' || story.kind === 'close' ? eob(clamp(lt / 0.4)) : 0, -0.025);
      },
    });
    cue(at, i === 0 ? 'tock' : 'whoosh', { gain: 0.45 });
  });
  STORYBOARD.cues.forEach((item) => {
    const start = shots[item.line]?.at;
    if (Number.isFinite(start)) cue(start + 0.12, item.type, { gain: item.gain, dur: item.dur });
  });
  return { shots, cues };
}
