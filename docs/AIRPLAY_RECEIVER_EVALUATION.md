# AirPlay receiver evaluation

Target TV: Android 14, HiSilicon Hi3751V553, Mali-450 MP, approximately 1 GB RAM.

## Current receiver

Package observed on the TV: `io.github.jqssun.airplay`.

Safety rule: do not uninstall, disable, overwrite, or change its boot settings while evaluating alternatives. It remains the rollback option.

## Candidates

### iMirror
Repository: https://github.com/prat3ik/iMirror

Candidate for a low-overhead test. Before selecting it, verify:
- APK ABI and minimum Android version;
- supported AirPlay protocol and codec combinations;
- whether video decoding uses Android MediaCodec hardware acceleration;
- whether the receiver runs a separate service or keeps a large activity alive;
- reconnect behaviour and memory use on the actual HiSilicon TV.

### OpenTV-Cast
Repository: https://github.com/levhakobyan/OpenTV-Cast

Second candidate. Its source history describes video-renderer and frame-callback changes. This is worth testing for playback interruptions, but it does not prove that it is lighter on the target SoC.

## Test procedure

Run each receiver separately, without removing the current receiver:
1. Confirm iPhone and TV are on the same Wi-Fi network.
2. Start a 10–15 minute video stream at a known resolution and codec.
3. Record dropped frames/stutters, audio sync, reconnects and CPU/RAM.
4. Repeat with a second video codec/resolution if available.
5. Stop the stream and measure idle RAM after 2 minutes.
6. Reboot the TV and verify receiver discovery/startup.

## Selection criteria

Prefer the receiver that:
- uses MediaCodec hardware decoding for supported formats;
- keeps CPU usage low during steady playback;
- does not allocate large frame buffers or repeatedly copy full frames;
- has stable network buffering and reconnection;
- stays within the TV's available memory.

APK size alone is not a performance measurement. No alternative is selected until it is tested on the physical TV. The launcher will only open/configure a receiver after the user chooses it; it will not silently replace the installed receiver.
