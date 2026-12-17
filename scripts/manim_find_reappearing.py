#!/usr/bin/env python3
"""Finds nodes that disappear and reappear within a stage of Vineflower manim exports.

Usage:
    manim_find_reappearing.py <export.py or directory>... [--examples N]

A node that is removed by one step of a stage and comes back in a later step (itself, or as a copy) looks like it
vanished and reappeared out of nowhere. It usually means that the stage keeps it somewhere outside of the statement tree
in the meantime, which should be shown as the memory of its substeps (see docs/manim-export.md). Nodes shown in the
memory panel count as present. Directories are searched recursively for exported .py files.

Prints the number of such cases per stage, with examples (file, scene, event, step it disappears at, step it comes
back at, nodes, step label).
"""
import argparse
import collections
import json
import os
import sys

DATA_START = "DATA = json.loads(r'''"


def exports(paths):
    for path in paths:
        if os.path.isdir(path):
            for root, _, files in os.walk(path):
                for name in sorted(files):
                    if name.endswith(".py"):
                        yield os.path.join(root, name)
        else:
            yield path


def load(path):
    s = open(path, encoding="utf-8").read()
    if DATA_START not in s:
        return {}
    i = s.index(DATA_START) + len(DATA_START)
    return json.loads(s[i:s.index("''')", i)])["scenes"]


def check_scene(path, name, scene, stats, examples):
    lines, frames, lineage = scene["lines"], scene["frames"], scene.get("lineage", {})
    memory = scene.get("memory", {})

    def owners(frame):
        res = set()
        for line in frames[frame] + memory.get(str(frame), {}).get("lines", []):
            # Memory rows come and go with what they hold, only what they hold counts
            res.update(t[2] for t in lines[line][0] if not t[2].startswith("mem/"))
            res.update(t[3] for t in lines[line][1] if not t[3].startswith("mem/"))
        return res

    for index, event in enumerate(scene["events"]):
        steps = [s for s in event.get("steps", []) if s["style"] != "instant"]
        if len(steps) < 2:
            continue
        sequence = [steps[0]["from"]] + [s["to"] for s in steps]
        present = [owners(f) for f in sequence]
        for k in range(1, len(sequence) - 1):
            gone = present[k - 1] - present[k]
            for j in range(k + 1, len(sequence)):
                if not gone:
                    break
                # A new node copied from a node that is gone (its nearest ancestor shown before)
                sources = set()
                for node in present[j] - present[j - 1]:
                    for ancestor in lineage.get(node, []):
                        if any(ancestor in present[x] for x in range(j)):
                            if ancestor in gone and ancestor not in present[j - 1]:
                                sources.add(ancestor)
                            break
                back = {o for o in gone if o in present[j]} | sources
                if back:
                    stats[event["name"]] += 1
                    examples[event["name"]].append((path, name, index, k, j, sorted(back)[:4], steps[k - 1].get("label")))
                    gone -= back


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("paths", nargs="+", help="exported .py files, or directories containing them")
    ap.add_argument("--examples", type=int, default=2, help="the number of examples shown per stage")
    args = ap.parse_args()

    stats, examples, scenes = collections.Counter(), collections.defaultdict(list), 0
    for path in exports(args.paths):
        for name, scene in load(path).items():
            scenes += 1
            check_scene(path, name, scene, stats, examples)
    print(f"{scenes} scenes, {sum(stats.values())} nodes that disappear and reappear")
    for stage, count in stats.most_common():
        print(f"{count:6d} {stage}")
        for example in examples[stage][:args.examples]:
            print("         %s %s event %d: gone at step %d, back at step %d: %s (%s)" % example)
    sys.exit(1 if stats else 0)


if __name__ == "__main__":
    main()
