package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.client.CausticaSettings;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GlareSettingsTest {
    @Test
    void numericSettingsClampToDeclaredBounds() {
        CausticaConfig.FloatSetting strength = CausticaConfig.Rt.Glare.STRENGTH;
        CausticaConfig.FloatSetting spread = CausticaConfig.Rt.Glare.BLOOM_SPREAD;
        CausticaConfig.IntSetting blades = CausticaConfig.Rt.Glare.BLADES;
        CausticaConfig.IntSetting coating = CausticaConfig.Rt.Glare.COATING;
        CausticaConfig.IntSetting resolution = CausticaConfig.Rt.Glare.RESOLUTION;
        float prevStrength = strength.value();
        float prevSpread = spread.value();
        int prevBlades = blades.value();
        int prevCoating = coating.value();
        int prevResolution = resolution.value();
        try {
            strength.set(9.0f);
            assertEquals(3.0f, strength.value(), 1.0e-6f);
            strength.set(-1.0f);
            assertEquals(0.0f, strength.value(), 1.0e-6f);
            strength.set(Float.NaN);
            assertEquals(strength.defaultValue(), strength.value(), 1.0e-6f);

            spread.set(1.5f);
            assertEquals(0.95f, spread.value(), 1.0e-6f);
            spread.set(0.1f);
            assertEquals(0.5f, spread.value(), 1.0e-6f);

            blades.set(20);
            assertEquals(12, blades.value());
            blades.set(1);
            assertEquals(3, blades.value());

            coating.set(5);
            assertEquals(2, coating.value());
            coating.set(-1);
            assertEquals(0, coating.value());

            resolution.set(16);
            assertEquals(8, resolution.value());
            resolution.set(1);
            assertEquals(2, resolution.value());
        } finally {
            strength.set(prevStrength);
            spread.set(prevSpread);
            blades.set(prevBlades);
            coating.set(prevCoating);
            resolution.set(prevResolution);
        }
    }

    @Test
    void catalogRegistersEveryGlareRowGatedUnderMasterSwitch() {
        CausticaSettings.Option master = CausticaSettings.byPath("glare.enabled");
        assertNotNull(master);
        assertEquals(CausticaSettings.Page.LENS, master.page());
        List<String> children = List.of(
                "glare.strength", "glare.bloom", "glare.bloom-spread", "glare.soft-focus",
                "glare.bloom-fog", "glare.veiling-glare", "glare.point-spread", "glare.halation",
                "glare.starburst", "glare.blades", "glare.star-length", "glare.ghosts",
                "glare.coating", "glare.streak", "glare.screen-flare", "glare.resolution");

        boolean prev = CausticaConfig.Rt.Glare.ENABLED.value();
        try {
            CausticaConfig.Rt.Glare.ENABLED.set(false);
            for (String path : children) {
                CausticaSettings.Option option = CausticaSettings.byPath(path);
                assertNotNull(option, path);
                assertEquals(master.page(), option.page());
                assertNotNull(option.gate().dependsOn(), path);
                assertEquals("glare.enabled", option.gate().dependsOn().parentPath());
                assertTrue(CausticaSettings.ALL.indexOf(master) < CausticaSettings.ALL.indexOf(option));
                assertFalse(option.enabledNow(), path);
            }
            CausticaConfig.Rt.Glare.ENABLED.set(true);
            for (String path : children) {
                assertTrue(CausticaSettings.byPath(path).enabledNow(), path);
            }
        } finally {
            CausticaConfig.Rt.Glare.ENABLED.set(prev);
        }
    }
}
