/* Adapted from ADB Remote (https://github.com/joonshakya/adb-remote), commit 7e8e7130a01599795d5de73c7d3e7e6948dc7978. Licensed under GPL-3.0; see repository LICENSE and THIRD_PARTY_NOTICES.md. */
package local.adbremote.helper;

import android.content.Context;
import android.os.SystemClock;
import android.util.Base64;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;

/**
 * Long-running key injector for devices without scrcpy (Android 4.x). Each `input keyevent`
 * starts a new VM (1-2 s on a busy TV); this process starts once and injects in ~1 ms.
 *
 * Reads one command per line from stdin:
 *   K keycode metaState longPress(0/1)
 *   T base64-utf8-text
 *   P action x y           touch at a screen pixel: 0 = down, 1 = up, 2 = move
 *   W x y horizontal vertical   mouse-wheel scroll at a screen pixel
 * Prints READY once, then nothing unless a command fails (ERR ...).
 */
final class InputServer {
    private final Object inputManager;
    private final Method inject;

    InputServer() throws Exception {
        Class<?> cls = Class.forName("android.hardware.input.InputManager");
        Object manager = null;
        Method resolvedInject = null;
        // First use the system-server Binder interface. This is the reliable route for
        // root app_process on vendor ROMs where InputManager's local singleton is null.
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            Method getService = serviceManager.getDeclaredMethod("getService", String.class);
            getService.setAccessible(true);
            android.os.IBinder binder = (android.os.IBinder) getService.invoke(null, "input");
            if (binder != null) {
                Class<?> iface = Class.forName("android.hardware.input.IInputManager");
                Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
                Method asInterface = stub.getDeclaredMethod("asInterface", android.os.IBinder.class);
                asInterface.setAccessible(true);
                manager = asInterface.invoke(null, binder);
                if (manager != null) {
                    resolvedInject = iface.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                    resolvedInject.setAccessible(true);
                }
            }
        } catch (Throwable ignored) { }
        // Compatibility fallback for ROMs exposing only the framework InputManager wrapper.
        if (manager == null) {
            try {
                Class<?> activityThread = Class.forName("android.app.ActivityThread");
                Object thread = activityThread.getMethod("systemMain").invoke(null);
                Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
                manager = context.getSystemService(Context.INPUT_SERVICE);
                if (manager != null) {
                    resolvedInject = cls.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                    resolvedInject.setAccessible(true);
                }
            } catch (Throwable ignored) { }
        }
        if (manager == null) {
            try {
                manager = cls.getDeclaredMethod("getInstance").invoke(null);
                if (manager != null) {
                    resolvedInject = cls.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                    resolvedInject.setAccessible(true);
                }
            } catch (Throwable ignored) { }
        }
        if (manager == null || resolvedInject == null) {
            throw new IllegalStateException("INPUT_SERVICE_BINDER_UNAVAILABLE");
        }
        inputManager = manager;
        inject = resolvedInject;
    }

    void run(PrintStream out) throws Exception {
        out.println("READY");
        out.flush();
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        String line;
        while ((line = reader.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equals("Q")) break;
            try {
                String[] f = line.split(" ");
                if (f[0].equals("K")) {
                    key(Integer.parseInt(f[1]), Integer.parseInt(f[2]), f.length > 3 && f[3].equals("1"));
                } else if (f[0].equals("P") && f.length >= 4) {
                    touch(Integer.parseInt(f[1]), Float.parseFloat(f[2]), Float.parseFloat(f[3]));
                } else if (f[0].equals("W") && f.length >= 5) {
                    scroll(Float.parseFloat(f[1]), Float.parseFloat(f[2]), Float.parseFloat(f[3]), Float.parseFloat(f[4]));
                } else if (f[0].equals("T") && f.length > 1) {
                    text(new String(Base64.decode(f[1], Base64.DEFAULT), "UTF-8"));
                }
            } catch (Throwable t) {
                Throwable cause = rootCause(t);
                out.println("ERR " + describeError(cause));
                out.flush();
                continue;
            }
            out.println("OK");
            out.flush();
        }
    }

    private void key(int keycode, int meta, boolean longPress) throws Exception {
        long now = SystemClock.uptimeMillis();
        boolean ctrl = (meta & KeyEvent.META_CTRL_ON) != 0;
        if (ctrl) send(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, 0, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON));
        send(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keycode, 0, meta));
        if (longPress) {
            Thread.sleep(600);
            send(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, keycode, 1, meta,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_LONG_PRESS));
        }
        send(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keycode, 0, meta));
        if (ctrl) send(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT, 0, 0));
    }

    private long touchDown;

    /** A finger on the screen at (x, y): what a click with the pointer turns into. */
    private void touch(int action, float x, float y) throws Exception {
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) touchDown = now;
        MotionEvent event = MotionEvent.obtain(touchDown, now, action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            Object accepted = inject.invoke(inputManager, event, 0);
            if (accepted instanceof Boolean && !((Boolean) accepted)) {
                throw new IllegalStateException("INJECTION_REJECTED action=" + action);
            }
        } finally {
            event.recycle();
        }
    }

    /** Wheel scroll at (x, y), like a mouse wheel over that spot. */
    private void scroll(float x, float y, float horizontal, float vertical) throws Exception {
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = { new MotionEvent.PointerProperties() };
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] coords = { new MotionEvent.PointerCoords() };
        coords[0].x = x;
        coords[0].y = y;
        coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal);
        coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vertical);
        MotionEvent event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            Object accepted = inject.invoke(inputManager, event, 0);
            if (accepted instanceof Boolean && !((Boolean) accepted)) {
                throw new IllegalStateException("INJECTION_REJECTED scroll");
            }
        } finally {
            event.recycle();
        }
    }

    /** Same approach as `input text`: map characters to key events with the virtual keyboard map. */
    private void text(String text) throws Exception {
        KeyCharacterMap map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = map.getEvents(text.toCharArray());
        if (events == null) {
            // Characters the keyboard map can't produce (emoji, other scripts).
            long now = SystemClock.uptimeMillis();
            send(new KeyEvent(now, text, KeyCharacterMap.VIRTUAL_KEYBOARD, 0));
            return;
        }
        for (KeyEvent event : events) send(KeyEvent.changeTimeRepeat(event, SystemClock.uptimeMillis(), 0));
    }

    private void send(KeyEvent event) throws Exception {
        if (event.getSource() == InputDevice.SOURCE_UNKNOWN) event.setSource(InputDevice.SOURCE_KEYBOARD);
        // 0 = INJECT_INPUT_EVENT_MODE_ASYNC
        Object accepted = inject.invoke(inputManager, event, 0);
        if (accepted instanceof Boolean && !((Boolean) accepted)) {
            throw new IllegalStateException("INJECTION_REJECTED key/text");
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        for (int i = 0; i < 8; i++) {
            Throwable next = current instanceof java.lang.reflect.InvocationTargetException
                    ? ((java.lang.reflect.InvocationTargetException) current).getTargetException()
                    : current.getCause();
            if (next == null || next == current) break;
            current = next;
        }
        return current;
    }

    private static String describeError(Throwable error) {
        String message = error.getMessage();
        String detail = error.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ":" + message.replaceAll("[\\r\\n]+", " "));
        StackTraceElement[] trace = error.getStackTrace();
        if (trace != null) {
            for (int i = 0; i < Math.min(3, trace.length); i++) {
                detail += "@" + trace[i].getClassName() + "." + trace[i].getMethodName()
                        + ":" + trace[i].getLineNumber();
            }
        }
        return detail.length() > 400 ? detail.substring(0, 400) : detail;
    }
}
