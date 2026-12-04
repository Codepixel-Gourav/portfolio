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
const sceneTypes = ["hook", "query", "breakdown", "comparison", "mockup", "workflow", "insight", "cta"];

function run(command, args, timeoutMs = 60_000) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { stdio: ["ignore", "pipe", "pipe"] });
    let stdout = "";
    let stderr = "";
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error(`${command} timed out.`));
    }, timeoutMs);
    child.stdout.setEncoding("utf8").on("data", (chunk) => { stdout += chunk; });
    child.stderr.setEncoding("utf8").on("data", (chunk) => { stderr += chunk; });
    child.on("error", (error) => {
      clearTimeout(timer);
      reject(error);
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      if (code !== 0) {
        reject(new Error(`${command} exited with code ${code}: ${(stderr || stdout).slice(-2000)}`));
      } else {
        resolve(stdout.trim());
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

function validateStoryboard(value) {
  if (!value || !Array.isArray(value.scenes) || value.scenes.length !== sceneTypes.length) {
    throw new Error("storyboard.json must contain exactly eight scenes.");
  }
  value.scenes.forEach((scene, index) => {
    if (scene.type !== sceneTypes[index] || !scene.narration?.trim()
        || !scene.heading?.trim() || !scene.body?.trim()) {
      throw new Error(`Storyboard scene ${index + 1} is incomplete or out of order.`);
    }
    if (scene.type === "breakdown" && (!Array.isArray(scene.cards) || scene.cards.length !== 4)) {
      throw new Error("The breakdown scene must contain four cards.");
    }
    if (scene.type === "comparison" && (!scene.before || !scene.after || !scene.competitor)) {
      throw new Error("The comparison scene requires before, after, and competitor text.");
    }
    if (scene.type === "mockup" && (!scene.desktop || !scene.mobile)) {
      throw new Error("The mockup scene requires desktop and mobile labels.");
    }
  });
}

async function generateNarration(scene, index, workDir, language) {
  const prefix = path.join(workDir, `scene-${String(index + 1).padStart(2, "0")}`);
  const mp3Path = `${prefix}.mp3`;
  const gttsLanguage = language.startsWith("hi") || language === "hinglish" ? "hi" : "en";
  const gttsProgram = [
    "import sys",
    "from gtts import gTTS",
    "gTTS(sys.argv[1], lang=sys.argv[2], tld='co.in').save(sys.argv[3])",
  ].join("; ");

  try {
    await run("python3", ["-c", gttsProgram, scene.narration, gttsLanguage, mp3Path], 45_000);
    if ((await stat(mp3Path)).size === 0) throw new Error("gTTS created an empty audio file.");
  } catch (error) {
    console.warn(`gTTS failed for scene ${index + 1}; falling back to espeak-ng: ${error.message}`);
    const wavPath = `${prefix}.wav`;
    try {
      await run("espeak-ng", ["-v", "hi", "-w", wavPath, scene.narration], 30_000);
    } catch {
      await run("espeak-ng", ["-v", "en-us", "-w", wavPath, scene.narration], 30_000);
    }
    await run("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y", "-i", wavPath,
      "-c:a", "libmp3lame", "-b:a", "128k", mp3Path,
    ]);
  }

  const wavOutput = `${prefix}-normalized.wav`;
  await run("ffmpeg", [
    "-hide_banner", "-loglevel", "error", "-y", "-i", mp3Path, "-vn",
    "-af", "loudnorm=I=-16:TP=-1.5:LRA=11",
    "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", wavOutput,
  ]);
  const duration = Number(await run("ffprobe", [
    "-v", "error", "-show_entries", "format=duration",
    "-of", "default=noprint_wrappers=1:nokey=1", wavOutput,
  ]));
  if (!Number.isFinite(duration) || duration <= 0) {
    throw new Error(`Unable to determine audio duration for scene ${index + 1}.`);
  }
  return { wavPath: wavOutput, duration };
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
    for (let i = 0; i < storyboard.scenes.length; i += 1) {
      audioScenes.push(await generateNarration(
        storyboard.scenes[i], i, workDir, storyboard.language || "hinglish"));
      storyboard.scenes[i].durationMs = audioScenes[i].duration * 1000;
    }

    const concatList = path.join(workDir, "audio-scenes.txt");
    await writeFile(concatList, audioScenes.map(({ wavPath }) =>
      `file ${concatQuote(wavPath)}`).join("\n") + "\n");
    const sourceAudio = path.join(workDir, "voiceover-source.wav");
    await run("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y",
      "-f", "concat", "-safe", "0", "-i", concatList,
      "-c:a", "pcm_s16le", sourceAudio,
    ]);
    const audioPath = path.join(workDir, "voiceover.m4a");
    await run("ffmpeg", [
      "-hide_banner", "-loglevel", "error", "-y", "-i", sourceAudio,
      "-vn", "-ar", "44100", "-ac", "2", "-c:a", "aac", "-b:a", "128k",
      audioPath,
    ]);
    const totalDuration = Number(await run("ffprobe", [
      "-v", "error", "-show_entries", "format=duration",
      "-of", "default=noprint_wrappers=1:nokey=1", audioPath,
    ]));
    if (!Number.isFinite(totalDuration) || totalDuration <= 0) {
      throw new Error("Unable to determine the combined voiceover duration.");
    }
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
    const frameCount = Math.ceil(totalDuration * frameRate);
    try {
      for (let frame = 0; frame < frameCount; frame += 1) {
        if (ffmpegError) throw ffmpegError;
        await page.evaluate((timeMs) => window.__SET_TIME__(timeMs), frame * 1000 / frameRate);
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
