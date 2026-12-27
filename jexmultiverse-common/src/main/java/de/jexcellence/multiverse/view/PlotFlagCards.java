package de.jexcellence.multiverse.view;

import de.jexcellence.jexplatform.gui.component.CardLore;
import de.jexcellence.jexplatform.gui.style.GensPanel;
import de.jexcellence.jexplatform.gui.style.LockedIcon;
import de.jexcellence.multiverse.database.entity.Plot;
import de.jexcellence.multiverse.service.PlotFlag;
import de.jexcellence.multiverse.service.PlotService;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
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
public final class PlotFlagCards {

    private static final String KEY = MultiverseCards.ROOT + "plot_flags.";

    private PlotFlagCards() {
    }

    /**
     * Whether a flag changes anything in the world of the plot. Without natural monsters in the world the monster flag
     * does not.
     *
     * @param plot the plot
     * @param flag the flag
     * @return false when the flag has no effect there
     */
    public static boolean hasEffect(@NotNull Plot plot, @NotNull PlotFlag flag) {
        if (flag != PlotFlag.MOB_SPAWNING) {
            return true;
        }
        var world = Bukkit.getWorld(plot.getWorldName());
        return world == null || !Boolean.FALSE.equals(world.getGameRuleValue(GameRules.SPAWN_MONSTERS));
    }

    /**
     * The card of one flag: its name with the state behind it and what it does. Without the drawn slider below it, the
     * card also says what a click does.
     *
     * @param player  the viewer
     * @param plot    the plot
     * @param service the plot service
     * @param flag    the flag
     * @return the card
     */
    static @NotNull ItemStack card(@NotNull Player player, @NotNull Plot plot, @NotNull PlotService service,
                                   @NotNull PlotFlag flag) {
        return describe(new ItemStack(icon(flag)), player, plot, service, flag);
    }

    /**
     * The switch below a flag's card: green while the flag is on, grey while it is off. A viewer who may not change
     * the plot sees it with a padlock, and a flag without effect has a pale switch without a side.
     *
     * @param player  the viewer
     * @param plot    the plot
     * @param service the plot service
     * @param flag    the flag
     * @return the switch
     */
    static @NotNull ItemStack lever(@NotNull Player player, @NotNull Plot plot, @NotNull PlotService service,
                                    @NotNull PlotFlag flag) {
        if (!hasEffect(plot, flag)) {
            return describe(GensPanel.icon(player, "switch_disabled", new ItemStack(Material.LIGHT_GRAY_DYE)),
                    player, plot, service, flag);
        }
        String drawn = service.getFlag(plot, flag) ? "switch_on" : "switch_off";
        ItemStack base = PlotActions.canManage(player, plot)
                ? GensPanel.icon(player, drawn, new ItemStack(service.getFlag(plot, flag) ? Material.LIME_DYE : Material.GRAY_DYE))
                : GensPanel.icon(player, drawn + "_locked", LockedIcon.item(player));
        return describe(base, player, plot, service, flag);
    }

    private static @NotNull ItemStack describe(@NotNull ItemStack base, @NotNull Player player, @NotNull Plot plot,
                                               @NotNull PlotService service, @NotNull PlotFlag flag) {
        String key = KEY + "flag." + flag.key();
        boolean effect = hasEffect(plot, flag);
        boolean enabled = effect && service.getFlag(plot, flag);
        List<Component> action = !effect ? List.of(MultiverseCards.locked(player, "no-effect"))
                : !PlotActions.canManage(player, plot) ? List.of(MultiverseCards.ownerOnly(player))
                : GensPanel.active(player) ? List.of()
                : List.of(MultiverseCards.click(player, false, KEY + (enabled ? "switch-off" : "switch-on")));
        Component name = MultiverseCards.ic(MultiverseCards.msg(KEY + "name")
                .with("flag", MultiverseCards.flagName(player, flag.key())), player);
        return MultiverseCards.card(base, name.append(MultiverseCards.stateTag(player, enabled)),
                CardLore.create()
                        .block(MultiverseCards.paragraphOf(player, key + (enabled ? ".allowed" : ".blocked")))
                        .block(action)
                        .build());
    }

    private static @NotNull Material icon(@NotNull PlotFlag flag) {
        return switch (flag) {
            case PVP -> Material.DIAMOND_SWORD;
            case MOB_SPAWNING -> Material.ZOMBIE_HEAD;
            case EXPLOSION -> Material.TNT;
            case FIRE_SPREAD -> Material.FLINT_AND_STEEL;
            case KEEP_INVENTORY -> Material.TOTEM_OF_UNDYING;
            case ENTRY -> Material.OAK_DOOR;
            case LIQUID_FLOW -> Material.WATER_BUCKET;
            case ICE_FORM_MELT -> Material.ICE;
        };
    }
}
