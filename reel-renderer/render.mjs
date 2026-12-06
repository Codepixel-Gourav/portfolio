import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import path from "node:path";

const rendererDir = path.dirname(fileURLToPath(import.meta.url));
const runner = path.resolve(rendererDir, "..", "faceless-shorts", "scripts", "render_reel.py");
const args = process.argv.slice(2);
const python = process.env.PYTHON || (process.platform === "win32" ? "python" : "python3");

if (args.length < 1) {
  console.error("Usage: npm run render -- <storyboard.json> [style] [output.mp4]");
  process.exitCode = 2;
} else {
  const child = spawn(python, [runner, args[0], args[1] || process.env.STYLE || "night-file",
    args[2] || path.join(rendererDir, "reel.mp4")], { stdio: "inherit", env: process.env });
  child.on("error", (error) => {
    console.error(`[render] Could not start faceless-shorts runner: ${error.message}`);
    process.exitCode = 1;
  });
  child.on("close", (code) => {
    process.exitCode = code ?? 1;
  });
}
