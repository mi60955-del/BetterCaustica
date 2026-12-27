package dev.comfyfluffy.caustica.photo;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;

/**
 * Mouse-look capture, WASD walk and lens-shake motion for the viewfinder.
 *
 * <p>Cursor capture tracks GLFW's real cursor input mode rather than only a local flag: Gui.setScreen
 * calls MouseHandler.releaseMouse() after Screen.added() and can flip GLFW back to CURSOR_NORMAL after
 * we grabbed it. Re-checking glfwGetInputMode every frame repairs that immediately, and mouse-driven
 * turning is gated on the cursor actually being in CURSOR_DISABLED mode.
 *
 * <p>Lens shake is controlled purely by the lensShake setting (no extra trigger keys). While enabled
 * under mouse lock, mouse X steers a smoothed roll target (soft tanh saturation plus time-based decay
 * to zero) tracked by a critically damped follower, so it never chatters and rests level when stopped.
 *
 * <p>While mouse lock is active and not Alt-released, physical WASD keys drive the player's movement
 * key mappings; releasing lock or leaving the viewfinder releases them immediately.
 */
final class LensMotion {
    private static final double MAX_TARGET_DEGREES = 14.0;
    private static final double TARGET_DEGREES_PER_PIXEL = 0.16;
    private static final double TARGET_DECAY_SECONDS = 0.28;
    private static final double FOLLOWER_OMEGA = 22.0;

    private final CameraPreferences preferences;
    private Z8Screen screen;
    private boolean mouseLookEnabled;
    private boolean altToggleReleased;
    private boolean altWasDown;
    private boolean cursorCaptured;
    private boolean pointerInitialized;
    private double lastRawX, lastRawY;
    private double targetRoll, rollAngle, rollVelocity;
    private float lastRollDegrees;
    private long lastPhysicsNanos = System.nanoTime();

    LensMotion(CameraPreferences preferences) {
        this.preferences = preferences;
        this.mouseLookEnabled = preferences.mouseLook;
    }

    void attach(Z8Screen viewfinder) {
        screen = viewfinder;
        pointerInitialized = false;
        altWasDown = altDown(Minecraft.getInstance());
        lastPhysicsNanos = System.nanoTime();
    }

    void detach(Minecraft client) {
        screen = null;
        releaseWalk(client);
        if (actualCursorLocked(client)) {
            releaseCursor(client);
        }
        cursorCaptured = false;
        targetRoll = 0;
        rollAngle = 0;
        rollVelocity = 0;
        lastRollDegrees = 0;
        pointerInitialized = false;
    }

    boolean isAttached() { return screen != null; }
    boolean mouseLookEnabled() { return mouseLookEnabled; }

    private static boolean actualCursorLocked(Minecraft client) {
        Window window = client.getWindow();
        return GLFW.glfwGetInputMode(window.handle(),InputConstants.CURSOR) == InputConstants.CURSOR_DISABLED;
    }

    /** Whether Alt currently releases the mouse-look control (hold follows key, toggle follows latch). */
    private boolean altReleases() {
        return preferences.mouseLockAltMode == CameraPreferences.AltMode.HOLD
                ? altDown(Minecraft.getInstance()) : altToggleReleased;
    }

    /** True while the cursor is genuinely locked and mouse motion steers the lens. */
    boolean controlActive(Minecraft client) {
        return screen != null && client.gui.screen() == screen && client.isWindowActive()
                && mouseLookEnabled && !altReleases() && actualCursorLocked(client)
                && !screen.isPlayback() && !screen.isCapturing();
    }

    /** True while the settings-controlled lens shake replaces yaw with lens tilt. */
    boolean tiltActive(Minecraft client) {
        return preferences.lensShake && controlActive(client);
    }

    private boolean wantsCapture(Minecraft client) {
        return screen != null && client.gui.screen() == screen && client.isWindowActive()
                && mouseLookEnabled && !altReleases()
                && !screen.isPlayback();
    }

    /** Polls Alt edges, enforces the real GLFW cursor mode and updates WASD movement; per-frame safe. */
    void frame(Minecraft client) {
        boolean altDown = altDown(Minecraft.getInstance());
        if (altDown && !altWasDown
                && preferences.mouseLockAltMode == CameraPreferences.AltMode.TOGGLE
                && screen != null && client.gui.screen() == screen) {
            altToggleReleased = !altToggleReleased;
            pointerInitialized = false;
        }
        altWasDown = altDown;
        boolean lockedNow = actualCursorLocked(client);
        if (wantsCapture(client) && !lockedNow) {
            captureCursor(client);
        } else if (!wantsCapture(client) && lockedNow) {
            releaseCursor(client);
        }
        cursorCaptured = actualCursorLocked(client);
        syncWalk(client);
    }

    private static boolean altDown(Minecraft client) {
        Window window = client.getWindow();
        return InputConstants.isKeyDown(window,InputConstants.KEY_LALT)
                || InputConstants.isKeyDown(window,InputConstants.KEY_RALT);
    }

    private void captureCursor(Minecraft client) {
        if (actualCursorLocked(client)) {
            cursorCaptured = true;
            return;
        }
        Window window = client.getWindow();
        client.mouseHandler.setIgnoreFirstMove();
        InputConstants.grabOrReleaseMouse(window,InputConstants.CURSOR_DISABLED,
                window.getScreenWidth()/2.0,window.getScreenHeight()/2.0);
        cursorCaptured = true;
        pointerInitialized = false;
    }

    private void releaseCursor(Minecraft client) {
        cursorCaptured = false;
        pointerInitialized = false;
        Window window = client.getWindow();
        client.mouseHandler.setIgnoreFirstMove();
        InputConstants.grabOrReleaseMouse(window,InputConstants.CURSOR_NORMAL,
                window.getScreenWidth()/2.0,window.getScreenHeight()/2.0);
    }

    /** Drives vanilla movement key states from physical WASD while mouse lock is active. */
    private void syncWalk(Minecraft client) {
        boolean walk = controlActive(client) && client.player != null && !client.isPaused();
        Window window = client.getWindow();
        setKeyDown(client.options.keyUp,walk && InputConstants.isKeyDown(window,GLFW.GLFW_KEY_W));
        setKeyDown(client.options.keyDown,walk && InputConstants.isKeyDown(window,GLFW.GLFW_KEY_S));
        setKeyDown(client.options.keyLeft,walk && InputConstants.isKeyDown(window,GLFW.GLFW_KEY_A));
        setKeyDown(client.options.keyRight,walk && InputConstants.isKeyDown(window,GLFW.GLFW_KEY_D));
    }

    private static void setKeyDown(KeyMapping mapping, boolean down) {
        if (mapping.isDown() != down) {
            mapping.setDown(down);
        }
    }

    private static void releaseWalk(Minecraft client) {
        client.options.keyUp.setDown(false);
        client.options.keyDown.setDown(false);
        client.options.keyLeft.setDown(false);
        client.options.keyRight.setDown(false);
    }

    void toggleMouseLock(Minecraft client) {
        mouseLookEnabled = !mouseLookEnabled;
        preferences.mouseLook = mouseLookEnabled;
        altToggleReleased = false;
        pointerInitialized = false;
        try {
            preferences.save();
        } catch (java.io.IOException ignored) {
            // Preference persistence is best effort; the setting still applies for this session.
        }
        frame(client);
    }

    /** Applies one frame's cursor motion to yaw/pitch, or to lens roll target when tilt is enabled. */
    void mouseMoved(Minecraft client, Z8Settings settings) {
        frame(client);
        double rawX = client.mouseHandler.xpos();
        double rawY = client.mouseHandler.ypos();
        if (!pointerInitialized) {
            lastRawX = rawX;
            lastRawY = rawY;
            pointerInitialized = true;
            return;
        }
        double dx = rawX-lastRawX;
        double dy = rawY-lastRawY;
        lastRawX = rawX;
        lastRawY = rawY;
        // While an exposure accumulates samples, keep player pose fixed: RtStillRender resets its sample
        // count on any pose change, and a moving pose would smear multi-frame averages.
        if ((screen != null && screen.isCapturing()) || !controlActive(client)
                || client.player == null || (dx == 0 && dy == 0)) {
            return;
        }
        boolean tilt = preferences.lensShake;
        double s = client.options.sensitivity().get()*0.6+0.2;
        double multiplier = s*s*s*8.0;
        // Long lenses narrow the field of view, so scale look speed down to keep framing controllable.
        double zoomScale = Math.clamp(24.0/Math.max(8.0,settings.projectionFocal()),0.08,1.2);
        double yaw = dx*multiplier*zoomScale;
        double pitch = dy*multiplier*zoomScale*(client.options.invertMouseY().get() ? -1 : 1);
        if (yaw != 0 || pitch != 0) {
            client.player.turn(yaw,pitch);
            settings.clearFocus();
        }
        if (tilt) {
            targetRoll = MAX_TARGET_DEGREES*Math.tanh((targetRoll+dx*TARGET_DEGREES_PER_PIXEL)/MAX_TARGET_DEGREES);
        }
    }

    /** Steps the smooth tilt follower per rendered frame; consumed by the camera roll mixin. */
    float rollDegrees(Minecraft client) {
        long now = System.nanoTime();
        double dt = Math.clamp((now-lastPhysicsNanos)/1_000_000_000.0,0.0,0.05);
        lastPhysicsNanos = now;
        if (screen == null || client.gui.screen() != screen) {
            targetRoll = 0;
            rollAngle = 0;
            rollVelocity = 0;
            lastRollDegrees = 0;
            return 0.0f;
        }
        // Hold the exact displayed tilt while an exposure collects frames so samples never smear.
        if (screen.isCapturing()) {
            return lastRollDegrees;
        }
        // Time-based exponential decay brings the target gently back to level when the hand stops or
        // the setting is turned off. A critically damped follower (no overshoot) tracks it smoothly.
        targetRoll *= Math.exp(-dt/TARGET_DECAY_SECONDS);
        if (dt > 0) {
            int steps = Math.max(1,(int)Math.ceil(dt/0.004));
            double step = dt/steps;
            for (int i = 0; i < steps; i++) {
                double accel = FOLLOWER_OMEGA*FOLLOWER_OMEGA*(targetRoll-rollAngle)
                        - 2*FOLLOWER_OMEGA*rollVelocity;
                rollVelocity += accel*step;
                rollAngle += rollVelocity*step;
            }
        }
        double result = Math.abs(rollAngle) < 1e-3 && Math.abs(targetRoll) < 1e-3 ? 0 : rollAngle;
        if (result == 0) {
            rollAngle = 0;
            rollVelocity = 0;
        }
        lastRollDegrees = (float)result;
        return lastRollDegrees;
    }

    /** Current tilt in degrees for HUD feedback, without stepping physics. */
    float currentRollForHud() { return (float)rollAngle; }
}
