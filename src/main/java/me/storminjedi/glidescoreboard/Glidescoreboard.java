package me.storminjedi.glidescoreboard;

import me.storminjedi.glidescoreboard.RaceTiming.Plane;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.Location;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scoreboard.*;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.Particle;

import java.util.*;
import java.io.File;
import java.io.IOException;
import java.util.stream.Collectors;

public class Glidescoreboard extends JavaPlugin implements Listener {
    private int stopTimerSeconds;
    private int stopGhostSeconds;
    private int maxGhostHistory; // Max number of ghost files to keep per world
    private FileConfiguration config;
    private Map<UUID, Long> playerStartTimes;
    private Map<String, Map<String, List<Long>>> worldHighScores;
    private Map<UUID, BukkitTask> playerScoreboardTasks;
    private String lobbyWorld;
    private Map<UUID, List<Location>> playerGhostData;

    // Ghost data folder structure: ghostdata/<worldname>/ghostdata.yml, ghostdata1.yml, ...
    private File ghostDataFolder;

    // Highscores folder structure: highscores/<worldname>.yml
    private File highscoresFolder;

    private Map<String, List<Location>> worldGhostLocations; // Store ghost locations by world
    private BukkitTask ghostVisualizerTask; // Task for showing particles
    private static final double VIEW_DISTANCE = 75.0; // Maximum distance to show particles
    private Map<UUID, Integer> playerGhostProgress; // Track ghost progress for each racing player
    private Set<UUID> notifiedPlayers; // Track players notified for ghost data
    private Particle fillParticle;
    private Particle raceParticle;

    // --- Sub-tick timing -------------------------------------------------------------------
    /** Server tick counter, bumped once per tick. All timing is based on this, never on wall-clock ms. */
    private long currentTick = 0;
    /** Per-racing-player timing state (only exists while the player is tagged as racing). */
    private Map<UUID, RaceClock> raceClocks = new HashMap<>();
    /** Start / finish planes by world name. */
    private final Map<String, Plane> startLines = new HashMap<>();
    private final Map<String, Plane> finishLines = new HashMap<>();
    private File linesFile;
    private int timeDigitsKept = 5;       // decimals of a second that are stored
    private int timeDigitsDisplayed = 3;  // decimals of a second that are shown
    private boolean roundResultToTick = false;
    private double lineHalfSize = 25.0;
    private int showLineSeconds = 15;

    // --- Optional "public results" permission ----------------------------------------------
    private static final String PUBLIC_RESULTS_PERMISSION = "glide.publicresults";
    private boolean requirePermissionForPublic = false;
    /** Names of players who, the last time we looked, did NOT have glide.publicresults. Tracked even while the option is off. */
    private final Set<String> hiddenPlayers = new HashSet<>();
    /** Players tagged as racing while lacking the permission (no ghost is recorded for their run). */
    private final Set<UUID> noPublicRun = new HashSet<>();
    private File publicFlagsFile;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        config = getConfig();
        playerStartTimes = new HashMap<>();
        worldHighScores = new HashMap<>();
        playerScoreboardTasks = new HashMap<>();
        playerGhostData = new HashMap<>();
        notifiedPlayers = new HashSet<>();

        loadParticleSettings();
        loadTimerSettings();

        // Tick counter: the time base for all race timing
        Bukkit.getScheduler().runTaskTimer(this, () -> currentTick++, 0L, 1L);

        // Start / finish lines
        linesFile = new File(getDataFolder(), "lines.yml");
        loadLines();

        // Load lobby world
        List<String> lobbyWorlds = config.getStringList("lobby");

        // Set up highscores folder, migrating legacy config.yml data if needed
        highscoresFolder = new File(getDataFolder(), "highscores");
        highscoresFolder.mkdirs();
        migrateLegacyHighScores();

        loadHighScores();

        getServer().getPluginManager().registerEvents(this, this);
        getCommand("glidescoreboard").setExecutor(this);

        // Start scoreboard for all online players
        for (Player player : Bukkit.getOnlinePlayers()) {
            startScoreboardUpdate(player);
        }

        // Set up ghost data folder, migrating legacy file if needed
        ghostDataFolder = new File(getDataFolder(), "ghostdata");
        migrateLegacyGhostData();
        ghostDataFolder.mkdirs();

        // Start ghost data collection for racing players
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (UUID uuid : playerStartTimes.keySet()) {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null) {
                    recordGhostPosition(player);
                }
            }
        }, 0L, 2L); // Run every 2 ticks

        // Initialize ghost locations map
        worldGhostLocations = new HashMap<>();

        playerGhostProgress = new HashMap<>();

        // Load all ghost data
        loadAllGhostData();

        // Who has glide.publicresults? Remembered across restarts so offline players can be filtered.
        publicFlagsFile = new File(getDataFolder(), "publicresults.yml");
        loadHiddenPlayers();
        refreshPublicFlags();
        Bukkit.getScheduler().runTaskTimer(this, this::refreshPublicFlags, 100L, 100L);

        // Start ghost visualization task
        startGhostVisualizerTask();

        // Start ghost realtime-visualization task
        startGhostPositionUpdate();
    }

    // -------------------------------------------------------------------------
    // Ghost data folder helpers
    // -------------------------------------------------------------------------

    /**
     * Returns the folder for a given world's ghost data, creating it if absent.
     */
    private File getWorldGhostFolder(String worldName) {
        File folder = new File(ghostDataFolder, worldName);
        folder.mkdirs();
        return folder;
    }

    /**
     * Returns the primary ghost file name for a world: ghostdata_<player>.yml
     */
    private File getPrimaryGhostFile(String worldName, String playerName) {
        return new File(getWorldGhostFolder(worldName), "ghostdata_" + playerName + ".yml");
    }

    /**
     * Scans the world ghost folder and returns the current primary ghost file
     * (the file whose name starts with "ghostdata_" but has no leading number),
     * or null if none exists.
     */
    private File findExistingPrimaryGhostFile(String worldName) {
        File folder = getWorldGhostFolder(worldName);
        File[] files = folder.listFiles();
        if (files == null) return null;
        for (File f : files) {
            String name = f.getName();
            // Primary file: ghostdata_<player>.yml  (no digit right after "ghostdata")
            if (name.startsWith("ghostdata_") && name.endsWith(".yml")) {
                return f;
            }
        }
        return null;
    }

    /**
     * Returns the numbered history file ghostdata<N>_<player>.yml for the given index (1-based).
     * Scans the folder to find whichever file currently holds that slot.
     * Returns null if no file occupies that slot.
     */
    private File findHistoryGhostFile(String worldName, int index) {
        File folder = getWorldGhostFolder(worldName);
        File[] files = folder.listFiles();
        if (files == null) return null;
        String prefix = "ghostdata" + index + "_";
        for (File f : files) {
            if (f.getName().startsWith(prefix) && f.getName().endsWith(".yml")) {
                return f;
            }
        }
        return null;
    }

    /**
     * Builds the target filename for a history slot: ghostdata<N>_<player>.yml,
     * preserving the player name already embedded in the source filename.
     */
    private File buildHistoryGhostFile(String worldName, File sourceFile, int newIndex) {
        // Extract player name from current filename (ghostdata[N_]_<player>.yml)
        String name = sourceFile.getName(); // e.g. "ghostdata_StorminJedi.yml" or "ghostdata1_StorminJedi.yml"
        int underscorePos = name.indexOf('_');
        String playerPart = name.substring(underscorePos); // "_StorminJedi.yml"
        return new File(getWorldGhostFolder(worldName), "ghostdata" + newIndex + playerPart);
    }

    // -------------------------------------------------------------------------
    // Legacy migration
    // -------------------------------------------------------------------------

    /**
     * If a flat ghostdata.yml file exists in the plugin folder (old format), convert it
     * to the new folder structure and delete the old file.
     * Since there is no player name in the legacy format, files are saved as
     * ghostdata_unknown.yml.
     */
    private void migrateLegacyGhostData() {
        File legacyFile = new File(getDataFolder(), "ghostdata.yml");
        if (!legacyFile.exists()) {
            return; // Nothing to migrate
        }

        // If ghostdata is already a folder someone manually created, skip
        if (ghostDataFolder.exists() && ghostDataFolder.isDirectory()) {
            getLogger().warning("Both a legacy ghostdata.yml and a ghostdata/ folder exist. " +
                    "Skipping auto-migration to avoid overwriting data. " +
                    "Please manually remove or merge ghostdata.yml.");
            return;
        }

        getLogger().info("Detected legacy ghostdata.yml — migrating to new folder structure...");

        FileConfiguration legacyConfig = YamlConfiguration.loadConfiguration(legacyFile);
        ghostDataFolder.mkdirs();

        for (String worldName : legacyConfig.getKeys(false)) {
            String ghostDataString = legacyConfig.getString(worldName);
            if (ghostDataString == null || ghostDataString.trim().isEmpty()) {
                continue;
            }

            // No player name available in legacy format — use "unknown"
            File primaryFile = getPrimaryGhostFile(worldName, "unknown");

            YamlConfiguration newConfig = new YamlConfiguration();
            newConfig.set("ghost_data", ghostDataString);
            try {
                newConfig.save(primaryFile);
                getLogger().info("  Migrated ghost data for world: " + worldName);
            } catch (IOException e) {
                getLogger().warning("  Failed to migrate ghost data for " + worldName + ": " + e.getMessage());
            }
        }

        // Rename legacy file to ghostdata.yml.bak so it is not re-processed
        File backup = new File(getDataFolder(), "ghostdata.yml.bak");
        if (legacyFile.renameTo(backup)) {
            getLogger().info("Legacy ghostdata.yml renamed to ghostdata.yml.bak. Migration complete.");
        } else {
            getLogger().warning("Could not rename legacy ghostdata.yml. Please delete it manually.");
        }
    }

    // -------------------------------------------------------------------------
    // Save ghost data (new format with history rotation)
    // -------------------------------------------------------------------------

    private void saveGhostData(String worldName, String playerName, List<Location> locations) {
        File primaryFile = getPrimaryGhostFile(worldName, playerName);

        // --- Rotate existing files ---
        // Find the current highest occupied history slot
        int highestIndex = 0;
        for (int i = 1; i <= maxGhostHistory; i++) {
            if (findHistoryGhostFile(worldName, i) != null) {
                highestIndex = i;
            }
        }

        // If a primary file already exists, push everything down by one slot
        File existingPrimary = findExistingPrimaryGhostFile(worldName);
        if (existingPrimary != null) {
            // Delete the oldest history file if we are at the limit
            if (highestIndex >= maxGhostHistory) {
                File oldest = findHistoryGhostFile(worldName, maxGhostHistory);
                if (oldest != null) {
                    oldest.delete();
                }
                highestIndex = maxGhostHistory - 1;
            }

            // Shift ghostdata<N>_<player>.yml → ghostdata<N+1>_<player>.yml (highest first)
            for (int i = highestIndex; i >= 1; i--) {
                File src = findHistoryGhostFile(worldName, i);
                if (src != null) {
                    File dst = buildHistoryGhostFile(worldName, src, i + 1);
                    src.renameTo(dst);
                }
            }

            // Move current primary → ghostdata1_<player>.yml
            File slot1 = buildHistoryGhostFile(worldName, existingPrimary, 1);
            existingPrimary.renameTo(slot1);
        }

        // --- Write the new primary file ---
        StringBuilder ghostDataBuilder = new StringBuilder();
        for (Location loc : locations) {
            ghostDataBuilder.append(String.format("%.2f %.2f %.2f\n",
                    loc.getX(), loc.getY(), loc.getZ()));
        }

        YamlConfiguration newConfig = new YamlConfiguration();
        newConfig.set("ghost_data", ghostDataBuilder.toString());
        try {
            newConfig.save(primaryFile);
        } catch (IOException e) {
            getLogger().warning("Failed to save ghost data for " + worldName + ": " + e.getMessage());
        }

        // Update in-memory ghost locations (always use the newest / primary record)
        worldGhostLocations.put(worldName, new ArrayList<>(locations));
    }

    // -------------------------------------------------------------------------
    // Load ghost data (new folder format)
    // -------------------------------------------------------------------------

    private void loadAllGhostData() {
        for (String worldName : config.getStringList("worlds")) {
            loadGhostDataForWorld(worldName);
        }
    }

    /**
     * Loads the primary (most recent) ghost data file for the given world into memory.
     */
    private void loadGhostDataForWorld(String worldName) {
        File primaryFile = findBestVisibleGhostFile(worldName);
        if (primaryFile == null) {
            return;
        }

        FileConfiguration wConfig = YamlConfiguration.loadConfiguration(primaryFile);
        String ghostDataString = wConfig.getString("ghost_data");
        if (ghostDataString == null || ghostDataString.trim().isEmpty()) {
            return;
        }

        World bukkitWorld = Bukkit.getWorld(worldName);
        if (bukkitWorld == null) {
            return;
        }

        List<Location> locations = new ArrayList<>();
        for (String line : ghostDataString.split("\n")) {
            String[] coords = line.trim().split(" ");
            if (coords.length >= 3) {
                try {
                    double x = Double.parseDouble(coords[0]);
                    double y = Double.parseDouble(coords[1]);
                    double z = Double.parseDouble(coords[2]);
                    locations.add(new Location(bukkitWorld, x, y, z));
                } catch (NumberFormatException e) {
                    getLogger().warning("Invalid ghost data coordinate in world " + worldName + ": " + line);
                }
            }
        }

        worldGhostLocations.put(worldName, locations);
    }

    // -------------------------------------------------------------------------
    // Particle / timer / highscore helpers (unchanged logic)
    // -------------------------------------------------------------------------

    private void loadParticleSettings() {
        String fillParticleName = config.getString("particle.fill", "DOLPHIN");
        String raceParticleName = config.getString("particle.race", "WAX_ON");

        try {
            fillParticle = Particle.valueOf(fillParticleName.toUpperCase());
            raceParticle = Particle.valueOf(raceParticleName.toUpperCase());
        } catch (IllegalArgumentException e) {
            getLogger().warning("Invalid particle type in config! Using defaults...");
            fillParticle = Particle.DOLPHIN;
            raceParticle = Particle.WAX_ON;
        }
    }

    private void loadTimerSettings() {
        stopTimerSeconds = config.getInt("stop_timer", 900);
        stopGhostSeconds = config.getInt("stop_ghost", 250);
        maxGhostHistory  = config.getInt("max_ghost_history", 10);
        timeDigitsKept = RaceTiming.clampDigits(config.getInt("time_digits_kept", 5));
        timeDigitsDisplayed = RaceTiming.clampDigits(config.getInt("time_digits_displayed", 3));
        roundResultToTick = config.getBoolean("round_result_to_tick", false);
        lineHalfSize = Math.max(1.0, config.getDouble("line_half_size", 25.0));
        showLineSeconds = Math.max(1, config.getInt("showline_seconds", 15));
        requirePermissionForPublic = config.getBoolean("require_permission_for_public", false);
    }

    private void startGhostPositionUpdate() {
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Map.Entry<String, List<Location>> entry : worldGhostLocations.entrySet()) {
                String worldName = entry.getKey();
                List<Location> locations = entry.getValue();
                World world = Bukkit.getWorld(worldName);

                if (world != null && !locations.isEmpty()) {
                    for (Player player : world.getPlayers()) {
                        if (player.hasPermission("glidescoreboard.showghostdata") &&
                                playerStartTimes.containsKey(player.getUniqueId())) {

                            Location playerLoc = player.getLocation();
                            long raceTime = System.currentTimeMillis() - playerStartTimes.get(player.getUniqueId());
                            int currentIndex = (int) (raceTime / 100);

                            if (currentIndex >= 0 && currentIndex < locations.size()) {
                                Location ghostLoc = locations.get(currentIndex);

                                if (ghostLoc.getWorld().equals(playerLoc.getWorld()) &&
                                        ghostLoc.distance(playerLoc) <= VIEW_DISTANCE) {

                                    player.spawnParticle(raceParticle,
                                            ghostLoc.getX(), ghostLoc.getY(), ghostLoc.getZ(),
                                            1, 0, 0, 0, 0, null, true);
                                }
                            }
                        }
                    }
                }
            }
        }, 0L, 2L);
    }

    private void startGhostVisualizerTask() {
        ghostVisualizerTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Map.Entry<String, List<Location>> entry : worldGhostLocations.entrySet()) {
                String worldName = entry.getKey();
                List<Location> locations = entry.getValue();
                World world = Bukkit.getWorld(worldName);

                if (world != null && !locations.isEmpty()) {
                    for (Player player : world.getPlayers()) {
                        if (player.hasPermission("glidescoreboard.showghostdata")) {
                            Location playerLoc = player.getLocation();

                            int progressIndex = -1;
                            if (playerStartTimes.containsKey(player.getUniqueId())) {
                                long raceTime = System.currentTimeMillis() - playerStartTimes.get(player.getUniqueId());
                                progressIndex = (int) (raceTime / 100);
                            }

                            for (int i = 0; i < locations.size(); i++) {
                                Location ghostLoc = locations.get(i);

                                if (ghostLoc.getWorld().equals(playerLoc.getWorld()) &&
                                        ghostLoc.distance(playerLoc) <= VIEW_DISTANCE) {

                                    Particle particleType = (progressIndex >= i) ?
                                            raceParticle : fillParticle;

                                    player.spawnParticle(particleType, ghostLoc.getX(), ghostLoc.getY(), ghostLoc.getZ(), 1, 0, 0, 0, 0, null, true);
                                }
                            }
                        }
                    }
                }
            }
        }, 0L, 5L);
    }

    // -------------------------------------------------------------------------
    // Commands
    // -------------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("glidescoreboard")) {
            return false;
        }

        if (!sender.hasPermission("glidescoreboard.admin")) {
            sender.sendMessage(ChatColor.RED + "You don't have permission to use this command!");
            return true;
        }

        if (args.length == 0) {
            sender.sendMessage(ChatColor.RED + "Usage: /glidescoreboard <add|remove|reload|stoprace|startline|finishline|showline|size> [worldname|player]");
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "add":
                if (args.length != 2) {
                    sender.sendMessage(ChatColor.RED + "Usage: /glidescoreboard add <worldname>");
                    return true;
                }
                handleAddWorld(sender, args[1]);
                break;

            case "remove":
                if (args.length != 2) {
                    sender.sendMessage(ChatColor.RED + "Usage: /glidescoreboard remove <worldname>");
                    return true;
                }
                handleRemoveWorld(sender, args[1]);
                break;

            case "reload":
                handleReload(sender);
                break;

            case "stoprace":
                if (args.length != 2) {
                    sender.sendMessage(ChatColor.RED + "Usage: /glidescoreboard stoprace <player>");
                    return true;
                }
                handleStopRace(sender, args[1]);
                break;

            case "startline":
                handleSetLine(sender, true);
                break;

            case "finishline":
                handleSetLine(sender, false);
                break;

            case "showline":
                handleShowLine(sender, args.length >= 2 ? args[1] : null);
                break;

            case "size":
                handleSetLineSize(sender, args.length >= 2 ? args[1] : null, args.length >= 3 ? args[2] : null);
                break;

            default:
                sender.sendMessage(ChatColor.RED + "Unknown command. Use add, remove, reload, stoprace, startline, finishline, showline, or size.");
                return true;
        }

        return true;
    }

    private void handleAddWorld(CommandSender sender, String worldName) {
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            sender.sendMessage(ChatColor.RED + "World '" + worldName + "' does not exist!");
            return;
        }

        List<String> worlds = config.getStringList("worlds");
        if (worlds.contains(worldName)) {
            sender.sendMessage(ChatColor.RED + "World '" + worldName + "' is already enabled!");
            return;
        }

        worlds.add(worldName);
        config.set("worlds", worlds);
        saveConfig();
        loadHighScores();

        for (Player player : world.getPlayers()) {
            startScoreboardUpdate(player);
        }

        sender.sendMessage(ChatColor.GREEN + "World '" + worldName + "' has been added to GlideScoreboard!");
    }

    private void handleRemoveWorld(CommandSender sender, String worldName) {
        List<String> worlds = config.getStringList("worlds");
        if (!worlds.contains(worldName)) {
            sender.sendMessage(ChatColor.RED + "World '" + worldName + "' is not enabled!");
            return;
        }

        worlds.remove(worldName);
        config.set("worlds", worlds);
        saveConfig();
        loadHighScores();

        World world = Bukkit.getWorld(worldName);
        if (world != null) {
            for (Player player : world.getPlayers()) {
                stopScoreboardUpdate(player);
            }
        }

        sender.sendMessage(ChatColor.GREEN + "World '" + worldName + "' has been removed from GlideScoreboard!");
    }

    private void handleReload(CommandSender sender) {
        // Stop all scoreboards
        playerScoreboardTasks.values().forEach(BukkitTask::cancel);
        playerScoreboardTasks.clear();

        // Reload config
        reloadConfig();
        config = getConfig();
        loadHighScores();
        loadParticleSettings();
        loadTimerSettings(); // also reloads maxGhostHistory + time settings
        loadLines();

        // Reload ghost data from disk (picks up any manual edits to ghostdata files)
        worldGhostLocations.clear();
        loadAllGhostData();

        // Restart scoreboards for all applicable players
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (config.getStringList("worlds").contains(player.getWorld().getName())) {
                startScoreboardUpdate(player);
            }
        }

        sender.sendMessage(ChatColor.GREEN + "GlideScoreboard configuration reloaded!");
    }

    // -------------------------------------------------------------------------
    // Ghost recording
    // -------------------------------------------------------------------------

    private void recordGhostPosition(Player player) {
        UUID playerUUID = player.getUniqueId();

        // Players without glide.publicresults (when required) don't get ghost data recorded
        if (noPublicRun.contains(playerUUID)) {
            return;
        }

        Long startTime = playerStartTimes.get(playerUUID);
        if (startTime != null) {
            long elapsedTimeSeconds = (System.currentTimeMillis() - startTime) / 1000;

            if (elapsedTimeSeconds > stopGhostSeconds) {
                playerGhostData.remove(playerUUID);

                if (!notifiedPlayers.contains(playerUUID)) {
                    player.sendMessage(ChatColor.RED + "Race is longer than " + stopGhostSeconds + " seconds, no longer storing Ghost Data");
                    notifiedPlayers.add(playerUUID);
                }
                return;
            }
        }

        Location location = player.getLocation();
        location.setY(location.getY() + 0.3);

        playerGhostData.computeIfAbsent(playerUUID, k -> new ArrayList<>()).add(location);
    }

    // -------------------------------------------------------------------------
    // Race result processing
    // -------------------------------------------------------------------------

    private void processResult(Player player, String worldName, long timeTakenMicros, boolean publicRun) {
        Map<String, List<Long>> worldScores = worldHighScores.computeIfAbsent(worldName, k -> new HashMap<>());
        String playerName = player.getName();

        List<Long> playerScores = worldScores.computeIfAbsent(playerName, k -> new ArrayList<>());

        // Only scores that count publicly are compared against: a hidden player's time must never stop
        // anyone else from setting a record, and a hidden player can't set one themselves.
        List<Long> publicTimes = worldScores.entrySet().stream()
                .filter(e -> e.getKey().equals(playerName) ? publicRun : isScoreVisible(e.getKey()))
                .flatMap(e -> e.getValue().stream())
                .collect(Collectors.toList());

        boolean isMapRecord = publicRun && publicTimes.stream().noneMatch(score -> score < timeTakenMicros);

        if (isMapRecord) {
            List<Location> ghostLocations = playerGhostData.get(player.getUniqueId());
            if (ghostLocations != null) {
                saveGhostData(worldName, playerName, ghostLocations);
            }
        }

        playerGhostData.remove(player.getUniqueId());

        List<Long> topFiveTimes = publicTimes.stream()
                .sorted()
                .limit(5)
                .collect(Collectors.toList());

        boolean isTopFiveRecord = publicRun
                && (topFiveTimes.isEmpty() || timeTakenMicros < topFiveTimes.get(topFiveTimes.size() - 1));

        if (playerScores.size() == 5 && timeTakenMicros >= playerScores.get(playerScores.size() - 1)) {
            String subtitle = "Finished in " + formatTime(timeTakenMicros) + " seconds";
            ChatColor subtitleColor = ChatColor.GREEN;
            String unicodeImage = "\uE001  ";
            player.sendTitle(unicodeImage, subtitleColor + subtitle, 10, 70, 20);
            player.sendMessage("You completed the course in " + formatTime(timeTakenMicros) + " seconds!");
            return;
        }

        playerScores.add(timeTakenMicros);
        Collections.sort(playerScores);

        while (playerScores.size() > 5) {
            playerScores.remove(playerScores.size() - 1);
        }

        boolean isNewPersonalBest = playerScores.get(0).equals(timeTakenMicros);

        player.sendMessage("You completed the course in " + formatTime(timeTakenMicros) + " seconds!");

        String subtitle;
        ChatColor subtitleColor;
        if (isMapRecord) {
            subtitle = "New Map Record!";
            subtitleColor = ChatColor.GOLD;
        } else if (isTopFiveRecord && isNewPersonalBest) {
            subtitle = "New Top 5 Record!";
            subtitleColor = ChatColor.YELLOW;
        } else if (isNewPersonalBest) {
            subtitle = "New Personal Best!";
            subtitleColor = ChatColor.AQUA;
        } else {
            subtitle = "Finished in " + formatTime(timeTakenMicros) + " seconds";
            subtitleColor = ChatColor.GREEN;
        }

        String unicodeImage = "\uE001  ";
        player.sendTitle(unicodeImage, subtitleColor + subtitle, 10, 70, 20);

        saveHighScores();

        clearRace(player.getUniqueId());

        playerGhostProgress.remove(player.getUniqueId());

        notifiedPlayers.remove(player.getUniqueId());
    }

    // -------------------------------------------------------------------------
    // High score persistence
    // -------------------------------------------------------------------------

    // -------------------------------------------------------------------------
    // Highscores folder helpers
    // -------------------------------------------------------------------------

    /**
     * Returns the .yml file for a world's highscores inside the highscores/ folder.
     */
    private File getWorldHighScoreFile(String worldName) {
        return new File(highscoresFolder, worldName + ".yml");
    }

    /**
     * If highscores are still stored inside config.yml (old format), extract each world
     * into its own highscores/<world>.yml file, back up config.yml to config.yml.bak,
     * and strip the highscores section from the live config.yml.
     */
    private void migrateLegacyHighScores() {
        ConfigurationSection legacySection = config.getConfigurationSection("highscores");
        if (legacySection == null) {
            return; // Nothing to migrate
        }

        // Check whether any world actually has player data worth migrating
        boolean hasData = false;
        for (String worldName : legacySection.getKeys(false)) {
            ConfigurationSection playerSection =
                    config.getConfigurationSection("highscores." + worldName + ".player");
            if (playerSection != null && !playerSection.getKeys(false).isEmpty()) {
                hasData = true;
                break;
            }
        }

        if (!hasData) {
            return; // Only empty placeholder keys — nothing to migrate
        }

        getLogger().info("Detected legacy highscores in config.yml — migrating to highscores/ folder...");

        // Write each world's scores to its own file
        for (String worldName : legacySection.getKeys(false)) {
            ConfigurationSection playerSection =
                    config.getConfigurationSection("highscores." + worldName + ".player");
            if (playerSection == null) {
                continue;
            }

            YamlConfiguration worldConfig = new YamlConfiguration();
            for (String playerName : playerSection.getKeys(false)) {
                List<Long> scores = config.getLongList(
                        "highscores." + worldName + ".player." + playerName);
                worldConfig.set("player." + playerName, scores);
            }

            File worldFile = getWorldHighScoreFile(worldName);
            try {
                worldConfig.save(worldFile);
                getLogger().info("  Migrated highscores for world: " + worldName);
            } catch (IOException e) {
                getLogger().warning("  Failed to migrate highscores for " + worldName + ": " + e.getMessage());
            }
        }

        // Back up config.yml → config.yml.bak
        File configFile   = new File(getDataFolder(), "config.yml");
        File configBackup = new File(getDataFolder(), "config.yml.bak");
        try {
            java.nio.file.Files.copy(configFile.toPath(), configBackup.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            getLogger().info("config.yml backed up to config.yml.bak");
        } catch (IOException e) {
            getLogger().warning("Could not back up config.yml: " + e.getMessage());
        }

        // Remove highscores section from live config and save
        config.set("highscores", null);
        saveConfig();
        getLogger().info("Highscores section removed from config.yml. Migration complete.");
    }

    private void loadHighScores() {
        worldHighScores.clear();
        for (String worldName : config.getStringList("worlds")) {
            Map<String, List<Long>> playerScores = new HashMap<>();
            File worldFile = getWorldHighScoreFile(worldName);

            if (worldFile.exists()) {
                FileConfiguration worldConfig = YamlConfiguration.loadConfiguration(worldFile);
                ConfigurationSection playerSection = worldConfig.getConfigurationSection("player");
                // Files from older versions store milliseconds and have no "time_unit" key.
                // Scores are now held in microseconds so sub-tick times keep their precision.
                long unitMultiplier = "microseconds".equals(worldConfig.getString("time_unit")) ? 1L : 1000L;
                if (playerSection != null) {
                    for (String playerName : playerSection.getKeys(false)) {
                        List<Long> scores = new ArrayList<>();
                        for (Long raw : worldConfig.getLongList("player." + playerName)) {
                            scores.add(raw * unitMultiplier);
                        }
                        playerScores.put(playerName, scores);
                    }
                }
            }

            worldHighScores.put(worldName, playerScores);
        }
    }

    private void saveHighScores() {
        for (Map.Entry<String, Map<String, List<Long>>> worldEntry : worldHighScores.entrySet()) {
            String worldName = worldEntry.getKey();
            Map<String, List<Long>> playerScores = worldEntry.getValue();

            YamlConfiguration worldConfig = new YamlConfiguration();
            worldConfig.set("time_unit", "microseconds");
            for (Map.Entry<String, List<Long>> playerEntry : playerScores.entrySet()) {
                worldConfig.set("player." + playerEntry.getKey(), playerEntry.getValue());
            }

            File worldFile = getWorldHighScoreFile(worldName);
            try {
                worldConfig.save(worldFile);
            } catch (IOException e) {
                getLogger().warning("Failed to save highscores for " + worldName + ": " + e.getMessage());
            }
        }
    }

    // -------------------------------------------------------------------------
    // Event handlers
    // -------------------------------------------------------------------------

    @EventHandler
    public void onPlayerMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        World world = player.getWorld();
        String worldName = world.getName();

        if (!config.getStringList("worlds").contains(worldName)) {
            return;
        }

        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) {
            return;
        }
        UUID uuid = player.getUniqueId();

        // Which light block (if any) is the player in? Use where they are NOW (the "to" position).
        int lightLevel = -1;
        Block block = to.getBlock();
        if (block.getType() == Material.LIGHT) {
            BlockData blockData = block.getBlockData();
            if (blockData instanceof Levelled) {
                lightLevel = ((Levelled) blockData).getLevel();
            }
        }

        double[] fromPos = {from.getX(), from.getY(), from.getZ()};
        double[] toPos = {to.getX(), to.getY(), to.getZ()};
        Plane startLine = startLines.get(worldName);
        Plane finishLine = finishLines.get(worldName);

        // Light block 0: the player is now tagged as racing. This only tags them; the clock does not
        // start until they cross the start plane (or immediately, if this world has no planes set).
        if (lightLevel == 0 && !playerStartTimes.containsKey(uuid)) {
            long currentTime = System.currentTimeMillis();
            long roundedStartTime = (currentTime / 50) * 50; // only used for ghost playback + timeout
            playerStartTimes.put(uuid, roundedStartTime);
            playerGhostProgress.put(uuid, 0);
            raceClocks.put(uuid, new RaceClock(startLine != null && finishLine != null, fromPos, currentTick));
            noPublicRun.remove(uuid);
            if (requirePermissionForPublic && !player.hasPermission(PUBLIC_RESULTS_PERMISSION)) {
                noPublicRun.add(uuid); // their run won't record a ghost or count publicly
            }
            player.sendMessage("Course started!");
        }

        // Track the player tick-by-tick while racing; this works out when each plane was crossed.
        RaceClock clock = raceClocks.get(uuid);
        if (clock != null) {
            clock.sample(fromPos, toPos, currentTick, startLine, finishLine);
        }

        // Light block 15 always ends the run. The planes only decided the exact start/finish moments.
        if (lightLevel == 15 && clock != null) {
            // Decide before clearRace() wipes the tag-time flag
            boolean publicRun = !requirePermissionForPublic
                    || (!noPublicRun.contains(uuid) && player.hasPermission(PUBLIC_RESULTS_PERMISSION));
            clearRace(uuid);
            playerGhostProgress.remove(uuid);
            notifiedPlayers.remove(uuid);

            clock.finish(currentTick);
            long micros = RaceTiming.ticksToMicros(clock.elapsedTicks());
            if (roundResultToTick) {
                micros = RaceTiming.floorToTick(micros);
            }
            micros = RaceTiming.truncate(micros, timeDigitsKept);

            if (clock.usedLightBlockFallback()) {
                getLogger().warning(player.getName() + "'s run in " + worldName + " didn't cross the start and/or finish plane "
                        + "inside its area, so the light block touch was used for that end. Check /glidescoreboard showline.");
            }
            processResult(player, worldName, micros, publicRun);
        }

        Long startTime = playerStartTimes.get(player.getUniqueId());
        if (startTime != null) {
            long elapsedTimeSeconds = (System.currentTimeMillis() - startTime) / 1000;

            if (elapsedTimeSeconds > stopTimerSeconds) {
                clearRace(player.getUniqueId());
                playerGhostProgress.remove(player.getUniqueId());
                playerGhostData.remove(player.getUniqueId());
                notifiedPlayers.remove(player.getUniqueId());
                player.sendMessage(ChatColor.RED + "Race has exceeded " + stopTimerSeconds + " seconds, stopping timer");
            }
        }
    }

    /** Removes all race tracking for a player (tag time + timing clock). */
    private void clearRace(UUID uuid) {
        playerStartTimes.remove(uuid);
        raceClocks.remove(uuid);
        noPublicRun.remove(uuid);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (updatePublicFlag(player)) {
            onPublicFlagsChanged();
        }
        String worldName = player.getWorld().getName();

        if (config.getStringList("worlds").contains(worldName) ||
                config.getStringList("lobby").contains(worldName)) {
            startScoreboardUpdate(player);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (updatePublicFlag(player)) { // remember their final state for when they're offline
            onPublicFlagsChanged();
        }
        clearRace(player.getUniqueId());
        playerGhostProgress.remove(player.getUniqueId());
        playerGhostData.remove(player.getUniqueId());
        notifiedPlayers.remove(player.getUniqueId());

        player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        stopScoreboardUpdate(player);
    }

    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        String newWorldName = player.getWorld().getName();
        clearRace(player.getUniqueId());
        playerGhostProgress.remove(player.getUniqueId());
        playerGhostData.remove(player.getUniqueId());
        notifiedPlayers.remove(player.getUniqueId());
        stopScoreboardUpdate(player);

        if (config.getStringList("worlds").contains(newWorldName) ||
                config.getStringList("lobby").contains(newWorldName)) {
            startScoreboardUpdate(player);
        } else {
            player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        }
    }

    // -------------------------------------------------------------------------
    // Scoreboard helpers
    // -------------------------------------------------------------------------

    private void startScoreboardUpdate(Player player) {
        stopScoreboardUpdate(player);

        String worldName = player.getWorld().getName();
        if (config.getStringList("worlds").contains(worldName) ||
                config.getStringList("lobby").contains(worldName)) {
            ScoreboardManager manager = Bukkit.getScoreboardManager();
            Scoreboard board = manager.getNewScoreboard();
            player.setScoreboard(board);

            BukkitTask task = Bukkit.getScheduler().runTaskTimer(this, () -> {
                if (config.getStringList("worlds").contains(worldName)) {
                    updateScoreboard(player);
                } else if (config.getStringList("lobby").contains(worldName)) {
                    updateLobbyScoreboard(player);
                }
            }, 0L, 2L);
            playerScoreboardTasks.put(player.getUniqueId(), task);
        }
    }

    private void stopScoreboardUpdate(Player player) {
        BukkitTask task = playerScoreboardTasks.remove(player.getUniqueId());
        if (task != null) {
            task.cancel();
        }

        String worldName = player.getWorld().getName();
        if (config.getStringList("worlds").contains(worldName) ||
                config.getStringList("lobby").contains(worldName)) {
            player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        }
    }

    private void updateScoreboard(Player player) {
        String worldName = player.getWorld().getName();

        if (worldName.equals(lobbyWorld)) {
            updateLobbyScoreboard(player);
            return;
        }

        Map<String, List<Long>> worldScores = worldHighScores.get(worldName);
        if (worldScores == null) {
            return;
        }

        ScoreboardManager manager = Bukkit.getScoreboardManager();
        Scoreboard board = manager.getNewScoreboard();
        Objective objective = board.registerNewObjective("highscores", "dummy", ChatColor.GOLD + "High Scores");
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);

        List<Map.Entry<String, List<Long>>> sortedPlayers = worldScores.entrySet().stream()
                .filter(entry -> isScoreVisible(entry.getKey()))
                .sorted((a, b) -> Long.compare(
                        a.getValue().isEmpty() ? Long.MAX_VALUE : a.getValue().get(0),
                        b.getValue().isEmpty() ? Long.MAX_VALUE : b.getValue().get(0)
                ))
                .limit(5)
                .collect(Collectors.toList());

        int scoreValue = 7;
        for (Map.Entry<String, List<Long>> entry : sortedPlayers) {
            if (!entry.getValue().isEmpty()) {
                String displayName = formatTime(entry.getValue().get(0)) + " " + entry.getKey();
                Score scoreEntry = objective.getScore(displayName);
                scoreEntry.setScore(scoreValue);
                scoreValue--;
            }
        }

        String playerName = player.getName();
        List<Long> playerScores = worldScores.get(playerName);
        if (playerScores != null && !playerScores.isEmpty()) {
            Score blankLine = objective.getScore(" ");
            blankLine.setScore(scoreValue--);

            Score personalRecordsTitle = objective.getScore(ChatColor.GREEN + "Personal Records:");
            personalRecordsTitle.setScore(scoreValue--);

            for (Long score : playerScores) {
                String personalScore = formatTime(score);
                Score personalScoreEntry = objective.getScore(personalScore);
                personalScoreEntry.setScore(scoreValue--);
            }
        }

        RaceClock liveClock = raceClocks.get(player.getUniqueId());
        if (liveClock != null) {
            // Stays at 0.0 until the start plane has actually been crossed
            String timeDisplay = ChatColor.GREEN + "Current: " + RaceTiming.format(liveClock.liveMicros(currentTick), 1);
            Score currentTimeScore = objective.getScore(timeDisplay);
            currentTimeScore.setScore(8);
        } else {
            Score notStartedScore = objective.getScore(ChatColor.YELLOW + "Not started");
            notStartedScore.setScore(8);
        }

        player.setScoreboard(board);
    }

    private void updateLobbyScoreboard(Player player) {
        if (!config.getStringList("lobby").contains(player.getWorld().getName())) {
            return;
        }

        ScoreboardManager manager = Bukkit.getScoreboardManager();
        Scoreboard board = manager.getNewScoreboard();
        Objective objective = board.registerNewObjective("worldrecords", "dummy", ChatColor.GOLD + "Records");
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);

        int scoreValue = 7;
        for (String world : config.getStringList("worlds")) {
            Map<String, List<Long>> worldScores = worldHighScores.get(world);
            if (worldScores == null || worldScores.isEmpty()) {
                continue;
            }

            Optional<Map.Entry<String, List<Long>>> topRecord = worldScores.entrySet().stream()
                    .filter(entry -> !entry.getValue().isEmpty() && isScoreVisible(entry.getKey()))
                    .min(Comparator.comparingLong(entry -> entry.getValue().get(0)));

            if (topRecord.isPresent()) {
                String worldName = world.replace("glide_", "").replace("_", " ");
                String recordDisplay = String.format("%s: %s, %s",
                        worldName.substring(0, 1).toUpperCase() + worldName.substring(1),
                        formatTime(topRecord.get().getValue().get(0)),
                        topRecord.get().getKey());

                Score scoreEntry = objective.getScore(recordDisplay);
                scoreEntry.setScore(scoreValue--);
            }
        }

        player.setScoreboard(board);
    }

    // -------------------------------------------------------------------------
    // Stop race command helper
    // -------------------------------------------------------------------------

    private void handleStopRace(CommandSender sender, String playerName) {
        Player targetPlayer = Bukkit.getPlayer(playerName);

        if (targetPlayer == null) {
            sender.sendMessage(ChatColor.RED + "Player '" + playerName + "' is not online!");
            return;
        }

        UUID playerUUID = targetPlayer.getUniqueId();
        if (!playerStartTimes.containsKey(playerUUID)) {
            sender.sendMessage(ChatColor.RED + "Player '" + playerName + "' is not in a race!");
            return;
        }

        clearRace(playerUUID);
        playerGhostProgress.remove(playerUUID);
        notifiedPlayers.remove(playerUUID);
        playerGhostData.remove(playerUUID);

        updateScoreboard(targetPlayer);
    }

    // -------------------------------------------------------------------------
    // Public results permission (require_permission_for_public)
    // -------------------------------------------------------------------------

    /** Should this player's scores show on the per-map and lobby leaderboards? Always true if the option is off. */
    private boolean isScoreVisible(String playerName) {
        return !requirePermissionForPublic || !hiddenPlayers.contains(playerName);
    }

    /**
     * Records whether the player currently has glide.publicresults.
     * Bukkit can't check permissions of OFFLINE players, so the last known state is remembered and
     * refreshed whenever the player is online (join, quit, and every 5 seconds).
     * @return true if their state changed
     */
    private boolean updatePublicFlag(Player player) {
        return player.hasPermission(PUBLIC_RESULTS_PERMISSION)
                ? hiddenPlayers.remove(player.getName())
                : hiddenPlayers.add(player.getName());
    }

    private void refreshPublicFlags() {
        boolean changed = false;
        for (Player player : Bukkit.getOnlinePlayers()) {
            changed |= updatePublicFlag(player);
        }
        if (changed) {
            onPublicFlagsChanged();
        }
    }

    private void onPublicFlagsChanged() {
        saveHiddenPlayers();
        if (requirePermissionForPublic && worldGhostLocations != null) {
            // The ghost shown on each map may have belonged to someone who just lost/gained the permission
            worldGhostLocations.clear();
            loadAllGhostData();
        }
    }

    private void loadHiddenPlayers() {
        hiddenPlayers.clear();
        if (publicFlagsFile != null && publicFlagsFile.exists()) {
            hiddenPlayers.addAll(YamlConfiguration.loadConfiguration(publicFlagsFile).getStringList("hidden"));
        }
    }

    private void saveHiddenPlayers() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("hidden", new ArrayList<>(new TreeSet<>(hiddenPlayers)));
        try {
            yaml.save(publicFlagsFile);
        } catch (IOException e) {
            getLogger().warning("Failed to save publicresults.yml: " + e.getMessage());
        }
    }

    /**
     * The ghost to show on a map: normally the primary (record) ghost. With require_permission_for_public
     * on, ghosts belonging to players without the permission are skipped, falling back to the newest
     * history ghost whose owner is allowed.
     */
    private File findBestVisibleGhostFile(String worldName) {
        File primary = findExistingPrimaryGhostFile(worldName);
        if (!requirePermissionForPublic) {
            return primary;
        }
        if (primary != null && isScoreVisible(ghostOwnerName(primary))) {
            return primary;
        }
        for (int i = 1; i <= maxGhostHistory; i++) {
            File history = findHistoryGhostFile(worldName, i);
            if (history != null && isScoreVisible(ghostOwnerName(history))) {
                return history;
            }
        }
        return null;
    }

    /** "ghostdata_Steve.yml" / "ghostdata3_Steve.yml" -> "Steve" */
    private String ghostOwnerName(File ghostFile) {
        String name = ghostFile.getName();
        int underscore = name.indexOf('_');
        if (underscore < 0) {
            return "";
        }
        return name.substring(underscore + 1, name.endsWith(".yml") ? name.length() - 4 : name.length());
    }

    // -------------------------------------------------------------------------
    // Time formatting
    // -------------------------------------------------------------------------

    /** Formats a stored time (microseconds) using the configured number of displayed decimals. Rounds DOWN. */
    private String formatTime(long micros) {
        return RaceTiming.format(micros, timeDigitsDisplayed);
    }

    // -------------------------------------------------------------------------
    // Start / finish lines
    // -------------------------------------------------------------------------

    private static final double LINE_TARGET_RANGE = 100.0;
    private static final String[] AXIS_NAMES = {"X", "Y", "Z"};

    private boolean requireAdminPlayer(CommandSender sender) {
        if (!sender.hasPermission("glidescoreboard.admin")) {
            sender.sendMessage(ChatColor.RED + "You don't have permission to use this command!");
            return false;
        }
        if (!(sender instanceof Player)) {
            sender.sendMessage(ChatColor.RED + "This command must be run in-game, looking at a block.");
            return false;
        }
        return true;
    }

    /**
     * /glidescoreboard startline | finishline
     * Sets the line to the FACE of the block the admin is looking at. The side of that face the admin is
     * standing on is the inside of the course.
     */
    private void handleSetLine(CommandSender sender, boolean isStart) {
        if (!requireAdminPlayer(sender)) {
            return;
        }
        Player player = (Player) sender;
        String label = isStart ? "Start" : "Finish";

        RayTraceResult hit = player.rayTraceBlocks(LINE_TARGET_RANGE, FluidCollisionMode.NEVER);
        if (hit == null || hit.getHitBlock() == null || hit.getHitBlockFace() == null) {
            player.sendMessage(ChatColor.RED + "Look at a block face (within " + (int) LINE_TARGET_RANGE
                    + " blocks) from the INSIDE of the course, then run this again.");
            return;
        }

        Block target = hit.getHitBlock();
        BlockFace face = hit.getHitBlockFace();
        String worldName = player.getWorld().getName();
        Plane plane = Plane.fromBlockFace(worldName, target.getX(), target.getY(), target.getZ(),
                face.getModX(), face.getModY(), face.getModZ(), lineHalfSize);

        (isStart ? startLines : finishLines).put(worldName, plane);
        saveLines();

        player.sendMessage(ChatColor.GREEN + label + " line set on the " + face + " face of block ("
                + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").");
        player.sendMessage(ChatColor.GRAY + "Plane " + AXIS_NAMES[plane.axis] + " = " + plane.coord
                + ", extends " + (int) lineHalfSize + " blocks each way from the block. Course side = "
                + (plane.sign > 0 ? "+" : "-") + AXIS_NAMES[plane.axis] + " (the side you're standing on).");
        player.sendMessage(ChatColor.GRAY + "Use /glidescoreboard showline to check it.");

        if (!config.getStringList("worlds").contains(worldName)) {
            player.sendMessage(ChatColor.YELLOW + "Note: '" + worldName + "' isn't enabled yet. Use /glidescoreboard add "
                    + worldName + " for it to be timed.");
        }
        if (startLines.get(worldName) == null || finishLines.get(worldName) == null) {
            player.sendMessage(ChatColor.YELLOW + "Set the " + (isStart ? "finish" : "start")
                    + " line too. Until both exist, this world falls back to timing from light block 0 to 15.");
        }
    }

    private static final double MAX_LINE_HALF_SIZE = 100.0;

    /**
     * /glidescoreboard size <start|finish> <size>
     * Changes how far the start or finish line of the CURRENT world extends from the block it was set on
     * (up/down and left/right). Each line and each world has its own size.
     */
    private void handleSetLineSize(CommandSender sender, String which, String sizeArg) {
        if (!requireAdminPlayer(sender)) {
            return;
        }
        Player player = (Player) sender;
        if (which == null || sizeArg == null
                || !(which.equalsIgnoreCase("start") || which.equalsIgnoreCase("finish"))) {
            player.sendMessage(ChatColor.RED + "Usage: /glidescoreboard size <start|finish> <size>");
            return;
        }
        boolean isStart = which.equalsIgnoreCase("start");

        double size;
        try {
            size = Double.parseDouble(sizeArg);
        } catch (NumberFormatException e) {
            player.sendMessage(ChatColor.RED + "'" + sizeArg + "' isn't a number.");
            return;
        }
        if (Double.isNaN(size) || Double.isInfinite(size) || size < 1.0 || size > MAX_LINE_HALF_SIZE) {
            player.sendMessage(ChatColor.RED + "Size must be between 1 and " + (int) MAX_LINE_HALF_SIZE + " blocks.");
            return;
        }

        String worldName = player.getWorld().getName();
        Map<String, Plane> lines = isStart ? startLines : finishLines;
        Plane old = lines.get(worldName);
        if (old == null) {
            player.sendMessage(ChatColor.RED + "No " + (isStart ? "start" : "finish") + " line is set in this world yet. Use /glidescoreboard "
                    + (isStart ? "startline" : "finishline") + " first.");
            return;
        }

        lines.put(worldName, new Plane(old.world, old.axis, old.coord, old.sign, old.center, size));
        saveLines();
        player.sendMessage(ChatColor.GREEN + (isStart ? "Start" : "Finish") + " line in '" + worldName + "' now extends "
                + sizeArg + " blocks each way from its block. Use /glidescoreboard showline to check it.");
    }

    /**
     * /glidescoreboard showline [start|finish]
     * Draws particles over the plane(s) for this world so the admin can check them by eye.
     * Start = green, finish = red, and a white arrow points toward the course side.
     */
    private void handleShowLine(CommandSender sender, String which) {
        if (!requireAdminPlayer(sender)) {
            return;
        }
        Player player = (Player) sender;
        String worldName = player.getWorld().getName();

        boolean wantStart = which == null || which.equalsIgnoreCase("start");
        boolean wantFinish = which == null || which.equalsIgnoreCase("finish");
        if (!wantStart && !wantFinish) {
            player.sendMessage(ChatColor.RED + "Usage: /glidescoreboard showline [start|finish]");
            return;
        }

        final Plane start = wantStart ? startLines.get(worldName) : null;
        final Plane finish = wantFinish ? finishLines.get(worldName) : null;
        if (start == null && finish == null) {
            player.sendMessage(ChatColor.RED + "No line set in this world. Use /glidescoreboard startline and finishline first.");
            return;
        }

        player.sendMessage(ChatColor.GREEN + "Showing " + (start != null ? "start (green)" : "")
                + (start != null && finish != null ? " and " : "") + (finish != null ? "finish (red)" : "")
                + " for " + showLineSeconds + "s. White arrow = the course side.");

        final int totalRuns = Math.max(1, showLineSeconds * 2); // every 10 ticks
        new BukkitRunnable() {
            int runs = 0;

            @Override
            public void run() {
                if (!player.isOnline() || runs++ >= totalRuns) {
                    cancel();
                    return;
                }
                if (start != null) {
                    drawPlane(player, start, Color.LIME);
                }
                if (finish != null) {
                    drawPlane(player, finish, Color.RED);
                }
            }
        }.runTaskTimer(this, 0L, 10L);
    }

    /** Covers the plane's rectangle with a grid (1 block apart, wider for very big planes), a denser outline, and an arrow toward the course side. */
    private void drawPlane(Player player, Plane plane, Color color) {
        World world = Bukkit.getWorld(plane.world);
        if (world == null || !world.equals(player.getWorld())) {
            return;
        }
        Particle.DustOptions fill = new Particle.DustOptions(color, 1.0f);
        Particle.DustOptions edge = new Particle.DustOptions(color, 1.6f);
        Particle.DustOptions arrow = new Particle.DustOptions(Color.WHITE, 1.4f);

        int u = (plane.axis + 1) % 3;
        int v = (plane.axis + 2) % 3;
        double h = plane.halfSize;
        double[] p = new double[3];
        p[plane.axis] = plane.coord;

        // Grid covering the whole plane
        double step = Math.max(1.0, h / 25.0);
        for (double du = -h; du <= h + 1e-9; du += step) {
            for (double dv = -h; dv <= h + 1e-9; dv += step) {
                p[u] = plane.center[u] + du;
                p[v] = plane.center[v] + dv;
                spawnDust(player, p, fill);
            }
        }
        // Outline of the rectangle
        for (double d = -h; d <= h + 1e-9; d += 0.5) {
            p[u] = plane.center[u] + d; p[v] = plane.center[v] - h; spawnDust(player, p, edge);
            p[u] = plane.center[u] + d; p[v] = plane.center[v] + h; spawnDust(player, p, edge);
            p[u] = plane.center[u] - h; p[v] = plane.center[v] + d; spawnDust(player, p, edge);
            p[u] = plane.center[u] + h; p[v] = plane.center[v] + d; spawnDust(player, p, edge);
        }
        // Arrow from the middle of the plane pointing toward the course side
        p[u] = plane.center[u];
        p[v] = plane.center[v];
        for (double d = 0; d <= 4.0; d += 0.25) {
            p[plane.axis] = plane.coord + d * plane.sign;
            spawnDust(player, p, arrow);
        }
    }

    private void spawnDust(Player player, double[] p, Particle.DustOptions dust) {
        Location l = player.getLocation();
        double dx = p[0] - l.getX(), dy = p[1] - l.getY(), dz = p[2] - l.getZ();
        if (dx * dx + dy * dy + dz * dz > 80.0 * 80.0) {
            return; // only draw what the admin can actually see
        }
        player.spawnParticle(Particle.DUST, p[0], p[1], p[2], 1, 0, 0, 0, 0, dust, true);
    }

    // -------------------------------------------------------------------------
    // Line persistence (lines.yml)
    // -------------------------------------------------------------------------

    private void loadLines() {
        startLines.clear();
        finishLines.clear();
        if (linesFile == null || !linesFile.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(linesFile);
        ConfigurationSection worlds = yaml.getConfigurationSection("worlds");
        if (worlds == null) {
            return;
        }
        for (String worldName : worlds.getKeys(false)) {
            Plane start = readPlane(worlds.getConfigurationSection(worldName + ".start"), worldName);
            Plane finish = readPlane(worlds.getConfigurationSection(worldName + ".finish"), worldName);
            if (start != null) startLines.put(worldName, start);
            if (finish != null) finishLines.put(worldName, finish);
        }
    }

    private Plane readPlane(ConfigurationSection sec, String worldName) {
        if (sec == null) {
            return null;
        }
        int axis = sec.getInt("axis", -1);
        if (axis < 0 || axis > 2) {
            getLogger().warning("Ignoring invalid line in lines.yml for world " + worldName);
            return null;
        }
        double[] center = {sec.getDouble("center_x"), sec.getDouble("center_y"), sec.getDouble("center_z")};
        // Each line keeps its own size (see /glidescoreboard size). line_half_size is only the default
        // for lines that don't have one saved.
        return new Plane(worldName, axis, sec.getDouble("coord"), sec.getInt("sign", 1), center,
                sec.getDouble("half_size", lineHalfSize));
    }

    private void saveLines() {
        YamlConfiguration yaml = new YamlConfiguration();
        Set<String> names = new TreeSet<>(startLines.keySet());
        names.addAll(finishLines.keySet());
        for (String worldName : names) {
            writePlane(yaml, "worlds." + worldName + ".start", startLines.get(worldName));
            writePlane(yaml, "worlds." + worldName + ".finish", finishLines.get(worldName));
        }
        try {
            yaml.save(linesFile);
        } catch (IOException e) {
            getLogger().warning("Failed to save lines.yml: " + e.getMessage());
        }
    }

    private void writePlane(YamlConfiguration yaml, String path, Plane plane) {
        if (plane == null) {
            return;
        }
        yaml.set(path + ".axis", plane.axis);
        yaml.set(path + ".coord", plane.coord);
        yaml.set(path + ".sign", plane.sign);
        yaml.set(path + ".center_x", plane.center[0]);
        yaml.set(path + ".center_y", plane.center[1]);
        yaml.set(path + ".center_z", plane.center[2]);
        yaml.set(path + ".half_size", plane.halfSize);
    }

    // -------------------------------------------------------------------------
    // Plugin lifecycle
    // -------------------------------------------------------------------------

    @Override
    public void onDisable() {
        if (ghostVisualizerTask != null) {
            ghostVisualizerTask.cancel();
        }
        saveHighScores();
        playerScoreboardTasks.values().forEach(BukkitTask::cancel);
    }

    // -------------------------------------------------------------------------
    // Utility
    // -------------------------------------------------------------------------

    private static class PlayerScore implements Comparable<PlayerScore> {
        String playerName;
        long time;

        PlayerScore(String playerName, long time) {
            this.playerName = playerName;
            this.time = time;
        }

        @Override
        public int compareTo(PlayerScore other) {
            return Long.compare(this.time, other.time);
        }
    }
}
