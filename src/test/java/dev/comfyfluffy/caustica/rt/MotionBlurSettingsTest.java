package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.client.CausticaSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MotionBlurSettingsTest {
    @Test
    void settingsClampToTheirDeclaredBounds() {
        CausticaConfig.FloatSetting camera = CausticaConfig.Rt.MotionBlur.CAMERA_STRENGTH;
        CausticaConfig.FloatSetting object = CausticaConfig.Rt.MotionBlur.OBJECT_STRENGTH;
        CausticaConfig.IntSetting samples = CausticaConfig.Rt.MotionBlur.SAMPLES;
        CausticaConfig.FloatSetting maxBlur = CausticaConfig.Rt.MotionBlur.MAX_BLUR;
        float prevCamera = camera.value();
        float prevObject = object.value();
        int prevSamples = samples.value();
        float prevMax = maxBlur.value();
        try {
            camera.set(5.0f);
            assertEquals(2.0f, camera.value(), 1.0e-6f);
            camera.set(-1.0f);
            assertEquals(0.0f, camera.value(), 1.0e-6f);
            camera.set(Float.NaN);
            assertEquals(camera.defaultValue(), camera.value(), 1.0e-6f);

            object.set(2.5f);
            assertEquals(2.0f, object.value(), 1.0e-6f);
            object.set(-0.2f);
            assertEquals(0.0f, object.value(), 1.0e-6f);

            samples.set(100);
            assertEquals(64, samples.value());
            samples.set(1);
            assertEquals(8, samples.value());

            maxBlur.set(0.0f);
            assertEquals(0.01f, maxBlur.value(), 1.0e-6f);
            maxBlur.set(1.0f);
            assertEquals(0.30f, maxBlur.value(), 1.0e-6f);
        } finally {
            camera.set(prevCamera);
            object.set(prevObject);
            samples.set(prevSamples);
            maxBlur.set(prevMax);
        }
    }

    @Test
    void catalogGatesChildrenUnderTheMasterSwitch() {
        CausticaSettings.Option master = CausticaSettings.byPath("motion-blur.enabled");
        assertNotNull(master);
        assertEquals(CausticaSettings.Page.OUTPUT, master.page());
        String[] children = {
                "motion-blur.camera-strength", "motion-blur.object-strength",
                "motion-blur.samples", "motion-blur.max-blur"
        };
        boolean prev = CausticaConfig.Rt.MotionBlur.ENABLED.value();
        try {
            CausticaConfig.Rt.MotionBlur.ENABLED.set(false);
            for (String path : children) {
                CausticaSettings.Option option = CausticaSettings.byPath(path);
                assertNotNull(option, path);
                assertEquals(master.page(), option.page());
                assertNotNull(option.gate().dependsOn(), path);
                assertEquals("motion-blur.enabled", option.gate().dependsOn().parentPath());
                assertTrue(CausticaSettings.ALL.indexOf(master) < CausticaSettings.ALL.indexOf(option));
                assertFalse(option.enabledNow(), path);
            }
            CausticaConfig.Rt.MotionBlur.ENABLED.set(true);
            for (String path : children) {
                assertTrue(CausticaSettings.byPath(path).enabledNow(), path);
            }
        } finally {
            CausticaConfig.Rt.MotionBlur.ENABLED.set(prev);
        }
    }
}
