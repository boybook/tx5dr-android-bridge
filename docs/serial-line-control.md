# Serial Line Control (DTR/RTS)

TX-5DR reaches an Android USB serial adapter through a Linux PTY inside PRoot.
Linux PTYs implement no modem-control ioctls (`TIOCMSET`, `TIOCMBIS`, … return
`ENOTTY`), so DTR/RTS changes cannot travel through the PTY. The Android app
therefore serves a second Unix socket per port that drives DTR/RTS directly on
the USB serial driver. TX-5DR uses it for DTR/RTS PTT, serial CW keying and the
initial line levels Hamlib would normally set when it opens a port.

The PTY data path (`tx5dr-android-serial-pty`, `serial-ttyUSB<n>.sock`) is
unchanged and carries only bytes and termios (baud, data bits, stop bits,
parity). Line control does not pass through the PTY helper, so it needs no
rootfs update and is not queued behind CAT data writes.

## Discovery

`android-serial-devices.json` (`TX5DR_ANDROID_SERIAL_DEVICES_FILE`) lists each
port. A port that supports line control carries:

```json
{
  "path": "/opt/tx5dr-data/android-dev/ttyUSB0",
  "lineControl": {
    "protocol": 1,
    "socket": "/opt/tx5dr-data/runtime/sockets/serial-ttyUSB0-ctl.sock"
  }
}
```

An entry without `lineControl` comes from an APK that predates this channel;
TX-5DR reports line-controlled features as unsupported instead of silently
switching to another PTT method. The socket exists only while the Android USB
serial session for that port is running.

## Protocol 1

Stream socket, UTF-8, one JSON object per line (`\n`), at most 1024 bytes per
line. Every request gets exactly one response, in request order. `id` is an
integer chosen by the client and echoed back.

| Request | Meaning |
| --- | --- |
| `{"id":1,"op":"hello"}` | Version handshake. |
| `{"id":2,"op":"get"}` | Last commanded levels. |
| `{"id":3,"op":"set","dtr":true}` | Drive DTR; RTS unchanged. |
| `{"id":4,"op":"set","dtr":false,"rts":true}` | Drive both lines. |

Successful response:

```json
{"id":3,"ok":true,"dtr":true,"rts":null}
```

`hello` additionally returns `"protocol":1` and `"path"`. `dtr`/`rts` are the
last commanded levels; `null` means not commanded since the USB session opened,
or unknown after a failed write. The response to `set` is written only after
the USB driver call returned, so `ok:true` confirms the control transfer
completed. Failure:

```json
{"id":3,"ok":false,"code":"driver-error","error":"..."}
```

Codes: `invalid-request`, `unsupported-op`, `driver-error`. A request line over
1024 bytes closes the connection.

## Ownership and release

- Writes from all clients of a port are serialized; omitted lines keep their
  level, so a PTT client and a CW client may drive different lines.
- When the last control client disconnects, every line that was commanded high
  or whose last write failed is driven low, like a Linux tty closed with
  `HUPCL`. Lines never driven through this channel are left alone. A crashed or stuck
  TX-5DR therefore cannot leave PTT or a CW key asserted. The same release runs
  before the USB session closes the port, because closing a USB serial port does
  not drop DTR/RTS by itself. A client that times
  out waiting for a response should close the socket for the same reason.
- At most 8 control clients per port are accepted.
- Stopping the USB serial session or unplugging the adapter closes all control
  clients.

## Diagnostics

The periodic `USB serial stats` log line includes `lineControlWrites` and
`serialLineControl.p50/p95/p99/max` — the time spent in the USB driver for each
`set`. Inside PRoot the socket can be exercised manually:

```bash
printf '{"id":1,"op":"hello"}\n{"id":2,"op":"set","rts":true}\n{"id":3,"op":"set","rts":false}\n' \
  | socat - UNIX-CONNECT:/opt/tx5dr-data/runtime/sockets/serial-ttyUSB0-ctl.sock
```

`tools/measure-serial-line-control.mjs` measures round-trip latency and jitter
with the runtime's Node inside PRoot. Without `--toggle` it sends only `get`
(no line changes); `--toggle` and `--cw --wpm N` drive a real line and key the
transmitter, so use a dummy load or a disconnected keying interface. For CW the
p99 edge round trip plus schedule lateness should stay well below one dit
(60 ms at 20 WPM, 40 ms at 30 WPM).
