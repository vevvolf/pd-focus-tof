#!/usr/bin/env python3
"""Compare direct and accumulated ROI depth on a PD Focus recording."""

import argparse
import math
from collections import Counter, deque
from pathlib import Path
from statistics import median
from struct import Struct


HEADER = Struct("<4s4i")
TIMESTAMP = Struct("<q")


def read_roi(path, roi_size, center_x, center_y):
    data = path.read_bytes()
    if len(data) < HEADER.size:
        raise ValueError("Incomplete TOF1 header")
    magic, width, height, mode, count = HEADER.unpack_from(data)
    frame_size = TIMESTAMP.size + 2 * width * height
    if magic != b"TOF1" or count <= 0:
        raise ValueError("Invalid capture header")
    if (width, height) != (240, 180):
        raise ValueError("ROI analysis requires a 240×180 depth map")
    if len(data) != HEADER.size + count * frame_size:
        raise ValueError("Capture size does not match frame count")
    width, height = {10: (80, 60), 11: (48, 36)}.get(mode, (width, height))
    if min(width, height) < roi_size:
        raise ValueError("ROI size exceeds the logical depth map")

    roi_row = Struct(f"<{roi_size}H")
    # Convert the portrait reticle position back into coordinates in the sensor frame.
    raw_x = math.floor(center_y * (width - 1) + 0.5)
    raw_y = height - 1 - math.floor(center_x * (height - 1) + 0.5)
    left = max(0, min(raw_x - roi_size // 2, width - roi_size))
    top = max(0, min(raw_y - roi_size // 2, height - roi_size))
    frames = []
    for index in range(count):
        start = HEADER.size + index * frame_size
        timestamp, = TIMESTAMP.unpack_from(data, start)
        words = []
        for y in range(top, top + roi_size):
            row_start = start + TIMESTAMP.size + 2 * (y * width + left)
            words.extend(roi_row.unpack_from(data, row_start))
        frames.append((timestamp, words))
    if any(a[0] >= b[0] for a, b in zip(frames, frames[1:])):
        raise ValueError("Non-increasing frame timestamps")
    return mode, frames


def estimate_cluster(history, cluster_span_mm, min_frames, max_age_ns):
    samples = sorted((depth, timestamp) for timestamp, depths in history for depth in depths)
    best = None
    counts = Counter()
    last = 0
    for first, (near_mm, first_timestamp) in enumerate(samples):
        while last < len(samples) and samples[last][0] - near_mm <= cluster_span_mm:
            counts[samples[last][1]] += 1
            last += 1
        size = last - first
        if size >= 4 and len(counts) >= min_frames:
            newest = max(counts)
            score = size, newest
            if history[-1][0] - newest <= max_age_ns and (best is None or score > best[0]):
                middle = (samples[(first + last - 1) // 2][0] + samples[(first + last) // 2][0]) / 2
                best = score, middle
        counts[first_timestamp] -= 1
        if counts[first_timestamp] == 0:
            del counts[first_timestamp]
    return None if best is None else best[1]


def results(values, target, tolerance):
    present = [value for value in values if value is not None]
    accurate = [value for value in present if abs(value - target) <= tolerance]
    coverage = f"{len(accurate)}/{len(values)} on target, {len(present) - len(accurate)} outside"
    if not present:
        return coverage
    middle = median(present)
    errors = sorted(abs(value - target) for value in present)
    p95 = errors[math.ceil(0.95 * len(errors)) - 1]
    jitter = median(abs(value - middle) for value in present)
    return f"{coverage}, median {middle:g} mm, P95 error {p95:g} mm, MAD {jitter:g} mm"


def analyze(frames, target, tolerance, depth_hint):
    direct_hits, packed_hits = [], []
    per_frame, clustered, accumulated = [], [], []
    history = deque(maxlen=3)
    hinted_direct, hinted_accumulated = [], []
    hinted_history = deque(maxlen=3)
    for timestamp, words in frames:
        plausible = [(word, word & 0x1FFF) for word in words if 60 <= (word & 0x1FFF) <= 7200]
        legacy = [depth for word, depth in plausible if word <= 32000]
        packed_only = [depth for word, depth in plausible if word > 32000]
        direct_hits.append(sum(abs(depth - target) <= tolerance for depth in legacy))
        packed_hits.append(sum(abs(depth - target) <= tolerance for depth in packed_only))
        per_frame.append(median(legacy) if legacy else None)
        clustered.append(estimate_cluster([(timestamp, legacy)], 150, 1, 0))
        history.append((timestamp, legacy))
        accumulated.append(estimate_cluster(history, 150, 2, 300_000_000))
        if depth_hint is not None:
            near_hint = [depth for depth in legacy if abs(depth - depth_hint) <= 150]
            hinted_direct.append(estimate_cluster([(timestamp, near_hint)], 150, 1, 0))
            hinted_history.append((timestamp, near_hint))
            hinted_accumulated.append(estimate_cluster(hinted_history, 150, 2, 300_000_000))

    intervals_ms = [(b[0] - a[0]) / 1e6 for a, b in zip(frames, frames[1:])]
    if intervals_ms:
        print(f"Median frame interval: {median(intervals_ms):.1f} ms")
    print(f"Direct ROI returns near target: {sum(count > 0 for count in direct_hits)}/{len(frames)} frames, "
          f"{median(direct_hits):g} points/frame median")
    print(f"Additional packed returns near target: {sum(count > 0 for count in packed_hits)}/{len(frames)} frames")
    for label, values in [("Direct median", per_frame), ("Single-frame cluster", clustered),
                          ("Cluster over 3 frames", accumulated)]:
        print(f"{label}: {results(values, target, tolerance)}")
    if depth_hint is not None:
        print(f"Depth hint: {depth_hint:g} mm ±150 mm")
        print(f"Single-frame cluster with hint: {results(hinted_direct, target, tolerance)}")
        print(f"Cluster over 3 frames with hint: {results(hinted_accumulated, target, tolerance)}")
        carry_over = [direct if direct is not None else recent
                      for direct, recent in zip(hinted_direct, hinted_accumulated)]
        print(f"Single frame with hint and brief carry-over: {results(carry_over, target, tolerance)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument("distance_m", type=float)
    parser.add_argument("--tolerance-mm", type=int, default=150)
    parser.add_argument("--roi", type=int, default=9)
    parser.add_argument("--center", type=float, nargs=2, default=(0.5, 0.5), metavar=("X", "Y"))
    parser.add_argument("--depth-hint-m", type=float, help="Depth from a prior target observation")
    args = parser.parse_args()
    if args.roi <= 0 or args.roi % 2 == 0 or args.tolerance_mm <= 0 or args.distance_m <= 0:
        parser.error("Use a positive odd ROI size, distance, and tolerance")
    if not all(0 <= coordinate <= 1 for coordinate in args.center):
        parser.error("ROI center coordinates must be in [0, 1]")
    if args.depth_hint_m is not None and not 0.06 <= args.depth_hint_m <= 7.2:
        parser.error("Depth hint must be within 0.06–7.2 m")
    try:
        mode, frames = read_roi(args.capture, args.roi, *args.center)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    print(f"Mode {mode}, {len(frames)} frames, ROI {args.roi}×{args.roi} at {args.center[0]:g}/{args.center[1]:g}, "
          f"target {args.distance_m:g} m ±{args.tolerance_mm} mm")
    depth_hint = args.depth_hint_m * 1000 if args.depth_hint_m is not None else None
    analyze(frames, args.distance_m * 1000, args.tolerance_mm, depth_hint)


if __name__ == "__main__":
    main()
