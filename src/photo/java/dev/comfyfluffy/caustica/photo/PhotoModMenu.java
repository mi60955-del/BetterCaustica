package dev.comfyfluffy.caustica.photo;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/**
 * Gives Mod Menu a Settings button for the camera. Reached only through the {@code modmenu} Fabric entry
 * point, so Mod Menu is a compile-time target and not a dependency.
 */
public final class PhotoModMenu implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return parent -> {
            CameraClient controller = CameraClient.instance();
            return controller == null ? parent : new CameraSettingsScreen(controller, parent);
        };
    }
}
