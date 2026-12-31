package ac.grim.grimac.command.commands;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.command.BuildableCommand;
import ac.grim.grimac.platform.api.manager.cloud.CloudPlatformCommandArguments;
import ac.grim.grimac.platform.api.player.PlatformPlayer;
import ac.grim.grimac.platform.api.sender.Sender;
import ac.grim.grimac.utils.anticheat.MessageUtil;
import ac.grim.grimac.wardly.FakePlayerManager;
import ac.grim.grimac.wardly.OverheadStatsManager;
import ac.grim.grimac.wardly.PunishmentService;
import ac.grim.grimac.wardly.WardlyAtlasRecorder;
import ac.grim.grimac.wardly.WardlyBufferManager;
import ac.grim.grimac.wardly.WardlyCloudClient;
import ac.grim.grimac.wardly.WardlyConfig;
import ac.grim.grimac.wardly.WardlyMLManager;
import org.incendo.cloud.CommandManager;
import org.incendo.cloud.context.CommandContext;
import org.incendo.cloud.description.Description;
import org.incendo.cloud.parser.standard.StringParser;
import org.incendo.cloud.permission.Permission;
import org.incendo.cloud.permission.PredicatePermission;
import org.incendo.cloud.suggestion.SuggestionProvider;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class WardlyCommand implements BuildableCommand {

    private volatile CommandManager<Sender> commandManager;
    private final AtomicBoolean trainRegistered = new AtomicBoolean(false);

    @Override
    public void register(CommandManager<Sender> commandManager, CloudPlatformCommandArguments arguments) {
        this.commandManager = commandManager;
        var root = commandManager.commandBuilder("wardlyac", "ac");

        commandManager.command(
                root.literal("status", Description.of("Show WardlyAC Layer 0 + Layer 1 status"))
                        .permission("grim.alerts")
                        .handler(this::handleStatus)
        );

        commandManager.command(
                root.literal("key", Description.of("Set WardlyAC Cloud License Key"))
                        .permission("grim.reload")
                        .required("licenseKey", StringParser.stringParser())
                        .handler(this::handleKey)
        );

        commandManager.command(
                root.literal("model", Description.of("View or switch active WardlyAC ML model"))
                        .permission("grim.reload")
                        .optional("modelName", StringParser.stringParser(),
                                SuggestionProvider.blockingStrings((ctx, input) -> {
                                    var list = new java.util.ArrayList<>(WardlyMLManager.INSTANCE.getCloudClient().getAvailableModelIds());
                                    if (!list.contains("auto")) list.add("auto");
                                    return list;
                                }))
                        .handler(this::handleModel)
        );

        // /ac train is NOT registered for regular license keys; it is registered dynamically
        // only when the cloud authenticates an admin key (can_train=true).
        WardlyMLManager.INSTANCE.getCloudClient().setOnCanTrainChanged(this::syncTrainCommand);
        syncTrainCommand();

        commandManager.command(
                root.literal("fakeplayer", Description.of("Spawn or remove NPC bot for ML testing"))
                        .permission("grim.alerts")
                        .required("action", StringParser.stringParser(),
                                SuggestionProvider.suggestingStrings("spawn", "strafe", "pvp", "fly", "sphere", "remove", "clear"))
                        .handler(this::handleFakePlayer)
        );

        commandManager.command(
                root.literal("inspect", Description.of("Open ML inspection GUI for a player"))
                        .permission("grim.alerts")
                        .required("target", StringParser.stringParser(),
                                SuggestionProvider.blockingStrings((ctx, input) ->
                                        GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()
                                                .stream().map(PlatformPlayer::getName).toList()))
                        .handler(this::handleInspect)
        );

        commandManager.command(
                root.literal("compare", Description.of("Toggle shadow comparison model in alerts"))
                        .permission("grim.alerts")
                        .required("model", StringParser.stringParser(),
                                SuggestionProvider.blockingStrings((ctx, input) -> {
                                    var list = new java.util.ArrayList<>(WardlyMLManager.INSTANCE.getCloudClient().getAvailableModelIds());
                                    if (!list.contains("off")) list.add("off");
                                    return list;
                                }))
                        .handler(this::handleCompare)
        );

        commandManager.command(
                root.literal("tags", Description.of("Toggle admin-only ML stats above players (1m/5m/10m)"))
                        .permission("grim.alerts")
                        .handler(this::handleTags)
        );

        commandManager.command(
                root.literal("telemetry", Description.of("View or toggle Atlas PvP telemetry"))
                        .permission("grim.reload")
                        .optional("action", StringParser.stringParser(),
                                SuggestionProvider.suggestingStrings("on", "off"))
                        .optional("confirm", StringParser.stringParser(),
                                SuggestionProvider.suggestingStrings("confirm"))
                        .handler(this::handleTelemetry)
        );

        commandManager.command(
                root.literal("reload", Description.of("Reload wardly.yml config"))
                        .permission("grim.reload")
                        .handler(this::handleReload)
        );

        commandManager.command(
                root.literal("buffer", Description.of("Check or reset player VL buffer"))
                        .permission("grim.alerts")
                        .required("target", StringParser.stringParser(),
                                SuggestionProvider.blockingStrings((ctx, input) ->
                                        GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()
                                                .stream().map(PlatformPlayer::getName).toList()))
                        .optional("action", StringParser.stringParser(),
                                SuggestionProvider.suggestingStrings("reset", "add"))
                        .handler(this::handleBuffer)
        );

        commandManager.command(
                root.literal("testban", Description.of("Preview ban animation on a player"))
                        .permission("grim.reload")
                        .required("target", StringParser.stringParser(),
                                SuggestionProvider.blockingStrings((ctx, input) ->
                                        GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()
                                                .stream().map(PlatformPlayer::getName).toList()))
                        .optional("animation", StringParser.stringParser(),
                                SuggestionProvider.suggestingStrings("meteor", "levitate", "lightning", "none"))
                        .handler(this::handleTestBan)
        );
    }

    private void syncTrainCommand() {
        CommandManager<Sender> mgr = this.commandManager;
        if (mgr == null) return;
        boolean allowed = WardlyMLManager.INSTANCE.getCloudClient().canTrain();
        GrimAPI.INSTANCE.getScheduler().getGlobalRegionScheduler().run(GrimAPI.INSTANCE.getGrimPlugin(), () -> {
            if (allowed && trainRegistered.compareAndSet(false, true)) {
                var root = mgr.commandBuilder("wardlyac", "ac");
                mgr.command(
                        root.literal("train", Description.of("Record ML dataset for player"))
                                .permission(Permission.allOf(
                                        Permission.of("grim.alerts"),
                                        PredicatePermission.of(sender -> WardlyMLManager.INSTANCE.getCloudClient().canTrain())
                                ))
                                .required("target", StringParser.stringParser(),
                                        SuggestionProvider.blockingStrings((ctx, input) ->
                                                GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()
                                                        .stream().map(PlatformPlayer::getName).toList()))
                                .required("mode", StringParser.stringParser(),
                                        SuggestionProvider.suggestingStrings("legit", "cheat", "killaura", "trigger", "crystal", "anchor", "test", "stop"))
                                .optional("label", StringParser.stringParser(),
                                        SuggestionProvider.suggestingStrings("cheat", "legit"))
                                .handler(this::handleTrain)
                );
            }
            WardlyMLManager.INSTANCE.refreshPlayerCommands();
        });
    }

    private void handleTelemetry(@NotNull CommandContext<Sender> ctx) {
        Sender s = ctx.sender();
        WardlyAtlasRecorder rec = WardlyAtlasRecorder.INSTANCE;
        WardlyCloudClient cloud = WardlyMLManager.INSTANCE.getCloudClient();
        String action = ctx.getOrDefault("action", "").toLowerCase();
        String confirm = ctx.getOrDefault("confirm", "").toLowerCase();

        if (action.isEmpty()) {
            String state = rec.isTelemetryEnabled() ? "<#55FF55>ВКЛ (-25% расход квоты)" : "<#FF5555>ВЫКЛ";
            double kb = rec.getBytesUploaded() / 1024.0;
            s.sendMessage(MessageUtil.miniMessage("<gradient:#7ED5FF:#6286FF>WardlyAC Telemetry</gradient> <dark_gray>»</dark_gray> " + state));
            s.sendMessage(MessageUtil.miniMessage("<gray>Тариф:</gray> <white>" + cloud.getTariffTier().toUpperCase()
                    + "</white> <dark_gray>|</dark_gray> <gray>Модель:</gray> <white>" + cloud.getPlanTier().toUpperCase()
                    + "</white> <dark_gray>(" + WardlyCloudClient.formatQuotaWeight(cloud.getQuotaWeight()) + "x квота)</dark_gray> <dark_gray>|</dark_gray> <gray>Клипов:</gray> <white>" + rec.getClipsUploaded() + "</white>"));
            s.sendMessage(MessageUtil.miniMessage("<gray>Чанков отправлено:</gray> <white>" + rec.getChunksUploaded() + "</white> <dark_gray>|</dark_gray> <gray>Кэш (пропущено):</gray> <white>" + rec.getChunksDeduplicated() + "</white> <dark_gray>|</dark_gray> <gray>Трафик:</gray> <white>" + String.format("%.1f KB", kb) + "</white>"));
            s.sendMessage(MessageUtil.miniMessage("<dark_gray>Уходят только PvP-окна с AC >= 20% и чанки вокруг боя (без чата/паролей).</dark_gray>"));
            return;
        }

        if ("on".equals(action)) {
            rec.setTelemetryEnabled(true);
            WardlyConfig.INSTANCE.setTelemetryEnabled(true);
            cloud.sendTelemetryState(true);
            s.sendMessage(MessageUtil.miniMessage("<#55FF55>[Atlas] Telemetry включена.</#55FF55> <gray>Активна скидка <green>-25%</green> к расходу квоты (PRO 1.5x, FLASH 0.75x) и доступ к Pro на Free.</gray>"));
            return;
        }

        if ("off".equals(action)) {
            if (!"confirm".equals(confirm)) {
                s.sendMessage(MessageUtil.miniMessage("<#FFAA00>[Atlas] Вы точно хотите выключить telemetry?</#FFAA00>"));
                s.sendMessage(MessageUtil.miniMessage("<gray>На FREE это переключит модель с <yellow>Pro</yellow> на <aqua>Flash</aqua>. На LITE/PRO модель Pro останется, но отключится бонус <green>-25%</green> к расходу квоты (PRO станет 2x вместо 1.5x).</gray>"));
                s.sendMessage(MessageUtil.miniMessage("<gray>Подтвердить:</gray> <white>/ac telemetry off confirm</white>"));
                return;
            }
            rec.setTelemetryEnabled(false);
            WardlyConfig.INSTANCE.setTelemetryEnabled(false);
            cloud.sendTelemetryState(false);
            s.sendMessage(MessageUtil.miniMessage("<#FF5555>[Atlas] Telemetry выключена.</#FF5555>"));
            return;
        }

        s.sendMessage(MessageUtil.miniMessage("<gray>Использование:</gray> <white>/ac telemetry [on|off]</white>"));
    }

    private void handleStatus(@NotNull CommandContext<Sender> ctx) {
        Sender s = ctx.sender();
        WardlyCloudClient cloud = WardlyMLManager.INSTANCE.getCloudClient();
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        String mlStatus = cloud.isAuthenticated()
                ? cfg.getMsg("status-connected", "<#55FF55>ᴄᴏɴɴᴇᴄᴛᴇᴅ</#55FF55>")
                : cfg.getMsg("status-disconnected", "<#FF5555>ᴅɪsᴄᴏɴɴᴇᴄᴛᴇᴅ</#FF5555>");
        String modelBadge = cloud.formatModelBadge(cloud.getPlanTier());
        String tariffUpper = cloud.getTariffTier().toUpperCase();

        List<String> lines = cfg.getMsgList("status", List.of(
                "<#535452>━━━━━━</#535452> <gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ sᴛᴀᴛᴜs</gradient> <#535452>━━━━━━</#535452>",
                "<gradient:#7ED5FF:#6286FF>ʟᴀʏᴇʀ 0 · ɢʀɪᴍ</gradient> <#555555>»</#555555> <#55FF55>ᴀᴄᴛɪᴠᴇ</#55FF55>",
                "<gradient:#C084FC:#6286FF>ʟᴀʏᴇʀ 1 · ᴍʟ</gradient> <#555555>»</#555555> %ml_status% <#555555>»</#555555> <gray>ᴛᴀʀɪꜰꜰ:</gray> <white>%tariff%</white> <#555555>|</#555555> <gray>ᴍᴏᴅᴇʟ:</gray> %model%",
                "<gray>ᴛʀᴀɪɴ sᴇssɪᴏɴs:</gray> <white>%train_count%</white> <#555555>»</#555555> <gray>ꜰᴀᴋᴇᴘʟᴀʏᴇʀs:</gray> <white>%fake_count%</white>"
        ));
        for (String line : lines) {
            s.sendMessage(MessageUtil.miniMessage(line
                    .replace("%ml_status%", mlStatus)
                    .replace("%tariff%", tariffUpper)
                    .replace("%model%", modelBadge)
                    .replace("%train_count%", String.valueOf(WardlyMLManager.INSTANCE.getActiveTrainCount()))
                    .replace("%fake_count%", String.valueOf(WardlyMLManager.INSTANCE.getFakePlayerManager().getActiveCount()))));
        }
    }

    private void handleModel(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        WardlyCloudClient cloud = WardlyMLManager.INSTANCE.getCloudClient();
        String prefix = WardlyConfig.INSTANCE.getMsg("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        String requested = ctx.getOrDefault("modelName", "").trim().toLowerCase();

        if (requested.isEmpty() || requested.equals("list")) {
            String activeBadge = cloud.formatModelBadge(cloud.getPlanTier());
            sender.sendMessage(MessageUtil.miniMessage(
                    "<#535452>━━━━━━</#535452> <gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ ᴍᴏᴅᴇʟs</gradient> <#535452>━━━━━━</#535452>"));
            String discTag = cloud.getTelemetryDiscountPercent() > 0
                    ? " <#55FF55>(-" + cloud.getTelemetryDiscountPercent() + "%)</#55FF55>"
                    : "";
            sender.sendMessage(MessageUtil.miniMessage(
                    "<gray>Тариф ключа:</gray> <white>" + cloud.getTariffTier().toUpperCase()
                            + "</white> <#555555>|</#555555> <gray>Активная модель:</gray> " + activeBadge
                            + " <gray>(" + cloud.getWindowTicks() + "t, квота "
                            + WardlyCloudClient.formatQuotaWeight(cloud.getQuotaWeight()) + "x" + discTag + "<gray>)</gray>"));
            List<WardlyCloudClient.ModelOption> models = cloud.getAvailableModels();
            if (models.isEmpty()) {
                sender.sendMessage(MessageUtil.miniMessage(
                        "<gray>Список моделей загрузится после подключения к облаку (/ac status).</gray>"));
            } else {
                sender.sendMessage(MessageUtil.miniMessage("<gray>Доступные модели:</gray>"));
                for (WardlyCloudClient.ModelOption m : models) {
                    boolean active = m.id().equalsIgnoreCase(cloud.getPlanTier());
                    String mark = active ? "<#55FF55>●</#55FF55>" : "<#555555>○</#555555>";
                    String tag = "legacy".equalsIgnoreCase(m.status())
                            ? " <#9CA3AF>[LEGACY]</#9CA3AF>"
                            : "experimental".equalsIgnoreCase(m.status())
                            ? " <#4ADE80>[TEST]</#4ADE80>"
                            : "";
                    String badge = cloud.formatModelBadge(m.id());
                    sender.sendMessage(MessageUtil.miniMessage(
                            " " + mark + " " + badge + tag
                                    + " <dark_gray>(" + m.windowTicks() + "t, " + m.quotaWeight() + "x)</dark_gray>"
                                    + (m.description().isEmpty() ? "" : " <gray>- " + m.description() + "</gray>")));
                }
            }
            sender.sendMessage(MessageUtil.miniMessage(
                    "<dark_gray>Переключить: <white>/ac model <название|auto></white></dark_gray>"));
            return;
        }

        cloud.requestModelSwitch(requested, msg ->
                sender.sendMessage(MessageUtil.miniMessage(prefix + msg)));
    }

    private void handleKey(@NotNull CommandContext<Sender> ctx) {
        String key = ctx.get("licenseKey");
        WardlyMLManager.INSTANCE.getCloudClient().setLicenseKey(key);
        ctx.sender().sendMessage(MessageUtil.miniMessage(
                WardlyConfig.INSTANCE.getMsg("key-set", "<#8BA6FF>Ключ установлен — переподключение к облаку...</#8BA6FF>")));
    }

    private void handleTrain(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        String targetName = ctx.get("target");
        String mode = ctx.<String>get("mode").toLowerCase();
        String label = ctx.<String>optional("label").map(String::toLowerCase).orElse(null);

        PlatformPlayer target = GrimAPI.INSTANCE.getPlatformPlayerFactory().getFromName(targetName);
        if (target == null) {
            sender.sendMessage(MessageUtil.miniMessage(
                    cfg.getMsg("player-not-found", "<#FF5555>Игрок не найден:</#FF5555> <white>%player%</white>")
                            .replace("%player%", targetName)));
            return;
        }

        if (mode.equals("stop") || mode.equals("off")) {
            boolean connected = WardlyMLManager.INSTANCE.getCloudClient().isAuthenticated();
            int flushed = WardlyMLManager.INSTANCE.stopTraining(target.getUniqueId());
            if (!connected && flushed > 0) {
                sender.sendMessage(MessageUtil.miniMessage(
                        cfg.getMsg("train-no-cloud-stop", "<#FF5555>Обучение остановлено, но облако не подключено — %count% записей не отправлены!</#FF5555>")
                                .replace("%count%", String.valueOf(flushed))));
            } else {
                sender.sendMessage(MessageUtil.miniMessage(
                        cfg.getMsg("train-stopped", "<#8BA6FF>Запись остановлена для</#8BA6FF> <white>%player%</white> <gray>(отправлено %count%)</gray>")
                                .replace("%player%", target.getName())
                                .replace("%count%", String.valueOf(flushed))));
            }
            return;
        }

        if (!WardlyMLManager.INSTANCE.getCloudClient().isAuthenticated()) {
            sender.sendMessage(MessageUtil.miniMessage(
                    cfg.getMsg("no-cloud", "<#FF5555>Облако не подключено! Введите /ac key <ключ></#FF5555>")));
            return;
        }

        // Universal legit mode: records KillAura + Trigger + Crystal + Anchor legit simultaneously
        if (mode.equals("legit") && label == null) {
            WardlyMLManager.INSTANCE.startTrainingAllLegit(target.getUniqueId());
            sender.sendMessage(MessageUtil.miniMessage(
                    cfg.getMsg("train-started", "<#8BA6FF>Запись</#8BA6FF> <#535452>[%mode%<#535452>] для <white>%player%</white>")
                            .replace("%mode%", "<#55FF55>ᴀʟʟ ʟᴇɢɪᴛ (ᴋɪʟʟᴀᴜʀᴀ+ᴛʀɪɢɢᴇʀ+ᴄʀʏsᴛᴀʟ+ᴀɴᴄʜᴏʀ)</#55FF55>")
                            .replace("%player%", target.getName())));
            return;
        }

        // Short cheat alias -> killaura cheat
        if (mode.equals("cheat") && label == null) {
            WardlyMLManager.INSTANCE.startTrainingModule(target.getUniqueId(), "killaura", "cheat");
            sender.sendMessage(MessageUtil.miniMessage(
                    cfg.getMsg("train-started", "<#8BA6FF>Запись</#8BA6FF> <#535452>[%mode%<#535452>] для <white>%player%</white>")
                            .replace("%mode%", "<#FF5555>ᴋɪʟʟᴀᴜʀᴀ ᴄʜᴇᴀᴛ</#FF5555>")
                            .replace("%player%", target.getName())));
            return;
        }

        // Module-specific mode: /ac train <player> <killaura|trigger|crystal|anchor|test> <cheat|legit>
        if (mode.equals("killaura") || mode.equals("trigger") || mode.equals("crystal") || mode.equals("anchor") || mode.equals("test")) {
            if (label == null || (!label.equals("cheat") && !label.equals("legit"))) {
                sender.sendMessage(MessageUtil.miniMessage(
                        "<#FF5555>Укажите метку: /ac train " + target.getName() + " " + mode + " <cheat|legit></#FF5555>"));
                return;
            }
            WardlyMLManager.INSTANCE.startTrainingModule(target.getUniqueId(), mode, label);
            String color = label.equals("cheat") ? "<#FF5555>" : "<#55FF55>";
            String endColor = label.equals("cheat") ? "</#FF5555>" : "</#55FF55>";
            sender.sendMessage(MessageUtil.miniMessage(
                    cfg.getMsg("train-started", "<#8BA6FF>Запись</#8BA6FF> <#535452>[%mode%<#535452>] для <white>%player%</white>")
                            .replace("%mode%", color + mode.toUpperCase() + " " + label.toUpperCase() + endColor)
                            .replace("%player%", target.getName())));
            return;
        }

        sender.sendMessage(MessageUtil.miniMessage(
                "<#FF5555>Использование: /ac train <игрок> <legit|cheat|stop> или /ac train <игрок> <killaura|trigger|crystal|anchor> <cheat|legit></#FF5555>"));
    }

    private void handleFakePlayer(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        String action = ctx.<String>get("action").toLowerCase();
        FakePlayerManager fpm = WardlyMLManager.INSTANCE.getFakePlayerManager();

        if (action.equals("remove") || action.equals("clear")) {
            int removed = fpm.removeAll();
            sender.sendMessage(MessageUtil.miniMessage(
                    cfg.getMsg("fakeplayer-removed", "<#8BA6FF>Удалено ꜰᴀᴋᴇᴘʟᴀʏᴇʀ:</#8BA6FF> <white>%count%</white>")
                            .replace("%count%", String.valueOf(removed))));
            return;
        }

        if (!sender.isPlayer()) {
            sender.sendMessage(MessageUtil.miniMessage("<#FF5555>Эту команду нужно вызывать от имени игрока!</#FF5555>"));
            return;
        }

        PlatformPlayer player = sender.getPlatformPlayer();
        FakePlayerManager.BotMode mode = switch (action) {
            case "strafe" -> FakePlayerManager.BotMode.STRAFE;
            case "pvp" -> FakePlayerManager.BotMode.PVP;
            case "fly" -> FakePlayerManager.BotMode.FLY;
            case "sphere" -> FakePlayerManager.BotMode.SPHERE;
            default -> FakePlayerManager.BotMode.STATIC;
        };
        FakePlayerManager.FakeBot bot = fpm.spawnFakePlayer(player, mode, 0.0);
        String modeDesc = switch (mode) {
            case STRAFE -> "(кружится по кругу)";
            case PVP -> "(прыгает и стрейфится)";
            case FLY -> "(летает вокруг и по высоте)";
            case SPHERE -> "(3D-сфера со всех сторон)";
            default -> "(стоит на месте)";
        };
        sender.sendMessage(MessageUtil.miniMessage(
                cfg.getMsg("fakeplayer-spawned", "<#8BA6FF>Заспавнен ꜰᴀᴋᴇᴘʟᴀʏᴇʀ</#8BA6FF> <white>%bot%</white> <gray>%mode%</gray>")
                        .replace("%bot%", bot.name)
                        .replace("%mode%", modeDesc)));
    }

    private void handleInspect(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        if (!sender.isPlayer()) {
            sender.sendMessage(MessageUtil.miniMessage("<#FF5555>Эту команду нужно вызывать от имени игрока!</#FF5555>"));
            return;
        }
        var service = WardlyMLManager.INSTANCE.getInspectMenuService();
        if (service == null) {
            sender.sendMessage(MessageUtil.miniMessage("<#FF5555>Inspect GUI недоступен на этой платформе.</#FF5555>"));
            return;
        }
        String targetName = ctx.get("target");
        PlatformPlayer viewer = sender.getPlatformPlayer();
        sender.sendMessage(MessageUtil.miniMessage(
                WardlyConfig.INSTANCE.getMsg("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ")
                        + "<#8BA6FF>Загрузка ᴍʟ-истории для</#8BA6FF> <white>" + targetName + "</white><gray>...</gray>"));
        service.openInspectMenu(viewer, targetName, 1);
    }

    private void handleCompare(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        String raw = ((String) ctx.get("model")).trim().toLowerCase();
        WardlyCloudClient cloud = WardlyMLManager.INSTANCE.getCloudClient();
        String prefix = WardlyConfig.INSTANCE.getMsg("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");

        if (raw.equals("off") || raw.equals("none")) {
            cloud.setCompareModel("off");
            sender.sendMessage(MessageUtil.miniMessage(prefix + "<gray>Режим сравнения моделей <red>выключен</red>.</gray>"));
            return;
        }
        if (raw.equals(cloud.getPlanTier().toLowerCase())) {
            sender.sendMessage(MessageUtil.miniMessage(prefix + "<#FFAA00>Модель " + raw.toUpperCase() + " уже активна как основная.</#FFAA00>"));
            return;
        }
        cloud.setCompareModel(raw);
        sender.sendMessage(MessageUtil.miniMessage(
                prefix + "<#8BA6FF>Теневое сравнение включено:</#8BA6FF> <white>" + cloud.getPlanTier().toUpperCase()
                        + "</white> <gray>+ shadow</gray> <green>" + raw.toUpperCase() + "</green>"));
    }

    private void handleTags(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        String prefix = WardlyConfig.INSTANCE.getMsg("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        if (!sender.isPlayer()) {
            sender.sendMessage(MessageUtil.miniMessage(prefix + "<#FF5555>Эту команду нужно вызывать от имени игрока!</#FF5555>"));
            return;
        }
        PlatformPlayer viewer = sender.getPlatformPlayer();
        boolean enabled = OverheadStatsManager.INSTANCE.toggleViewer(viewer.getUniqueId());
        if (enabled) {
            sender.sendMessage(MessageUtil.miniMessage(
                    prefix + "<#8BA6FF>ML-индикаторы над игроками (1м/5м/10м):</#8BA6FF> <#55FF55>ВКЛЮЧЕНЫ</#55FF55>"));
        } else {
            sender.sendMessage(MessageUtil.miniMessage(
                    prefix + "<#8BA6FF>ML-индикаторы над игроками:</#8BA6FF> <#FF5555>ВЫКЛЮЧЕНЫ</#FF5555>"));
        }
    }

    private void handleReload(@NotNull CommandContext<Sender> ctx) {
        WardlyConfig.INSTANCE.reload();
        String prefix = WardlyConfig.INSTANCE.getMsg("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        ctx.sender().sendMessage(MessageUtil.miniMessage(prefix + "<#55FF55>wardly.yml перезагружен!</#55FF55>"));
    }

    private void handleBuffer(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        String prefix = WardlyConfig.INSTANCE.getMsg("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        String targetName = ctx.get("target");
        PlatformPlayer target = GrimAPI.INSTANCE.getPlatformPlayerFactory().getFromName(targetName);
        if (target == null) {
            sender.sendMessage(MessageUtil.miniMessage(prefix + "<#FF5555>Игрок не найден:</#FF5555> <white>" + targetName + "</white>"));
            return;
        }
        String action = ctx.getOrDefault("action", "").toLowerCase();
        if ("reset".equals(action)) {
            WardlyBufferManager.INSTANCE.resetBuffer(target.getUniqueId());
            sender.sendMessage(MessageUtil.miniMessage(prefix + "<#8BA6FF>Буфер сброшен для</#8BA6FF> <white>" + target.getName() + "</white>"));
            return;
        }
        int buf = "add".equals(action)
                ? WardlyBufferManager.INSTANCE.addBuffer(target.getUniqueId(), 1, "Manual")
                : WardlyBufferManager.INSTANCE.getBuffer(target.getUniqueId());
        double red = WardlyBufferManager.INSTANCE.getDamageReducePercent(buf);
        double inc = WardlyBufferManager.INSTANCE.getDamageIncreasePercent(buf);
        sender.sendMessage(MessageUtil.miniMessage(
                String.format(java.util.Locale.US,
                        "%s<white>%s</white> <gray>buf=</gray><#F59E0B>%d</#F59E0B><#555555>/%d</#555555> <dark_gray>|</dark_gray> <gray>урон -%.0f%% / по нему +%.0f%%</gray>",
                        prefix, target.getName(), buf, WardlyConfig.INSTANCE.getBanBuffer(), red, inc)));
    }

    private void handleTestBan(@NotNull CommandContext<Sender> ctx) {
        Sender sender = ctx.sender();
        String prefix = WardlyConfig.INSTANCE.getMsg("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        String targetName = ctx.get("target");
        PlatformPlayer target = GrimAPI.INSTANCE.getPlatformPlayerFactory().getFromName(targetName);
        if (target == null) {
            sender.sendMessage(MessageUtil.miniMessage(prefix + "<#FF5555>Игрок не найден:</#FF5555> <white>" + targetName + "</white>"));
            return;
        }
        PunishmentService ps = WardlyMLManager.INSTANCE.getPunishmentService();
        if (ps == null) {
            sender.sendMessage(MessageUtil.miniMessage(prefix + "<#FF5555>PunishmentService недоступен.</#FF5555>"));
            return;
        }
        String anim = ctx.getOrDefault("animation", WardlyConfig.INSTANCE.getBanAnimation());
        ps.triggerBan(target.getUniqueId(), target.getName(), "ML.Test", anim);
        sender.sendMessage(MessageUtil.miniMessage(
                prefix + "<#8BA6FF>Запущена анимация бана</#8BA6FF> <white>" + anim + "</white> <gray>для</gray> <white>" + target.getName() + "</white>"));
    }
}
