package com.lighttv.launcher;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;

/**
 * Independent Radiq mouse device injector.
 * Runs in a root app_process and emits SOURCE_MOUSE events without changing
 * the TV's stock remote, pointer settings, or system configuration.
 */
public final class RootMouseInjector {
    private static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2;
    private static Object inputManager;
    private static Method injectMethod;
    private static Method setDisplayIdMethod;
    private static String lastError = "";
    private static boolean hoverStarted = false;
    private static boolean buttonDown = false;
    private static long downTime = 0L;
    private static float lastX = 0f;
    private static float lastY = 0f;

    private RootMouseInjector() {}

    @SuppressLint("BlockedPrivateApi")
    public static void main(String[] args) {
        try {
            Class<?> managerClass = Class.forName("android.hardware.input.InputManager");
            // Resolve the system input Binder directly. Standalone app_process does not
            // reliably initialise InputManager's process-local singleton on vendor TV ROMs.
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
                    inputManager = asInterface.invoke(null, binder);
                    if (inputManager != null) {
                        injectMethod = iface.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                        injectMethod.setAccessible(true);
                    }
                }
            } catch (Throwable ignored) { }
            // Fallbacks for framework builds which expose InputManager but hide its Binder interface.
            if (inputManager == null) {
                try {
                    Class<?> activityThread = Class.forName("android.app.ActivityThread");
                    Object thread = activityThread.getMethod("systemMain").invoke(null);
                    Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
                    inputManager = context.getSystemService(Context.INPUT_SERVICE);
                    if (inputManager != null) {
                        injectMethod = managerClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                        injectMethod.setAccessible(true);
                    }
                } catch (Throwable ignored) { }
            }
            if (inputManager == null) {
                try {
                    Method getInstance = managerClass.getDeclaredMethod("getInstance");
                    getInstance.setAccessible(true);
                    inputManager = getInstance.invoke(null);
                    if (inputManager != null) {
                        injectMethod = managerClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
                        injectMethod.setAccessible(true);
                    }
                } catch (Throwable ignored) { }
            }
            if (inputManager == null || injectMethod == null) {
                throw new IllegalStateException("INPUT_SERVICE_BINDER_UNAVAILABLE");
            }
            try {
                setDisplayIdMethod = MotionEvent.class.getDeclaredMethod("setDisplayId", int.class);
                setDisplayIdMethod.setAccessible(true);
            } catch (Throwable unavailableOnVendorBuild) {
                // Older/vendor-modified frameworks may omit this hidden method.
                // Keep default-display events rather than aborting injector startup.
                setDisplayIdMethod = null;
            }
            System.out.println("RADIQ_READY");
            System.out.flush();

            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length == 0 || fields[0].isEmpty()) continue;
                if ("QUIT".equals(fields[0])) {
                    releaseButton();
                    reply(true, "BYE");
                    return;
                }
                if ("PING".equals(fields[0])) {
                    reply(true, "");
                    continue;
                }
                try {
                    boolean ok = dispatch(fields);
                    reply(ok, ok ? "" : (lastError.isEmpty() ? "INJECTION_REJECTED" : lastError));
                } catch (Throwable error) {
                    Throwable cause = rootCause(error);
                    lastError = describeError(cause);
                    reply(false, lastError);
                }
            }
        } catch (Throwable error) {
            Throwable cause = rootCause(error);
            System.out.println("RADIQ_ERR:STARTUP_" + describeError(cause));
            for (StackTraceElement frame : cause.getStackTrace()) {
                System.out.println("RADIQ_TRACE:" + frame.toString());
            }
            System.out.flush();
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        for (int i = 0; i < 8; i++) {
            Throwable next = current instanceof InvocationTargetException
                    ? ((InvocationTargetException) current).getTargetException()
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
        if (trace != null && trace.length > 0) {
            detail += "@" + trace[0].getClassName() + "." + trace[0].getMethodName()
                    + ":" + trace[0].getLineNumber();
        }
        return detail.length() > 170 ? detail.substring(0, 170) : detail;
    }

    private static boolean dispatch(String[] f) throws Exception {
        if (f.length < 3) return false;
        String action = f[0];
        float x = Float.parseFloat(f[1]);
        float y = Float.parseFloat(f[2]);
        lastX = x;
        lastY = y;

        if ("MOVE".equals(action)) {
            if (!ensureHover()) return false;
            return injectMouse(buttonDown ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_HOVER_MOVE,
                    x, y, 0f, 0f, buttonDown ? MotionEvent.BUTTON_PRIMARY : 0,
                    buttonDown ? downTime : SystemClock.uptimeMillis());
        }
        if ("DOWN".equals(action)) {
            if (buttonDown) return true;
            if (!ensureHover()) return false;
            downTime = SystemClock.uptimeMillis();
            boolean ok = injectMouse(MotionEvent.ACTION_DOWN, x, y, 0f, 0f,
                    MotionEvent.BUTTON_PRIMARY, downTime);
            buttonDown = ok;
            return ok;
        }
        if ("UP".equals(action)) return releaseButtonAt(x, y);
        if ("CLICK".equals(action)) {
            if (!ensureHover()) return false;
            if (buttonDown && !releaseButtonAt(x, y)) return false;
            long now = SystemClock.uptimeMillis();
            if (!injectMouse(MotionEvent.ACTION_DOWN, x, y, 0f, 0f,
                    MotionEvent.BUTTON_PRIMARY, now)) return false;
            return injectMouse(MotionEvent.ACTION_UP, x, y, 0f, 0f, 0, now);
        }
        if ("SCROLL".equals(action) && f.length == 5) {
            if (!ensureHover()) return false;
            String axis = f[3];
            float amount = Float.parseFloat(f[4]);
            if (!"V".equals(axis) && !"H".equals(axis)) return false;
            return injectMouse(MotionEvent.ACTION_SCROLL, x, y,
                    "V".equals(axis) ? amount : 0f,
                    "H".equals(axis) ? amount : 0f,
                    0, SystemClock.uptimeMillis());
        }
        return false;
    }

    private static boolean ensureHover() throws Exception {
        if (hoverStarted) return true;
        long now = SystemClock.uptimeMillis();
        boolean ok = injectMouse(MotionEvent.ACTION_HOVER_ENTER, lastX, lastY,
                0f, 0f, 0, now);
        hoverStarted = ok;
        return ok;
    }

    private static boolean releaseButton() {
        try {
            return releaseButtonAt(lastX, lastY);
        } catch (Throwable ignored) {
            buttonDown = false;
            return false;
        }
    }

    private static boolean releaseButtonAt(float x, float y) throws Exception {
        if (!buttonDown) return true;
        boolean ok = injectMouse(MotionEvent.ACTION_UP, x, y, 0f, 0f, 0, downTime);
        buttonDown = false;
        return ok;
    }

    private static boolean injectMouse(int action, float x, float y,
                                       float verticalScroll, float horizontalScroll,
                                       int buttonState, long eventDownTime) throws Exception {
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.clear();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_MOUSE;

        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.clear();
        coords.setAxisValue(MotionEvent.AXIS_X, x);
        coords.setAxisValue(MotionEvent.AXIS_Y, y);
        coords.setAxisValue(MotionEvent.AXIS_PRESSURE,
                action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE && buttonDown ? 1f : 0f);
        if (action == MotionEvent.ACTION_SCROLL) {
            coords.setAxisValue(MotionEvent.AXIS_VSCROLL, verticalScroll);
            coords.setAxisValue(MotionEvent.AXIS_HSCROLL, horizontalScroll);
        }

        int deviceId = 0;
        for (int candidate : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(candidate);
            if (device != null && device.supportsSource(InputDevice.SOURCE_MOUSE)) {
                deviceId = candidate;
                break;
            }
        }
        MotionEvent event = MotionEvent.obtain(
                eventDownTime, now, action, 1,
                new MotionEvent.PointerProperties[]{properties},
                new MotionEvent.PointerCoords[]{coords},
                0, buttonState, 1f, 1f, deviceId, 0,
                InputDevice.SOURCE_MOUSE, 0);
        try {
            // Android's input dispatcher needs pointer events assigned to the default display.
            // Leaving displayId as INVALID_DISPLAY makes some vendor builds reject injected mice.
            if (setDisplayIdMethod != null) setDisplayIdMethod.invoke(event, 0);
            boolean accepted = Boolean.TRUE.equals(injectMethod.invoke(
                    inputManager, event, INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH));
            lastError = accepted ? "" : "INJECTION_REJECTED display=0 source=SOURCE_MOUSE deviceId=" + deviceId + " action=" + action;
            return accepted;
        } finally {
            event.recycle();
        }
    }

    private static void reply(boolean ok, String detail) {
        System.out.println(ok ? "RADIQ_OK" : "RADIQ_ERR:" + detail);
        System.out.flush();
    }
}