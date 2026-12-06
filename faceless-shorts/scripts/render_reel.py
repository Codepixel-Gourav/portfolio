#!/usr/bin/env python3
"""Render a validated faceless-shorts storyboard for the Instagram Reel callback."""
import asyncio
import json
import math
import os
import re
import shutil
import subprocess
import sys
import uuid
from difflib import SequenceMatcher
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
STYLES = {"night-file", "deep-dive", "paper-atlas", "inside-out", "stick-story", "tall-tale"}
SHOT_KINDS = {"hook", "diagram", "contrast", "process", "evidence", "reveal", "takeaway", "close"}
SUPPORTED_CUES = {
    "whoosh", "slide", "pop", "plop", "gulp", "boing", "bubbles", "sizzle", "sparkle",
    "thud", "slam", "tock", "zip", "alarm", "inhale", "heartbeat",
}


def fail(message):
    print(f"[faceless-render] ERROR: {message}", file=sys.stderr, flush=True)
    if os.environ.get("GITHUB_OUTPUT"):
        delimiter = f"render_{uuid.uuid4().hex}"
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write(f"failure_message<<{delimiter}\n{message[-1800:]}\n{delimiter}\n")
    raise SystemExit(1)


def run(command, cwd, env):
    print(f"[faceless-render] $ {' '.join(map(str, command))}", flush=True)
    result = subprocess.run(command, cwd=cwd, env=env, text=True, capture_output=True)
    if result.stdout:
        print(result.stdout, end="", flush=True)
    if result.returncode:
        logs = (result.stdout + "\n" + result.stderr).strip()
        raise RuntimeError(f"Command failed ({result.returncode}): {' '.join(map(str, command))}\n{logs[-5000:]}")
    if result.stderr:
        print(result.stderr, end="", file=sys.stderr, flush=True)
    return result.stdout.strip()


def normalize(word):
    return re.sub(r"[^a-z0-9]+", "", word.lower())


def align_words(script_words, boundaries, duration):
    script_norm = [normalize(word) for word in script_words]
    heard_norm = [normalize(item["text"]) for item in boundaries]
    timed = [None] * len(script_words)
    for block in SequenceMatcher(None, script_norm, heard_norm, autojunk=False).get_matching_blocks():
        for offset in range(block.size):
            heard = boundaries[block.b + offset]
            timed[block.a + offset] = (heard["start"], heard["end"])

    cursor = 0
    while cursor < len(timed):
        if timed[cursor] is not None:
            cursor += 1
            continue
        end = cursor
        while end < len(timed) and timed[end] is None:
            end += 1
        low = timed[cursor - 1][1] if cursor else 0.0
        high = timed[end][0] if end < len(timed) else duration
        if high <= low:
            high = low + 0.05 * (end - cursor)
        weights = [max(1, len(script_norm[index])) for index in range(cursor, end)]
        total = sum(weights)
        position = low
        for index, weight in zip(range(cursor, end), weights):
            span = (high - low) * weight / total
            timed[index] = (position, position + span * 0.9)
            position += span
        cursor = end
    return timed


async def synthesize(text, audio_path, boundary_path, voice):
    import edge_tts

    communicator = edge_tts.Communicate(text, voice, rate="+0%", pitch="+0Hz")
    boundaries = []
    with open(audio_path, "wb") as audio:
        async for part in communicator.stream():
            if part["type"] == "audio":
                audio.write(part["data"])
            elif part["type"] == "WordBoundary":
                boundaries.append({
                    "text": part["text"],
                    "start": float(part["offset"]) / 10_000_000,
                    "end": (float(part["offset"]) + float(part["duration"])) / 10_000_000,
                })
    with open(boundary_path, "w", encoding="utf-8") as output:
        json.dump(boundaries, output, ensure_ascii=False)
    if not Path(audio_path).is_file() or Path(audio_path).stat().st_size == 0:
        raise RuntimeError("edge-tts returned an empty voiceover.")
    return boundaries


def validate(payload, selected_style):
    if not isinstance(payload, dict) or payload.get("style") not in STYLES:
        raise ValueError("Storyboard must select one of the six supported faceless styles.")
    if payload["style"] != selected_style:
        raise ValueError("workflow_dispatch style does not match the storyboard style.")
    script = payload.get("script")
    lines = script.get("lines") if isinstance(script, dict) else None
    shots = payload.get("shots")
    cues = payload.get("cues")
    if not isinstance(lines, list) or not 9 <= len(lines) <= 12:
        raise ValueError("Storyboard script must contain 9 to 12 narration lines.")
    if not isinstance(shots, list) or len(shots) != len(lines):
        raise ValueError("Storyboard must contain exactly one shot descriptor per narration line.")
    if not isinstance(cues, list) or len(cues) > len(lines) * 2:
        raise ValueError("Storyboard sound cues are malformed or excessive.")
    title = re.sub(r"\s+", " ", re.sub(r"[^\w]+", " ", payload.get("topic", "").lower())).strip()
    total_words = 0
    for index, line in enumerate(lines):
        if not isinstance(line, dict) or not isinstance(line.get("text"), str) or not line["text"].strip():
            raise ValueError(f"Narration line {index} is missing text.")
        line_words = line["text"].split()
        if not 5 <= len(line_words) <= 16 or "..." in line["text"] or "…" in line["text"]:
            raise ValueError(f"Narration line {index} is clipped or outside the pacing limits.")
        total_words += len(line_words)
        if title and len(title.split()) > 1:
            narration = re.sub(r"\s+", " ", re.sub(r"[^\w]+", " ", line["text"].lower())).strip()
            if title in narration:
                raise ValueError("Narration must not repeat the raw topic title.")
        if not isinstance(line.get("caps"), str) or not line["caps"].strip():
            raise ValueError(f"Narration line {index} is missing faceless caption chunks.")
        caption_chunks = [chunk.strip() for chunk in line["caps"].split("|")]
        for chunk in caption_chunks:
            count = len(chunk.split())
            if selected_style == "tall-tale":
                if not 1 <= count <= 2 or "*" in chunk:
                    raise ValueError(f"Tall Tale captions on line {index} must be one word or a short pair.")
            else:
                maximum = 5 if selected_style == "night-file" else 4 if selected_style in {
                    "paper-atlas", "stick-story"} else 3
                if not 1 <= count <= maximum or chunk.count("*") != 1:
                    raise ValueError(f"Caption chunk on line {index} needs one style accent and short wording.")
            if "..." in chunk or "…" in chunk:
                raise ValueError(f"Caption chunk on line {index} is clipped.")
        shot = shots[index]
        if (not isinstance(shot, dict) or shot.get("kind") not in SHOT_KINDS
                or not isinstance(shot.get("headline"), str) or not shot["headline"].strip()
                or not isinstance(shot.get("detail"), str)):
            raise ValueError(f"Shot descriptor {index} is invalid.")
        for label in (shot["headline"], shot["detail"]):
            count = len(label.split())
            if count < 2 or count > 4 or "..." in label or "…" in label:
                raise ValueError(f"Shot descriptor {index} needs complete 2 to 4 word visual labels.")
    for cue in cues:
        if (not isinstance(cue, dict) or not isinstance(cue.get("line"), int)
                or not 0 <= cue["line"] < len(lines) or cue.get("type") not in SUPPORTED_CUES
                or not isinstance(cue.get("gain"), (int, float))
                or not math.isfinite(cue["gain"]) or not 0.1 <= cue["gain"] <= 0.9
                or not isinstance(cue.get("dur"), (int, float))
                or not math.isfinite(cue["dur"]) or not 0.05 <= cue["dur"] <= 4.0):
            raise ValueError("Storyboard contains an unsupported sound cue.")
    if not 90 <= total_words <= 110:
        raise ValueError("Narration must contain 90 to 110 words.")
    return script, lines, shots, cues


def main():
    if len(sys.argv) != 3:
        fail("Usage: render_reel.py <prepared-project> <output.mp4>")
    project = Path(sys.argv[1]).resolve()
    output_file = Path(sys.argv[2]).resolve()
    try:
        director_file = project / "director.json"
        if not director_file.is_file():
            raise FileNotFoundError(f"Prepared director payload is missing: {director_file}")
        payload = json.loads(director_file.read_text(encoding="utf-8"))
        selected_style = payload.get("style", "")
        script, lines, shots, cue_plan = validate(payload, selected_style)
        shots_file = project / "src" / "shots.js"
        if not shots_file.is_file():
            raise FileNotFoundError(f"Prepared scene coder output is missing: {shots_file}")
        for name in ("narration.wav", "mix.wav", "words.json", "words.txt", "lines.json", "cues.json"):
            (project / "data" / name).unlink(missing_ok=True)

        storyboard_module = project / "src" / "storyboard.js"
        storyboard_module.write_text(
            "export const STORYBOARD = " + json.dumps(payload, ensure_ascii=False) + ";\n",
            encoding="utf-8",
        )
        clean_script = {
            "title": script.get("title", "A System Worth Trusting"),
            "voice": script.get("voice", "hi-IN-MadhurNeural"),
            "speed": 1.0,
            "lead": float(script.get("lead", 0.45)),
            "outro": float(script.get("outro", 0.9)),
            "gap": float(script.get("gap", 0.3)),
            "music": script.get("music", "bed"),
            "sources": script.get("sources", []),
            "lines": lines,
        }
        if clean_script["voice"] not in {"hi-IN-MadhurNeural", "en-IN-PrabhatNeural"}:
            clean_script["voice"] = "hi-IN-MadhurNeural"
        if clean_script["music"] not in {"bed", "tension", "bounce", "none"}:
            clean_script["music"] = "bed"
        (project / "script.json").write_text(
            json.dumps(clean_script, ensure_ascii=False, indent=2) + "\n", encoding="utf-8",
        )

        data_dir = project / "data"
        data_dir.mkdir(exist_ok=True)
        full_text = " ".join(line["text"].strip() for line in lines)
        work = project.parent
        voice_mp3 = work / "voiceover.mp3"
        boundary_json = work / "boundaries.json"
        print(f"[voice] Synthesizing {len(full_text.split())} Hinglish words with {clean_script['voice']}.",
              flush=True)
        boundaries = asyncio.run(synthesize(
            full_text, voice_mp3, boundary_json, clean_script["voice"]))
        speech_duration = float(run(
            ["ffprobe", "-v", "error", "-show_entries", "format=duration",
             "-of", "default=noprint_wrappers=1:nokey=1", str(voice_mp3)],
            project, os.environ.copy()))
        lead = clean_script["lead"]
        outro = clean_script["outro"]
        narration_wav = data_dir / "narration.wav"
        run([
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(voice_mp3),
            "-af", f"loudnorm=I=-16:TP=-1.5:LRA=11,adelay={round(lead * 1000)}|{round(lead * 1000)},"
                   f"apad=pad_dur={outro}",
            "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le", str(narration_wav),
        ], project, os.environ.copy())
        wav_duration = float(run(
            ["ffprobe", "-v", "error", "-show_entries", "format=duration",
             "-of", "default=noprint_wrappers=1:nokey=1", str(narration_wav)],
            project, os.environ.copy()))
        scaled_speech_duration = max(0.01, wav_duration - lead - outro)
        scale = scaled_speech_duration / speech_duration

        script_words = [word for line in lines for word in line["text"].split()]
        timed = align_words(script_words, boundaries, speech_duration)
        words_json = []
        line_timings = []
        cursor = 0
        for line_index, line in enumerate(lines):
            line_words = line["text"].split()
            line_start = None
            line_end = None
            for word in line_words:
                start, end = timed[cursor]
                start = round(lead + start * scale, 3)
                end = round(lead + end * scale, 3)
                words_json.append({"w": word, "line": line_index, "s": start, "e": max(start, end)})
                line_start = start if line_start is None else min(line_start, start)
                line_end = end if line_end is None else max(line_end, end)
                cursor += 1
            line_timings.append({
                "i": line_index, "text": line["text"], "start": line_start, "end": line_end,
            })
        (data_dir / "words.json").write_text(
            json.dumps(words_json, ensure_ascii=False, indent=1) + "\n", encoding="utf-8",
        )
        (data_dir / "words.txt").write_text(
            "\n".join(f"{word['s']:7.2f} {word['e']:7.2f}  L{word['line']:<2d} {word['w']}"
                      for word in words_json) + "\n",
            encoding="utf-8",
        )
        (data_dir / "lines.json").write_text(
            json.dumps({
                "duration": round(wav_duration, 3), "voice": clean_script["voice"],
                "speed": 1.0, "lines": line_timings,
            }, ensure_ascii=False, indent=1) + "\n",
            encoding="utf-8",
        )

        dependencies = ROOT / "reel-renderer" / "node_modules"
        if not dependencies.is_dir():
            raise FileNotFoundError("reel-renderer/node_modules is missing; install npm dependencies first.")
        (project / "node_modules").symlink_to(dependencies, target_is_directory=True)
        env = os.environ.copy()
        env.update({
            "FPS": "24",
            "CHROME": os.environ.get("CHROME", ""),
            "SOFTWARE_GL": "1",
            "QS": "&res=0.4&aa=0&shadow=512",
        })
        node = shutil.which("node")
        if not node:
            raise FileNotFoundError("Node.js is not installed.")
        check_output = run([node, "tools/capture.mjs", "check"], project, env)
        if "CHECK OK" not in check_output:
            raise RuntimeError(f"capture.mjs check did not pass:\n{check_output[-3000:]}")
        run([node, "tools/capture.mjs", "cues"], project, env)
        run([sys.executable, "tools/mix.py", "."], project, env)
        rendered = project / "renders" / "reel.mp4"
        run([node, "tools/capture.mjs", "video", str(rendered)], project, env)
        if not rendered.is_file() or rendered.stat().st_size == 0:
            raise RuntimeError("capture.mjs did not create a non-empty MP4.")
        output_file.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(rendered, output_file)
        print(f"[faceless-render] Rendered {selected_style} Reel to {output_file}", flush=True)
    except Exception as error:
        fail(f"{type(error).__name__}: {error}")


if __name__ == "__main__":
    main()
