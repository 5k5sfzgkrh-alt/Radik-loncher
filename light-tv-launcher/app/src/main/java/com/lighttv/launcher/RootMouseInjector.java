package com.lighttv.launcher;

import android.annotation.SuppressLint;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Independent Radiq mouse device injector.
 * Runs in a root app_process and emits SOURCE_MOUSE events without changing
 * the TV's stock remote, pointer settings, or system configuration.
 */
public final class RootMouseInjector {
    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;
    private static int mouseDeviceId = 0;
    private static Object inputManager;
    private static Method injectMethod;
    private static Method setDisplayIdMethod;
    private static String lastError = "";
    private static boolean hoverStarted = false;
    private static boolean buttonDown = false;
    private static long downTime = 0L;
    private static float lastX = 0f;
    private static float lastY = 0f;
    private static final ScheduledExecutorService POINTER_TIMER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "radik-pointer-idle");
        thread.setDaemon(true);
        return thread;
    });
    private static ScheduledFuture<?> hidePointerTask;

    private RootMouseInjector() {}

    @SuppressLint("BlockedPrivateApi")
    public static void main(String[] args) {
        try {
            try {
                Class<?> managerClass = Class.forName("android.hardware.input.InputManager");
                Method getInstance = findMethod(managerClass, "getInstance");
                inputManager = getInstance.invoke(null);
                injectMethod = findMethod(managerClass, "injectInputEvent", InputEvent.class, int.class);
            } catch (Throwable legacyManagerFailure) {
                // Android 13/14 moved the implementation behind InputManagerGlobal on
                // some builds. Try the platform implementation before reporting startup failure.
                Class<?> managerClass = Class.forName("android.hardware.input.InputManagerGlobal");
                Method getInstance = findMethod(managerClass, "getInstance");
                inputManager = getInstance.invoke(null);
                injectMethod = findMethod(managerClass, "injectInputEvent", InputEvent.class, int.class);
            }
            // setDisplayId is hidden/absent on some vendor Android 14 builds. It is
            // an optional enhancement, never a reason for the injector process to die.
            try {
                setDisplayIdMethod = MotionEvent.class.getDeclaredMethod("setDisplayId", int.class);
                setDisplayIdMethod.setAccessible(true);
            } catch (Throwable unavailable) {
                setDisplayIdMethod = null;
            }
            // Cache a real mouse device once; enumerating every input device on every move is unnecessary.
            for (int candidate : InputDevice.getDeviceIds()) {
                InputDevice device = InputDevice.getDevice(candidate);
                if (device != null && device.supportsSource(InputDevice.SOURCE_MOUSE)) {
                    mouseDeviceId = candidate;
                    break;
                }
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
            System.out.flush();
        }
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... parameters) throws Exception {
        try {
            Method method = type.getDeclaredMethod(name, parameters);
            try { method.setAccessible(true); } catch (Throwable ignored) { }
            return method;
        } catch (NoSuchMethodException missingDeclared) {
            return type.getMethod(name, parameters);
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

    private static synchronized boolean dispatch(String[] f) throws Exception {
        boolean accepted = dispatchInternal(f);
        if (accepted) schedulePointerHide();
        return accepted;
    }

    private static boolean dispatchInternal(String[] f) throws Exception {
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

    private static void schedulePointerHide() {
        if (hidePointerTask != null) {
            hidePointerTask.cancel(false);
            hidePointerTask = null;
        }
        if (buttonDown || !hoverStarted) return;
        hidePointerTask = POINTER_TIMER.schedule(() -> {
            synchronized (RootMouseInjector.class) {
                hidePointerTask = null;
                if (buttonDown || !hoverStarted) return;
                try {
                    boolean hidden = injectMouse(MotionEvent.ACTION_HOVER_EXIT, lastX, lastY,
                            0f, 0f, 0, SystemClock.uptimeMillis());
                    if (hidden) hoverStarted = false;
                } catch (Throwable error) {
                    lastError = describeError(rootCause(error));
                }
            }
        }, 12L, TimeUnit.SECONDS);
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

        int deviceId = mouseDeviceId;
        MotionEvent event = MotionEvent.obtain(
                eventDownTime, now, action, 1,
                new MotionEvent.PointerProperties[]{properties},
                new MotionEvent.PointerCoords[]{coords},
                0, buttonState, 1f, 1f, deviceId, 0,
                InputDevice.SOURCE_MOUSE, 0);
        try {
            // Android's input dispatcher needs pointer events assigned to the default display.
            // Leaving displayId as INVALID_DISPLAY makes some vendor builds reject injected mice.
            if (setDisplayIdMethod != null) {
                try { setDisplayIdMethod.invoke(event, 0); }
                catch (Throwable ignored) { /* Default display is used when vendor API rejects reflection. */ }
            }
            boolean accepted = Boolean.TRUE.equals(injectMethod.invoke(
                    inputManager, event, INJECT_INPUT_EVENT_MODE_ASYNC));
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