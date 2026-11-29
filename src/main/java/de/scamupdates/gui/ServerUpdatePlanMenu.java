package de.scamupdates.gui;

import de.scamupdates.security.Perm;
import de.scamupdates.update.ServerUpdatePlanner;
import de.scamupdates.update.ServerUpdateService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static de.scamupdates.messaging.Messages.ph;

/**
 * Detail- und Risikozusammenfassung fuer ein geplantes Serverupdate auf eine konkrete Zielversion.
 * Ermoeglicht Auswahl kompatibler/optionaler Plugins und startet erst nach expliziter Bestaetigung.
 */
final class ServerUpdatePlanMenu extends PagedMenu<ServerUpdatePlanner.PluginPlan> {

    private final String targetMc;
    private final ServerUpdateService.TargetDiscovery discovery;
    private final Set<String> selectedPlugins = new HashSet<>();
    private ServerUpdatePlanner.ServerPlan plan;
    private boolean loading = true;
    private String error;
    private Integer customBuild;

    ServerUpdatePlanMenu(GuiService gui, Player viewer, String targetMc, ServerUpdateService.TargetDiscovery discovery) {
        super(gui, viewer);
        this.targetMc = targetMc;
        this.discovery = discovery;
        loadPlan(null);
    }

    private void loadPlan(Integer buildId) {
        ServerUpdateService su = gui.plugin().serverUpdates();
        if (su == null) {
            loading = false;
            error = "Serverupdate-Service nicht verfuegbar";
            return;
        }
        loading = true;
        error = null;
        this.customBuild = buildId;
        su.plan(targetMc, buildId).whenComplete((res, err) -> gui.plugin().runMain(() -> {
            loading = false;
            if (err != null) {
                Throwable cause = err.getCause() != null ? err.getCause() : err;
                error = gui.plugin().log().redact(String.valueOf(cause.getMessage()));
            } else {
                plan = res;
                selectedPlugins.clear();
                for (ServerUpdatePlanner.PluginPlan pp : res.plugins()) {
                    if (pp.selectedByDefault()) {
                        selectedPlugins.add(pp.plugin().name().toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (isViewing()) render();
        }));
    }

    @Override protected int rows() { return 6; }

    @Override protected Component title() { return gui.config().title("server-update-plan", ph("target", targetMc)); }

    @Override
    protected List<ServerUpdatePlanner.PluginPlan> entries() {
        return plan == null ? List.of() : plan.plugins();
    }

    @Override
    protected Button button(ServerUpdatePlanner.PluginPlan pp) {
        String pName = pp.plugin().name();
        String low = pName.toLowerCase(Locale.ROOT);
        boolean selected = selectedPlugins.contains(low);
        String fromVer = pp.plugin().version();
        String toVer = pp.release() == null ? "-" : pp.release().version();
        boolean downloadable = pp.release() != null && pp.release().downloadUrl() != null && !pp.release().downloadUrl().isBlank();

        switch (pp.compat()) {
            case COMPATIBLE_UPDATE -> {
                return Button.of(gui.item("server-update-plugin-compat", Material.LIME_DYE,
                        ph("plugin", pName), ph("from", fromVer), ph("to", toVer),
                        ph("status", "Kompatibles Update"),
                        ph("selected", selected ? "AUSGEWAEHLT" : "UEBERSPRUNGEN"),
                        ph("detail", pp.detail())).build(), Perm.UPDATE_SERVER, c -> {
                    if (selected) selectedPlugins.remove(low); else selectedPlugins.add(low);
                    render();
                });
            }
            case UNKNOWN_COMPATIBILITY -> {
                ItemBuilder b = gui.item("server-update-plugin-unknown", Material.YELLOW_DYE,
                        ph("plugin", pName), ph("from", fromVer), ph("to", toVer),
                        ph("selected", downloadable ? (selected ? "MIT RISIKO" : "BEIBEHALTEN") : "UNBEKANNT"),
                        ph("detail", pp.detail()));
                if (downloadable) {
                    return Button.of(b.build(), Perm.UPDATE_SERVER, c -> {
                        if (selected) selectedPlugins.remove(low); else selectedPlugins.add(low);
                        render();
                    });
                }
                return Button.display(b.build());
            }
            case KNOWN_INCOMPATIBLE, ERROR -> {
                return Button.display(gui.item("server-update-plugin-incompat", Material.RED_DYE,
                        ph("plugin", pName), ph("from", fromVer), ph("detail", pp.detail())).build());
            }
            default -> {
                return Button.display(gui.item("server-update-plugin-skip", Material.GRAY_DYE,
                        ph("plugin", pName), ph("from", fromVer),
                        ph("status", pp.compat().name()), ph("detail", pp.detail())).build());
            }
        }
    }

    @Override
    protected Button emptyButton() {
        if (loading) return Button.display(gui.item("check-progress-paper", Material.PAPER).build());
        if (error != null) return Button.display(gui.item("server-update-blocked", Material.BARRIER, ph("blockers", error)).build());
        return Button.display(gui.item("lib-empty", Material.STRUCTURE_VOID).build());
    }

    @Override
    protected void extras(List<ServerUpdatePlanner.PluginPlan> all) {
        if (plan == null) return;
        String buildText = plan.targetBuild() == null ? "-" : String.valueOf(plan.targetBuild().id());
        String channelText = plan.targetBuild() == null ? "-" : plan.targetBuild().channel();

        // Build-Nummer per Amboss/Chat anpassbar
        set(Slots.EXTRA_LEFT, Button.of(gui.item("server-update-paper-summary", Material.PAPER,
                ph("target", plan.targetMc()),
                ph("build", buildText),
                ph("from", plan.fromMc()),
                ph("from-build", plan.fromBuild() > 0 ? String.valueOf(plan.fromBuild()) : "?"),
                ph("relation", plan.relation().name()),
                ph("swap", gui.config().label(plan.swapNeeded() ? "yes-label" : "no-label")),
                ph("channel", channelText)).build(), Perm.UPDATE_SERVER, c -> askBuildNumber()));

        set(Slots.EXTRA_RIGHT, gui.item("server-update-risks", Material.WRITABLE_BOOK,
                ph("compat-upd", plan.count(ServerUpdatePlanner.PluginCompat.COMPATIBLE_UPDATE)),
                ph("compat-cur", plan.count(ServerUpdatePlanner.PluginCompat.COMPATIBLE_CURRENT)),
                ph("unknown", plan.count(ServerUpdatePlanner.PluginCompat.UNKNOWN_COMPATIBILITY)),
                ph("incompat", plan.count(ServerUpdatePlanner.PluginCompat.KNOWN_INCOMPATIBLE)),
                ph("other", plan.count(ServerUpdatePlanner.PluginCompat.EXCLUDED)
                        + plan.count(ServerUpdatePlanner.PluginCompat.NO_MATCHING_RELEASE))).build());

        if (plan.hasBlockers()) {
            set(Slots.CONFIRM, Button.display(gui.item("server-update-blocked", Material.BARRIER,
                    ph("blockers", String.join("; ", plan.blockers()))).build()));
        } else {
            set(Slots.CONFIRM, Button.of(gui.item("server-update-start", Material.EMERALD_BLOCK,
                    ph("count", selectedPlugins.size())).build(), Perm.UPDATE_SERVER, c -> startConfirmed()));
        }
    }

    private void askBuildNumber() {
        String label = gui.plugin().messages().plain(gui.config().text("text.server-update.build-prompt"));
        String init = customBuild == null ? "" : String.valueOf(customBuild);
        gui.ask(viewer, gui.simplePrompt(label, init,
                in -> {
                    String s = in == null ? "" : in.trim();
                    if (s.isEmpty()) return java.util.Optional.empty();
                    try {
                        int v = Integer.parseInt(s);
                        return v > 0 ? java.util.Optional.empty()
                                : java.util.Optional.of(gui.plugin().messages().render("error-generic", ph("error", "Build > 0 erforderlich")));
                    } catch (NumberFormatException e) {
                        return java.util.Optional.of(gui.plugin().messages().render("error-generic", ph("error", "Ganze Build-Nummer erwartet")));
                    }
                },
                in -> {
                    String s = in == null ? "" : in.trim();
                    Integer b = s.isEmpty() ? null : Integer.parseInt(s);
                    open();
                    loadPlan(b);
                },
                this::open));
    }

    private void startConfirmed() {
        if (plan == null || plan.hasBlockers()) return;
        viewer.closeInventory();
        for (String w : plan.warnings()) {
            viewer.sendMessage(gui.plugin().messages().mini("<prefix><yellow>Hinweis: <white>" + w));
        }
        String risks = plan.warnings().isEmpty() ? "keine bekannten Risiken" : plan.warnings().size() + " Risiko-Hinweis(e)";
        String buildLabel = plan.targetBuild() == null ? "-" : "#" + plan.targetBuild().id();
        gui.plugin().command().confirmOrRunDirect(viewer, "server-update", Perm.UPDATE_SERVER, "server-update",
                new TagResolver[]{ph("target", plan.targetMc()), ph("build", buildLabel),
                        ph("plugins", selectedPlugins.size()), ph("risks", risks)},
                () -> gui.plugin().command().executeServerUpdate(viewer, plan, Set.copyOf(selectedPlugins)));
    }

    @Override
    protected void back() {
        if (discovery != null) new ServerUpdateMenu(gui, viewer, discovery).open();
        else new ServerUpdateMenu(gui, viewer).open();
    }
}
