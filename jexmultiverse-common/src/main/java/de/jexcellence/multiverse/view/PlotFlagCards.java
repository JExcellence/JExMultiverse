package de.jexcellence.multiverse.view;

import de.jexcellence.jexplatform.gui.component.CardLore;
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

    private static @NotNull List<Component> rows(@NotNull Player player, @NotNull Plot plot,
                                                 @NotNull PlotService service, @NotNull PlotFlag flag) {
        String source = service.hasFlagOverride(plot, flag) ? "override" : "default";
        return List.of(
                MultiverseCards.row(player, "status", MultiverseCards.state(player, service.getFlag(plot, flag))),
                MultiverseCards.row(player, "source", MultiverseCards.word(player, "muted", source)));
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
        boolean enabled = service.getFlag(plot, flag);
        return describe(new ItemStack(icon(flag, enabled)), player, plot, service, flag);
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
        ItemStack base = PlotActions.canManage(player, plot)
                ? new ItemStack(service.getFlag(plot, flag) ? Material.LIME_DYE : Material.GRAY_DYE)
                : LockedIcon.item(player);
        return describe(base, player, plot, service, flag);
    }

    private static @NotNull ItemStack describe(@NotNull ItemStack base, @NotNull Player player, @NotNull Plot plot,
                                               @NotNull PlotService service, @NotNull PlotFlag flag) {
        String key = KEY + "flag." + flag.key();
        Component action = PlotActions.canManage(player, plot)
                ? MultiverseCards.action(player, KEY + (service.getFlag(plot, flag) ? "turn-off" : "turn-on"))
                : MultiverseCards.ownerOnly(player);
        return MultiverseCards.card(base, MultiverseCards.ic(player, key + ".name"),
                CardLore.create()
                        .block(MultiverseCards.paragraphOf(player, key + ".description"))
                        .block(rows(player, plot, service, flag))
                        .block(List.of(action))
                        .build());
    }

    private static @NotNull Material icon(@NotNull PlotFlag flag, boolean enabled) {
        return switch (flag) {
            case PVP -> enabled ? Material.DIAMOND_SWORD : Material.WOODEN_SWORD;
            case MOB_SPAWNING -> enabled ? Material.ZOMBIE_HEAD : Material.BONE;
            case EXPLOSION -> enabled ? Material.TNT : Material.GUNPOWDER;
            case FIRE_SPREAD -> enabled ? Material.FIRE_CHARGE : Material.WATER_BUCKET;
            case KEEP_INVENTORY -> enabled ? Material.TOTEM_OF_UNDYING : Material.SKELETON_SKULL;
            case ENTRY -> enabled ? Material.OAK_DOOR : Material.IRON_DOOR;
            case LIQUID_FLOW -> enabled ? Material.WATER_BUCKET : Material.BUCKET;
            case ICE_FORM_MELT -> enabled ? Material.ICE : Material.PACKED_ICE;
            default -> Material.PAPER;
        };
    }
}
