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
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.*;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.Particle;

import java.util.*;
import java.io.File;
import java.io.IOException;
import java.util.stream.Collectors;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.user.User;
import net.luckperms.api.cacheddata.CachedPermissionData;


public class Glidescoreboard extends JavaPlugin implements Listener {
    private boolean requirePermissionForPublic;
    private int stopTimerSeconds;
    private int stopGhostSeconds;
    private FileConfiguration config;
    private Map<UUID, Long> playerStartTimes;
    private Map<String, Map<String, List<Long>>> worldHighScores;
    private Map<UUID, BukkitTask> playerScoreboardTasks;
    private String lobbyWorld;
    private Map<UUID, List<Location>> playerGhostData;
    private File ghostDataFile;
    private FileConfiguration ghostData;
    private Map<String, List<Location>> worldGhostLocations; // Store ghost locations by world
    private BukkitTask ghostVisualizerTask; // Task for showing particles
    private static final double VIEW_DISTANCE = 75.0; // Maximum distance to show particles
    private Map<UUID, Integer> playerGhostProgress; // Track ghost progress for each racing player
    private Set<UUID> notifiedPlayers; // Track players notified for ghost data
    private Particle fillParticle;
    private Particle raceParticle;
    private LuckPerms luckPerms;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        config = getConfig();
        playerStartTimes = new HashMap<>();
        worldHighScores = new HashMap<>();
        playerScoreboardTasks = new HashMap<>();
        playerGhostData = new HashMap<>();
        notifiedPlayers = new HashSet<>();

        // Try to hook into LuckPerms (optional)
        setupLuckPerms();

        loadParticleSettings();

        loadTimerSettings();

        // Load lobby world
        List<String> lobbyWorlds = config.getStringList("lobby");

        loadHighScores();

        // Preload LuckPerms user data for all players in high scores
        preloadLuckPermsUsers();

        getServer().getPluginManager().registerEvents(this, this);
        getCommand("glidescoreboard").setExecutor(this);

        // Start scoreboard for all online players
        for (Player player : Bukkit.getOnlinePlayers()) {
            startScoreboardUpdate(player);
        }

        ghostDataFile = new File(getDataFolder(), "ghostdata.yml");
        if (!ghostDataFile.exists()) {
            saveResource("ghostdata.yml", false);
        }
        ghostData = YamlConfiguration.loadConfiguration(ghostDataFile);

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

        requirePermissionForPublic = config.getBoolean("require_permission_for_public", false);

        // Warn if permission filtering is enabled but LuckPerms isn't available
        if (requirePermissionForPublic && luckPerms == null) {
            getLogger().warning("require_permission_for_public is enabled but LuckPerms is not installed!");
            getLogger().warning("Permission filtering will fall back to online players only.");
        }
    }

    private void preloadLuckPermsUsers() {
        if (luckPerms == null || !requirePermissionForPublic) {
            return;
        }

        getLogger().info("Preloading LuckPerms user data for permission checks...");

        // Collect all unique player names from high scores
        Set<String> allPlayers = new HashSet<>();
        for (Map<String, List<Long>> worldScores : worldHighScores.values()) {
            allPlayers.addAll(worldScores.keySet());
        }

        if (allPlayers.isEmpty()) {
            getLogger().info("No players to preload.");
            return;
        }

        // Load all users asynchronously
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            int loaded = 0;
            for (String playerName : allPlayers) {
                try {
                    UUID playerUUID = Bukkit.getOfflinePlayer(playerName).getUniqueId();

                    // Load user if not already cached
                    if (luckPerms.getUserManager().getUser(playerUUID) == null) {
                        luckPerms.getUserManager().loadUser(playerUUID).join();
                        loaded++;
                    }
                } catch (Exception e) {
                    getLogger().warning("Failed to preload user " + playerName + ": " + e.getMessage());
                }
            }

            getLogger().info("Preloaded " + loaded + " LuckPerms users for permission checks.");
        });
    }

    private void setupLuckPerms() {
        if (getServer().getPluginManager().getPlugin("LuckPerms") != null) {
            try {
                var registration = getServer().getServicesManager().getRegistration(LuckPerms.class);
                if (registration != null) {
                    luckPerms = registration.getProvider();
                    getLogger().info("LuckPerms found! Permission-based filtering enabled.");
                }
            } catch (Exception e) {
                luckPerms = null;
                getLogger().warning("Could not hook into LuckPerms: " + e.getMessage());
            }
        } else {
            luckPerms = null;
            getLogger().info("LuckPerms not found. Running without permission-based filtering.");
        }
    }

    private boolean hasPublicPermission(String playerName) {
        if (!requirePermissionForPublic) {
            return true;
        }

        // Try online player first (works with or without LuckPerms)
        Player onlinePlayer = Bukkit.getPlayer(playerName);
        if (onlinePlayer != null) {
            return onlinePlayer.hasPermission("glide.publicresults");
        }

        // If LuckPerms is available, check offline player
        if (luckPerms != null) {
            try {
                UUID playerUUID = Bukkit.getOfflinePlayer(playerName).getUniqueId();

                // Try to get cached user first
                User user = luckPerms.getUserManager().getUser(playerUUID);

                // If user is not loaded, load them synchronously (blocking)
                if (user == null) {
                    user = luckPerms.getUserManager().loadUser(playerUUID).join();
                }

                if (user != null) {
                    CachedPermissionData permissionData = user.getCachedData().getPermissionData();
                    return permissionData.checkPermission("glide.publicresults").asBoolean();
                }
            } catch (Exception e) {
                getLogger().warning("Error checking LuckPerms permission for " + playerName + ": " + e.getMessage());
            }
        }

        // Fallback: if LuckPerms isn't available and player is offline,
        // default to true (show everyone's scores)
        return true;
    }

    private void loadParticleSettings() {
        // Get particle types from config with defaults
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
    }

    private void loadAllGhostData() {
        for (String world : config.getStringList("worlds")) {
            String ghostDataString = ghostData.getString(world);
            if (ghostDataString != null) {
                List<Location> locations = new ArrayList<>();
                String[] locationStrings = ghostDataString.split("\n");

                World bukkitWorld = Bukkit.getWorld(world);
                if (bukkitWorld != null) {
                    for (String locationString : locationStrings) {
                        String[] coords = locationString.trim().split(" ");
                        if (coords.length >= 3) {
                            try {
                                double x = Double.parseDouble(coords[0]);
                                double y = Double.parseDouble(coords[1]);
                                double z = Double.parseDouble(coords[2]);
                                locations.add(new Location(bukkitWorld, x, y, z));
                            } catch (NumberFormatException e) {
                                getLogger().warning("Invalid ghost data coordinate in world " + world);
                            }
                        }
                    }
                }
                worldGhostLocations.put(world, locations);
            }
        }
    }

    private void startGhostPositionUpdate() {
        // Update current ghost position every 2 ticks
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

                            // Calculate current ghost position index
                            long raceTime = System.currentTimeMillis() - playerStartTimes.get(player.getUniqueId());
                            int currentIndex = (int) (raceTime / 100); // 2 ticks = 100ms

                            // Only show current ghost position if within valid range
                            if (currentIndex >= 0 && currentIndex < locations.size()) {
                                Location ghostLoc = locations.get(currentIndex);

                                // Only show if within view distance
                                if (ghostLoc.getWorld().equals(playerLoc.getWorld()) &&
                                        ghostLoc.distance(playerLoc) <= VIEW_DISTANCE) {

                                    // Spawn only the current position particle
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
            // For each world with ghost data
            for (Map.Entry<String, List<Location>> entry : worldGhostLocations.entrySet()) {
                String worldName = entry.getKey();
                List<Location> locations = entry.getValue();
                World world = Bukkit.getWorld(worldName);

                if (world != null && !locations.isEmpty()) {
                    // Get all players in this world who have the permission
                    for (Player player : world.getPlayers()) {
                        if (player.hasPermission("glidescoreboard.showghostdata")) {
                            Location playerLoc = player.getLocation();

                            // Get the current ghost progress for this player if they're racing
                            int progressIndex = -1;
                            if (playerStartTimes.containsKey(player.getUniqueId())) {
                                long raceTime = System.currentTimeMillis() - playerStartTimes.get(player.getUniqueId());
                                // Convert race time to ticks (1 tick = 50ms)
                                progressIndex = (int) (raceTime / 100); // 2 ticks = 100ms
                            }

                            // Show particles for ghost trail
                            for (int i = 0; i < locations.size(); i++) {
                                Location ghostLoc = locations.get(i);

                                // Only show particles within VIEW_DISTANCE blocks
                                if (ghostLoc.getWorld().equals(playerLoc.getWorld()) &&
                                        ghostLoc.distance(playerLoc) <= VIEW_DISTANCE) {

                                    // Determine particle type based on ghost progress
                                    Particle particleType = (progressIndex >= i) ?
                                            raceParticle : fillParticle;

                                    player.spawnParticle(particleType, ghostLoc.getX(), ghostLoc.getY(), ghostLoc.getZ(), 1, 0, 0, 0, 0, null, true);
                                }
                            }
                        }
                    }
                }
            }
        }, 0L, 5L); // Run every 5 ticks
    }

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
            sender.sendMessage(ChatColor.RED + "Usage: /glidescoreboard <add|remove|reload> [worldname]");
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

        // Start scoreboard for players in the newly added world
        for (Player player : world.getPlayers()) {
            startScoreboardUpdate(player);
        }

        sender.sendMessage(ChatColor.GREEN + "World '" + worldName + "' has been added to GlideScoreboard!");
    }

    private void recordGhostPosition(Player player) {
        UUID playerUUID = player.getUniqueId();

        // Check if permission is required and player doesn't have it
        if (requirePermissionForPublic && !player.hasPermission("glide.publicresults")) {
            return; // Don't record ghost data for players without permission
        }

        // Check if the player is currently racing
        Long startTime = playerStartTimes.get(playerUUID);
        if (startTime != null) {
            long elapsedTimeSeconds = (System.currentTimeMillis() - startTime) / 1000;

            // If the race time exceeds 150 seconds, clear ghost data
            if (elapsedTimeSeconds > stopGhostSeconds) {
                playerGhostData.remove(playerUUID);

                // Send the message only once
                if (!notifiedPlayers.contains(playerUUID)) {
                    player.sendMessage(ChatColor.RED + "Race is longer than " + stopGhostSeconds + " seconds, no longer storing Ghost Data");
                    notifiedPlayers.add(playerUUID); // Mark the player as notified
                }
                return;
            }
        }

        // Record player's current location, adjusted 0.3 blocks above the origin
        Location location = player.getLocation();
        location.setY(location.getY() + 0.3);

        playerGhostData.computeIfAbsent(playerUUID, k -> new ArrayList<>()).add(location);
    }

    private void saveGhostData(String worldName, List<Location> locations) {
        StringBuilder ghostDataBuilder = new StringBuilder();

        // Convert locations to string format
        for (Location loc : locations) {
            ghostDataBuilder.append(String.format("%.2f %.2f %.2f\n",
                    loc.getX(), loc.getY(), loc.getZ()));
        }

        // Save to configuration
        ghostData.set(worldName, ghostDataBuilder.toString());

        // Update in-memory ghost locations
        worldGhostLocations.put(worldName, new ArrayList<>(locations));

        // Save the file
        try {
            ghostData.save(ghostDataFile);
        } catch (IOException e) {
            getLogger().warning("Failed to save ghost data: " + e.getMessage());
        }
    }

    private void handleRemoveWorld(CommandSender sender, String worldName) {
        List<String> worlds = config.getStringList("worlds");
        if (!worlds.contains(worldName)) {
            sender.sendMessage(ChatColor.RED + "World '" + worldName + "' is not enabled!");
            return;
        }

        worlds.remove(worldName);
        config.set("worlds", worlds);
        config.set("highscores." + worldName, null);  // Remove highscores for this world
        saveConfig();
        loadHighScores();

        // Stop scoreboards for players in the removed world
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
        loadTimerSettings();
        requirePermissionForPublic = config.getBoolean("require_permission_for_public", false);

        // Restart scoreboards for all applicable players
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (config.getStringList("worlds").contains(player.getWorld().getName())) {
                startScoreboardUpdate(player);
            }
        }

        sender.sendMessage(ChatColor.GREEN + "GlideScoreboard configuration reloaded!");
    }

    @Override
    public void onDisable() {
        // Cancel ghost visualizer task
        if (ghostVisualizerTask != null) {
            ghostVisualizerTask.cancel();
        }
        saveHighScores();
        playerScoreboardTasks.values().forEach(BukkitTask::cancel);
    }

    private void loadHighScores() {
        worldHighScores.clear();
        for (String world : config.getStringList("worlds")) {
            Map<String, List<Long>> playerScores = new HashMap<>();
            ConfigurationSection worldSection = config.getConfigurationSection("highscores." + world + ".player");

            if (worldSection != null) {
                for (String playerName : worldSection.getKeys(false)) {
                    List<Long> scores = worldSection.getLongList(playerName);
                    playerScores.put(playerName, scores);
                }
            }

            worldHighScores.put(world, playerScores);
        }
    }

    private void saveHighScores() {
        for (Map.Entry<String, Map<String, List<Long>>> worldEntry : worldHighScores.entrySet()) {
            String world = worldEntry.getKey();
            Map<String, List<Long>> playerScores = worldEntry.getValue();

            for (Map.Entry<String, List<Long>> playerEntry : playerScores.entrySet()) {
                config.set("highscores." + world + ".player." + playerEntry.getKey(), playerEntry.getValue());
            }
        }
        saveConfig();
    }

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
                    // Start the timer - round DOWN to nearest tick
                    long currentTime = System.currentTimeMillis();
                    long roundedStartTime = (currentTime / 50) * 50;
                    playerStartTimes.put(player.getUniqueId(), roundedStartTime);
                    playerGhostProgress.put(player.getUniqueId(), 0);
                    player.sendMessage("Course started!");
                } else if (lightLevel == 15) {
                    // End the timer and process the result
                    Long startTime = playerStartTimes.remove(player.getUniqueId());
                    playerGhostProgress.remove(player.getUniqueId());
                    notifiedPlayers.remove(player.getUniqueId());
                    if (startTime != null) {
                        // Round DOWN end time to nearest tick
                        long currentEndTime = System.currentTimeMillis();
                        long roundedEndTime = (currentEndTime / 50) * 50;
                        long timeTakenMillis = roundedEndTime - startTime;
                        processResult(player, worldName, timeTakenMillis);
                    }
                }
            }
        }

        // Add logic to handle races exceeding 900 seconds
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

        // Only modify scoreboard if in configured world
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

        // Restore main scoreboard before player quits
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

        // Check if the new world is in our config
        if (config.getStringList("worlds").contains(newWorldName) ||
                config.getStringList("lobby").contains(newWorldName)) {
            startScoreboardUpdate(player);
        } else {
            // If not in our worlds, restore their original scoreboard
            player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        }
    }

    private void processResult(Player player, String worldName, long timeTakenMillis) {
        Map<String, List<Long>> worldScores = worldHighScores.computeIfAbsent(worldName, k -> new HashMap<>());
        String playerName = player.getName();
        boolean hasPublicPermission = hasPublicPermission(playerName); // Use helper method

        // Get or create player's score list
        List<Long> playerScores = worldScores.computeIfAbsent(playerName, k -> new ArrayList<>());

        // Check if this is the fastest time ever for this world (only among players with permission if required)
        boolean isMapRecord = false;
        if (hasPublicPermission) {
            isMapRecord = worldScores.entrySet().stream()
                    .filter(entry -> !requirePermissionForPublic ||
                            Bukkit.getOfflinePlayer(entry.getKey()).getPlayer() == null ||
                            Bukkit.getOfflinePlayer(entry.getKey()).getPlayer().hasPermission("glide.publicresults"))
                    .flatMap(entry -> entry.getValue().stream())
                    .noneMatch(score -> score < timeTakenMillis);

            if (isMapRecord) {
                List<Location> ghostLocations = playerGhostData.get(player.getUniqueId());
                if (ghostLocations != null) {
                    saveGhostData(worldName, ghostLocations);
                }
            }
        }

        // Clear ghost data for this player
        playerGhostData.remove(player.getUniqueId());

        // Find the top 5 times (only among players with permission if required)
        List<Long> topFiveTimes;
        if (requirePermissionForPublic) {
            topFiveTimes = worldScores.entrySet().stream()
                    .filter(entry -> hasPublicPermission(entry.getKey())) // Use helper method
                    .flatMap(entry -> entry.getValue().stream())
                    .sorted()
                    .limit(5)
                    .collect(Collectors.toList());
        } else {
            topFiveTimes = worldScores.values().stream()
                    .flatMap(List::stream)
                    .sorted()
                    .limit(5)
                    .collect(Collectors.toList());
        }

        // Check if this time is a top 5 record
        boolean isTopFiveRecord = hasPublicPermission &&
                (topFiveTimes.isEmpty() || timeTakenMillis < topFiveTimes.get(topFiveTimes.size() - 1));

        // If this time is slower than the 5th best time, don't add it (only for players with permission)
        if (hasPublicPermission && playerScores.size() == 5 && timeTakenMillis >= playerScores.get(playerScores.size() - 1)) {
            String subtitle = String.format("Finished in %.2f seconds", timeTakenMillis / 1000.0);
            ChatColor subtitleColor = ChatColor.GREEN;
            String unicodeImage = "\uE001  ";
            player.sendTitle(unicodeImage, subtitleColor + subtitle, 10, 70, 20);
            player.sendMessage(String.format("You completed the course in %.2f seconds!", timeTakenMillis / 1000.0));
            return;
        }

        // Add the new time (always add for personal tracking)
        playerScores.add(timeTakenMillis);

        // Sort the scores
        Collections.sort(playerScores);

        // Keep only the top 5
        while (playerScores.size() > 5) {
            playerScores.remove(playerScores.size() - 1);
        }

        // Check if this is a record
        boolean isNewPersonalBest = playerScores.get(0).equals(timeTakenMillis);

        // Display results
        player.sendMessage(String.format("You completed the course in %.2f seconds!", timeTakenMillis / 1000.0));

        // Title and subtitle logic
        String subtitle;
        ChatColor subtitleColor;
        if (isMapRecord && hasPublicPermission) {
            subtitle = "New Map Record!";
            subtitleColor = ChatColor.GOLD;
        } else if (isTopFiveRecord && isNewPersonalBest && hasPublicPermission) {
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

        // Only save if player has permission (for public leaderboard)
        if (hasPublicPermission) {
            saveHighScores();
        }

        playerStartTimes.remove(player.getUniqueId());
        playerGhostProgress.remove(player.getUniqueId());
        notifiedPlayers.remove(player.getUniqueId());
    }

    private void startScoreboardUpdate(Player player) {
        stopScoreboardUpdate(player);  // Ensure any existing task is cancelled

        String worldName = player.getWorld().getName();
        if (config.getStringList("worlds").contains(worldName) ||
                config.getStringList("lobby").contains(worldName)) {
            // Create a new scoreboard for this player in our world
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
        // Only reset scoreboard if player is leaving a configured world
        if (config.getStringList("worlds").contains(worldName) ||
                config.getStringList("lobby").contains(worldName)) {
            player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        }
    }

    private void updateScoreboard(Player player) {
        String worldName = player.getWorld().getName();

        // Check for lobby world scoreboard
        if (worldName.equals(lobbyWorld)) {
            updateLobbyScoreboard(player);
            return;
        }

        // Normal world scoreboard
        Map<String, List<Long>> worldScores = worldHighScores.get(worldName);
        if (worldScores == null) {
            return;
        }

        // Get or create scoreboard and objective
        Scoreboard board = player.getScoreboard();
        if (board == Bukkit.getScoreboardManager().getMainScoreboard()) {
            board = Bukkit.getScoreboardManager().getNewScoreboard();
            player.setScoreboard(board);
        }

        Objective objective = board.getObjective("highscores");
        if (objective == null) {
            objective = board.registerNewObjective("highscores", "dummy", ChatColor.GOLD + "High Scores");
            objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        }

        // Clear all existing scores
        for (String entry : board.getEntries()) {
            board.resetScores(entry);
        }

        // Top 5 Players (filtered by permission if required)
        List<Map.Entry<String, List<Long>>> sortedPlayers;
        if (requirePermissionForPublic) {
            sortedPlayers = worldScores.entrySet().stream()
                    .filter(entry -> hasPublicPermission(entry.getKey()))
                    .sorted((a, b) -> Long.compare(
                            a.getValue().isEmpty() ? Long.MAX_VALUE : a.getValue().get(0),
                            b.getValue().isEmpty() ? Long.MAX_VALUE : b.getValue().get(0)
                    ))
                    .limit(5)
                    .collect(Collectors.toList());
        } else {
            sortedPlayers = worldScores.entrySet().stream()
                    .sorted((a, b) -> Long.compare(
                            a.getValue().isEmpty() ? Long.MAX_VALUE : a.getValue().get(0),
                            b.getValue().isEmpty() ? Long.MAX_VALUE : b.getValue().get(0)
                    ))
                    .limit(5)
                    .collect(Collectors.toList());
        }

        int scoreValue = 7;
        for (Map.Entry<String, List<Long>> entry : sortedPlayers) {
            if (!entry.getValue().isEmpty()) {
                String displayName = String.format("%.2f %s", entry.getValue().get(0) / 1000.0, entry.getKey());
                Score scoreEntry = objective.getScore(displayName);
                scoreEntry.setScore(scoreValue);
                scoreValue--;
            }
        }

        // Personal Records
        String playerName = player.getName();
        List<Long> playerScores = worldScores.get(playerName);
        if (playerScores != null && !playerScores.isEmpty()) {
            // Add a blank line before personal records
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

        // Current run timer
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
    }

    private void updateLobbyScoreboard(Player player) {
        // Check if the player is in a lobby world
        if (!config.getStringList("lobby").contains(player.getWorld().getName())) {
            return;
        }

        // Get or create scoreboard and objective
        Scoreboard board = player.getScoreboard();
        if (board == Bukkit.getScoreboardManager().getMainScoreboard()) {
            board = Bukkit.getScoreboardManager().getNewScoreboard();
            player.setScoreboard(board);
        }

        Objective objective = board.getObjective("worldrecords");
        if (objective == null) {
            objective = board.registerNewObjective("worldrecords", "dummy", ChatColor.GOLD + "Records");
            objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        }

        // Clear all existing scores
        for (String entry : board.getEntries()) {
            board.resetScores(entry);
        }

        int scoreValue = 7;
        for (String world : config.getStringList("worlds")) {
            Map<String, List<Long>> worldScores = worldHighScores.get(world);
            if (worldScores == null || worldScores.isEmpty()) {
                continue;
            }

            // Find top record for this world (filtered by permission if required)
            Optional<Map.Entry<String, List<Long>>> topRecord;
            if (requirePermissionForPublic) {
                topRecord = worldScores.entrySet().stream()
                        .filter(entry -> !entry.getValue().isEmpty())
                        .filter(entry -> hasPublicPermission(entry.getKey()))
                        .min(Comparator.comparingLong(entry -> entry.getValue().get(0)));
            } else {
                topRecord = worldScores.entrySet().stream()
                        .filter(entry -> !entry.getValue().isEmpty())
                        .min(Comparator.comparingLong(entry -> entry.getValue().get(0)));
            }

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
    }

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

        // Remove the player's timer
        playerStartTimes.remove(playerUUID);

        playerGhostProgress.remove(playerUUID);

        notifiedPlayers.remove(playerUUID);

        playerGhostData.remove(playerUUID);

        // Update their scoreboard
        updateScoreboard(targetPlayer);

    }

    private static class PlayerScore implements Comparable<PlayerScore> {
        String playerName;
        long time;  // Time in nanoseconds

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
