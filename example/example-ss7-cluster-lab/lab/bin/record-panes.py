#!/usr/bin/env python3
"""Record a tmux session's panes in real time (text + colours), for render-video.py.

usage: record-panes.py <tmux-session> <out.jsonl> <stop-file> [interval-seconds]

Every interval: `tmux capture-pane -p -e` of each pane (what the terminal shows, with SGR
colours), plus the current phase banner from <out dir>/phase.txt. One JSON line per frame
with a wall-clock timestamp, so the video is a faithful real-time record of the run.
"""
import json
import os
import subprocess
import sys
import time


def panes(session):
    out = subprocess.run(["tmux", "list-panes", "-t", session, "-F",
                          "#{pane_id}\t#{pane_title}\t#{pane_left}\t#{pane_top}\t#{pane_width}\t#{pane_height}"],
                         capture_output=True, text=True, check=True).stdout
    result = []
    for line in out.splitlines():
        pid, title, left, top, width, height = line.split("\t")
        result.append({"id": pid, "title": title, "left": int(left), "top": int(top),
                       "width": int(width), "height": int(height)})
    return result


def capture(pane_id):
    return subprocess.run(["tmux", "capture-pane", "-p", "-e", "-t", pane_id],
                          capture_output=True, text=True).stdout


def main():
    session, out_path, stop_file = sys.argv[1:4]
    interval = float(sys.argv[4]) if len(sys.argv) > 4 else 0.5
    phase_file = os.path.join(os.path.dirname(out_path), "phase.txt")
    with open(out_path, "w") as out:
        next_tick = time.time()
        while not os.path.exists(stop_file):
            now = time.time()
            try:
                layout = panes(session)
            except subprocess.CalledProcessError:
                break
            try:
                phase = open(phase_file).read().strip()
            except OSError:
                phase = ""
            frame = {"t": now, "phase": phase,
                     "panes": [dict(p, text=capture(p["id"])) for p in layout]}
            out.write(json.dumps(frame) + "\n")
            out.flush()
            next_tick += interval
            time.sleep(max(0.0, next_tick - time.time()))


if __name__ == "__main__":
    main()
