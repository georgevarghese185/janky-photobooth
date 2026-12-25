#!/bin/bash
# Assemble a self-contained sample site. Never copy the Drive adapter or host configuration.
set -eu
cd "$(dirname "$0")/.."
out=${1:-dist}
mkdir -p "$out/samples"
cp public/{index.html,app.js,styles.css} "$out/"
cp demo/data.js "$out/data.js"
sample() {
  local dest="$out/samples/$1.jpg"
  curl -fsSL --retry 3 "https://images.unsplash.com/photo-$2?w=$3&h=$4&fit=crop&fm=jpg&q=90${5:-}" -o "$dest"
}
sample 1 1519741497674-611481863552 4032 2268
sample 2 1465495976277-4387d4b0b4c6 2268 4032
sample 3 1510076857177-7470076d4098 4032 2268
sample 4 1511285560929-80b456fea0bc 4032 2268 "&border=60,F9F3E9"
sample 5 1511795409834-ef04bbd61622 4032 2268
sample 6 1523438885200-e635ba2c371e 4032 2268
sample 7 1515934751635-c81c6bc9a2d8 4032 2268
