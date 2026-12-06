import { spawn } from "node:child_process";
import { access, appendFile, mkdir, mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { chromium } from "playwright";

const rendererDir = path.dirname(fileURLToPath(import.meta.url));
const storyboardPath = path.join(rendererDir, "storyboard.json");
const outputPath = path.join(rendererDir, "reel.mp4");
const frameRate = 24;
const captureFrameRate = 12;
const allowedVisualTypes = new Set([
  "ui_card", "comparison_ui", "flow_diagram", "code_terminal", "metrics_summary", "cta_card",
]);
const allowedTones = new Set(["warm", "cool", "dark", "bright", "light"]);
const allowedPaces = new Set(["quick", "steady", "linger"]);
const paceRates = { quick: "+3%", steady: "+0%", linger: "-3%" };
const pacePausesMs = { quick: 160, steady: 240, linger: 360 };
const hindiCreatorWords = new Set([
  "aap", "aapka", "aapke", "aapki", "ab", "agar", "apne", "bahut", "bas", "batao",
  "bhi", "chahiye", "dekho", "hai", "hain", "hoga", "hogi", "hota", "hoti", "isliye",
  "jab", "ka", "kaise", "kar", "karo", "karna", "ke", "ki", "ko", "koi", "kyun",
  "liye", "lo", "mat", "mein", "nahi", "par", "phir", "raha", "rahe", "rahi", "sakta",
  "sakti", "samajh", "samjho", "se", "socho", "suno", "tab", "toh", "wala", "waale",
  "wali", "wahan", "yahan", "ye",
]);

async function runStage(name, operation) {
  try {
    return await operation();
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    console.error(`[${name}] failed: ${message}`);
    throw error;
  }
}

function run(command, args, timeoutMs = 45_000) {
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

function waitForChild(child, timeoutMs = 180_000, progressLabel = "FFmpeg encoding") {
  return new Promise((resolve, reject) => {
    let stderr = "";
    let settled = false;
    const startedAt = Date.now();
    const finish = (error) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      clearInterval(progressTimer);
      if (error) reject(error);
      else resolve();
    };
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      finish(new Error(`FFmpeg encoding timed out after ${Math.round(timeoutMs / 1000)} seconds.`));
    }, timeoutMs);
    const progressTimer = setInterval(() => {
      console.log(`[${progressLabel}] still running; elapsed ${((Date.now() - startedAt) / 1000).toFixed(1)}s`);
    }, 15_000);
    child.stderr.setEncoding("utf8").on("data", (chunk) => {
      stderr = (stderr + chunk).slice(-4000);
    });
    child.on("error", (error) => finish(error));
    child.on("close", (code) => {
      if (code === 0) finish();
      else finish(new Error(`ffmpeg exited with code ${code}: ${stderr}`));
    });
  });
}

function withTimeout(promise, timeoutMs, description) {
  let timer;
  return Promise.race([
    promise,
    new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(`${description} timed out after ${timeoutMs / 1000} seconds.`)),
        timeoutMs);
    }),
  ]).finally(() => clearTimeout(timer));
}

function wordCount(text) {
  return text.trim().split(/\s+/u).filter(Boolean).length;
}

function validateStoryboard(value) {
  if (!value || !Array.isArray(value.scenes) || value.scenes.length < 7 || value.scenes.length > 9) {
    throw new Error("storyboard.json must contain seven to nine scenes.");
  }
  if (value.scenes.at(-1)?.visualType !== "cta_card") {
    throw new Error("The final storyboard scene must be a CTA card.");
  }
  if (value.scenes[0]?.visualType !== "ui_card") {
    throw new Error("The opening storyboard scene must establish the hook in a UI card.");
  }
  const isObject = (item) => item !== null && typeof item === "object" && !Array.isArray(item);
  const hasText = (item, key) => typeof item?.[key] === "string" && item[key].trim().length > 0;
  const hasObjectRows = (rows, keys) => Array.isArray(rows) && rows.length > 0
    && rows.every((row) => isObject(row) && keys.every((key) => hasText(row, key)));
  value.scenes.forEach((scene, index) => {
    const data = scene.visualData;
    const hasPanel = (panel) => isObject(panel) && hasText(panel, "label") && hasText(panel, "title")
      && hasObjectRows(panel.items, ["text"]);
    const hasVisualData = isObject(data) && (
      scene.visualType === "ui_card" ? hasText(data, "title") && hasObjectRows(data.rows, ["label", "value"])
        : scene.visualType === "comparison_ui" ? hasPanel(data.left) && hasPanel(data.right)
          : scene.visualType === "flow_diagram" ? hasObjectRows(data.nodes, ["label"])
            && data.nodes.length >= 2 && data.nodes.length <= 4
            : scene.visualType === "code_terminal" ? Array.isArray(data.codeLines) && data.codeLines.length > 0
              && data.codeLines.every((line) => typeof line === "string" ? line.trim().length > 0
                : isObject(line) && hasText(line, "text"))
              : scene.visualType === "metrics_summary" ? Array.isArray(data.metrics) && data.metrics.length > 0
                && data.metrics.every((metric) => isObject(metric) && hasText(metric, "label")
                  && ((typeof metric.value === "string" && metric.value.trim().length > 0)
                    || Number.isFinite(metric.value)))
                : scene.visualType === "cta_card" ? hasText(data, "takeaway") && hasText(data, "action") : false);
    if (!allowedVisualTypes.has(scene.visualType) || !hasVisualData
        || (index > 0 && scene.visualType === value.scenes[index - 1].visualType)
        || !allowedTones.has(scene.tone) || !allowedPaces.has(scene.pace)
        || wordCount(scene.badge || "") < 1 || wordCount(scene.badge || "") > 2
        || wordCount(scene.headline || "") < 3 || wordCount(scene.headline || "") > 6
        || !scene.narration?.trim()) {
      throw new Error(`Storyboard scene ${index + 1} is incomplete or uses an unsupported visual type.`);
    }
    const words = wordCount(scene.narration);
    if (words < 10 || words > 14 || !/[.!?]$/u.test(scene.narration.trim())
        || /\b(?:scene|storyboard|narration|video)\b/iu.test(scene.narration)) {
      throw new Error(`Scene ${index + 1} narration must be a complete 10-to-14-word spoken sentence.`);
    }
  });
}

function hasDevanagari(text) {
  return /[\u0900-\u097f]/u.test(text);
}

function isHindiNarration(text) {
  if (hasDevanagari(text)) return true;
  const words = text.toLocaleLowerCase("en-IN").match(/[a-z]+/gu) || [];
  const hindiWords = words.filter((word) => hindiCreatorWords.has(word)).length;
  return hindiWords >= 2 || (hindiWords === 1 && words.length <= 6);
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
  return runStage("ffprobe audio duration", async () => {
    const output = await run("ffprobe", [
      "-v", "error", "-show_entries", "format=duration",
      "-of", "default=noprint_wrappers=1:nokey=1", filePath,
    ]);
    const duration = Number(output);
    if (!Number.isFinite(duration) || duration <= 0) {
      throw new Error(`Unable to determine audio duration for ${path.basename(filePath)}.`);
    }
    return duration;
  });
}

async function synthesizeWithEdgeTts(scene, audioPath, boundaryPath) {
  const voice = isHindiNarration(scene.narration) ? "hi-IN-MadhurNeural" : "en-IN-PrabhatNeural";
  const rate = paceRates[scene.pace] || paceRates.steady;
  const program = [
    "import asyncio, json, sys",
    "import edge_tts",
    "async def main():",
    "    text, voice, rate, audio_path, boundary_path = sys.argv[1:6]",
    "    communicator = edge_tts.Communicate(text, voice, rate=rate, pitch='+0Hz')",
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
  return runStage("edge-tts synthesis", async () => {
    await run("python3", ["-c", program, scene.narration, voice, rate, audioPath, boundaryPath], 20_000);
    if ((await stat(audioPath)).size === 0) throw new Error("edge-tts created an empty audio file.");
    return JSON.parse(await readFile(boundaryPath, "utf8"));
  });
}

async function synthesizeWithGtts(scene, audioPath) {
  const language = isHindiNarration(scene.narration) ? "hi" : "en";
  const program = [
    "import sys",
    "from gtts import gTTS",
    "gTTS(sys.argv[1], lang=sys.argv[2], tld='co.in').save(sys.argv[3])",
  ].join("; ");
  await runStage("gTTS synthesis", async () => {
    await run("python3", ["-c", program, scene.narration, language, audioPath], 15_000);
    if ((await stat(audioPath)).size === 0) throw new Error("gTTS created an empty audio file.");
  });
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
    console.error(`[audio scene ${index + 1}] edge-tts failed; trying gTTS: ${edgeError.message}`);
    await rm(mp3Path, { force: true });
    await rm(boundaryPath, { force: true });
    try {
      await synthesizeWithGtts(scene, mp3Path);
    } catch (gttsError) {
      console.error(`[audio scene ${index + 1}] gTTS failed; trying espeak-ng: ${gttsError.message}`);
      await rm(mp3Path, { force: true });
      const voice = isHindiNarration(scene.narration) ? "hi" : "en-us";
      let spokenWav = `${prefix}-espeak.wav`;
      try {
        await runStage("espeak-ng synthesis", () =>
          run("espeak-ng", ["-v", voice, "-w", spokenWav, scene.narration], 10_000));
      } catch (espeakError) {
        if (voice === "en-us") {
          throw new Error(`All voice providers failed for scene ${index + 1}: ${espeakError.message}`);
        }
        spokenWav = `${prefix}-espeak-en.wav`;
        try {
          await runStage("espeak-ng English fallback synthesis", () =>
            run("espeak-ng", ["-v", "en-us", "-w", spokenWav, scene.narration], 10_000));
        } catch (englishEspeakError) {
          throw new Error(`All voice providers failed for scene ${index + 1}: ${englishEspeakError.message}`);
        }
      }
      await runStage("ffmpeg espeak audio encoding", () => run("ffmpeg", [
        "-hide_banner", "-loglevel", "error", "-y", "-i", spokenWav,
        "-c:a", "libmp3lame", "-b:a", "128k", mp3Path,
      ]));
    }
  }

  await runStage("ffmpeg narration conversion", () => run("ffmpeg", [
    "-hide_banner", "-loglevel", "error", "-y", "-i", mp3Path, "-vn",
    "-af", "loudnorm=I=-16:TP=-1.5:LRA=11",
    "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", wavPath,
  ]));
  const speechDurationMs = (await probeDuration(wavPath)) * 1000;
  const paddedPath = `${prefix}-padded.wav`;
  const pauseSeconds = (pacePausesMs[scene.pace] || pacePausesMs.steady) / 1000;
  await runStage("ffmpeg narration padding", () => run("ffmpeg", [
    "-hide_banner", "-loglevel", "error", "-y", "-i", wavPath,
    "-af", `apad=pad_dur=${pauseSeconds.toFixed(2)}`,
    "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", paddedPath,
  ]));
  wavPath = paddedPath;
  const duration = await probeDuration(wavPath);
  const durationMs = duration * 1000;
  const timings = edgeWordTimings(boundaries, edgeSourceDuration, speechDurationMs)
    || approximateWordTimings(scene.narration, speechDurationMs);
  console.log(`[audio timing] Scene ${index + 1}: ${speechDurationMs.toFixed(0)}ms speech + `
    + `${pauseSeconds * 1000}ms pause = ${durationMs.toFixed(0)}ms total.`);
  return { wavPath, duration, durationMs, wordTimings: timings };
}

function concatQuote(filePath) {
  return `'${filePath.replaceAll("'", "'\\''")}'`;
}

async function main() {
  const storyboard = await runStage("storyboard JSON parsing and validation", async () => {
    let value;
    try {
      value = JSON.parse(await readFile(storyboardPath, "utf8"));
    } catch (error) {
      throw new Error(`Unable to read or parse ${storyboardPath}: ${error.message}`);
    }
    validateStoryboard(value);
    return value;
  });
  const workDir = await mkdtemp(path.join(rendererDir, ".render-work-"));
  let browser;
  try {
    console.log("[1/4] Synthesizing audio...");
    const audioScenes = [];
    let nextScene = 0;
    const workers = Array.from({ length: Math.min(4, storyboard.scenes.length) }, async () => {
      while (nextScene < storyboard.scenes.length) {
        const index = nextScene;
        nextScene += 1;
        const audio = await generateNarration(storyboard.scenes[index], index, workDir);
        audioScenes[index] = audio;
        storyboard.scenes[index].durationMs = audio.durationMs;
        storyboard.scenes[index].wordTimings = audio.wordTimings;
        console.log(`  Audio ready for scene ${index + 1}/${storyboard.scenes.length}`);
      }
    });
    const workerResults = await Promise.allSettled(workers);
    const workerFailure = workerResults.find((result) => result.status === "rejected");
    if (workerFailure) throw workerFailure.reason;

    const concatList = path.join(workDir, "audio-scenes.txt");
    await writeFile(concatList, audioScenes.map(({ wavPath }) =>
      `file ${concatQuote(wavPath)}`).join("\n") + "\n");
    const audioPath = path.join(workDir, "voiceover.wav");
    await runStage("ffmpeg voiceover encoding", () => run("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y",
      "-f", "concat", "-safe", "0", "-i", concatList,
      "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", audioPath,
    ]));
    const totalDuration = await probeDuration(audioPath);
    if (!Number.isFinite(totalDuration) || totalDuration <= 0) {
      throw new Error("Unable to determine the combined voiceover duration.");
    }
    const sceneDurationMs = storyboard.scenes.reduce((sum, scene) => sum + scene.durationMs, 0);
    storyboard.scenes.at(-1).durationMs += totalDuration * 1000 - sceneDurationMs;
    console.log(`[audio timing] ${storyboard.scenes.length} scenes; combined voiceover ${totalDuration.toFixed(2)}s.`);
    await writeFile(storyboardPath, `${JSON.stringify(storyboard, null, 2)}\n`);

    browser = await runStage("Playwright Chromium launch", async () => {
      const executable = chromium.executablePath();
      try {
        await access(executable);
      } catch {
        throw new Error(`Playwright Chromium binary is missing at ${executable}. Install it with "npx playwright install --with-deps chromium".`);
      }
      console.log(`[browser] Launching Chromium from ${executable} with --no-sandbox and --disable-dev-shm-usage.`);
      try {
        return await chromium.launch({
          headless: true,
          args: ["--no-sandbox", "--disable-dev-shm-usage"],
          timeout: 15_000,
        });
      } catch (error) {
        throw new Error(`Chromium launch failed. Check Playwright system dependencies and installed fonts/audio packages: ${error.message}`);
      }
    });
    const page = await runStage("Playwright page and template setup", async () => {
      const newPage = await browser.newPage({
        viewport: { width: 1080, height: 1920 },
        deviceScaleFactor: 1,
      });
      newPage.setDefaultTimeout(10_000);
      newPage.setDefaultNavigationTimeout(15_000);
      await newPage.goto(pathToFileURL(path.join(rendererDir, "template.html")).href, {
        waitUntil: "load",
        timeout: 15_000,
      });
      await withTimeout(
        newPage.evaluate((value) => window.__SET_STORYBOARD__(value), storyboard),
        10_000,
        "Initializing Reel template",
      );
      return newPage;
    });

    const frameCount = Math.ceil(totalDuration * captureFrameRate) + 2;
    const frameDir = path.join(workDir, "frames");
    const framePattern = path.join(frameDir, "frame-%04d.jpg");
    await mkdir(frameDir);
    console.log(`[2/4] Rendering ${frameCount} JPEG frames at ${captureFrameRate} FPS...`);
    const frameStartedAt = Date.now();
    let renderedFrames = 0;
    await runStage("Playwright frame rendering", async () => {
      try {
        for (let frame = 0; frame < frameCount; frame += 1) {
          if (Date.now() - frameStartedAt >= 180_000) {
            throw new Error(`Frame rendering exceeded 180 seconds after ${renderedFrames}/${frameCount} frames.`);
          }
          const timeMs = frame * 1000 / captureFrameRate;
          await withTimeout(
            page.evaluate((currentTime) => window.__SET_TIME__(currentTime), timeMs),
            10_000,
            `Updating frame ${frame + 1}`,
          );
          const image = await withTimeout(
            page.screenshot({ type: "jpeg", quality: 82, animations: "disabled", timeout: 10_000 }),
            12_000,
            `Capturing frame ${frame + 1}`,
          );
          await writeFile(path.join(frameDir, `frame-${String(frame + 1).padStart(4, "0")}.jpg`), image);
          renderedFrames = frame + 1;
          if (renderedFrames % Math.max(1, Math.floor(frameCount / 10)) === 0 || renderedFrames === frameCount) {
            const elapsedSeconds = ((Date.now() - frameStartedAt) / 1000).toFixed(1);
            console.log(`[frames] ${renderedFrames}/${frameCount} captured in ${elapsedSeconds}s`);
          }
        }
      } catch (error) {
        const elapsedSeconds = ((Date.now() - frameStartedAt) / 1000).toFixed(1);
        throw new Error(`Frame ${renderedFrames + 1}/${frameCount} failed after ${elapsedSeconds}s: ${error.message}`);
      }
    });
    console.log(`[frames] Finished ${renderedFrames}/${frameCount} frames in ${((Date.now() - frameStartedAt) / 1000).toFixed(1)}s`);

    console.log(`[3/4] Encoding ${frameCount} JPEG frames to MP4 at ${frameRate} FPS...`);
    const encodingStartedAt = Date.now();
    const output = spawn("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y",
      "-thread_queue_size", "512", "-framerate", String(captureFrameRate),
      "-start_number", "1", "-i", framePattern,
      "-thread_queue_size", "512", "-i", audioPath,
      "-thread_queue_size", "512", "-f", "lavfi", "-i",
      `sine=f=55:r=44100:d=${totalDuration},volume=-25dB,tremolo=f=0.75:d=0.2`,
      "-filter_complex", "[1:a][2:a]amix=inputs=2:duration=first:dropout_transition=0:weights='1 0.15',alimiter=limit=0.95[aout]",
      "-map", "0:v:0", "-map", "[aout]",
      "-vf", "scale=1080:1920:flags=lanczos",
      "-r", String(frameRate), "-c:v", "libx264", "-profile:v", "main",
      "-preset", "ultrafast", "-crf", "28", "-threads", "1", "-pix_fmt", "yuv420p",
      "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2",
      "-shortest", "-movflags", "+faststart", outputPath,
    ], { stdio: ["ignore", "ignore", "pipe"] });
    await runStage("FFmpeg MP4 encoding", async () => {
      await waitForChild(output, 180_000, `ffmpeg ${frameCount} frames`);
      console.log(`[ffmpeg] Encoded ${frameCount} frames in ${((Date.now() - encodingStartedAt) / 1000).toFixed(1)}s`);
    });
    const outputStats = await stat(outputPath);
    if (outputStats.size === 0) throw new Error("FFmpeg created an empty Reel.");
    console.log(`Rendered ${frameCount} captured frames at ${captureFrameRate} FPS, encoded at ${frameRate} FPS to ${outputPath}`);
  } finally {
    if (browser) await browser.close();
    await rm(workDir, { recursive: true, force: true });
  }
}

main().catch(async (error) => {
  const message = error instanceof Error ? error.message : String(error);
  console.error(`[render] failed: ${error instanceof Error ? error.stack : message}`);
  if (process.env.GITHUB_OUTPUT) {
    const outputMessage = message.replace(/\s+/gu, " ").slice(0, 600);
    try {
      await appendFile(process.env.GITHUB_OUTPUT, `failure_message=${outputMessage}\n`, "utf8");
    } catch (outputError) {
      console.error(`[render] could not write GitHub Actions failure output: ${outputError.message}`);
    }
  }
  process.exitCode = 1;
});
