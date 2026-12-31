package ac.wardly.ml;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class WardlyCommandExecutor implements CommandExecutor, TabCompleter {

    private final WardlyMlPlugin plugin;

    public WardlyCommandExecutor(WardlyMlPlugin plugin) {
        this.plugin = plugin;
    }

    private boolean canAlerts(CommandSender s) {
        return s.hasPermission("wardlyac.alerts") || s.hasPermission("grim.alerts") || s.isOp();
    }

    private boolean canReload(CommandSender s) {
        return s.hasPermission("wardlyac.reload") || s.hasPermission("grim.reload") || s.isOp();
    }

    @Override
    public boolean onCommand(CommandSender s, Command command, String label, String[] args) {
        String prefix = WardlyConfig.INSTANCE.getPrefix();
        WardlyCloudClient cloud = plugin.getCloudClient();
        if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            if (!canAlerts(s)) { s.sendMessage(WardlyCloudClient.mm(prefix + "<#FF5555>Нет прав.</#FF5555>")); return true; }
            String st = cloud.isAuthenticated() ? "<#55FF55>ᴄᴏɴɴᴇᴄᴛᴇᴅ</#55FF55>" : "<#FF5555>ᴅɪsᴄᴏɴɴᴇᴄᴛᴇᴅ</#FF5555>";
            s.sendMessage(WardlyCloudClient.mm("<#535452>━━━━━━</#535452> <gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ · ᴘᴜʀᴇ ᴍʟ</gradient> <#535452>━━━━━━</#535452>"));
            s.sendMessage(WardlyCloudClient.mm("<gradient:#C084FC:#6286FF>ᴄʟᴏᴜᴅ ᴍʟ</gradient> <#555555>»</#555555> " + st
                    + " <#555555>»</#555555> <gray>ᴛᴀʀɪꜰꜰ:</gray> <white>" + cloud.getTariffTier().toUpperCase(Locale.ROOT)
                    + "</white> <#555555>|</#555555> <gray>ᴍᴏᴅᴇʟ:</gray> " + cloud.formatModelBadge(cloud.getPlanTier())));
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "key" -> {
                if (!canReload(s) || args.length < 2) {
                    s.sendMessage(WardlyCloudClient.mm(prefix + "<gray>Использование: /ac key <ключ></gray>"));
                    return true;
                }
                cloud.setLicenseKey(args[1]);
                s.sendMessage(WardlyCloudClient.mm(prefix + "<#8BA6FF>Ключ установлен — переподключение к облаку...</#8BA6FF>"));
            }
            case "model" -> {
                if (!canReload(s)) { s.sendMessage(WardlyCloudClient.mm(prefix + "<#FF5555>Нет прав.</#FF5555>")); return true; }
                if (args.length < 2 || "list".equalsIgnoreCase(args[1])) {
                    String disc = cloud.getTelemetryDiscountPercent() > 0 ? " <#55FF55>(-" + cloud.getTelemetryDiscountPercent() + "%)</#55FF55>" : "";
                    s.sendMessage(WardlyCloudClient.mm("<#535452>━━━━━━</#535452> <gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ ᴍᴏᴅᴇʟs</gradient> <#535452>━━━━━━</#535452>"));
                    s.sendMessage(WardlyCloudClient.mm("<gray>Тариф:</gray> <white>" + cloud.getTariffTier().toUpperCase(Locale.ROOT)
                            + "</white> <#555555>|</#555555> <gray>Модель:</gray> " + cloud.formatModelBadge(cloud.getPlanTier())
                            + " <gray>(квота " + WardlyCloudClient.formatQuotaWeight(cloud.getQuotaWeight()) + "x" + disc + "<gray>)</gray>"));
                    for (WardlyCloudClient.ModelOption m : cloud.getAvailableModels()) {
                        String mark = m.id().equalsIgnoreCase(cloud.getPlanTier()) ? "<#55FF55>●</#55FF55>" : "<#555555>○</#555555>";
                        s.sendMessage(WardlyCloudClient.mm(" " + mark + " " + cloud.formatModelBadge(m.id())
                                + " <dark_gray>(" + m.quotaWeight() + "x)</dark_gray> <gray>- " + m.description() + "</gray>"));
                    }
                    s.sendMessage(WardlyCloudClient.mm("<dark_gray>Переключить: <white>/ac model <имя|auto></white></dark_gray>"));
                    return true;
                }
                cloud.requestModelSwitch(args[1], msg -> Bukkit.getScheduler().runTask(plugin, () -> s.sendMessage(WardlyCloudClient.mm(prefix + msg))));
            }
            case "alerts" -> {
                if (!(s instanceof Player p) || !canAlerts(s)) return true;
                boolean on = cloud.toggleAlerts(p.getUniqueId());
                s.sendMessage(WardlyCloudClient.mm(prefix + (on ? "<#55FF55>Алерты ML включены.</#55FF55>" : "<#FF5555>Алерты ML выключены.</#FF5555>")));
            }
            case "telemetry" -> {
                if (!canReload(s)) return true;
                if (args.length < 2) {
                    boolean en = WardlyConfig.INSTANCE.isTelemetryEnabled();
                    s.sendMessage(WardlyCloudClient.mm(prefix + "<gray>Телеметрия:</gray> " + (en ? "<#55FF55>ВКЛ (-25% расход квоты)</#55FF55>" : "<#FF5555>ВЫКЛ</#FF5555>")));
                    return true;
                }
                if ("on".equalsIgnoreCase(args[1])) {
                    WardlyConfig.INSTANCE.setTelemetryEnabled(true);
                    cloud.sendTelemetryState(true);
                    s.sendMessage(WardlyCloudClient.mm(prefix + "<#55FF55>Телеметрия включена (-25% расход лимитов).</#55FF55>"));
                } else if ("off".equalsIgnoreCase(args[1])) {
                    WardlyConfig.INSTANCE.setTelemetryEnabled(false);
                    cloud.sendTelemetryState(false);
                    s.sendMessage(WardlyCloudClient.mm(prefix + "<#FF5555>Телеметрия выключена.</#FF5555>"));
                }
            }
            case "compare" -> {
                if (!canAlerts(s) || args.length < 2) return true;
                cloud.setCompareModel(args[1]);
                s.sendMessage(WardlyCloudClient.mm(prefix + "<#8BA6FF>Shadow-сравнение:</#8BA6FF> <white>" + args[1].toUpperCase(Locale.ROOT) + "</white>"));
            }
            case "buffer" -> {
                if (!canAlerts(s) || args.length < 2) return true;
                Player t = Bukkit.getPlayerExact(args[1]);
                if (t == null) { s.sendMessage(WardlyCloudClient.mm(prefix + "<#FF5555>Игрок не найден.</#FF5555>")); return true; }
                if (args.length >= 3 && "reset".equalsIgnoreCase(args[2])) {
                    WardlyBufferManager.INSTANCE.resetBuffer(t.getUniqueId());
                    s.sendMessage(WardlyCloudClient.mm(prefix + "<#8BA6FF>Буфер сброшен для</#8BA6FF> <white>" + t.getName() + "</white>"));
                    return true;
                }
                int buf = (args.length >= 3 && "add".equalsIgnoreCase(args[2]))
                        ? WardlyBufferManager.INSTANCE.addBuffer(t.getUniqueId(), 1, "Manual")
                        : WardlyBufferManager.INSTANCE.getBuffer(t.getUniqueId());
                s.sendMessage(WardlyCloudClient.mm(prefix + "<white>" + t.getName() + "</white> <gray>buf=</gray><#F59E0B>" + buf + "</#F59E0B>"));
            }
            case "inspect" -> {
                if (!(s instanceof Player p) || !canAlerts(s) || args.length < 2) return true;
                plugin.getInspectMenu().open(p, args[1], 1);
            }
            case "testban" -> {
                if (!canReload(s) || args.length < 2) return true;
                Player t = Bukkit.getPlayerExact(args[1]);
                if (t == null) return true;
                String anim = args.length >= 3 ? args[2] : WardlyConfig.INSTANCE.getBanAnimation();
                plugin.getPunishmentService().triggerBan(t.getUniqueId(), t.getName(), "ML.Test", anim, true);
                s.sendMessage(WardlyCloudClient.mm(prefix + "<#8BA6FF>Предпросмотр анимации:</#8BA6FF> <white>" + anim + "</white>"));
            }
            case "reload" -> {
                if (!canReload(s)) return true;
                WardlyConfig.INSTANCE.reload();
                s.sendMessage(WardlyCloudClient.mm(prefix + "<#55FF55>wardly.yml перезагружен!</#55FF55>"));
            }
            default -> s.sendMessage(WardlyCloudClient.mm(prefix + "<gray>Команды: /ac <status|key|model|alerts|buffer|inspect|compare|telemetry|reload|testban></gray>"));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] args) {
        if (args.length == 1) {
            return List.of("status", "key", "model", "alerts", "buffer", "inspect", "compare", "telemetry", "reload", "testban");
        }
        if (args.length == 2) {
            return switch (args[0].toLowerCase(Locale.ROOT)) {
                case "model" -> {
                    var l = new ArrayList<>(plugin.getCloudClient().getAvailableModelIds());
                    l.add("auto");
                    yield l;
                }
                case "compare" -> {
                    var l = new ArrayList<>(plugin.getCloudClient().getAvailableModelIds());
                    l.add("off");
                    yield l;
                }
                case "telemetry" -> List.of("on", "off");
                case "buffer", "inspect", "testban" -> Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
                default -> List.of();
            };
        }
        if (args.length == 3 && "buffer".equalsIgnoreCase(args[0])) return List.of("reset", "add");
        if (args.length == 3 && "testban".equalsIgnoreCase(args[0])) return List.of("meteor", "levitate", "lightning", "none");
        return List.of();
    }
}
