#!/usr/bin/env python3
"""Renders a scene of a Vineflower manim export in parallel chunks of events, then joins the chunks into one video.

Usage:
    manim_render_chunks.py <export.py> <SceneName> <out.mp4> [--chunks N] [--jobs N] [--quality l|m|h|p|k]
                           [--renderer cairo|opengl] [--manim PATH] [--progress-dir DIR]

Rendering is dominated by the Python side of manim (building and matching mobjects), which runs on a single core.
Each chunk is a separate `manim render` process with VF_MANIM_EVENTS=<first>:<end>, which makes the runtime replay the
state at its first event without rendering anything, and then render only its own events (see the "chunked rendering"
section of manim_runtime.py). The chunks are joined losslessly with ffmpeg, so the result is the same as rendering the
whole scene in one process.

Chunks are balanced by an estimate of their rendering cost. Long stages are split between chunks at step boundaries
(VF_MANIM_EVENTS=<event>.<step>:<event>.<step>), so that a stage with hundreds of substeps doesn't end up in one chunk.

With --progress-dir, every chunk writes {"scene", "done", "total", "pid"} (seconds of video) to chunk-<n>.json in that
directory, and the launcher writes plan.json, for progress displays.

Requires manim (Community Edition) and ffmpeg.
"""
import argparse
import concurrent.futures as cf
import json
import os
import shutil
import subprocess
import sys
import time

# Must match the timing constants of manim_runtime.py. Only used to balance the chunks and to estimate the total.
TITLE_SWAP_TIME, FLICK_HOLD, PAUSE_BEFORE, PAUSE_AFTER = 0.2, 0.05, 0.6, 0.8
STEP_TIME, HIGHLIGHT_TIME, INLAY_STEP_TIME, PHASE_TIME = 1.0, 0.25, 0.6, 0.4
FAST_STEP_TIME, FAST_HIGHLIGHT_TIME = 0.5, 0.12  # substeps (compacting and zooming of tall steps is not counted)
INSTRUCTION_STEP_TIME = 0.35  # substeps of expression building: a single instruction
INTRO_TIME, MARK_TIME, MARK_HOLD = 1.6, 0.7, 0.5
FPS = {"l": 15, "m": 30, "h": 60, "p": 60, "k": 60}
DATA_START = "DATA = json.loads(r'''"


def load_scene(path, scene):
    s = open(path, encoding="utf-8").read()
    i = s.index(DATA_START) + len(DATA_START)
    scenes = json.loads(s[i:s.index("''')", i)])["scenes"]
    if scene not in scenes:
        sys.exit("Unknown scene %s, the file contains: %s" % (scene, ", ".join(scenes)))
    return scenes[scene]


def step_duration(step, pace=1.0):
    if step.get("style") == "instant":
        return 0.0
    if step.get("style") == "mark":
        return (MARK_TIME + MARK_HOLD) * pace
    if step.get("style") == "inlay_only":
        return INLAY_STEP_TIME * pace
    if step.get("fast") and step.get("style") == "expr_build":
        return INSTRUCTION_STEP_TIME * pace
    if step.get("fast"):
        return (FAST_HIGHLIGHT_TIME + FAST_STEP_TIME) * pace
    return (HIGHLIGHT_TIME + STEP_TIME) * pace


def pause_before(event):
    return TITLE_SWAP_TIME + PAUSE_BEFORE + (INTRO_TIME if event.get("intro") else 0)


def splittable(event):
    """Whether the runtime can split an event between chunks. Must match DecompilationScene._splittable."""
    return event["type"] == "stage" and bool(event.get("changed"))


def duration(event, fps):
    """An estimate of the video duration of an event, in seconds."""
    kind = event["type"]
    if kind == "init":
        return TITLE_SWAP_TIME + 0.5 + PAUSE_AFTER + (INTRO_TIME if event.get("intro") else 0)
    steps = [s for s in event["steps"] if s.get("style") != "instant"]
    if kind == "phase":
        return PHASE_TIME / 2 + PHASE_TIME * len(steps)
    if not event.get("changed"):
        return TITLE_SWAP_TIME + max(FLICK_HOLD, 1 / fps)
    return pause_before(event) + PAUSE_AFTER + sum(step_duration(s, event.get("pace", 1.0)) for s in steps)


def units(events, fps):
    """The units chunks are made of, as ((event, step), cost, video duration): whole events, or single steps of long
    stages. The cost estimates rendering time, which is dominated by building mobjects about once per step and once
    per event."""
    res = []
    for i, event in enumerate(events):
        steps = event.get("steps", [])
        if splittable(event) and len(steps) > 1:
            for k, step in enumerate(steps):
                video = step_duration(step, event.get("pace", 1.0))
                if k == 0:
                    video += pause_before(event)
                if k == len(steps) - 1:
                    video += PAUSE_AFTER
                cost = video + (0.5 if step.get("style") != "instant" else 0.0) + (0.3 if k == 0 else 0.0)
                if k > 0 and steps[k - 1].get("style") == "mark":
                    # Never split right after a mark step, its highlights only last until the next step
                    (start, c, v) = res[-1]
                    res[-1] = (start, c + cost, v + video)
                    continue
                res.append(((i, k), cost, video))
        else:
            busy = sum(1 for s in steps if s.get("style") != "instant")
            res.append(((i, 0), duration(event, fps) + 0.5 * busy + 0.3, duration(event, fps)))
    return res


def split(events, chunks, fps):
    """Splits the scene into at most `chunks` ranges [(event, step), (event, step)) of about the same cost.
    Returns [(first, end, cost, video duration)]."""
    parts = units(events, fps)
    target = sum(p[1] for p in parts) / chunks
    bounds, totals, acc, video = [(0, 0)], [], 0.0, 0.0
    for start, cost, seconds in parts:
        if acc >= target and len(bounds) < chunks:
            bounds.append(start)
            totals.append((acc, video))
            acc, video = 0.0, 0.0
        acc += cost
        video += seconds
    bounds.append((len(events), 0))
    totals.append((acc, video))
    return [(a, b, c, v) for a, b, (c, v) in zip(bounds, bounds[1:], totals) if b > a]


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("file", help="the Python file written by the manim export")
    ap.add_argument("scene", help="the scene to render, e.g. MyClass_myMethod")
    ap.add_argument("out", help="the video to write")
    ap.add_argument("--chunks", type=int, default=None, help="the number of chunks (default: 3 per job)")
    ap.add_argument("--jobs", type=int, default=os.cpu_count(), help="the number of chunks rendered at once")
    ap.add_argument("--quality", default="l", choices=sorted(FPS), help="manim's quality flag (l: 480p15, h: 1080p60)")
    ap.add_argument("--renderer", default="cairo", help="manim's renderer (cairo is faster for this runtime)")
    ap.add_argument("--manim", default=shutil.which("manim") or "manim", help="the manim executable")
    ap.add_argument("--progress-dir", default=None, help="a directory for progress files")
    args = ap.parse_args()
    if shutil.which("ffmpeg") is None:
        sys.exit("ffmpeg is required to join the chunks")

    fps = FPS[args.quality]
    events = load_scene(args.file, args.scene)["events"]
    ranges = split(events, args.chunks or 3 * args.jobs, fps)
    total = sum(duration(e, fps) for e in events)
    file = os.path.abspath(args.file)
    out = os.path.abspath(args.out)
    work_dir = os.path.splitext(out)[0] + "-chunks"
    shutil.rmtree(work_dir, ignore_errors=True)
    os.makedirs(work_dir)
    if os.path.exists(out):
        os.remove(out)

    start = time.time()
    progress = os.path.abspath(args.progress_dir) if args.progress_dir else None
    if progress:
        shutil.rmtree(progress, ignore_errors=True)
        os.makedirs(progress)
        with open(os.path.join(progress, "plan.json"), "w") as f:
            # chunk_totals: the estimated video duration of each chunk. Each chunk reports a more precise total (which
            # includes the compacting and zooming of tall steps) once it starts.
            json.dump({"scene": args.scene, "label": args.scene.split("_", 1)[-1], "total": total, "start": int(start),
                       "final": out, "chunks": len(ranges), "jobs": args.jobs,
                       "chunk_totals": [r[3] for r in ranges]}, f)
    print(f"{len(events)} events, ~{total:.0f}s of video, {len(ranges)} chunks on {args.jobs} jobs", flush=True)

    def run(index, first, end, _cost, _video):
        env = dict(os.environ, VF_MANIM_EVENTS="%d.%d:%d.%d" % (first + end), VF_MANIM_CHUNK=str(index))
        if progress:
            env["VF_MANIM_PROGRESS"] = progress
        media = os.path.join(work_dir, f"media-{index:02d}")
        log = os.path.join(work_dir, f"chunk-{index:02d}.log")
        cmd = [args.manim, "render", f"-q{args.quality}", f"--renderer={args.renderer}", "--media_dir", media,
               "--progress_bar", "none", "-o", f"chunk-{index:02d}", file, args.scene]
        t = time.time()
        with open(log, "w") as lf:
            code = subprocess.call(cmd, env=env, stdout=lf, stderr=subprocess.STDOUT, cwd=os.path.dirname(file))
        videos = []
        for root, _, files in os.walk(media):
            if "partial_movie_files" not in root:
                videos += [os.path.join(root, f) for f in files if f == f"chunk-{index:02d}.mp4"]
        return index, code, time.time() - t, videos[0] if videos else None, log

    results = {}
    # Longest chunks first, so that the last running chunks are short ones
    order = sorted(range(len(ranges)), key=lambda i: -ranges[i][2])
    with cf.ThreadPoolExecutor(args.jobs) as pool:
        futures = [pool.submit(run, i, *ranges[i]) for i in order]
        for fut in cf.as_completed(futures):
            index, code, secs, video, log = fut.result()
            results[index] = (code, video, log)
            (a, sa), (b, sb), _, _ = ranges[index]
            print(f"chunk {index:2d} from {a}.{sa} to {b}.{sb}: exit {code} in {secs:.0f}s", flush=True)

    failed = [i for i, (code, video, _) in results.items() if code != 0 or video is None]
    if failed:
        for i in sorted(failed):
            print(f"chunk {i} failed, see {results[i][2]}", file=sys.stderr)
        sys.exit(1)

    listing = os.path.join(work_dir, "concat.txt")
    with open(listing, "w") as f:
        for i in sorted(results):
            f.write(f"file '{results[i][1]}'\n")
    subprocess.check_call(["ffmpeg", "-loglevel", "error", "-y", "-f", "concat", "-safe", "0", "-i", listing,
                           "-c", "copy", out])
    print(f"done in {time.time() - start:.0f}s: {out}", flush=True)


if __name__ == "__main__":
    main()
