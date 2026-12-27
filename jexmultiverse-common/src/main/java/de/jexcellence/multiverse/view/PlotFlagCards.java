package de.jexcellence.multiverse.view;

import de.jexcellence.jexplatform.gui.component.CardLore;
import de.jexcellence.jexplatform.gui.style.GensPanel;
import de.jexcellence.jexplatform.gui.style.LockedIcon;
import de.jexcellence.multiverse.database.entity.Plot;
import de.jexcellence.multiverse.service.PlotFlag;
import de.jexcellence.multiverse.service.PlotService;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * The two items of a plot flag in {@link PlotMenuView}: the card that names it and the switch below.
 *
 * @author JExcellence
 * @since 3.8.0
 */
final class PlotFlagCards {

    private static final String KEY = MultiverseCards.ROOT + "plot_flags.";

    private PlotFlagCards() {
    }

    /**
     * The card of one flag: what it does, its state, where the value comes from and what a click does.
     *
     * @param player  the viewer
     * @param plot    the plot
     * @param service the plot service
     * @param flag    the flag
     * @return the card
     */
    static @NotNull ItemStack card(@NotNull Player player, @NotNull Plot plot, @NotNull PlotService service,
                                   @NotNull PlotFlag flag) {
        Icon icon = icon(flag);
        return describe(GensPanel.icon(player, icon.drawn(), new ItemStack(icon.material())), player, plot, service, flag);
    }

    /**
     * The switch below a flag's card: green while the flag is on, grey while it is off, locked for a viewer who may
     * not change the plot.
     *
     * @param player  the viewer
     * @param plot    the plot
     * @param service the plot service
     * @param flag    the flag
     * @return the switch
     */
    static @NotNull ItemStack lever(@NotNull Player player, @NotNull Plot plot, @NotNull PlotService service,
                                    @NotNull PlotFlag flag) {
        boolean enabled = service.getFlag(plot, flag);
        ItemStack base = PlotActions.canManage(player, plot)
                ? GensPanel.icon(player, enabled ? "switch_on" : "switch_off",
                        new ItemStack(enabled ? Material.LIME_DYE : Material.GRAY_DYE))
                : LockedIcon.item(player);
        return describe(base, player, plot, service, flag);
    }

    private static @NotNull ItemStack describe(@NotNull ItemStack base, @NotNull Player player, @NotNull Plot plot,
                                               @NotNull PlotService service, @NotNull PlotFlag flag) {
        String key = KEY + "flag." + flag.key();
        boolean enabled = service.getFlag(plot, flag);
        Component action = PlotActions.canManage(player, plot)
                ? MultiverseCards.click(player, false, KEY + (enabled ? "switch-off" : "switch-on"))
                : MultiverseCards.ownerOnly(player);
        return MultiverseCards.card(base,
                MultiverseCards.ic(MultiverseCards.msg(KEY + "name")
                        .with("flag", MultiverseCards.flagName(player, flag.key()))
                        .with("state", state(player, enabled)), player),
                CardLore.create()
                        .block(MultiverseCards.paragraphOf(player, key + (enabled ? ".allowed" : ".blocked")))
                        .block(List.of(MultiverseCards.row(player, "server-default", state(player, flag.defaultValue()))))
                        .block(List.of(action))
                        .build());
    }

    private static @NotNull String state(@NotNull Player player, boolean enabled) {
        return MultiverseCards.word(player, enabled ? "ok" : "bad", enabled ? "switched-on" : "switched-off");
    }

    private static @NotNull Icon icon(@NotNull PlotFlag flag) {
        return switch (flag) {
            case PVP -> new Icon("raids", Material.DIAMOND_SWORD);
            case MOB_SPAWNING -> new Icon("flag_monsters", Material.CREEPER_HEAD);
            case EXPLOSION -> new Icon("flag_explosions", Material.TNT);
            case FIRE_SPREAD -> new Icon("flag_fire", Material.FIRE_CHARGE);
            case KEEP_INVENTORY -> new Icon("keeps", Material.CHEST);
            case ENTRY -> new Icon("flag_visitors", Material.OAK_DOOR);
            case LIQUID_FLOW -> new Icon("flag_liquids", Material.WATER_BUCKET);
            case ICE_FORM_MELT -> new Icon("flag_ice", Material.SNOW_BLOCK);
        };
    }

    /**
     * How a flag looks.
     *
     * @param drawn    the menu icon of the AuraGens pack
     * @param material the item everywhere else
     */
    private record Icon(@NotNull String drawn, @NotNull Material material) {
    }
}
