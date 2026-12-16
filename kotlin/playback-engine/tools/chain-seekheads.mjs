// Makes a test file with the layout Media3 cannot seek (specs/playback-contract.md): the first
// SeekHead names a second one, appended at the end of the segment, and only that one names the Cues.
//
//   ffmpeg -f lavfi -i testsrc2=... -write_crc32 0 plain.mkv
//   node tools/chain-seekheads.mjs plain.mkv chained.mkv
import { readFileSync, writeFileSync } from "node:fs";

const [source, target] = process.argv.slice(2);
if (!source || !target) throw new Error("usage: chain-seekheads.mjs <in.mkv> <out.mkv>");
const file = readFileSync(source);

const SEGMENT = 0x18538067, SEEK_HEAD = 0x114d9b74, SEEK = 0x4dbb, SEEK_ID = 0x53ab, SEEK_POSITION = 0x53ac, CUES = 0x1c53bb6b;

function vint(at, keepMarker) {
  const length = Math.clz32(file[at]) - 23;
  let value = keepMarker ? file[at] : file[at] & (0xff >> length);
  for (let i = 1; i < length; i++) value = value * 256 + file[at + i];
  return { value, length };
}
function element(at) {
  const id = vint(at, true), size = vint(at + id.length, false);
  const data = at + id.length + size.length;
  return { id: id.value, at, sizeAt: at + id.length, sizeLength: size.length, data, size: size.value, end: data + size.value };
}
function* children(from, to) {
  for (let at = from; at < to; ) {
    const next = element(at);
    yield next;
    at = next.end;
  }
}
const number = (from, to) => [...file.subarray(from, to)].reduce((sum, byte) => sum * 256 + byte, 0);

const segment = element(element(0).end);
if (segment.id !== SEGMENT || segment.end !== file.length) throw new Error("expected one segment of known size, to the end");
const head = [...children(segment.data, segment.end)].find((child) => child.id === SEEK_HEAD);
let entry;
for (const seek of children(head.data, head.end)) {
  if (seek.id !== SEEK) continue;
  const fields = [...children(seek.data, seek.end)];
  const id = fields.find((field) => field.id === SEEK_ID);
  const position = fields.find((field) => field.id === SEEK_POSITION);
  if (number(id.data, id.end) === CUES) entry = { id, position };
}
if (!entry) throw new Error("the first SeekHead does not name Cues");

const bytes = (value, length) => Array.from({ length }, (_, i) => Math.floor(value / 256 ** (length - 1 - i)) % 256);
const cuesAt = number(entry.position.data, entry.position.end);
const secondAt = file.length - segment.data;
if (secondAt >= 256 ** entry.position.size) throw new Error("the position does not fit the first SeekHead's field");
const field = (id, data) => [...id, 0x80 | data.length, ...data];
const seek = field([0x4d, 0xbb], [...field([0x53, 0xab], bytes(CUES, 4)), ...field([0x53, 0xac], bytes(cuesAt, 8))]);
const second = Buffer.from(field(bytes(SEEK_HEAD, 4), seek));

const out = Buffer.concat([file, second]);
out.set(bytes(SEEK_HEAD, 4), entry.id.data);
out.set(bytes(secondAt, entry.position.size), entry.position.data);
// The segment is longer by the second SeekHead; its size keeps its width.
const size = bytes(segment.size + second.length, segment.sizeLength);
size[0] |= 0x80 >> (segment.sizeLength - 1);
out.set(size, segment.sizeAt);
writeFileSync(target, out);
