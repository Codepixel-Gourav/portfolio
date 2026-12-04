import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { chromium } from "playwright";

const rendererDir = path.dirname(fileURLToPath(import.meta.url));
const storyboardPath = path.join(rendererDir, "storyboard.json");
const outputPath = path.join(rendererDir, "reel.mp4");
const frameRate = 24;
const minBeatSeconds = 3.5;
const maxBeatSeconds = 5.5;
const allowedLayouts = new Set(["hook", "stat", "compare", "steps", "showcase", "callout", "cta"]);
const allowedTones = new Set(["warm", "cool", "dark", "bright"]);
const paceSeconds = { quick: 3.9, steady: 4.5, linger: 5.2 };

function run(command, args, timeoutMs = 60_000) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { stdio: ["ignore", "pipe", "pipe"] });
    let stdout = "";
    let stderr = "";
    let settled = false;
    const finish = (error, value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (error) reject(error);
      else resolve(value);
    };
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      finish(new Error(`${command} timed out.`));
    }, timeoutMs);
    child.stdout.setEncoding("utf8").on("data", (chunk) => { stdout += chunk; });
    child.stderr.setEncoding("utf8").on("data", (chunk) => { stderr += chunk; });
    child.on("error", (error) => finish(error));
    child.on("close", (code) => {
      if (code !== 0) {
        finish(new Error(`${command} exited with code ${code}: ${(stderr || stdout).slice(-2000)}`));
      } else {
        finish(null, stdout.trim());
      }
    });
  });
}

function waitForChild(child) {
  return new Promise((resolve, reject) => {
    let stderr = "";
    child.stderr.setEncoding("utf8").on("data", (chunk) => {
      stderr = (stderr + chunk).slice(-4000);
    });
    child.on("error", reject);
    child.on("close", (code) => {
      if (code === 0) resolve();
      else reject(new Error(`ffmpeg exited with code ${code}: ${stderr}`));
    });
  });
}

function wordCount(text) {
  return text.trim().split(/\s+/u).filter(Boolean).length;
}

function validateStoryboard(value) {
  if (!value || !Array.isArray(value.scenes) || value.scenes.length < 8 || value.scenes.length > 10) {
    throw new Error("storyboard.json must contain eight to ten scenes.");
  }
  if (value.scenes[0].layout !== "hook" || value.scenes.at(-1).layout !== "cta") {
    throw new Error("The storyboard must open with a hook and close with a CTA.");
  }
  let previousLayout = "";
  value.scenes.forEach((scene, index) => {
    if (!allowedLayouts.has(scene.layout) || scene.layout === previousLayout
        || !allowedTones.has(scene.tone) || !Object.hasOwn(paceSeconds, scene.pace) || !scene.headline?.trim()
        || !Array.isArray(scene.supportingPoints) || scene.supportingPoints.length < 1
        || scene.supportingPoints.length > 3 || !scene.narration?.trim()) {
      throw new Error(`Storyboard scene ${index + 1} is incomplete or repetitive.`);
    }
    const words = wordCount(scene.narration);
    if (words < 10 || words > 15) {
      throw new Error(`Scene ${index + 1} narration must contain 10 to 15 words.`);
    }
    previousLayout = scene.layout;
  });
}

function hasDevanagari(text) {
  return /[\u0900-\u097f]/u.test(text);
}

function approximateWordTimings(text, durationMs) {
  const words = text.trim().split(/\s+/u).filter(Boolean);
  const weights = words.map((word) => {
    const letters = Array.from(word.replace(/[^\p{L}\p{N}]/gu, "")).length;
    const pause = /[.!?]$/u.test(word) ? 1.5 : /[,;:]$/u.test(word) ? 0.65 : 0;
    return Math.max(1, letters / 3.5) + pause;
  });
  const totalWeight = weights.reduce((sum, weight) => sum + weight, 0) || words.length;
  let cursor = durationMs * 0.025;
  const speechDuration = durationMs * 0.95;
  return words.map((text, index) => {
    const startMs = cursor;
    cursor += speechDuration * weights[index] / totalWeight;
    return { text, startMs, endMs: Math.min(durationMs, cursor) };
  });
}

function atempoFilter(factor) {
  const filters = [];
  while (factor < 0.5) {
    filters.push("atempo=0.5");
    factor /= 0.5;
  }
  while (factor > 2) {
    filters.push("atempo=2");
    factor /= 2;
  }
  filters.push(`atempo=${factor.toFixed(5)}`);
  return filters.join(",");
}

function edgeWordTimings(boundaries, sourceDuration, durationMs) {
  if (!Array.isArray(boundaries) || sourceDuration <= 0) return null;
  const scale = durationMs / (sourceDuration * 1000);
  const timings = boundaries
    .filter((boundary) => boundary.text && Number.isFinite(Number(boundary.offset))
      && Number.isFinite(Number(boundary.duration)))
    .map((boundary) => {
      const startMs = Math.max(0, Number(boundary.offset) / 10_000 * scale);
      const endMs = Math.max(startMs + 1, (Number(boundary.offset) + Number(boundary.duration)) / 10_000 * scale);
      return { text: boundary.text, startMs: Math.min(durationMs, startMs), endMs: Math.min(durationMs, endMs) };
    })
    .filter((word) => word.endMs > word.startMs);
  return timings.length ? timings : null;
}

async function probeDuration(filePath) {
  const output = await run("ffprobe", [
    "-v", "error", "-show_entries", "format=duration",
    "-of", "default=noprint_wrappers=1:nokey=1", filePath,
  ]);
  const duration = Number(output);
  if (!Number.isFinite(duration) || duration <= 0) {
    throw new Error(`Unable to determine audio duration for ${path.basename(filePath)}.`);
  }
  return duration;
}

async function synthesizeWithEdgeTts(scene, audioPath, boundaryPath) {
  const voice = hasDevanagari(scene.narration) ? "hi-IN-MadhurNeural" : "en-IN-NeerjaNeural";
  const program = [
    "import asyncio, json, sys",
    "import edge_tts",
    "async def main():",
    "    text, voice, audio_path, boundary_path = sys.argv[1:5]",
    "    communicator = edge_tts.Communicate(text, voice)",
    "    boundaries = []",
    "    with open(audio_path, 'wb') as audio:",
    "        async for part in communicator.stream():",
    "            if part['type'] == 'audio':",
    "                audio.write(part['data'])",
    "            elif part['type'] == 'WordBoundary':",
    "                boundaries.append({key: part[key] for key in ('text', 'offset', 'duration')})",
    "    with open(boundary_path, 'w', encoding='utf-8') as output:",
    "        json.dump(boundaries, output)",
    "asyncio.run(main())",
  ].join("\n");
  await run("python3", ["-c", program, scene.narration, voice, audioPath, boundaryPath], 60_000);
  if ((await stat(audioPath)).size === 0) throw new Error("edge-tts created an empty audio file.");
  return JSON.parse(await readFile(boundaryPath, "utf8"));
}

async function synthesizeWithGtts(scene, audioPath) {
  const language = hasDevanagari(scene.narration) ? "hi" : "en";
  const program = [
    "import sys",
    "from gtts import gTTS",
    "gTTS(sys.argv[1], lang=sys.argv[2], tld='co.in').save(sys.argv[3])",
  ].join("; ");
  await run("python3", ["-c", program, scene.narration, language, audioPath], 45_000);
  if ((await stat(audioPath)).size === 0) throw new Error("gTTS created an empty audio file.");
}

async function generateNarration(scene, index, workDir) {
  const prefix = path.join(workDir, `scene-${String(index + 1).padStart(2, "0")}`);
  const mp3Path = `${prefix}.mp3`;
  const boundaryPath = `${prefix}-words.json`;
  let wavPath = `${prefix}.wav`;
  let boundaries = [];
  let edgeSourceDuration = 0;

  try {
    boundaries = await synthesizeWithEdgeTts(scene, mp3Path, boundaryPath);
    edgeSourceDuration = await probeDuration(mp3Path);
  } catch (edgeError) {
    console.warn(`edge-tts failed for scene ${index + 1}; trying gTTS: ${edgeError.message}`);
    await rm(mp3Path, { force: true });
    await rm(boundaryPath, { force: true });
    try {
      await synthesizeWithGtts(scene, mp3Path);
    } catch (gttsError) {
      console.warn(`gTTS failed for scene ${index + 1}; trying espeak-ng: ${gttsError.message}`);
      await rm(mp3Path, { force: true });
      const voice = hasDevanagari(scene.narration) ? "hi" : "en-us";
      let spokenWav = `${prefix}-espeak.wav`;
      try {
        await run("espeak-ng", ["-v", voice, "-w", spokenWav, scene.narration], 30_000);
      } catch (espeakError) {
        if (voice === "en-us") {
          throw new Error(`All voice providers failed for scene ${index + 1}: ${espeakError.message}`);
        }
        spokenWav = `${prefix}-espeak-en.wav`;
        try {
          await run("espeak-ng", ["-v", "en-us", "-w", spokenWav, scene.narration], 30_000);
        } catch (englishEspeakError) {
          throw new Error(`All voice providers failed for scene ${index + 1}: ${englishEspeakError.message}`);
        }
      }
      await run("ffmpeg", [
        "-hide_banner", "-loglevel", "error", "-y", "-i", spokenWav,
        "-c:a", "libmp3lame", "-b:a", "128k", mp3Path,
      ]);
    }
  }

  await run("ffmpeg", [
    "-hide_banner", "-loglevel", "error", "-y", "-i", mp3Path, "-vn",
    "-af", "loudnorm=I=-16:TP=-1.5:LRA=11",
    "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", wavPath,
  ]);
  let duration = await probeDuration(wavPath);
  const requestedDuration = paceSeconds[scene.pace];
  const targetDuration = Math.max(minBeatSeconds, Math.min(maxBeatSeconds, requestedDuration));
  if (Math.abs(targetDuration - duration) > 0.04) {
    const adjustedPath = `${prefix}-paced.wav`;
    await run("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y", "-i", wavPath,
      "-af", atempoFilter(duration / targetDuration),
      "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", adjustedPath,
    ]);
    wavPath = adjustedPath;
    duration = await probeDuration(wavPath);
  }
  const durationMs = duration * 1000;
  const timings = edgeWordTimings(boundaries, edgeSourceDuration, durationMs)
    || approximateWordTimings(scene.narration, durationMs);
  return { wavPath, duration, durationMs, wordTimings: timings };
}

function concatQuote(filePath) {
  return `'${filePath.replaceAll("'", "'\\''")}'`;
}

async function waitForDrain(stream) {
  await once(stream, "drain");
}

async function main() {
  const storyboard = JSON.parse(await readFile(storyboardPath, "utf8"));
  validateStoryboard(storyboard);
  const workDir = await mkdtemp(path.join(rendererDir, ".render-work-"));
  let browser;
  try {
    const audioScenes = [];
    for (let index = 0; index < storyboard.scenes.length; index += 1) {
      const audio = await generateNarration(storyboard.scenes[index], index, workDir);
      audioScenes.push(audio);
      storyboard.scenes[index].durationMs = audio.durationMs;
      storyboard.scenes[index].wordTimings = audio.wordTimings;
    }

    const concatList = path.join(workDir, "audio-scenes.txt");
    await writeFile(concatList, audioScenes.map(({ wavPath }) =>
      `file ${concatQuote(wavPath)}`).join("\n") + "\n");
    const audioPath = path.join(workDir, "voiceover.wav");
    await run("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y",
      "-f", "concat", "-safe", "0", "-i", concatList,
      "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", audioPath,
    ]);
    const totalDuration = await probeDuration(audioPath);
    if (!Number.isFinite(totalDuration) || totalDuration <= 0) {
      throw new Error("Unable to determine the combined voiceover duration.");
    }
    const sceneDurationMs = storyboard.scenes.reduce((sum, scene) => sum + scene.durationMs, 0);
    storyboard.scenes.at(-1).durationMs += totalDuration * 1000 - sceneDurationMs;
    await writeFile(storyboardPath, `${JSON.stringify(storyboard, null, 2)}\n`);

    browser = await chromium.launch({
      headless: true,
      args: ["--no-sandbox", "--disable-dev-shm-usage"],
    });
    const page = await browser.newPage({
      viewport: { width: 1080, height: 1920 },
      deviceScaleFactor: 1,
    });
    await page.goto(pathToFileURL(path.join(rendererDir, "template.html")).href);
    await page.evaluate((value) => window.__SET_STORYBOARD__(value), storyboard);

    const output = spawn("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y",
      "-f", "image2pipe", "-vcodec", "mjpeg", "-framerate", String(frameRate), "-i", "pipe:0",
      "-i", audioPath,
      "-map", "0:v:0", "-map", "1:a:0",
      "-r", String(frameRate), "-c:v", "libx264", "-profile:v", "main",
      "-preset", "ultrafast", "-crf", "28", "-threads", "1", "-pix_fmt", "yuv420p",
      "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2",
      "-shortest", "-movflags", "+faststart", outputPath,
    ], { stdio: ["pipe", "ignore", "pipe"] });
    let ffmpegError;
    const ffmpegDone = waitForChild(output).catch((error) => { ffmpegError = error; });
    const frameCount = Math.ceil(totalDuration * frameRate) + 2;
    try {
      for (let frame = 0; frame < frameCount; frame += 1) {
        if (ffmpegError) throw ffmpegError;
        const timeMs = frame * 1000 / frameRate;
        await page.evaluate((currentTime) => window.__SET_TIME__(currentTime), timeMs);
        const image = await page.screenshot({ type: "jpeg", quality: 88, animations: "disabled" });
        if (!output.stdin.write(image)) await waitForDrain(output.stdin);
      }
      output.stdin.end();
      await ffmpegDone;
      if (ffmpegError) throw ffmpegError;
    } catch (error) {
      output.stdin.destroy();
      output.kill();
      await ffmpegDone;
      throw error;
    }
    const outputStats = await stat(outputPath);
    if (outputStats.size === 0) throw new Error("FFmpeg created an empty Reel.");
    console.log(`Rendered ${frameCount} frames at ${frameRate} FPS to ${outputPath}`);
  } finally {
    if (browser) await browser.close();
    await rm(workDir, { recursive: true, force: true });
  }
}

main().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
