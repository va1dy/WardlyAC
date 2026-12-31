package ac.grim.grimac.wardly;

import java.util.UUID;

public interface PunishmentService {
    void triggerBan(UUID uuid, String playerName, String check, String animationOverride);

    default void triggerBan(UUID uuid, String playerName, String check) {
        triggerBan(uuid, playerName, check, null);
    }

    boolean isBanning(UUID uuid);
}
