#!/usr/bin/env node
// Measures latency and jitter of the serial line-control socket
// (docs/serial-line-control.md). Run inside PRoot with the runtime's Node:
//
//   node measure-serial-line-control.mjs /opt/tx5dr-data/runtime/sockets/serial-ttyUSB0-ctl.sock
//   node measure-serial-line-control.mjs <socket> --toggle --line rts --count 500
//   node measure-serial-line-control.mjs <socket> --toggle --cw --wpm 25 --line dtr
//
// Without --toggle only `get` requests are sent: the lines are not touched,
// which measures the socket/thread round trip but not the USB control transfer.
// --toggle drives a real line. Connect the radio to a dummy load, or leave the
// keying interface disconnected, before using it: it keys the transmitter.
import net from 'node:net';

const args = process.argv.slice(2);
const socketPath = args.find((arg) => !arg.startsWith('--'));
const option = (name, fallback) => {
  const index = args.indexOf(`--${name}`);
  return index >= 0 && args[index + 1] && !args[index + 1].startsWith('--') ? args[index + 1] : fallback;
};
const flag = (name) => args.includes(`--${name}`);

if (!socketPath) {
  console.error('usage: measure-serial-line-control.mjs <control-socket> [--toggle] [--line rts|dtr] [--count N] [--cw --wpm N --chars N]');
  process.exit(2);
}

const line = option('line', 'rts');
const count = Number(option('count', '300'));
const toggle = flag('toggle');
const cw = flag('cw');
const wpm = Number(option('wpm', '25'));
const chars = Number(option('chars', '20'));

const socket = net.createConnection(socketPath);
socket.setNoDelay(true);
socket.setEncoding('utf8');
let buffer = '';
let nextId = 1;
const pending = new Map();
socket.on('data', (chunk) => {
  buffer += chunk;
  let newline;
  while ((newline = buffer.indexOf('\n')) >= 0) {
    const response = JSON.parse(buffer.slice(0, newline));
    buffer = buffer.slice(newline + 1);
    const resolve = pending.get(response.id);
    pending.delete(response.id);
    resolve?.(response);
  }
});
socket.on('error', (error) => { console.error(error.message); process.exit(1); });

function request(body) {
  const id = nextId++;
  const started = process.hrtime.bigint();
  return new Promise((resolve, reject) => {
    pending.set(id, (response) => {
      const ms = Number(process.hrtime.bigint() - started) / 1e6;
      if (!response.ok) reject(new Error(`${response.code}: ${response.error}`));
      else resolve({ response, ms });
    });
    socket.write(`${JSON.stringify({ id, ...body })}\n`);
  });
}

function summarize(label, values) {
  const sorted = [...values].sort((a, b) => a - b);
  const pick = (p) => sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1))];
  const mean = sorted.reduce((sum, value) => sum + value, 0) / sorted.length;
  const stdev = Math.sqrt(sorted.reduce((sum, value) => sum + (value - mean) ** 2, 0) / sorted.length);
  console.log(`${label}: n=${sorted.length} p50=${pick(0.5).toFixed(2)}ms p95=${pick(0.95).toFixed(2)}ms `
    + `p99=${pick(0.99).toFixed(2)}ms max=${sorted.at(-1).toFixed(2)}ms mean=${mean.toFixed(2)}ms stdev=${stdev.toFixed(2)}ms`);
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

await new Promise((resolve) => socket.once('connect', resolve));
const hello = await request({ op: 'hello' });
console.log(`connected: protocol=${hello.response.protocol} path=${hello.response.path} hello=${hello.ms.toFixed(2)}ms`);

try {
  if (!cw) {
    const samples = [];
    for (let i = 0; i < count; i += 1) {
      const body = toggle ? { op: 'set', [line]: i % 2 === 0 } : { op: 'get' };
      samples.push((await request(body)).ms);
      await sleep(5);
    }
    summarize(toggle ? `set ${line} round trip` : 'get round trip', samples);
  } else {
    if (!toggle) throw new Error('--cw keys a line and needs --toggle');
    // PARIS timing, the same element schedule the Host serial keyer follows:
    // wait for each edge's acknowledgement, then sleep until the next boundary.
    const unitMs = 1200 / wpm;
    const element = [[true, 1], [false, 1], [true, 3], [false, 1]];
    const schedule = [];
    for (let c = 0; c < chars; c += 1) schedule.push(...element, [false, 2]);
    const roundTrips = [];
    const lateness = [];
    let nextBoundary = performance.now();
    for (const [keyDown, units] of schedule) {
      const edgeAt = performance.now();
      lateness.push(edgeAt - nextBoundary);
      roundTrips.push((await request({ op: 'set', [line]: keyDown })).ms);
      nextBoundary += units * unitMs;
      const wait = nextBoundary - performance.now();
      if (wait > 0) await sleep(wait);
    }
    await request({ op: 'set', [line]: false });
    console.log(`cw: wpm=${wpm} unit=${unitMs.toFixed(1)}ms edges=${schedule.length}`);
    summarize('edge round trip', roundTrips);
    summarize('edge start lateness vs schedule', lateness);
    console.log('Usable when p99 round trip plus lateness stays well under one unit (dit).');
  }
} finally {
  if (toggle) await request({ op: 'set', [line]: false }).catch(() => undefined);
  socket.end();
}
