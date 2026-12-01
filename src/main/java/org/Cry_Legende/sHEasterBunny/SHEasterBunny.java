package org.Cry_Legende.sHEasterBunny;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Rabbit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class SHEasterBunny extends JavaPlugin implements Listener {

    // Remplacé par /sheasterbunny reload, lu aussi depuis les fils des mondes
    private volatile YamlConfiguration config;
    // Listes de commandes propres au serveur : jamais complétées par les exemples du jar
    private static final String[] CONTENT = {"commands", "golden-rabbit.commands"};
    private Messages messages;
    private BukkitTask spawnTask;
    private File dataFile;
    private FileConfiguration dataConfig;

    // UUIDs des lapins en jeu (ensemble concurrent : ChunkUnloadEvent arrive depuis le thread du monde du chunk)
    private final Set<String> spawnedRabbits = ConcurrentHashMap.newKeySet();
    // Marque les lapins dorés (dans le PDC du lapin, plus de FixedMetadataValue)
    private NamespacedKey goldenKey;

    // Timer de despawn (concurrent : retiré aussi depuis le thread du monde au déchargement d'un chunk)
    private final Map<UUID, BukkitTask> despawnTasks = new ConcurrentHashMap<>();

    // Total attrape (historique)
    private final Map<UUID, Integer> caughtRabbits = new HashMap<>();

    // Attrape du jour
    private final Map<UUID, Integer> dailyCaughtRabbits = new HashMap<>();
    private String dailyCounterDate;
    private final Map<UUID, Long> dailyLimitMessageCooldowns = new HashMap<>();

    // Compteur de respawns a executer (une par une)
    private int pendingRespawns = 0;

    // data.yml : écrit hors du thread principal, au plus toutes les 10 s, et seulement si quelque chose a changé
    private boolean dirty;
    private long saveSeq;
    private long writtenSeq;
    private final Object fileLock = new Object();

    @Override
    public void onEnable() {
        goldenKey = new NamespacedKey(this, "golden");
        try {
            config = FichierConfig.charger(this, "config.yml", CONTENT);
        } catch (IOException | InvalidConfigurationException e) {
            // Fichier laissé tel quel : les valeurs du jar servent jusqu'au prochain reload
            getLogger().severe("config.yml illisible, valeurs du jar utilisées : " + Messages.describe(e));
            config = new YamlConfiguration();
            config.setDefaults(Messages.jarFile(this, "config.yml"));
        }
        messages = new Messages(this);
        messages.load();
        loadData();

        Bukkit.getPluginManager().registerEvents(this, this);

        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new PlaceholderHook(this).register();
        } else {
            getLogger().warning("PlaceholderAPI non trouve. Le hook ne sera pas enregistre.");
        }

        scheduleSpawn();

        PluginCommand command = getCommand("sheasterbunny");
        if (command != null) {
            AdminCommand admin = new AdminCommand(this);
            command.setExecutor(admin);
            command.setTabCompleter(admin);
        }

        new BukkitRunnable() {
            @Override
            public void run() {
                if (dirty) {
                    dirty = false;
                    saveDataAsync();
                }
            }
        }.runTaskTimer(this, 200L, 200L);
    }

    /** (Re)lance la tâche d'apparition avec l'intervalle de spawn-interval-ticks. */
    private void scheduleSpawn() {
        if (spawnTask != null) {
            spawnTask.cancel();
        }
        int interval = config.getInt("spawn-interval-ticks", 400);
        spawnTask = new BukkitRunnable() {
            @Override
            public void run() {
                spawnRabbits();
            }
        }.runTaskTimer(this, 0, interval);
    }

    Messages messages() {
        return messages;
    }

    /**
     * Relit config.yml et messages.yml. Les deux fichiers sont lus avant de remplacer quoi que ce soit : si l'un est
     * invalide, l'ancienne configuration reste active. data.yml n'est pas touché.
     *
     * @return null si tout est rechargé, sinon le fichier et l'erreur
     */
    String reloadAll() {
        YamlConfiguration loadedConfig;
        try {
            loadedConfig = FichierConfig.charger(this, "config.yml", CONTENT);
        } catch (IOException | InvalidConfigurationException e) {
            return named("config.yml", e);
        }
        YamlConfiguration loadedMessages;
        try {
            loadedMessages = messages.read();
        } catch (IOException | InvalidConfigurationException e) {
            return named("messages.yml", e);
        }
        config = loadedConfig;
        messages.apply(loadedMessages);
        scheduleSpawn();
        return null;
    }

    /** « fichier : erreur », sans répéter le nom du fichier que l'erreur donne déjà. */
    private static String named(String file, Exception e) {
        String error = Messages.describe(e);
        return error.startsWith(file + " : ") ? error : file + " : " + error;
    }

    /**
     * config.yml du serveur lu par {@link FichierConfig} (valeurs du jar pour les options absentes) ; Messages y lit
     * l'ancienne section messages: au premier démarrage sans messages.yml.
     */
    @Override
    public FileConfiguration getConfig() {
        return config;
    }

    /** /sheasterbunny info : lapins attrapés au total et aujourd'hui par un joueur (en ligne ou non). */
    void sendInfo(CommandSender sender, String name) {
        Player online = Bukkit.getPlayerExact(name);
        // Jamais Bukkit.getOfflinePlayer(String) : il interroge Mojang et renvoie l'UUID premium, pas celui du réseau
        UUID id = online != null ? online.getUniqueId()
            : UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        String shown = online != null ? online.getName() : name;
        resetDailyIfNeeded();
        int total = caughtRabbits.getOrDefault(id, 0);
        int daily = dailyCaughtRabbits.getOrDefault(id, 0);
        if (online == null && total == 0 && daily == 0) {
            messages.send(sender, "info-no-data", "player", shown);
            return;
        }
        boolean limited = config.getBoolean("daily-limit.enabled", false);
        int max = config.getInt("daily-limit.max-per-day", 200);
        boolean unlimited = !limited || max < 0;
        messages.send(sender, "info",
            "player", shown,
            "total", String.valueOf(total),
            "daily_count", String.valueOf(daily),
            "daily_max", unlimited ? messages.raw("unlimited") : String.valueOf(max),
            "daily_remaining", unlimited ? messages.raw("unlimited") : String.valueOf(Math.max(0, max - daily)));
    }

    @Override
    public void onDisable() {
        for (String uuidString : spawnedRabbits) {
            try {
                Entity e = Bukkit.getEntity(UUID.fromString(uuidString));
                if (e != null) {
                    e.remove();
                }
            } catch (Exception ignored) {
            }
        }
        spawnedRabbits.clear();

        for (BukkitTask task : despawnTasks.values()) {
            task.cancel();
        }
        despawnTasks.clear();

        saveData();
    }

    private void loadData() {
        dataFile = new File(getDataFolder(), "data.yml");
        if (!dataFile.exists()) {
            dataFile.getParentFile().mkdirs();
            saveResource("data.yml", false);
        }
        dataConfig = YamlConfiguration.loadConfiguration(dataFile);

        dailyCounterDate = dataConfig.getString("daily.date", LocalDate.now().toString());

        if (dataConfig.contains("caughtRabbits") && dataConfig.getConfigurationSection("caughtRabbits") != null) {
            for (String key : dataConfig.getConfigurationSection("caughtRabbits").getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(key);
                    int count = dataConfig.getInt("caughtRabbits." + key);
                    caughtRabbits.put(uuid, count);
                } catch (IllegalArgumentException e) {
                    getLogger().warning("UUID invalide dans data.yml: " + key);
                }
            }
        }

        if (dataConfig.contains("daily.counts") && dataConfig.getConfigurationSection("daily.counts") != null) {
            for (String key : dataConfig.getConfigurationSection("daily.counts").getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(key);
                    int count = dataConfig.getInt("daily.counts." + key);
                    dailyCaughtRabbits.put(uuid, count);
                } catch (IllegalArgumentException e) {
                    getLogger().warning("UUID invalide dans data.yml (daily): " + key);
                }
            }
        }

        // Après la lecture des compteurs : le reset du jour ne doit plus jamais vider les totaux avant qu'ils soient relus
        resetDailyIfNeeded();
    }

    /** Écriture synchrone (arrêt du plugin). */
    private void saveData() {
        if (dataConfig == null || dataFile == null) {
            return;
        }
        writeData(snapshotData(), ++saveSeq);
    }

    /** L'instantané est pris sur le thread principal, seule l'écriture du fichier part en asynchrone. */
    private void saveDataAsync() {
        if (dataConfig == null || dataFile == null) {
            return;
        }
        String data = snapshotData();
        long seq = ++saveSeq;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> writeData(data, seq));
    }

    private String snapshotData() {
        dataConfig.set("daily.date", dailyCounterDate);
        dataConfig.set("daily.counts", null);
        for (Map.Entry<UUID, Integer> entry : dailyCaughtRabbits.entrySet()) {
            dataConfig.set("daily.counts." + entry.getKey(), entry.getValue());
        }

        dataConfig.set("caughtRabbits", null);
        for (Map.Entry<UUID, Integer> entry : caughtRabbits.entrySet()) {
            dataConfig.set("caughtRabbits." + entry.getKey(), entry.getValue());
        }

        return dataConfig.saveToString();
    }

    private void writeData(String data, long seq) {
        synchronized (fileLock) {
            if (seq < writtenSeq) {
                return; // un instantané plus récent a déjà été écrit
            }
            // Fichier temporaire puis remplacement : un arrêt en plein milieu ne tronque pas data.yml
            File tmp = new File(dataFile.getParentFile(), dataFile.getName() + ".tmp");
            try {
                Files.writeString(tmp.toPath(), data, StandardCharsets.UTF_8);
                Files.move(tmp.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                writtenSeq = seq;
            } catch (IOException e) {
                getLogger().severe("Erreur lors de la sauvegarde du fichier data.yml");
                e.printStackTrace();
            }
        }
    }

    private void resetDailyIfNeeded() {
        String today = LocalDate.now().toString();
        if (dailyCounterDate == null || !dailyCounterDate.equals(today)) {
            dailyCounterDate = today;
            dailyCaughtRabbits.clear();
            dirty = true;
        }
    }

    private String colorize(String input) {
        return ChatColor.translateAlternateColorCodes('&', input == null ? "" : input);
    }

    private String formatMessage(String path, Player player, int dailyCount, int maxDaily) {
        String raw = messages.raw(path);
        if (raw.isEmpty()) {
            return "";
        }

        int remaining = maxDaily < 0 ? -1 : Math.max(0, maxDaily - dailyCount);
        return colorize(raw)
            .replace("%player%", player.getName())
            .replace("%daily_count%", String.valueOf(dailyCount))
            .replace("%daily_max%", maxDaily < 0 ? messages.raw("unlimited") : String.valueOf(maxDaily))
            .replace("%daily_remaining%", remaining < 0 ? messages.raw("unlimited") : String.valueOf(remaining));
    }

    private boolean shouldSendDailyLimitMessage(Player player) {
        int cooldownSeconds = config.getInt("daily-limit.message-cooldown-seconds", 30);
        if (cooldownSeconds <= 0) {
            return true;
        }

        long now = System.currentTimeMillis();
        long cooldownMs = cooldownSeconds * 1000L;
        UUID playerId = player.getUniqueId();
        long lastSent = dailyLimitMessageCooldowns.getOrDefault(playerId, 0L);

        if (now - lastSent < cooldownMs) {
            return false;
        }

        dailyLimitMessageCooldowns.put(playerId, now);
        return true;
    }

    /**
     * Retourne une location de spawn ou le bloc au sol est solide
     * et ou les deux blocs au-dessus sont de l'air.
     */
    private World spawnWorld() {
        String name = config.getString("spawn-zone.world");
        return name == null ? null : Bukkit.getWorld(name);
    }

    private Location getValidSpawnLocation(World world) {
        double configMinX = config.getDouble("spawn-zone.min-x");
        double configMaxX = config.getDouble("spawn-zone.max-x");
        double configMinZ = config.getDouble("spawn-zone.min-z");
        double configMaxZ = config.getDouble("spawn-zone.max-z");
        int minY = config.getInt("spawn-zone.min-y");
        int maxY = config.getInt("spawn-zone.max-y");

        double minX = Math.min(configMinX, configMaxX);
        double maxX = Math.max(configMinX, configMaxX);
        double minZ = Math.min(configMinZ, configMaxZ);
        double maxZ = Math.max(configMinZ, configMaxZ);

        Location fallback = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            int x = (int) (minX + Math.random() * (maxX - minX + 1));
            int z = (int) (minZ + Math.random() * (maxZ - minZ + 1));
            // Chunk non chargé : le lire le chargerait depuis le disque sur le thread principal, pour un lapin que
            // personne ne verrait et qui serait retiré au déchargement du chunk
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                continue;
            }
            if (fallback == null) {
                fallback = new Location(world, x + 0.5, minY + 0.5, z + 0.5);
            }
            for (int y = maxY; y >= minY; y--) {
                Block ground = world.getBlockAt(x, y, z);
                if (!ground.getType().isAir()) {
                    Block above1 = world.getBlockAt(x, y + 1, z);
                    Block above2 = world.getBlockAt(x, y + 2, z);
                    if (above1.getType().isAir() && above2.getType().isAir()) {
                        return new Location(world, x + 0.5, y + 1, z + 0.5);
                    }
                    break;
                }
            }
        }
        // null quand aucun essai n'est tombé dans un chunk chargé : pas de lapin ce cycle-ci
        return fallback;
    }

    /**
     * Gere le spawn des lapins, incluant backlog de respawns.
     */
    public void spawnRabbits() {
        World world = spawnWorld();
        // Personne dans le monde de l'événement : aucun lapin à attraper, et ses chunks ne sont pas chargés
        if (world == null || world.getPlayerCount() == 0) {
            return;
        }
        spawnedRabbits.removeIf(uuid -> Bukkit.getEntity(UUID.fromString(uuid)) == null);

        if (pendingRespawns > 0) {
            if (spawnOneRabbit()) {
                pendingRespawns--;
            }
            return;
        }

        int maxRabbits = config.getInt("max-rabbits", 20);
        if (spawnedRabbits.size() >= maxRabbits) {
            return;
        }
        spawnOneRabbit();
    }

    /**
     * Logique de spawn d'un seul lapin.
     */
    private boolean spawnOneRabbit() {
        World world = spawnWorld();
        if (world == null) {
            return false;
        }

        Location spawnLocation = getValidSpawnLocation(world);
        if (spawnLocation == null) {
            return false;
        }
        Rabbit rabbit = world.spawn(spawnLocation, Rabbit.class);

        String normalName = colorize(config.getString("custom-name", "Attrape-moi !"));
        double goldenChance = config.getDouble("golden-rabbit.chance", 0.0);
        String goldenName = colorize(config.getString("golden-rabbit.custom-name", normalName));

        boolean isGolden = Math.random() < goldenChance;
        if (isGolden) {
            rabbit.setCustomName(goldenName);
            rabbit.getPersistentDataContainer().set(goldenKey, PersistentDataType.BYTE, (byte) 1);
        } else {
            rabbit.setCustomName(normalName);
        }
        rabbit.setCustomNameVisible(true);
        spawnedRabbits.add(rabbit.getUniqueId().toString());

        String texteSpawn = config.getString("spawn-sound", "ENTITY_ITEM_PICKUP 1 1");
        Son sonSpawn = Son.lire(texteSpawn);
        if (sonSpawn != null) {
            sonSpawn.jouer(spawnLocation);
        } else if (!Son.muet(texteSpawn)) {
            getLogger().warning("Son de spawn invalide dans la config.");
        }

        UUID rid = rabbit.getUniqueId();
        BukkitTask task = new BukkitRunnable() {
            @Override
            public void run() {
                Entity e = Bukkit.getEntity(rid);
                if (e instanceof Rabbit && spawnedRabbits.contains(rid.toString())) {
                    e.remove();
                    spawnedRabbits.remove(rid.toString());
                    spawnRabbits();
                }
                despawnTasks.remove(rid);
            }
        }.runTaskLater(this, 20L * Math.max(1, config.getInt("despawn-after-seconds")));
        despawnTasks.put(rid, task);
        return true;
    }

    @EventHandler
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (!(event.getRightClicked() instanceof Rabbit)) {
            return;
        }

        Rabbit rabbit = (Rabbit) event.getRightClicked();
        if (!spawnedRabbits.contains(rabbit.getUniqueId().toString())) {
            return;
        }

        event.setCancelled(true);
        Player player = event.getPlayer();

        resetDailyIfNeeded();

        boolean dailyLimitEnabled = config.getBoolean("daily-limit.enabled", false);
        int maxDaily = config.getInt("daily-limit.max-per-day", 200);
        int currentDaily = dailyCaughtRabbits.getOrDefault(player.getUniqueId(), 0);
        boolean rewardsAllowed = !(dailyLimitEnabled && maxDaily >= 0 && currentDaily >= maxDaily);

        UUID rid = rabbit.getUniqueId();
        BukkitTask pending = despawnTasks.remove(rid);
        if (pending != null) {
            pending.cancel();
        }

        Location loc = rabbit.getLocation();
        boolean isGolden = rabbit.getPersistentDataContainer().has(goldenKey, PersistentDataType.BYTE);

        caughtRabbits.put(player.getUniqueId(), caughtRabbits.getOrDefault(player.getUniqueId(), 0) + 1);
        if (rewardsAllowed) {
            dailyCaughtRabbits.put(player.getUniqueId(), currentDaily + 1);
        }
        dirty = true;

        spawnedRabbits.remove(rid.toString());
        rabbit.remove();

        if (rewardsAllowed) {
            for (String cmd : (isGolden ? config.getStringList("golden-rabbit.commands") : config.getStringList("commands"))) {
                if (cmd != null && !cmd.isEmpty()) {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("%player%", player.getName()));
                }
            }
        }

        // Le résultat n'est entendu que par celui qui a cliqué : récompense (grande pour le lapin doré), refus si la limite du jour est atteinte
        String cleSon = !rewardsAllowed ? "limit-sound" : isGolden ? "golden-click-sound" : "click-sound";
        String texteSon = config.getString(cleSon, !rewardsAllowed ? "ENTITY_VILLAGER_NO 0.6 1"
            : isGolden ? "UI_TOAST_CHALLENGE_COMPLETE 0.5 1" : "ENTITY_PLAYER_LEVELUP 0.5 1");
        Son sonClic = Son.lire(texteSon);
        if (sonClic != null) {
            sonClic.jouer(player);
        } else if (!Son.muet(texteSon)) {
            getLogger().warning("Son de clic invalide dans la config (" + cleSon + ").");
        }

        // Nom inconnu : signalé par NomsJeu, pas de particule
        Particle p = NomsJeu.particule(config.getString("particle"), getLogger(), "config.yml particle");
        if (p != null) {
            try {
                loc.getWorld().spawnParticle(p, loc, config.getInt("particle-amount"), 0.5, 0.5, 0.5, 0.1);
            } catch (IllegalArgumentException e) {
                getLogger().warning("Particule invalide dans la config (elle demande des données : couleur, bloc...).");
            }
        }

        if (rewardsAllowed) {
            int newDaily = dailyCaughtRabbits.getOrDefault(player.getUniqueId(), 0);
            String catchMsg = formatMessage("rabbit-caught", player, newDaily, maxDaily);
            if (!catchMsg.isEmpty()) {
                player.sendMessage(catchMsg);
            }
        } else if (shouldSendDailyLimitMessage(player)) {
            String msg = formatMessage("daily-limit-reached", player, currentDaily, maxDaily);
            if (!msg.isEmpty()) {
                player.sendMessage(msg);
            }
        }

        pendingRespawns++;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        dailyLimitMessageCooldowns.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent event) {
        if (spawnedRabbits.isEmpty()) {
            return;
        }
        Chunk chunk = event.getChunk();
        World chunkWorld = chunk.getWorld();
        for (Iterator<String> it = spawnedRabbits.iterator(); it.hasNext(); ) {
            String uuidString = it.next();
            UUID rid = UUID.fromString(uuidString);
            // Recherche dans le monde du chunk seulement (le thread courant en est le propriétaire) : un lapin d'un
            // autre monde ne correspondait de toute façon pas au test ci-dessous, et le chercher ailleurs croiserait leurs threads
            Entity entity = chunkWorld.getEntity(rid);
            // Comparaison par coordonnées : pas de création d'objet Chunk pour chaque lapin à chaque déchargement
            if (entity != null && entity.getWorld().equals(chunk.getWorld())
                && (entity.getLocation().getBlockX() >> 4) == chunk.getX()
                && (entity.getLocation().getBlockZ() >> 4) == chunk.getZ()) {
                entity.remove();
                it.remove();
                BukkitTask pending = despawnTasks.remove(rid);
                if (pending != null) {
                    pending.cancel();
                }
                new BukkitRunnable() {
                    @Override
                    public void run() {
                        spawnRabbits();
                    }
                }.runTaskLater(this, config.getInt("spawn-interval-ticks", 400));
            }
        }
    }

    // Nettoyage des lapins restés dans le monde de l'événement (arrêt brutal, chunk déchargé avant onDisable).
    // EntitiesLoadEvent : les entités d'un chunk sont chargées après ChunkLoadEvent, la liste y serait vide.
    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        World cfgWorld = spawnWorld();
        if (cfgWorld == null || !event.getWorld().equals(cfgWorld)) {
            return;
        }

        // Seuls les lapins de l'événement (reconnus à leur nom) non apparus depuis ce démarrage sont supprimés :
        // les autres lapins du monde (décor, animaux des joueurs) ne sont pas touchés
        String normalName = colorize(config.getString("custom-name", "Attrape-moi !"));
        String goldenName = colorize(config.getString("golden-rabbit.custom-name", normalName));
        for (Entity ent : event.getEntities()) {
            if (ent instanceof Rabbit rabbit && !spawnedRabbits.contains(rabbit.getUniqueId().toString())) {
                String name = rabbit.getCustomName();
                if (normalName.equals(name) || goldenName.equals(name)) {
                    rabbit.remove();
                }
            }
        }
    }

    public int getCaughtRabbits(Player player) {
        return caughtRabbits.getOrDefault(player.getUniqueId(), 0);
    }

    public static class PlaceholderHook extends PlaceholderExpansion {
        private final SHEasterBunny plugin;

        public PlaceholderHook(SHEasterBunny plugin) {
            this.plugin = plugin;
        }

        @Override
        public boolean canRegister() {
            return true;
        }

        // Sans cela, /papi reload désenregistre le placeholder
        @Override
        public boolean persist() {
            return true;
        }

        @Override
        public boolean register() {
            return super.register();
        }

        @Override
        public String getIdentifier() {
            return "sheasterbunny";
        }

        @Override
        public String getAuthor() {
            return plugin.getPluginMeta().getAuthors().get(0);
        }

        @Override
        public String getVersion() {
            return plugin.getPluginMeta().getVersion();
        }

        @Override
        public String onPlaceholderRequest(Player player, String id) {
            if (player == null) {
                return "";
            }
            if ("rabbits".equalsIgnoreCase(id)) {
                return String.valueOf(plugin.getCaughtRabbits(player));
            }
            return null;
        }
    }
}

