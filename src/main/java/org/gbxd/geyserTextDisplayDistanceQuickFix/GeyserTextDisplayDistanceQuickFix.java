package org.gbxd.geyserTextDisplayDistanceQuickFix;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.UUID;

public final class GeyserTextDisplayDistanceQuickFix extends JavaPlugin {

    private long checkInterval;

    @Override
    public void onEnable() {
        // Carrega o config.yml
        saveDefaultConfig();

        this.checkInterval = getConfig().getLong("check-interval", 20L);

        // Inicia a tarefa de checagem periódica
        Bukkit.getScheduler().runTaskTimer(this, this::checkAndHideTextDisplays, 0L, checkInterval);

        getLogger().info("Plugin ativado! Agora respeitando o NBT 'view_range' individual de cada TextDisplay.");
    }

    @Override
    public void onDisable() {
        Bukkit.getScheduler().cancelTasks(this);
        getLogger().info("Plugin desativado!");
    }

    private void checkAndHideTextDisplays() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            boolean isBedrock = isBedrockPlayer(player);

            // Pega todos os TextDisplays carregados no mundo do jogador
            for (TextDisplay display : player.getWorld().getEntitiesByClass(TextDisplay.class)) {

                // SE FOR JAVA: Garante visibilidade e ignora a lógica customizada
                if (!isBedrock) {
                    player.showEntity(this, display);
                    continue;
                }

                // SE FOR BEDROCK: Lê o NBT da entidade
                // O método getViewRange() puxa a tag NBT "view_range" da entidade.
                // No Vanilla, 1.0f de view_range equivale a uma distância real de 64 blocos.
                double maxDistance = display.getViewRange() * 64.0;
                double maxDistanceSquared = maxDistance * maxDistance;

                double distanceSquared = display.getLocation().distanceSquared(player.getLocation());

                // Oculta ou exibe baseado na regra nativa daquela entidade específica
                if (distanceSquared > maxDistanceSquared) {
                    player.hideEntity(this, display);
                } else {
                    player.showEntity(this, display);
                }
            }
        }
    }

    /**
     * Checa se o jogador é Bedrock verificando os plugins ativados no servidor.
     */
    private boolean isBedrockPlayer(Player player) {
        UUID uuid = player.getUniqueId();

        try {
            // Checa via Floodgate
            if (Bukkit.getPluginManager().isPluginEnabled("floodgate")) {
                if (checkFloodgate(uuid)) return true;
            }

            // Checa via Geyser nativo
            if (Bukkit.getPluginManager().isPluginEnabled("Geyser-Spigot")) {
                if (checkGeyser(uuid)) return true;
            }
        } catch (Exception | Error e) {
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
}