package de.jexcellence.multiverse.view;

import de.jexcellence.jexplatform.gui.component.CardLore;
import de.jexcellence.jexplatform.gui.style.GensPanel;
import de.jexcellence.jexplatform.gui.style.LockedIcon;
import de.jexcellence.multiverse.database.entity.MemberRole;
import de.jexcellence.multiverse.database.entity.Plot;
import de.jexcellence.multiverse.service.MultiverseService;
import de.jexcellence.multiverse.service.PlotFlag;
import de.jexcellence.multiverse.service.PlotService;
import me.devnatan.inventoryframework.context.OpenContext;
import me.devnatan.inventoryframework.context.RenderContext;
import me.devnatan.inventoryframework.context.SlotClickContext;
import me.devnatan.inventoryframework.state.State;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The {@code /plot menu} page: a header card with the plot's owner, location and members, every flag with its
 * switch, and the cards that open the members list, teleport to the plot centre and unclaim the plot (shift-click).
 *
 * <p>Required initial-data keys: {@code plugin}, {@code plot}, {@code service}, {@code multiverse}.
 *
 * @author JExcellence
 * @since 3.2.0
 */
public class PlotMenuView extends MultiverseBaseView {

    static final String DATA_PLUGIN = "plugin";
    static final String DATA_PLOT = "plot";
    static final String DATA_SERVICE = "service";
    static final String DATA_MULTIVERSE = "multiverse";

    static final String KEY = MultiverseCards.ROOT + "plot_menu.";
    private static final String GRID_X = "grid_x";
    private static final String GRID_Z = "grid_z";
    private static final String SUMMARY = ".summary";
    private static final String CLICK = ".click";
    private static final String NAME = ".name";
    private static final int FLAG_ROW = 2;
    private static final int SLOT_MEMBERS = 47;
    private static final int SLOT_HOME = 49;
    private static final int SLOT_UNCLAIM = 51;

    private final State<JavaPlugin> pluginState = initialState(DATA_PLUGIN);
    private final State<Plot> plotState = initialState(DATA_PLOT);
    private final State<PlotService> serviceState = initialState(DATA_SERVICE);
    private final State<MultiverseService> mvState = initialState(DATA_MULTIVERSE);

    @Override
    protected String translationKey() {
        return "mv_gui.plot_menu";
    }

    @Override
    protected GensPanel gensPanel() {
        return GensPanel.PLOT;
    }

    @Override
    protected Map<String, Object> titlePlaceholders(@NotNull OpenContext open) {
        Plot plot = plotState.get(open);
        return Map.of(GRID_X, plot.getGridX(), GRID_Z, plot.getGridZ());
    }

    @Override
    protected void onRender(@NotNull RenderContext render, @NotNull Player player) {
        Plot plot = plotState.get(render);
        PlotService service = serviceState.get(render);
        PlotActions actions = new PlotActions(pluginState.get(render), service, mvState.get(render));
        Map<String, Object> data = dataMap(plot, pluginState.get(render), service, mvState.get(render));

        render.slot(MultiverseLayout.SLOT_HEADER, header(player, plot, service));
        renderFlags(render, player, plot, service, actions);
        render.slot(SLOT_MEMBERS, membersCard(player, plot, service))
                .onClick(click -> click.openForPlayer(PlotMembersView.class, data));
        renderHome(render, player, plot, actions);
        if (!PlotActions.canManage(player, plot)) {
            render.slot(SLOT_UNCLAIM, lockedUnclaimCard(player));
            return;
        }
        render.slot(SLOT_UNCLAIM, unclaimCard(player)).onClick(click -> {
            if (click.isShiftClick()) {
                click.closeForPlayer();
                actions.unclaim(click.getPlayer(), plot);
            }
        });
    }

    private void renderFlags(@NotNull RenderContext render, @NotNull Player player, @NotNull Plot plot,
                             @NotNull PlotService service, @NotNull PlotActions actions) {
        PlotFlag[] flags = PlotFlag.values();
        int[] cards = MultiverseLayout.splitRow(flags.length, FLAG_ROW);
        int[] levers = MultiverseLayout.splitRow(flags.length, FLAG_ROW + 1);
        boolean manage = PlotActions.canManage(player, plot);
        for (int i = 0; i < cards.length; i++) {
            PlotFlag flag = flags[i];
            int card = cards[i];
            int lever = levers[i];
            var cardSlot = render.slot(card, PlotFlagCards.card(player, plot, service, flag));
            var leverSlot = render.slot(lever, PlotFlagCards.lever(player, plot, service, flag));
            if (!manage) {
                continue;
            }
            Consumer<SlotClickContext> toggle = click -> {
                Player clicker = click.getPlayer();
                actions.setFlag(clicker, plot, flag, !service.getFlag(plot, flag), () -> {
                    click.getClickedContainer().renderItem(card, PlotFlagCards.card(clicker, plot, service, flag));
                    click.getClickedContainer().renderItem(lever, PlotFlagCards.lever(clicker, plot, service, flag));
                });
            };
            cardSlot.onClick(toggle);
            leverSlot.onClick(toggle);
        }
    }

    private void renderHome(@NotNull RenderContext render, @NotNull Player player, @NotNull Plot plot,
                            @NotNull PlotActions actions) {
        if (actions.homeOf(plot) == null) {
            render.slot(SLOT_HOME, MultiverseCards.notice(player, LockedIcon.item(player), KEY + "home.unavailable"));
            return;
        }
        render.slot(SLOT_HOME, actionCard(player,
                        GensPanel.icon(player, "home", new ItemStack(Material.ENDER_PEARL)), "home", List.of()))
                .onClick(click -> {
                    click.closeForPlayer();
                    actions.teleportHome(click.getPlayer(), plot);
                });
    }

    /**
     * The plot's header card: owner head, location rows and member counts.
     *
     * @param player  the viewer
     * @param plot    the plot
     * @param service the plot service
     * @return the card
     */
    static @NotNull ItemStack header(@NotNull Player player, @NotNull Plot plot, @NotNull PlotService service) {
        Map<?, MemberRole> members = service.getMembers(plot);
        long trusted = members.values().stream().filter(role -> role == MemberRole.TRUSTED).count();
        long denied = members.values().stream().filter(role -> role == MemberRole.DENIED).count();
        long changed = Arrays.stream(PlotFlag.values()).filter(flag -> service.hasFlagOverride(plot, flag)).count();
        String rules = MultiverseCards.msg(MultiverseCards.COMMON + "value.of-total")
                .with("have", changed).with("total", PlotFlag.values().length).miniMessage(player);
        List<Component> place = new ArrayList<>(List.of(
                MultiverseCards.row(player, "world", MultiverseCards.value(player, plot.getWorldName())),
                MultiverseCards.row(player, "position", MultiverseCards.value(player, grid(plot)))));
        if (plot.getMergedGroupIdString() != null) {
            place.add(MultiverseCards.row(player, "merge", MultiverseCards.word(player, "plain", "merged")));
        }
        return MultiverseCards.card(MultiverseCards.head(plot.getOwnerUuid()),
                MultiverseCards.ic(MultiverseCards.msg(KEY + "header.name")
                        .with("owner_name", MultiverseCards.escape(plot.getOwnerName())), player),
                CardLore.create()
                        .block(place)
                        .block(List.of(
                                MultiverseCards.row(player, "may-build", MultiverseCards.value(player, String.valueOf(trusted))),
                                MultiverseCards.row(player, "locked-out", MultiverseCards.value(player, String.valueOf(denied))),
                                MultiverseCards.row(player, "changed-rules", rules)))
                        .build());
    }

    private static @NotNull ItemStack membersCard(@NotNull Player player, @NotNull Plot plot,
                                                  @NotNull PlotService service) {
        String count = String.valueOf(service.getMembers(plot).size());
        return actionCard(player, GensPanel.icon(player, "coop", new ItemStack(Material.NAME_TAG)), "members",
                List.of(MultiverseCards.row(player, "members", MultiverseCards.value(player, count))));
    }

    private static @NotNull ItemStack unclaimCard(@NotNull Player player) {
        return MultiverseCards.card(GensPanel.icon(player, "resets", new ItemStack(Material.LAVA_BUCKET)),
                MultiverseCards.ic(player, KEY + "unclaim" + NAME),
                CardLore.create()
                        .block(MultiverseCards.paragraphOf(player, KEY + "unclaim" + SUMMARY))
                        .block(List.of(MultiverseCards.click(player, true, KEY + "unclaim" + CLICK)))
                        .build());
    }

    private static @NotNull ItemStack lockedUnclaimCard(@NotNull Player player) {
        return MultiverseCards.card(LockedIcon.item(player), MultiverseCards.ic(player, KEY + "unclaim" + NAME),
                CardLore.create()
                        .block(MultiverseCards.paragraphOf(player, KEY + "unclaim" + SUMMARY))
                        .block(List.of(MultiverseCards.ownerOnly(player)))
                        .build());
    }

    private static @NotNull ItemStack actionCard(@NotNull Player player, @NotNull ItemStack icon,
                                                 @NotNull String card, @NotNull List<Component> rows) {
        return MultiverseCards.card(icon, MultiverseCards.ic(player, KEY + card + NAME), CardLore.create()
                .block(MultiverseCards.paragraphOf(player, KEY + card + SUMMARY))
                .block(rows)
                .block(List.of(MultiverseCards.click(player, false, KEY + card + CLICK)))
                .build());
    }

    /** Returns {@code x, z} of the plot's grid position. */
    static @NotNull String grid(@NotNull Plot plot) {
        return plot.getGridX() + ", " + plot.getGridZ();
    }

    /**
     * Builds the initial-data map required to open any plot view.
     *
     * @param plot    the target plot
     * @param plugin  the owning plugin instance
     * @param service the plot service
     * @param mv      the multiverse service
     * @return an immutable map keyed by the {@code DATA_*} constants
     */
    public static @NotNull Map<String, Object> dataMap(@NotNull Plot plot, @NotNull JavaPlugin plugin,
                                                       @NotNull PlotService service, @NotNull MultiverseService mv) {
        return Map.of(
                DATA_PLUGIN, plugin,
                DATA_PLOT, plot,
                DATA_SERVICE, service,
                DATA_MULTIVERSE, mv
        );
    }
}
