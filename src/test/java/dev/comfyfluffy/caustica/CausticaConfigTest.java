package dev.comfyfluffy.caustica;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.toml.TomlFormat;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CausticaConfigTest {
    @Test
    void everySettingWritesIntoATomlTree() {
        // save() sets each setting through NightConfig's dotted-path write. A path that lands under
        // another setting's leaf — a boolean at "volume.fog" with "volume.fog.layer-sun" beneath it —
        // throws there, and because screens save from removed(), the settings page then cannot be
        // closed at all. Writing the whole surface into a throwaway tree is the same call save makes,
        // without touching the disk.
        CausticaConfig.ensureRegistered();
        CommentedConfig tree = TomlFormat.instance().createConfig();
        for (CausticaConfig.RuntimeSetting<?> setting : CausticaConfig.settings()) {
            assertDoesNotThrow(() -> setting.writeToFile(tree), setting.tomlPath());
        }
    }

    @Test
    void configPathsNeverNestUnderAnotherSettingsLeaf() {
        // NightConfig splits a path on '.', so a boolean at "volume.fog" makes "volume.fog.layer-sun"
        // an attempt to add a table under a boolean: every save throws, and since screens save from
        // removed() the settings page stops being closable. Catch that shape here instead of in game.
        CausticaConfig.ensureRegistered();
        Set<String> paths = new HashSet<>();
        for (CausticaConfig.RuntimeSetting<?> setting : CausticaConfig.settings()) {
            assertTrue(paths.add(setting.tomlPath()), "duplicate config path " + setting.tomlPath());
        }
        // A holder whose static init failed is skipped by ensureRegistered, which would make this test
        // pass by checking almost nothing.
        assertTrue(paths.size() > 150, "only " + paths.size() + " settings registered");
        for (String path : paths) {
            for (int dot = path.indexOf('.'); dot >= 0; dot = path.indexOf('.', dot + 1)) {
                String parent = path.substring(0, dot);
                assertFalse(paths.contains(parent),
                        path + " nests under " + parent + ", which is itself a setting value");
            }
        }
    }

    @Test
    void invalidPeakNitsFallsBackToDefault() {
        CausticaConfig.IntSetting setting = CausticaConfig.Rt.Hdr.PEAK_NITS;
        int previous = setting.value();
        try {
            setting.set(2000);
            assertEquals(2000, setting.value());

            setting.set(900);
            assertEquals(1000, setting.value());
        } finally {
            setting.set(previous);
        }
    }

    @Test
    void swayMasterSwitchZeroesTheThrow() {
        // A zero throw is what tells the sway pass to put every section back on the geometry it was
        // meshed with, so the switch has to reach the throw and not only the settings screen.
        CausticaConfig.BooleanSetting enabled = CausticaConfig.Rt.Foliage.SWAY_ENABLED;
        CausticaConfig.FloatSetting strength = CausticaConfig.Rt.Foliage.SWAY_STRENGTH;
        boolean wasEnabled = enabled.value();
        float wasStrength = strength.value();
        try {
            enabled.set(true);
            strength.set(1.0f);
            assertEquals(0.25f, CausticaConfig.Rt.Foliage.swayThrow(), 1.0e-6f);

            enabled.set(false);
            assertEquals(0.0f, CausticaConfig.Rt.Foliage.swayThrow(), 0.0f);

            enabled.set(true);
            strength.set(0.0f);
            assertEquals(0.0f, CausticaConfig.Rt.Foliage.swayThrow(), 0.0f);
        } finally {
            strength.set(wasStrength);
            enabled.set(wasEnabled);
        }
    }
}
