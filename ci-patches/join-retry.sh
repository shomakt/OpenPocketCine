#!/usr/bin/env bash
# A camera whose Wi-Fi radio is still waking answers the station join with `01 01`; the policy
# rejected that at once. Treat any two-byte `01 xx` as "not yet" and allow five attempts.
set -euo pipefail
f=../OpenCine/Sources/OpenCineDJI/MulticamCommands.swift
sed -i 's/public static let maximumAttempts = 3/public static let maximumAttempts = 5/' "$f"
sed -i 's/if reply == \[1, 0xff\], attempt < maximumAttempts { return .retry }/if reply.count == 2, reply[0] == 1, attempt < maximumAttempts { return .retry }/' "$f"
grep -n 'maximumAttempts = 5' "$f"
grep -n 'reply.count == 2, reply\[0\] == 1' "$f"
