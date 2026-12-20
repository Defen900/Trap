package dev.trap;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ловушки со звуком. Совместимо с Folia: никаких BukkitScheduler и main-thread API.
 * Событие PHYSICAL приходит уже в потоке региона игрока, поэтому звук/эффекты
 * применяются напрямую (или через EntityScheduler).
 */
public final class TrapPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    /** key "world;x;y;z" -> имя ловушки */
    private final Map<String, String> byKey = new ConcurrentHashMap<>();
    /** имя -> key */
    private final Map<String, String> byName = new ConcurrentHashMap<>();
    private final Map<String, Long> lastTrigger = new ConcurrentHashMap<>();
    private final Object fileLock = new Object();
    private File dataFile;

    // кэш конфига
    private String soundKey;
    private float volume, pitch;
    private long cooldownMs;
    private double damage;
    private boolean notifyAdmins;
    private final List<PotionEffect> effects = new ArrayList<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "traps.yml");
        loadAll();
        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("trap");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
    }

    // ---------- загрузка/сохранение ----------

    private void loadAll() {
        reloadConfig();
        var c = getConfig();
        soundKey = c.getString("sound.key", "trap:alarm");
        volume = (float) c.getDouble("sound.volume", 3.0);
        pitch = (float) c.getDouble("sound.pitch", 1.0);
        cooldownMs = Math.max(0, c.getLong("cooldown-seconds", 20)) * 1000L;
        damage = c.getDouble("damage", 0.0);
        notifyAdmins = c.getBoolean("notify-admins", true);

        effects.clear();
        for (String s : c.getStringList("effects")) {
            String[] p = s.split(":");
            if (p.length < 2) continue;
            PotionEffectType type = Registry.POTION_EFFECT_TYPE.get(NamespacedKey.minecraft(p[0].toLowerCase(Locale.ROOT)));
            if (type == null) {
                getLogger().warning("Неизвестный эффект: " + p[0]);
                continue;
            }
            try {
                int sec = Integer.parseInt(p[1]);
                int amp = p.length > 2 ? Integer.parseInt(p[2]) : 0;
                effects.add(new PotionEffect(type, sec * 20, amp));
            } catch (NumberFormatException e) {
                getLogger().warning("Неверный формат эффекта: " + s);
            }
        }

        byKey.clear();
        byName.clear();
        if (dataFile.exists()) {
            var y = YamlConfiguration.loadConfiguration(dataFile);
            var sec = y.getConfigurationSection("traps");
            if (sec != null) {
                for (String name : sec.getKeys(false)) {
                    String key = sec.getString(name);
                    if (key != null) {
                        byKey.put(key, name);
                        byName.put(name, key);
                    }
                }
            }
        }
    }

    private void saveAsync() {
        // снимок, чтобы писать вне региональных потоков
        Map<String, String> snapshot = new HashMap<>(byName);
        getServer().getAsyncScheduler().runNow(this, task -> {
            synchronized (fileLock) {
                var y = new YamlConfiguration();
                snapshot.forEach((name, key) -> y.set("traps." + name, key));
                try {
                    getDataFolder().mkdirs();
                    y.save(dataFile);
                } catch (IOException e) {
                    getLogger().severe("Не удалось сохранить traps.yml: " + e.getMessage());
                }
            }
        });
    }

    private static String keyOf(Block b) {
        return b.getWorld().getName() + ";" + b.getX() + ";" + b.getY() + ";" + b.getZ();
    }

    private static boolean isTrapBlock(Material m) {
        return Tag.PRESSURE_PLATES.isTagged(m) || m == Material.TRIPWIRE;
    }

    // ---------- события ----------

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.PHYSICAL) return;
        Block b = e.getClickedBlock();
        if (b == null) return;

        String key = keyOf(b);
        String name = byKey.get(key);
        if (name == null) return;

        Player p = e.getPlayer();
        if (p.hasPermission("soundtrap.bypass")) return;

        long now = System.currentTimeMillis();
        Long last = lastTrigger.get(key);
        if (last != null && now - last < cooldownMs) return;
        lastTrigger.put(key, now);

        trigger(name, b.getLocation().add(0.5, 0.5, 0.5), p);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        var rp = getConfig().getConfigurationSection("resource-pack");
        if (rp == null) return;
        String url = rp.getString("url", "");
        String sha1 = rp.getString("sha1", "");
        if (url.isBlank() || sha1.length() != 40) return;
        try {
            byte[] hash = HexFormat.of().parseHex(sha1);
            Component prompt = MM.deserialize(rp.getString("prompt", ""));
            e.getPlayer().setResourcePack(UUID.nameUUIDFromBytes(url.getBytes()), url, hash, prompt, rp.getBoolean("force", false));
        } catch (IllegalArgumentException ex) {
            getLogger().warning("resource-pack.sha1 некорректный");
        }
    }

    // ---------- срабатывание ----------

    private void trigger(String trapName, Location where, Player victim) {
        // 1) звук для всех рядом (мы в потоке региона этой точки)
        where.getWorld().playSound(where, soundKey, SoundCategory.MASTER, volume, pitch);

        // 2) эффекты и урон — через планировщик сущности (безопасно для Folia)
        victim.getScheduler().run(this, t -> {
            for (PotionEffect ef : effects) victim.addPotionEffect(ef);
            if (damage > 0) victim.damage(damage);
        }, null);

        String vMsg = getConfig().getString("messages.victim", "");
        if (!vMsg.isBlank()) victim.sendMessage(MM.deserialize(vMsg));

        // 3) уведомление админам
        String aMsg = getConfig().getString("messages.alert", "");
        if (notifyAdmins && !aMsg.isBlank()) {
            Component c = MM.deserialize(aMsg,
                    Placeholder.unparsed("trap", trapName),
                    Placeholder.unparsed("player", victim.getName()));
            for (Player a : Bukkit.getOnlinePlayers()) {
                if (a.hasPermission("soundtrap.admin")) a.sendMessage(c);
            }
        }
    }

    // ---------- команды ----------

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length == 0) {
            s.sendMessage(Component.text("/trap add <имя> | remove <имя> | list | test | reload"));
            return true;
        }
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "add" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Только для игрока"); return true; }
                if (a.length < 2) { s.sendMessage("Укажите имя: /trap add <имя>"); return true; }
                Block b = p.getTargetBlockExact(6);
                if (b == null || !isTrapBlock(b.getType())) {
                    p.sendMessage(Component.text("Смотрите на нажимную плиту или растяжку (tripwire).", NamedTextColor.RED));
                    return true;
                }
                String name = a[1];
                if (byName.containsKey(name)) { p.sendMessage("Имя уже занято"); return true; }
                String key = keyOf(b);
                byKey.put(key, name);
                byName.put(name, key);
                saveAsync();
                p.sendMessage(Component.text("Ловушка '" + name + "' создана.", NamedTextColor.GREEN));
            }
            case "remove" -> {
                if (a.length < 2) { s.sendMessage("/trap remove <имя>"); return true; }
                String key = byName.remove(a[1]);
                if (key == null) { s.sendMessage("Не найдена"); return true; }
                byKey.remove(key);
                lastTrigger.remove(key);
                saveAsync();
                s.sendMessage("Удалена.");
            }
            case "list" -> {
                if (byName.isEmpty()) { s.sendMessage("Ловушек нет."); return true; }
                byName.forEach((n, k) -> s.sendMessage(n + " -> " + k.replace(';', ' ')));
            }
            case "test" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Только для игрока"); return true; }
                p.playSound(p.getLocation(), soundKey, SoundCategory.MASTER, volume, pitch);
                s.sendMessage("Играет " + soundKey + " (если не слышно — не принят ресурспак).");
            }
            case "reload" -> {
                loadAll();
                s.sendMessage("Перезагружено.");
            }
            default -> s.sendMessage("Неизвестная подкоманда.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        if (a.length == 1) return List.of("add", "remove", "list", "test", "reload");
        if (a.length == 2 && a[0].equalsIgnoreCase("remove")) return new ArrayList<>(byName.keySet());
        return List.of();
    }
}
