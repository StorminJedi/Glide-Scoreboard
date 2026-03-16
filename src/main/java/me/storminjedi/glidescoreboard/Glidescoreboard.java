package me.storminjedi.glidescoreboard;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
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
        File primaryFile = findExistingPrimaryGhostFile(worldName);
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
            sender.sendMessage(ChatColor.RED + "Usage: /glidescoreboard <add|remove|reload|stoprace> [worldname|player]");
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

            default:
                sender.sendMessage(ChatColor.RED + "Unknown command. Use add, remove, reload, or stoprace.");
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
        loadTimerSettings(); // also reloads maxGhostHistory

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

    private void processResult(Player player, String worldName, long timeTakenMillis) {
        Map<String, List<Long>> worldScores = worldHighScores.computeIfAbsent(worldName, k -> new HashMap<>());
        String playerName = player.getName();

        List<Long> playerScores = worldScores.computeIfAbsent(playerName, k -> new ArrayList<>());

        boolean isMapRecord = worldScores.values().stream()
                .flatMap(List::stream)
                .noneMatch(score -> score < timeTakenMillis);

        if (isMapRecord) {
            List<Location> ghostLocations = playerGhostData.get(player.getUniqueId());
            if (ghostLocations != null) {
                saveGhostData(worldName, playerName, ghostLocations);
            }
        }

        playerGhostData.remove(player.getUniqueId());

        List<Long> topFiveTimes = worldScores.values().stream()
                .flatMap(List::stream)
                .sorted()
                .limit(5)
                .collect(Collectors.toList());

        boolean isTopFiveRecord = topFiveTimes.isEmpty() || timeTakenMillis < topFiveTimes.get(topFiveTimes.size() - 1);

        if (playerScores.size() == 5 && timeTakenMillis >= playerScores.get(playerScores.size() - 1)) {
            String subtitle = String.format("Finished in %.2f seconds", timeTakenMillis / 1000.0);
            ChatColor subtitleColor = ChatColor.GREEN;
            String unicodeImage = "\uE001  ";
            player.sendTitle(unicodeImage, subtitleColor + subtitle, 10, 70, 20);
            player.sendMessage(String.format("You completed the course in %.2f seconds!", timeTakenMillis / 1000.0));
            return;
        }

        playerScores.add(timeTakenMillis);
        Collections.sort(playerScores);

        while (playerScores.size() > 5) {
            playerScores.remove(playerScores.size() - 1);
        }

        boolean isNewPersonalBest = playerScores.get(0).equals(timeTakenMillis);

        player.sendMessage(String.format("You completed the course in %.2f seconds!", timeTakenMillis / 1000.0));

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
            subtitle = String.format("Finished in %.2f seconds", timeTakenMillis / 1000.0);
            subtitleColor = ChatColor.GREEN;
        }

        String unicodeImage = "\uE001  ";
        player.sendTitle(unicodeImage, subtitleColor + subtitle, 10, 70, 20);

        saveHighScores();

        playerStartTimes.remove(player.getUniqueId());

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
                if (playerSection != null) {
                    for (String playerName : playerSection.getKeys(false)) {
                        List<Long> scores = worldConfig.getLongList("player." + playerName);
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

        Block block = player.getLocation().getBlock();
        if (block.getType() == Material.LIGHT) {
            BlockData blockData = block.getBlockData();
            if (blockData instanceof Levelled) {
                Levelled levelledBlock = (Levelled) blockData;
                int lightLevel = levelledBlock.getLevel();

                if (lightLevel == 0 && !playerStartTimes.containsKey(player.getUniqueId())) {
                    long currentTime = System.currentTimeMillis();
                    long roundedStartTime = (currentTime / 50) * 50;
                    playerStartTimes.put(player.getUniqueId(), roundedStartTime);
                    playerGhostProgress.put(player.getUniqueId(), 0);
                    player.sendMessage("Course started!");
                } else if (lightLevel == 15) {
                    Long startTime = playerStartTimes.remove(player.getUniqueId());
                    playerGhostProgress.remove(player.getUniqueId());
                    notifiedPlayers.remove(player.getUniqueId());
                    if (startTime != null) {
                        long currentEndTime = System.currentTimeMillis();
                        long roundedEndTime = (currentEndTime / 50) * 50;
                        long timeTakenMillis = roundedEndTime - startTime;
                        processResult(player, worldName, timeTakenMillis);
                    }
                }
            }
        }

        Long startTime = playerStartTimes.get(player.getUniqueId());
        if (startTime != null) {
            long elapsedTimeSeconds = (System.currentTimeMillis() - startTime) / 1000;

            if (elapsedTimeSeconds > stopTimerSeconds) {
                playerStartTimes.remove(player.getUniqueId());
                playerGhostProgress.remove(player.getUniqueId());
                playerGhostData.remove(player.getUniqueId());
                notifiedPlayers.remove(player.getUniqueId());
                player.sendMessage(ChatColor.RED + "Race has exceeded " + stopTimerSeconds + " seconds, stopping timer");
            }
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String worldName = player.getWorld().getName();

        if (config.getStringList("worlds").contains(worldName) ||
                config.getStringList("lobby").contains(worldName)) {
            startScoreboardUpdate(player);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        playerStartTimes.remove(player.getUniqueId());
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
        playerStartTimes.remove(player.getUniqueId());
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
                .sorted((a, b) -> Long.compare(
                        a.getValue().isEmpty() ? Long.MAX_VALUE : a.getValue().get(0),
                        b.getValue().isEmpty() ? Long.MAX_VALUE : b.getValue().get(0)
                ))
                .limit(5)
                .collect(Collectors.toList());

        int scoreValue = 7;
        for (Map.Entry<String, List<Long>> entry : sortedPlayers) {
            if (!entry.getValue().isEmpty()) {
                String displayName = String.format("%.2f %s", entry.getValue().get(0) / 1000.0, entry.getKey());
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
                String personalScore = String.format("%.2f", score / 1000.0);
                Score personalScoreEntry = objective.getScore(personalScore);
                personalScoreEntry.setScore(scoreValue--);
            }
        }

        Long startTime = playerStartTimes.get(player.getUniqueId());
        if (startTime != null) {
            long currentTimeMillis = System.currentTimeMillis() - startTime;
            String timeDisplay = String.format(ChatColor.GREEN + "Current: %.1f", currentTimeMillis / 1000.0);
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
                    .filter(entry -> !entry.getValue().isEmpty())
                    .min(Comparator.comparingLong(entry -> entry.getValue().get(0)));

            if (topRecord.isPresent()) {
                String worldName = world.replace("glide_", "").replace("_", " ");
                String recordDisplay = String.format("%s: %.2f, %s",
                        worldName.substring(0, 1).toUpperCase() + worldName.substring(1),
                        topRecord.get().getValue().get(0) / 1000.0,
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

        playerStartTimes.remove(playerUUID);
        playerGhostProgress.remove(playerUUID);
        notifiedPlayers.remove(playerUUID);
        playerGhostData.remove(playerUUID);

        updateScoreboard(targetPlayer);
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
