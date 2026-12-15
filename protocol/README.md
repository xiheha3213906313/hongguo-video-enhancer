# Remote video protocol v1

The phone initiates two TLS connections to the same server port. It verifies the SHA-256 fingerprint of the leaf DER certificate. All wire integers are unsigned, big-endian. TCP boundaries are independent of message boundaries.

## Pairing and session

- The control connection opens with the bytes `48 47 53 52 01 01` followed by the 32-byte pairing secret. The server returns a random 16-byte ticket.
- The media connection opens with `48 47 53 52 01 02` followed by the ticket. A ticket is single-use and must be claimed within 10 seconds. Closing either connection ends the generation.
- A new generation has a new ticket and new codec configurations. Session IDs are implicit in their distinct, authenticated connections. Recognition of late decoder output also uses a per-generation texture and callback.
- The phone sends START. The server initializes the requested model and return encoder, then sends READY. Each sender sends CONFIG followed by a keyframe before any dependent frames.

## Media messages

Each message has a four-byte size including its one-byte message type. FRAME is limited to 4 MiB, and the other messages to 64 KiB including the type.

| Type | ID | Payload |
| --- | --- | --- |
| START | 1 | Eight u32 values: codec, requested model, input width, input height, return width, return height, source fps, return bitrate in bits per second |
| CONFIG | 2 | Annex B parameter sets, SPS/PPS for AVC or VPS/SPS/PPS for HEVC |
| FRAME | 3 | u64 sequence, u64 source PTS in microseconds, u64 Android capture time in monotonic nanoseconds, byte keyframe flag, byte actual model, then one Annex B video access unit |
| READY | 4 | Empty |
| ERROR | 5 | Short UTF-8 diagnostic |

Codec IDs are 1 for AVC and 2 for HEVC. Widths and heights must be even, with 10–30 fps and a return bitrate of 1–64 Mbps. The upload has a 2048-pixel long-edge limit and a 1920 × 1080 pixel budget. The return stream has a 4096-pixel long-edge limit and a 3840 × 2160 pixel budget. Send each CONFIG once, after START and before the first video access unit for that direction. The client will accept return CONFIG only after READY.

| Model ID | Processing path |
| --- | --- |
| 1 | RTX VSR Mode 16, Mac |
| 2 | Apple VideoToolbox low-latency super resolution, Mac |
| 3 | Passthrough on Mac or Python with explicit `--diagnostic` (CPU codecs) |
| 4 | Automatic selection in START on Mac |
| 5 | NVIDIA RTX VSR Medium, Mode 2, Mac MLX or RTX SDK |
| 6 | NVIDIA RTX VSR High, Mode 3, Mac MLX or RTX SDK |
| 7 | NVIDIA RTX VSR Ultra, Mode 4, Mac MLX or RTX SDK |

Uploaded frames use model 0. When the phone requests a specific model, the returned model ID must match. Automatic selection can report the actual model used.

Only the phone interprets capture time for latency and discard decisions. The source PTS is passed through and its clock domain depends on the original playback route. Overflow or a format reset reconnects with fresh codec parameters and keyframes. Apply overload shedding to decoded images before inference. Preserve compressed reference frames until a new keyframe resets the stream.

Android limits the outstanding work to four pictures from submission to the upload encoder until the return decoder accepts the compressed data. When all four slots are occupied, it skips new captures before encoding and continues local playback. This also limits the burst while the phone creates the return decoder. Later sequence numbers retire earlier pictures skipped by the server. The phone discards decoded pictures older than 100 ms.

## Local verification

Run `python3 tools/verify.py server` in the repository root with JDK 17, OpenSSL, PyAV 17.0.1 and NumPy. This compiles the same Java TLS, wire, stream sizing and frame tracking code used by Android. It checks certificate and secret rejection, then connects to a loopback Python diagnostic server using short-lived test credentials. Four synthetic frames per codec are returned and decoded. The test checks metadata, picture dimensions and luma. No GPU or personal pairing credentials are used.

Run `python3 tools/verify.py wire` for Swift wire-format tests. Use `python3 tools/verify.py device-server` with one Android test device for the Android TLS implementation, the Python diagnostic server and MediaCodec playback. It installs the debug build and its test package, uses a temporary ADB reverse mapping and buffers the sample before playback. Use a physical device to measure latency, model quality and fallback on disconnect.
