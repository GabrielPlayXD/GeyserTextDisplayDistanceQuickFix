package org.gbxd.geyserTextDisplayDistanceQuickFix;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import io.papermc.paper.event.player.PlayerTrackEntityEvent;
import io.papermc.paper.event.player.PlayerUntrackEntityEvent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class GeyserTextDisplayDistanceQuickFix extends JavaPlugin implements Listener {

    private long checkInterval;
    private boolean hasFloodgate;
    private boolean hasGeyser;

    private final Map<UUID, BedrockPlayerState> bedrockStates = new HashMap<>();
    private final List<BedrockPlayerState> bedrockList = new ArrayList<>();
    private final Set<UUID> knownJavaPlayers = new HashSet<>();

    // Reusable scratch locations/buffers (main thread only) to avoid hot-loop allocations
    private final Location tickPlayerLoc = new Location(null, 0.0, 0.0, 0.0);
    private final Location tickDisplayLoc = new Location(null, 0.0, 0.0, 0.0);
    private final Location eventPlayerLoc = new Location(null, 0.0, 0.0, 0.0);
    private final Location eventDisplayLoc = new Location(null, 0.0, 0.0, 0.0);

    private final List<TextDisplay> toRemoveTrackedBuffer = new ArrayList<>();
    private final List<TextDisplay> toHideBuffer = new ArrayList<>();
    private final List<TextDisplay> toShowBuffer = new ArrayList<>();

    private int roundRobinCursor;
    private long workBudget;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        this.checkInterval = Math.max(1L, getConfig().getLong("check-interval", 20L));

        PluginManager pm = Bukkit.getPluginManager();
        this.hasFloodgate = pm.isPluginEnabled("floodgate");
        this.hasGeyser = pm.isPluginEnabled("Geyser-Spigot");

        pm.registerEvents(this, this);

        // Seed already-online players (e.g. after /reload)
        seedOnlinePlayers();

        // Spread Bedrock player checks evenly across ticks so each player is checked once per checkInterval
        Bukkit.getScheduler().runTaskTimer(this, this::tickPlayers, 1L, 1L);

        getLogger().info("Plugin ativado! Agora respeitando o NBT 'view_range' individual de cada TextDisplay.");
    }

    @Override
    public void onDisable() {
        Bukkit.getScheduler().cancelTasks(this);

        for (int i = 0, size = bedrockList.size(); i < size; i++) {
            BedrockPlayerState state = bedrockList.get(i);
            releaseHiddenDisplays(state);
            state.tracked.clear();
        }

        bedrockStates.clear();
        bedrockList.clear();
        knownJavaPlayers.clear();
        toRemoveTrackedBuffer.clear();
        toHideBuffer.clear();
        toShowBuffer.clear();
        roundRobinCursor = 0;
        workBudget = 0L;

        getLogger().info("Plugin desativado!");
    }

    private void seedOnlinePlayers() {
        Map<World, List<BedrockPlayerState>> bedrockByWorld = null;

        for (Player player : Bukkit.getOnlinePlayers()) {
            BedrockPlayerState state = getOrResolveBedrockState(player);
            if (state != null) {
                if (bedrockByWorld == null) {
                    bedrockByWorld = new HashMap<>();
                }
                bedrockByWorld.computeIfAbsent(player.getWorld(), w -> new ArrayList<>()).add(state);
            }
        }

        if (bedrockByWorld == null) {
            return;
        }

        // One-time startup scan only for worlds that already have online Bedrock players
        for (Map.Entry<World, List<BedrockPlayerState>> entry : bedrockByWorld.entrySet()) {
            World world = entry.getKey();
            List<BedrockPlayerState> playersInWorld = entry.getValue();

            for (TextDisplay display : world.getEntitiesByClass(TextDisplay.class)) {
                display.getLocation(tickDisplayLoc);
                long chunkKey = Chunk.getChunkKey(tickDisplayLoc.getBlockX() >> 4, tickDisplayLoc.getBlockZ() >> 4);
                float viewRange = display.getViewRange();

                for (int i = 0, size = playersInWorld.size(); i < size; i++) {
                    BedrockPlayerState state = playersInWorld.get(i);
                    Player player = state.player;
                    if (!player.isChunkSent(chunkKey)) {
                        continue;
                    }
                    player.getLocation(tickPlayerLoc);
                    if (shouldHideFromLocation(tickPlayerLoc, viewRange, tickDisplayLoc)) {
                        state.hidden.add(display);
                        if (player.canSee(display)) {
                            player.hideEntity(this, display);
                        }
                    } else if (display.getTrackedBy().contains(player)) {
                        state.tracked.add(display);
                    }
                }
            }
        }
    }

    private void tickPlayers() {
        int count = bedrockList.size();
        if (count == 0) {
            workBudget = 0L;
            roundRobinCursor = 0;
            return;
        }

        workBudget += count;
        long maxBudget = (long) count * checkInterval;
        if (workBudget > maxBudget) {
            workBudget = maxBudget;
        }

        int checksThisTick = 0;
        while (workBudget >= checkInterval && checksThisTick < count) {
            workBudget -= checkInterval;
            if (roundRobinCursor >= count) {
                roundRobinCursor = 0;
            }
            BedrockPlayerState state = bedrockList.get(roundRobinCursor++);
            checkPlayer(state);
            checksThisTick++;
        }
    }

    private void checkPlayer(BedrockPlayerState state) {
        Player player = state.player;
        if (!player.isOnline()) {
            return;
        }
        if (state.tracked.isEmpty() && state.hidden.isEmpty()) {
            return;
        }

        player.getLocation(tickPlayerLoc);
        World playerWorld = tickPlayerLoc.getWorld();

        toRemoveTrackedBuffer.clear();
        toHideBuffer.clear();
        toShowBuffer.clear();

        // 1. Check currently tracked (visible) displays: hide if now beyond view_range
        for (TextDisplay display : state.tracked) {
            if (!display.isValid() || display.getWorld() != playerWorld) {
                toRemoveTrackedBuffer.add(display);
                continue;
            }
            if (shouldHide(tickPlayerLoc, display, tickDisplayLoc)) {
                toHideBuffer.add(display);
            }
        }

        // 2. Check hidden displays: show if back within view_range, or release if chunk is no longer sent / invalid
        for (TextDisplay display : state.hidden) {
            if (!display.isValid() || display.getWorld() != playerWorld) {
                toShowBuffer.add(display);
                continue;
            }
            display.getLocation(tickDisplayLoc);
            long chunkKey = Chunk.getChunkKey(tickDisplayLoc.getBlockX() >> 4, tickDisplayLoc.getBlockZ() >> 4);
            if (!player.isChunkSent(chunkKey) || !shouldHideFromLocation(tickPlayerLoc, display.getViewRange(), tickDisplayLoc)) {
                toShowBuffer.add(display);
            }
        }

        // Apply mutations after iteration so synchronous track/untrack events cannot trigger CME
        for (int i = 0, size = toRemoveTrackedBuffer.size(); i < size; i++) {
            state.tracked.remove(toRemoveTrackedBuffer.get(i));
        }

        for (int i = 0, size = toHideBuffer.size(); i < size; i++) {
            TextDisplay display = toHideBuffer.get(i);
            state.tracked.remove(display);
            state.hidden.add(display);
            if (player.canSee(display)) {
                player.hideEntity(this, display);
            }
        }

        for (int i = 0, size = toShowBuffer.size(); i < size; i++) {
            TextDisplay display = toShowBuffer.get(i);
            state.hidden.remove(display);
            player.showEntity(this, display);
        }

        toRemoveTrackedBuffer.clear();
        toHideBuffer.clear();
        toShowBuffer.clear();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        getOrResolveBedrockState(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        knownJavaPlayers.remove(uuid);

        BedrockPlayerState removed = bedrockStates.remove(uuid);
        if (removed != null) {
            int idx = removed.listIndex;
            int lastIdx = bedrockList.size() - 1;
            if (idx != lastIdx) {
                BedrockPlayerState last = bedrockList.get(lastIdx);
                bedrockList.set(idx, last);
                last.listIndex = idx;
            }
            bedrockList.remove(lastIdx);
            removed.tracked.clear();
            removed.hidden.clear();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        BedrockPlayerState state = bedrockStates.get(event.getPlayer().getUniqueId());
        if (state != null) {
            state.tracked.clear();
            releaseHiddenDisplays(state);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTrackEntity(PlayerTrackEntityEvent event) {
        if (!(event.getEntity() instanceof TextDisplay display)) {
            return;
        }

        BedrockPlayerState state = getOrResolveBedrockState(event.getPlayer());
        if (state == null) {
            return;
        }

        Player player = state.player;
        player.getLocation(eventPlayerLoc);
        if (shouldHide(eventPlayerLoc, display, eventDisplayLoc)) {
            // Cancel immediately to prevent pop-in and mark hidden so Paper doesn't re-fire track every tick
            event.setCancelled(true);
            state.tracked.remove(display);
            state.hidden.add(display);
            if (player.canSee(display)) {
                player.hideEntity(this, display);
            }
        } else {
            state.hidden.remove(display);
            state.tracked.add(display);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerUntrackEntity(PlayerUntrackEntityEvent event) {
        if (bedrockStates.isEmpty() || !(event.getEntity() instanceof TextDisplay display)) {
            return;
        }
        BedrockPlayerState state = bedrockStates.get(event.getPlayer().getUniqueId());
        if (state != null) {
            state.tracked.remove(display);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoveFromWorld(EntityRemoveFromWorldEvent event) {
        if (bedrockList.isEmpty() || !(event.getEntity() instanceof TextDisplay display)) {
            return;
        }
        for (int i = 0, size = bedrockList.size(); i < size; i++) {
            BedrockPlayerState state = bedrockList.get(i);
            state.tracked.remove(display);
            if (state.hidden.remove(display)) {
                // Clear CraftPlayer.hiddenEntities entry so a later chunk reload doesn't keep it permanently hidden
                state.player.showEntity(this, display);
            }
        }
    }

    private void releaseHiddenDisplays(BedrockPlayerState state) {
        if (state.hidden.isEmpty()) {
            return;
        }
        Player player = state.player;
        for (TextDisplay display : state.hidden) {
            player.showEntity(this, display);
        }
        state.hidden.clear();
    }

    private BedrockPlayerState getOrResolveBedrockState(Player player) {
        UUID uuid = player.getUniqueId();
        BedrockPlayerState state = bedrockStates.get(uuid);
        if (state != null) {
            return state;
        }
        if (knownJavaPlayers.contains(uuid)) {
            return null;
        }

        if (isBedrockPlayer(uuid)) {
            BedrockPlayerState created = new BedrockPlayerState(player, bedrockList.size());
            bedrockStates.put(uuid, created);
            bedrockList.add(created);
            return created;
        }

        knownJavaPlayers.add(uuid);
        return null;
    }

    private static boolean shouldHide(Location playerLoc, TextDisplay display, Location displayLocBuffer) {
        float viewRange = display.getViewRange();
        if (viewRange <= 0.0f) {
            return true;
        }
        display.getLocation(displayLocBuffer);
        return shouldHideFromLocation(playerLoc, viewRange, displayLocBuffer);
    }

    private static boolean shouldHideFromLocation(Location playerLoc, float viewRange, Location displayLoc) {
        if (viewRange <= 0.0f || displayLoc.getWorld() != playerLoc.getWorld()) {
            return true;
        }
        double maxDistance = viewRange * 64.0;
        double dx = displayLoc.getX() - playerLoc.getX();
        double dy = displayLoc.getY() - playerLoc.getY();
        double dz = displayLoc.getZ() - playerLoc.getZ();
        return (dx * dx + dy * dy + dz * dz) > (maxDistance * maxDistance);
    }

    /**
     * Checa se o jogador é Bedrock verificando os plugins ativados no servidor.
     */
    private boolean isBedrockPlayer(UUID uuid) {
        try {
            if (hasFloodgate && checkFloodgate(uuid)) {
                return true;
            }
            if (hasGeyser && checkGeyser(uuid)) {
                return true;
            }
        } catch (Exception | Error ignored) {
            // Ignora falhas silenciosamente
        }
        return false;
    }

    // Métodos isolados para evitar erros de NoClassDefFoundError caso o plugin não exista
    private boolean checkFloodgate(UUID uuid) {
        return org.geysermc.floodgate.api.FloodgateApi.getInstance().isFloodgatePlayer(uuid);
    }

    private boolean checkGeyser(UUID uuid) {
        return org.geysermc.geyser.api.GeyserApi.api().connectionByUuid(uuid) != null;
    }

    private static final class BedrockPlayerState {
        final Player player;
        int listIndex;
        final Set<TextDisplay> tracked = new HashSet<>();
        final Set<TextDisplay> hidden = new HashSet<>();

        BedrockPlayerState(Player player, int listIndex) {
            this.player = player;
            this.listIndex = listIndex;
        }
    }
}
