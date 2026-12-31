package ac.grim.grimac.wardly;

import ac.grim.grimac.platform.api.player.PlatformPlayer;

public interface InspectMenuService {
    void openInspectMenu(PlatformPlayer viewer, String targetName, int page);
}
