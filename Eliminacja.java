package pl.eliminacja;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import com.destroystokyo.paper.profile.PlayerProfile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class Eliminacja extends JavaPlugin implements Listener {

    private File dataFile;
    private YamlConfiguration data;
    private NamespacedKey ownerKey;
    private NamespacedKey nameKey;
    // gracze, ktorzy nie moga nic robic (czat dziala na innym watku)
    private final Set<UUID> frozen = ConcurrentHashMap.newKeySet();
    // glowki, na ktorych trwa wlasnie rytual (nie mozna ich ruszyc)
    private final Set<Block> rituals = new HashSet<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        ownerKey = new NamespacedKey(this, "owner");
        nameKey = new NamespacedKey(this, "name");
        getServer().getPluginManager().registerEvents(this, this);
    }

    private void save() {
        try {
            data.save(dataFile);
        } catch (IOException e) {
            getLogger().severe("Nie mozna zapisac data.yml: " + e.getMessage());
        }
    }

    // ---------- KOMUNIKATY ----------

    private Component color(String raw) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(raw);
    }

    private Component text(String path, String... placeholders) {
        String raw = getConfig().getString(path, "");
        for (int i = 0; i + 1 < placeholders.length; i += 2) {
            raw = raw.replace(placeholders[i], placeholders[i + 1]);
        }
        return color(raw);
    }

    // pusty tekst w configu wylacza komunikat
    private void send(CommandSender to, String path, String... placeholders) {
        if (!getConfig().getString(path, "").isEmpty()) to.sendMessage(text(path, placeholders));
    }

    private void broadcast(String path, String... placeholders) {
        if (!getConfig().getString(path, "").isEmpty()) Bukkit.broadcast(text(path, placeholders));
    }

    // ---------- SMIERC ----------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getPlayer();
        if (isEliminated(victim.getUniqueId())) return;
        Player killer = victim.getKiller();
        boolean byPlayer = killer != null && !killer.equals(victim);
        if (!byPlayer && !getConfig().getBoolean("eliminacja-przy-kazdej-smierci")) return;

        UUID id = victim.getUniqueId();
        data.set("eliminated." + id, victim.getName());
        data.set("revived." + id, null);
        save();

        Location loc = victim.getLocation();
        Location watch = loc.getY() < loc.getWorld().getMinHeight()
                ? loc.getWorld().getSpawnLocation() : loc.clone();
        loc.getWorld().strikeLightningEffect(loc); // piorun bez obrazen i ognia

        ItemStack head = createHead(victim.getPlayerProfile(), id, victim.getName());
        if (loc.getY() < loc.getWorld().getMinHeight() && byPlayer) {
            // smierc w otchlani - glowka trafia do zabojcy
            killer.getInventory().addItem(head).values()
                    .forEach(left -> protect(killer.getWorld().dropItem(killer.getLocation(), left)));
        } else {
            if (loc.getY() < loc.getWorld().getMinHeight()) loc = loc.getWorld().getSpawnLocation();
            protect(loc.getWorld().dropItem(loc, head));
        }

        event.deathMessage(null);
        if (byPlayer) {
            broadcast("komunikaty.eliminacja", "{gracz}", victim.getName(), "{zabojca}", killer.getName());
        } else {
            broadcast("komunikaty.eliminacja-bez-zabojcy", "{gracz}", victim.getName());
        }

        getServer().getScheduler().runTaskLater(this, () -> {
            if (!victim.isOnline() || !isEliminated(id)) return;
            makeSpectator(victim);
            victim.teleportAsync(watch);
        }, 2L);
    }

    private void protect(Item item) {
        item.setUnlimitedLifetime(true); // nie znika
        item.setInvulnerable(true);      // nie spali sie ani nie wybuchnie
        item.setGlowing(true);
    }

    private ItemStack createHead(PlayerProfile profile, UUID id, String name) {
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        head.editMeta(SkullMeta.class, meta -> {
            meta.setPlayerProfile(profile);
            meta.displayName(text("glowka.nazwa", "{gracz}", name)
                    .decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE));
            meta.lore(getConfig().getStringList("glowka.opis").stream()
                    .map(line -> color(line.replace("{gracz}", name))
                            .decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE))
                    .toList());
            meta.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, id.toString());
            meta.getPersistentDataContainer().set(nameKey, PersistentDataType.STRING, name);
        });
        return head;
    }

    // ---------- ELIMINACJA ----------

    private boolean isEliminated(UUID id) {
        return data.contains("eliminated." + id);
    }

    private void makeSpectator(Player player) {
        if (player.isDead()) player.spigot().respawn();
        player.setGameMode(GameMode.SPECTATOR);
        frozen.add(player.getUniqueId());
        player.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS,
                PotionEffect.INFINITE_DURATION, 0, false, false, false));
        player.closeInventory();
        send(player, "komunikaty.po-smierci", "{gracz}", player.getName());
    }

    // ---------- ODRODZENIE ----------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (!event.canBuild() || !event.getItemInHand().hasItemMeta()) return;
        var pdc = event.getItemInHand().getItemMeta().getPersistentDataContainer();
        String raw = pdc.get(ownerKey, PersistentDataType.STRING);
        if (raw == null) return;
        UUID id = UUID.fromString(raw);
        if (!isEliminated(id)) return;

        Block block = event.getBlockPlaced();
        if (!block.getRelative(0, 1, 0).isPassable()) {
            send(event.getPlayer(), "komunikaty.brak-miejsca");
            event.setBuild(false);
            return;
        }

        String name = pdc.get(nameKey, PersistentDataType.STRING);
        Location spot = block.getLocation().add(0.5, 0, 0.5);

        data.set("eliminated." + id, null);
        String path = "revived." + id + ".";
        data.set(path + "world", spot.getWorld().getName());
        data.set(path + "x", spot.getX());
        data.set(path + "y", spot.getY());
        data.set(path + "z", spot.getZ());
        data.set(path + "yaw", faceYaw(block));
        save();

        startRitual(block, spot, id, name);
    }

    // w ktora strone patrzy twarz postawionej glowki
    private float faceYaw(Block block) {
        String state = block.getBlockData().getAsString();
        var rotation = java.util.regex.Pattern.compile("rotation=(\\d+)").matcher(state);
        if (rotation.find()) { // glowka na ziemi: 16 kierunkow
            return (Integer.parseInt(rotation.group(1)) * 22.5f + 180f) % 360f;
        }
        if (state.contains("facing=west")) return 90f;   // glowka na scianie
        if (state.contains("facing=north")) return 180f;
        if (state.contains("facing=east")) return 270f;
        return 0f;
    }

    private void startRitual(Block block, Location spot, UUID id, String name) {
        rituals.add(block);
        World world = spot.getWorld();
        world.playSound(spot, Sound.BLOCK_BEACON_ACTIVATE, 2f, 0.8f);

        new BukkitRunnable() {
            int tick = 0;

            @Override
            public void run() {
                // spirala przez 4 sekundy
                double angle = tick * 0.3;
                double height = (tick % 40) / 20.0;
                for (int i = 0; i < 2; i++) {
                    double a = angle + Math.PI * i;
                    world.spawnParticle(Particle.SOUL_FIRE_FLAME,
                            spot.clone().add(Math.cos(a) * 1.2, height, Math.sin(a) * 1.2), 3, 0, 0, 0, 0);
                }
                world.spawnParticle(Particle.ENCHANT, spot.clone().add(0, 1, 0), 10, 0.5, 0.5, 0.5, 0.5);
                if (tick % 20 == 0) {
                    world.playSound(spot, Sound.BLOCK_RESPAWN_ANCHOR_CHARGE, 1.5f, 0.8f + tick / 100f);
                }

                tick += 2;
                if (tick < 80) return;

                cancel();
                rituals.remove(block);
                block.setType(Material.AIR); // glowka zostaje zuzyta
                world.strikeLightningEffect(spot);
                broadcast("komunikaty.odrodzony", "{gracz}", name);
                Player revived = Bukkit.getPlayer(id);
                // efekty graja raz: przy odrodzeniu gracza online albo tutaj
                if (revived != null) revive(revived);
                else burst(spot);
            }
        }.runTaskTimer(this, 0L, 2L);
    }

    private void burst(Location spot) {
        World world = spot.getWorld();
        Location center = spot.clone().add(0, 1, 0);
        world.spawnParticle(Particle.TOTEM_OF_UNDYING, center, 150, 0.5, 1, 0.5, 0.4);
        world.spawnParticle(Particle.END_ROD, center, 60, 0.3, 0.8, 0.3, 0.1);
        world.playSound(spot, Sound.ITEM_TOTEM_USE, 2f, 1f);
        world.playSound(spot, Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.5f, 1f);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (isEliminated(player.getUniqueId())) frozen.add(player.getUniqueId());
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!player.isOnline()) return;
            if (isEliminated(player.getUniqueId())) makeSpectator(player);
            else revive(player);
        }, 10L);
    }

    // przywraca gracza do gry w miejscu postawionej glowki
    private void revive(Player player) {
        UUID id = player.getUniqueId();
        ConfigurationSection s = data.getConfigurationSection("revived." + id);
        if (s == null) return;

        World world = s.getString("world") == null ? null : Bukkit.getWorld(s.getString("world"));
        Location spot = world == null
                ? Bukkit.getWorlds().get(0).getSpawnLocation()
                : new Location(world, s.getDouble("x"), s.getDouble("y"), s.getDouble("z"),
                        (float) s.getDouble("yaw"), 0f);
        // trwa rytual - gracz odrodzi sie po jego zakonczeniu
        if (rituals.contains(spot.getBlock())) return;

        if (player.isDead()) player.spigot().respawn();
        if (player.getGameMode() == GameMode.SPECTATOR) player.setSpectatorTarget(null);

        player.teleportAsync(spot).thenAccept(ok -> {
            if (!ok) return;
            data.set("revived." + id, null);
            save();
            frozen.remove(id);
            player.removePotionEffect(PotionEffectType.BLINDNESS);
            player.setGameMode(GameMode.SURVIVAL);
            player.setHealth(player.getAttribute(Attribute.MAX_HEALTH).getValue());
            player.setFoodLevel(20);
            player.setFallDistance(0);
            player.setFireTicks(0);
            player.setNoDamageTicks(100); // chwila ochrony
            burst(spot);
        });
    }

    // ---------- BLOKADY DLA WYELIMINOWANYCH ----------

    private boolean isFrozen(Player player) {
        return frozen.contains(player.getUniqueId());
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!isFrozen(e.getPlayer()) || !e.hasChangedPosition()) return;
        Location stay = e.getFrom().clone();
        stay.setYaw(e.getTo().getYaw()); // mozna sie rozgladac
        stay.setPitch(e.getTo().getPitch());
        e.setTo(stay);
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpectatorTeleport(PlayerTeleportEvent e) {
        if (isFrozen(e.getPlayer()) && e.getCause() == PlayerTeleportEvent.TeleportCause.SPECTATE) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpectate(PlayerStartSpectatingEntityEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onInventory(InventoryOpenEvent e) {
        if (e.getPlayer() instanceof Player p && isFrozen(p)) e.setCancelled(true);
    }

    // ---------- OCHRONA GLOWKI PODCZAS RYTUALU ----------

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (rituals.contains(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDestroy(BlockDestroyEvent e) {
        if (rituals.contains(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        if (rituals.contains(e.getToBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPiston(BlockPistonExtendEvent e) {
        if (e.getBlocks().stream().anyMatch(rituals::contains)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(rituals::contains);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(rituals::contains);
    }

    // ---------- KOMENDY ADMINA ----------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("eliminacja")) {
            if (args.length != 1 || !args[0].equalsIgnoreCase("reload")) return false;
            reloadConfig();
            send(sender, "komunikaty.przeladowano");
            return true;
        }
        if (args.length != 1) return false;

        ConfigurationSection list = data.getConfigurationSection("eliminated");
        String found = list == null ? null : list.getKeys(false).stream()
                .filter(k -> args[0].equalsIgnoreCase(list.getString(k)))
                .findFirst().orElse(null);
        if (found == null) {
            send(sender, "komunikaty.nie-wyeliminowany", "{gracz}", args[0]);
            return true;
        }
        UUID id = UUID.fromString(found);
        String name = list.getString(found);

        if (command.getName().equalsIgnoreCase("odrodz")) {
            data.set("eliminated." + found, null);
            Location spawn = Bukkit.getWorlds().get(0).getSpawnLocation();
            String path = "revived." + found + ".";
            data.set(path + "world", spawn.getWorld().getName());
            data.set(path + "x", spawn.getX());
            data.set(path + "y", spawn.getY());
            data.set(path + "z", spawn.getZ());
            save();
            Player target = Bukkit.getPlayer(id);
            if (target != null) revive(target);
            send(sender, "komunikaty.admin-odrodzono", "{gracz}", name);
        } else if (sender instanceof Player admin) {
            PlayerProfile profile = Bukkit.createProfile(id, name);
            profile.update().thenAccept(full -> getServer().getScheduler().runTask(this,
                    () -> admin.getInventory().addItem(createHead(full, id, name))));
        } else {
            send(sender, "komunikaty.tylko-w-grze");
        }
        return true;
    }
}
