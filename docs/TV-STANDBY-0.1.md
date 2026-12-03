# Radik TV standby / wake 0.1

Branch: assis-tv-standby-0.1
Base: weather-upload-remote-0.4.1
App version: Radik 0.4.2 (isolated .assis package)

## Behaviour

- Assistant and Safari Remote keep using the existing foreground RadikControlService.
- Standby is requested with Android KEYCODE_SLEEP (223), not the KEYCODE_POWER toggle.
- Wake is requested with Android KEYCODE_WAKEUP (224).
- The wake path deliberately has no POWER-key fallback: a toggle could switch an already-awake TV back off.
- The service acquires a partial CPU wake lock and Wi-Fi lock while the display is non-interactive, and releases them after the display wakes.
- Screen on/off broadcasts and the service watchdog update the standby latch.
- While the TV is asleep, non-power remote commands remain blocked. The assistant POWER intent is the wake command.

## On-device validation required

This is not hardware-verified. After installing the isolated APK:

1. Pair Safari Remote and confirm /health remains reachable.
2. Ask Assis to put the TV to sleep; confirm the display goes dark and the TV is not fully shut down.
3. While the screen is dark, use Safari/Assis to issue the wake command.
4. Confirm the TV wakes and the remote reconnects.
5. Repeat using the physical remote's sleep and wake buttons, then test assistant wake.
6. Confirm the TV remains on the same Wi-Fi network and the foreground service notification remains present.

If Wi-Fi disconnects or the service is suspended in the vendor's deep standby state, app-level wake cannot guarantee wake-up. A hardware-supported wake source (for example IR, HDMI-CEC or Wake-on-LAN if supported by the TV) would then be needed.

## Safety

No firmware, partitions, bootloader, or stable main branch are changed. This branch only changes the isolated Radik app.
