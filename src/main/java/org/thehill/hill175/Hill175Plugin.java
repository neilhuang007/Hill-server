package org.thehill.hill175;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.auth.IdentityLinker;
import org.thehill.hill175.auth.IdentityLinkerFactory;
import org.thehill.hill175.auth.PasswordHasher;
import org.thehill.hill175.access.AccessControl;
import org.thehill.hill175.auth.sso.MicrosoftSsoService;
import org.thehill.hill175.auth.sso.SsoConfig;
import org.thehill.hill175.command.CommandModule;
import org.thehill.hill175.competition.CampusBuildCommands;
import org.thehill.hill175.competition.CampusWorldEdit;
import org.thehill.hill175.competition.CompetitionModule;
import org.thehill.hill175.data.CompetitionStore;
import org.thehill.hill175.data.SurvivalInventoryStore;
import org.thehill.hill175.data.YamlCompetitionStore;
import org.thehill.hill175.listener.ServerListener;
import org.thehill.hill175.listener.ServerListBrand;
import org.thehill.hill175.ui.HubNpcModule;
import org.thehill.hill175.ui.InstructionText;
import org.thehill.hill175.ui.MenuModule;
import org.thehill.hill175.world.WorldModule;
import org.thehill.hill175.site.CampusSiteServer;
import org.thehill.hill175.monitoring.DailyCounters;
import org.thehill.hill175.backup.CampusBackupService;
import org.thehill.hill175.backup.CampusRecoveryService;
import org.thehill.hill175.backup.CampusRecoveryPreview;
import org.thehill.hill175.listener.CampusSafetyListener;
import org.thehill.hill175.ui.BuildingLocationService;
import org.thehill.hill175.ui.CampusMapMenu;
import org.thehill.hill175.ui.CampusMapPack;
import org.thehill.hill175.ui.CampusWorkshop;
import org.thehill.hill175.undo.CampusUndoService;
import org.thehill.hill175.world.OfficialCampusMapRenderer;
import org.thehill.hill175.download.PersonalCampusSnapshot;
import org.thehill.hill175.download.StudentMapDownloadService;
import org.thehill.hill175.replay.BuildRecorder;
import org.thehill.hill175.replay.BuildReplayViewer;
import org.thehill.hill175.replay.IncidentReplayService;
import org.thehill.hill175.replay.PacketReplayService;
import org.thehill.hill175.blueprint.BlueprintService;
import org.thehill.hill175.party.PartyCommands;
import org.thehill.hill175.party.PartyService;
import org.thehill.hill175.moderation.SchoolChatSafety;
import org.thehill.hill175.minigames.hub.HubMinigames;

import java.util.List;
import java.util.Objects;
import java.io.IOException;
import java.io.UncheckedIOException;

public final class Hill175Plugin extends JavaPlugin {
    private CompetitionStore store;
    private CompetitionModule competition;
    private HubNpcModule hubNpcs;
    private HubMinigames minigames;
    private WorldModule worlds;
    private MicrosoftSsoService schoolIdentity;
    private CampusSiteServer campusSite;
    private DailyCounters gameActivity;
    private MenuModule menus;
    private org.thehill.hill175.ui.PlayerActions actions;
    private CampusRecoveryService campusBackups;
    private CampusRecoveryPreview recoveryPreview;
    private BuildingLocationService locations;
    private CampusMapMenu campusMap;
    private CampusUndoService campusUndo;
    private AccessControl access;
    private StudentMapDownloadService studentDownloads;
    private BuildRecorder buildRecorder;
    private BuildReplayViewer buildReplayViewer;
    private IncidentReplayService incidentReplay;
    private PacketReplayService packetReplay;
    private BlueprintService blueprint;
    private PartyService parties;
    private CampusWorldEdit campusWorldEdit;
    private Runnable unsubscribeBedrockPing;

    @Override
    public void onEnable() {
        try {
            CampusBackupService.applyPendingRestore(this);
            initialize();
        } catch (RuntimeException exception) {
            stopAfterStartupFailure(exception);
        }
    }

    private void initialize() {
        saveDefaultConfig();
        getConfig().options().copyDefaults(true);
        var microsoftConfig = SsoConfig.fromEnvironment(System.getenv());
        IdentityLinker identityLinker = null;
        if (microsoftConfig.isPresent()) {
            try {
                schoolIdentity = new MicrosoftSsoService(microsoftConfig.orElseThrow(),
                        getDataFolder().toPath().resolve("school-identities.json"));
            } catch (IOException exception) {
                throw new UncheckedIOException("Cannot start Microsoft school verification safely.", exception);
            }
        } else {
            identityLinker = IdentityLinkerFactory.create(getConfig());
            getLogger().warning("DEVELOPMENT AUTHENTICATION IS ACTIVE: any unregistered offline nickname can be claimed while registration is open.");
        }

        boolean personalCampuses = getConfig().getBoolean("personal-campus.enabled", true);
        if (personalCampuses) {
            BlueprintService.prepareTemplate(this);
            getConfig().set("people.structure-file", "");
            getConfig().set("people.require-template", true);
        }
        worlds = new WorldModule(this);
        worlds.initialize();

        store = new YamlCompetitionStore(getDataFolder(), getLogger());
        competition = new CompetitionModule(
                this,
                store,
                worlds,
                new PasswordHasher(),
                identityLinker,
                schoolIdentity
        );
        try {
            access = new AccessControl(this, getDataFolder().toPath().resolve("moderation.json"),
                    competition::isAuthenticated, competition::admitAdministrator, schoolIdentity == null ? null : schoolIdentity::nameLookup);
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot start staff roles and moderation safely.", exception);
        }
        access.displayNameChanged(competition::displayRoleName);
        competition.admission(access::authenticated);
        competition.accessAllowed(access::allowed);
        if (schoolIdentity != null) {
            schoolIdentity.admissionGuard(access::requireSchoolAdmission);
            schoolIdentity.administratorGrant(access::hasAdministratorGrant);
        }
        SchoolChatSafety chatSafety = new SchoolChatSafety(this, competition::isAuthenticated);
        competition.textAllowed(chatSafety::allows);
        if (personalCampuses) {
            blueprint = new BlueprintService(this, store, competition, worlds);
            blueprint.textAllowed(chatSafety::allows);
            blueprint.initialize();
            if (blueprint.ready()) getLogger().info("Personal campuses and blueprint ready at update #" + blueprint.latestUpdate() + ".");
            parties = new PartyService(this, competition, store, worlds,
                    blueprint::ensureCanCreateBranch, blueprint::registerBranch,
                    entry -> !blueprint.isRegistered(entry) || blueprint.isFrozen(entry));
            competition.personalCampuses(parties, blueprint);
        }
        if (!personalCampuses && worlds.sharedCampusEntry().isPresent()) {
            campusBackups = new CampusRecoveryService(this, competition::isAuthenticated);
            campusBackups.initialize(worlds);
        }
        if (schoolIdentity != null) {
            // Session construction validates the configured Java login mode and Floodgate before opening the endpoint.
            try {
                schoolIdentity.start();
            } catch (IOException exception) {
                throw new UncheckedIOException("Cannot open Microsoft school verification safely.", exception);
            }
        }
        try {
            // The campus tour's staff dashboard reads this file; see docs/operations/campus-website.md.
            gameActivity = new DailyCounters(getDataFolder().toPath().resolve("activity").resolve("game.tsv"), getLogger());
        } catch (IOException exception) {
            getLogger().log(java.util.logging.Level.WARNING, "Game activity tracking could not start. Player admission is unaffected.", exception);
        }
        if (getConfig().getBoolean("campus-site.enabled", false)) {
            campusSite = new CampusSiteServer(getConfig().getInt("campus-site.port", 8788), campusAssets());
            try {
                campusSite.start();
                getLogger().info("Campus tour listening on loopback port " + campusSite.port() + ".");
            } catch (IOException exception) {
                throw new UncheckedIOException("Cannot start the campus tour.", exception);
            }
        }
        menus = new MenuModule(competition, worlds);
        org.thehill.hill175.ui.BedrockChat.install(this);
        actions = new org.thehill.hill175.ui.PlayerActions(this, competition, menus, blueprint, access);
        var adminCommand = Objects.requireNonNull(getCommand("admin"));
        adminCommand.setExecutor((sender, command, label, args) -> {
            if (!(sender instanceof Player player)) InstructionText.send(sender, "Use /admin in game.");
            else if (args.length == 0) actions.admin(player);
            else if (args.length == 1) access.adminPassword(player, args[0]);
            else InstructionText.send(sender, "Use /admin <password>.");
            return true;
        });
        adminCommand.setTabCompleter((sender, command, label, args) -> java.util.List.of());
        var hillMenu = Objects.requireNonNull(getCommand("hillmenu"));
        hillMenu.setExecutor((sender, command, label, args) -> {
            if (sender instanceof Player player) {
                if (args.length == 1 && args[0].equalsIgnoreCase("sync") && blueprint != null && competition.isAuthenticated(player)) actions.sync(player);
                else actions.open(player);
            }
            return true;
        });
        hillMenu.setTabCompleter((sender, command, alias, args) -> sender instanceof Player player
                && blueprint != null && competition.isAuthenticated(player) && args.length == 1
                && "sync".regionMatches(true, 0, args[0], 0, args[0].length()) ? List.of("sync") : List.of());
        getServer().getPluginManager().registerEvents(actions, this);
        if (parties != null) parties.playerMenus(actions);
        competition.hillMenu(actions::open);
        hubNpcs = new HubNpcModule(this, competition, menus, worlds);
        if (parties != null) hubNpcs.campusGuides(player -> competition.home(player), actions::visitBlueprint);
        boolean minigamesConfigured = getConfig().getBoolean("minigames.enabled", true);
        minigames = new HubMinigames(this, competition, worlds, minigamesConfigured);
        var leaveGame = Objects.requireNonNull(getCommand("leave"));
        leaveGame.setExecutor((sender, command, label, args) -> {
            if (sender instanceof Player player) minigames.leaveGame(player);
            return true;
        });
        leaveGame.setTabCompleter((sender, command, alias, args) -> List.of());
        var playGame = Objects.requireNonNull(getCommand("play"));
        playGame.setExecutor((sender, command, label, args) -> {
            if (sender instanceof Player player) minigames.play(player, args);
            else InstructionText.send(sender, "Use /play in game.");
            return true;
        });
        playGame.setTabCompleter((sender, command, alias, args) -> minigames.complete(args));
        competition.hubTravelBlocked(minigames::blocksTravel);
        if (minigamesConfigured) hubNpcs.minigamesGuide(minigames::open);
        ServerListener serverListener = new ServerListener(this, competition, menus, worlds, gameActivity);
        serverListener.minigameWorld(minigames::ownsWorld);
        serverListener.minigameCommand(minigames::allowsCommand);
        CommandModule commands = new CommandModule(competition, menus);

        PluginManager pluginManager = getServer().getPluginManager();
        if (getConfig().getBoolean("build-replay.enabled", true)) {
            String authWorld = worlds.authenticationSpawn().getWorld().getName();
            buildRecorder = new BuildRecorder(this, competition, world -> !minigames.ownsWorld(world) && !world.getName().equals(authWorld)
                    && !world.getName().startsWith("hill_replay_") && !world.getName().startsWith("hill_recovery_")
                    && !world.getName().startsWith("hill_bp_"));
            buildRecorder.start();
        }
        buildReplayViewer = new BuildReplayViewer(this, competition,
                player -> buildRecorder != null && access.mayReviewReplays(player) && player.hasPermission("hill175.replay"), buildRecorder);
        buildReplayViewer.start();
        competition.buildReplay(buildReplayViewer::contains);
        if (buildRecorder != null) actions.buildReplays(buildRecorder, buildReplayViewer);
        if (blueprint != null && pluginManager.isPluginEnabled("WorldEdit")) {
            campusWorldEdit = new CampusWorldEdit(this, competition, blueprint, buildRecorder);
            serverListener.worldEditCommands(campusWorldEdit::handleCommand);
            pluginManager.registerEvents(campusWorldEdit, this);
        }
        pluginManager.registerEvents(access, this);
        pluginManager.registerEvents(chatSafety, this);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
                event -> PartyCommands.register(event.registrar(), parties));
        for (String name : List.of("blueprint", "review")) {
            var command = Objects.requireNonNull(getCommand(name));
            command.setExecutor((sender, ignoredCommand, label, arguments) -> {
                sender.sendMessage("Personal campuses are disabled on this server.");
                return true;
            });
            command.setTabCompleter((sender, ignoredCommand, alias, arguments) -> List.of());
        }
        if (parties != null) {
            pluginManager.registerEvents(parties, this);
            var blueprintCommand = Objects.requireNonNull(getCommand("blueprint"));
            var blueprintActions = blueprint.commands();
            blueprintCommand.setExecutor(blueprintActions);
            blueprintCommand.setTabCompleter(blueprintActions);
            var reviewCommand = Objects.requireNonNull(getCommand("review"));
            reviewCommand.setExecutor(blueprintActions);
            reviewCommand.setTabCompleter(blueprintActions);
        }
        var downloadCommand = Objects.requireNonNull(getCommand("download"));
        downloadCommand.setTabCompleter((sender, command, alias, arguments) -> List.of());
        downloadCommand.setExecutor((sender, command, label, arguments) -> {
            sender.sendMessage("Map downloads are not configured yet. Please contact staff.");
            return true;
        });
        try {
            if (parties != null) studentDownloads = StudentMapDownloadService.fromEnvironment(getDataFolder().toPath(),
                    competition::isAuthenticated, new PersonalCampusSnapshot(parties)).orElse(null);
            if (studentDownloads != null) {
                studentDownloads.bedrockForms(new org.thehill.hill175.ui.BedrockForms(this));
                studentDownloads.start();
                downloadCommand.setExecutor(studentDownloads);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot start protected student map downloads.", exception);
        }
        var replayCommand = Objects.requireNonNull(getCommand("hillreplay"));
        if (getConfig().getBoolean("incident-replay.enabled", true)) {
            incidentReplay = new IncidentReplayService(this, competition, access);
            incidentReplay.register(replayCommand);
        } else {
            replayCommand.setTabCompleter((sender, command, alias, arguments) -> List.of());
            replayCommand.setExecutor((sender, command, label, arguments) -> {
                sender.sendMessage("Incident history is disabled.");
                return true;
            });
        }
        String packetReplayEnabled = System.getenv("HILL175_PACKET_REPLAY_ENABLED");
        if (packetReplayEnabled != null) {
            if (!packetReplayEnabled.equals("true") && !packetReplayEnabled.equals("false")) {
                throw new IllegalArgumentException("HILL175_PACKET_REPLAY_ENABLED must be true or false.");
            }
            getConfig().set("packet-replay.enabled", Boolean.parseBoolean(packetReplayEnabled));
        }
        packetReplay = new PacketReplayService(this, competition);
        packetReplay.start();
        var staffCommand = Objects.requireNonNull(getCommand("hillstaff"));
        staffCommand.setExecutor(access);
        staffCommand.setTabCompleter(access);
        campusUndo = new CampusUndoService(this,
                (player, location) -> (campusBackups == null || !campusBackups.isRestoring()) && competition.mayBuild(player, location),
                world -> worlds.isSharedCampus(world) || blueprint != null && blueprint.isCampus(world));
        if (buildRecorder != null) campusUndo.appliedChanges(buildRecorder::changed);
        competition.campusUndo(player -> {
            if (campusBackups != null && campusBackups.isRestoring()) {
                player.sendMessage("Undo is paused while a campus area is being restored.");
            } else campusUndo.undo(player);
        });
        pluginManager.registerEvents(campusUndo, this);
        pluginManager.registerEvents(menus, this);
        pluginManager.registerEvents(hubNpcs, this);
        pluginManager.registerEvents(serverListener, this);
        if (blueprint != null) {
            pluginManager.registerEvents(new CampusBuildCommands(competition, blueprint, campusUndo, buildRecorder, incidentReplay), this);
            pluginManager.registerEvents(blueprint.listener(), this);
            pluginManager.registerEvents(blueprint.reviewControls(), this);
        }
        pluginManager.registerEvents(new CampusSafetyListener(world -> !worlds.isSurvivalWorld(world) && !minigames.ownsWorld(world)), this);
        locations = new BuildingLocationService(this, worlds::campusBuildings,
                world -> worlds.isSharedCampus(world) || world.getName().startsWith("hill_people_")
                        || world.getName().startsWith("hill_place_") || world.getName().equals("hill_blueprint"),
                player -> competition.isAuthenticated(player) && !competition.isCameraPreviewing(player));
        pluginManager.registerEvents(locations, this);
        locations.start();
        var backupCommand = Objects.requireNonNull(getCommand("campusbackup"));
        if (campusBackups != null) {
            var backupActions = campusBackups.commands();
            backupCommand.setExecutor(backupActions);
            backupCommand.setTabCompleter(backupActions);
        } else {
            backupCommand.setExecutor((sender, command, label, arguments) -> {
                sender.sendMessage("Campus recovery is not enabled on this server.");
                return true;
            });
            backupCommand.setTabCompleter((sender, command, alias, arguments) -> List.of());
        }
        initializeCampusWorkshop(pluginManager);

        for (String commandName : List.of("register", "login", "verify", "competition", "hub", "lobby", "help", "rules", "entry", "team", "camera")) {
            var command = Objects.requireNonNull(getCommand(commandName), "Missing command in plugin.yml: " + commandName);
            command.setExecutor(commands);
            command.setTabCompleter(commands);
        }

        Bukkit.getScheduler().runTask(this, () -> {
            try {
                unsubscribeBedrockPing = ServerListBrand.subscribeBedrock(this);
                hubNpcs.spawnCategoryNpcs();
            } catch (RuntimeException exception) {
                stopAfterStartupFailure(exception);
            }
        });
        Bukkit.getScheduler().runTask(this, competition::rebuildAllCameraMarkers);
        Bukkit.getScheduler().runTaskTimer(this, competition::tickSessionLocks, 1L, 1L);
        // Spawns are already blocked by ServerListener (CreatureSpawnEvent, EntitySpawnEvent) and CampusSafetyListener;
        // this sweep is only a cheap safety net for entities that arrive without a spawn event (chunk loads, portals).
        Bukkit.getScheduler().runTaskTimer(this, this::removeForbiddenMobsAndPrimedTnt, 200L, 200L);
        Bukkit.getScheduler().runTaskTimer(this, store::flush, 20L * 300L, 20L * 300L);

        for (Player onlinePlayer : Bukkit.getOnlinePlayers()) {
            competition.handleJoin(onlinePlayer);
        }
        getLogger().info(schoolIdentity == null
                ? "Hill: Minecraft Edition competition server enabled with development identity linking."
                : "Hill: Minecraft Edition competition server enabled with Microsoft school verification.");
    }

    private java.nio.file.Path campusAssets() {
        java.nio.file.Path assets = java.nio.file.Path.of(getConfig().getString(
                "gallery.asset-directory", getConfig().getString("campus-site.asset-directory", "plugins/Hill175/gallery-assets")));
        return assets.isAbsolute() ? assets : getServer().getWorldContainer().toPath().resolve(assets);
    }

    private void initializeCampusWorkshop(PluginManager pluginManager) {
        CampusWorkshop workshop = new CampusWorkshop(competition, worlds);
        java.nio.file.Path assets = campusAssets();
        java.nio.file.Path heldMap = assets.resolve("campus-held.png");
        if (java.nio.file.Files.isRegularFile(heldMap)) {
            try {
                java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(heldMap.toFile());
                if (image == null) throw new IOException("The held campus map is not a readable image.");
                competition.officialMapRenderer(() -> new OfficialCampusMapRenderer(image));
                getLogger().info("Official campus illustration loaded for held maps.");
            } catch (IOException exception) {
                throw new UncheckedIOException("Cannot load the official held campus map.", exception);
            }
        }
        CampusMapPack pack = null;
        if (java.nio.file.Files.isRegularFile(assets.resolve("campus-pack.zip"))) {
            String publicUrl = System.getenv("HILL175_CAMPUS_PACK_PUBLIC_URL");
            if (publicUrl == null || publicUrl.isBlank()) publicUrl = System.getenv("HILL175_CAMPUS_SITE_PUBLIC_URL");
            if (publicUrl == null || publicUrl.isBlank()) publicUrl = System.getenv("HILL175_GALLERY_PUBLIC_URL");
            if (publicUrl == null || publicUrl.isBlank()) publicUrl = getConfig().getString("gallery.public-base-url", getConfig().getString("campus-site.public-base-url", "http://localhost:8788"));
            try { pack = new CampusMapPack(assets, publicUrl, getServer().getIp()); }
            catch (IOException | IllegalArgumentException exception) {
                getLogger().log(java.util.logging.Level.WARNING, "Campus imagery is unavailable. Named selection remains active.", exception);
            }
        }
        java.nio.file.Path template = java.nio.file.Path.of(getConfig().getString("people.template-folder"));
        if (!template.isAbsolute()) template = getServer().getWorldContainer().toPath().resolve(template);
        String revision = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                template.resolve("hill-campus-template.yml").toFile()).getString("revision", "Selected campus");
        campusMap = new CampusMapMenu(this, revision, worlds.campusSelectionRegion(), worlds.buildings(), pack,
                competition::isAuthenticated, workshop::select, player -> player.closeInventory());
        if (campusBackups != null) {
            recoveryPreview = new CampusRecoveryPreview(this, campusBackups, competition);
            competition.recoveryPreview(recoveryPreview::contains);
            recoveryPreview.initialize();
            campusBackups.menuAction(recoveryPreview::open);
        }
        try {
            var labels = org.thehill.hill175.ui.CampusMapLabels.load(assets,
                    getResource("campus-map-destinations.json"), worlds.campusSelectionRegion(), worlds.buildings());
            campusMap.labels(labels);
            labels.artworkWarning().ifPresent(warning -> getLogger().warning(
                    "Clickable campus artwork is unavailable. Named destinations remain active. " + warning));
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot load safe campus map destinations.", exception);
        }
        workshop.map(campusMap);
        menus.campusWorkshop(workshop::open);
        pluginManager.registerEvents(campusMap, this);
        var command = Objects.requireNonNull(getCommand("campus"));
        command.setExecutor(workshop);
        command.setTabCompleter(workshop);
    }

    private void stopAfterStartupFailure(RuntimeException exception) {
        // Disabling only this plugin would remove admission and world protections
        // while leaving Paper open to player connections.
        getLogger().log(java.util.logging.Level.SEVERE,
                "Stopping Paper because Hill: Minecraft Edition could not start safely.", exception);
        getServer().shutdown();
    }

    @Override
    public void onDisable() {
        if (unsubscribeBedrockPing != null) unsubscribeBedrockPing.run();
        if (campusWorldEdit != null) campusWorldEdit.close();
        if (buildReplayViewer != null) buildReplayViewer.close();
        if (buildRecorder != null) buildRecorder.close();
        if (actions != null) actions.close();
        if (parties != null) parties.close();
        if (blueprint != null) blueprint.close();
        if (studentDownloads != null) studentDownloads.close();
        if (incidentReplay != null) incidentReplay.close();
        if (packetReplay != null) packetReplay.close();
        if (access != null) {
            try { access.close(); }
            catch (IOException exception) { getLogger().severe("Moderation storage did not close safely. Review the protected records before restarting."); }
        }
        if (recoveryPreview != null) recoveryPreview.close();
        if (campusMap != null) campusMap.close();
        if (campusUndo != null) campusUndo.close();
        if (locations != null) locations.close();
        if (campusBackups != null) campusBackups.close();
        org.thehill.hill175.ui.BedrockChat.uninstall();
        if (menus != null) menus.shutdown();
        if (campusSite != null) campusSite.close();
        if (gameActivity != null) gameActivity.close();
        if (schoolIdentity != null && !getServer().isStopping()) {
            // Hot-disabling admission protection must not leave an unprotected production server open.
            getServer().shutdown();
        }
        if (competition != null) {
            competition.shutdown();
        }
        if (hubNpcs != null) {
            hubNpcs.shutdown();
        }
        if (minigames != null) minigames.close();
        if (store != null) {
            // Blocks (bounded) until the background writer has put the final state on disk.
            store.close();
        }
        SurvivalInventoryStore.closeAll();
        if (schoolIdentity != null) {
            schoolIdentity.close();
        }
    }

    private void removeForbiddenMobsAndPrimedTnt() {
        for (var world : Bukkit.getWorlds()) {
            if (worlds.isSurvivalWorld(world) || minigames.ownsWorld(world) || world.getPlayers().isEmpty()) {
                continue;
            }
            removeForbiddenEntities(world);
        }
    }

    private static void removeForbiddenEntities(org.bukkit.World world) {
        for (var entity : world.getEntitiesByClasses(Mob.class, TNTPrimed.class)) {
            if (isForbiddenEntity(entity)) {
                entity.remove();
            }
        }
    }

    private static boolean isForbiddenEntity(org.bukkit.entity.Entity entity) {
        if (entity instanceof Mob) {
            return !entity.getScoreboardTags().contains("hill175_category_npc");
        }
        return entity.getType() == EntityType.TNT;
    }
}
