package de.scamupdates.gui;

import de.scamupdates.security.Perm;
import de.scamupdates.swap.SwapLauncher;
import de.scamupdates.update.ServerUpdatePlanner;
import de.scamupdates.update.ServerUpdateService;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.List;

import static de.scamupdates.messaging.Messages.ph;

/**
 * Zielversionsauswahl fuer vollstaendige Serverupdates (Paper + Plugins gemeinsam).
 */
final class ServerUpdateMenu extends PagedMenu<ServerUpdatePlanner.TargetVersionOption> {

    private ServerUpdateService.TargetDiscovery discovery;
    private boolean loading;
    private String error;

    ServerUpdateMenu(GuiService gui, Player viewer) {
        super(gui, viewer);
        reloadTargets();
    }

    ServerUpdateMenu(GuiService gui, Player viewer, ServerUpdateService.TargetDiscovery discovery) {
        super(gui, viewer);
        this.discovery = discovery;
    }

    private void reloadTargets() {
        ServerUpdateService su = gui.plugin().serverUpdates();
        if (su == null || !gui.plugin().config().serverUpdateEnabled()) {
            this.error = gui.plugin().config().serverUpdateEnabled()
                    ? "Serverupdate-Service nicht aktiv"
                    : "In config.yml deaktiviert (server-update.enabled: false)";
            return;
        }
        loading = true;
        error = null;
        su.discoverTargets().whenComplete((res, err) -> gui.plugin().runMain(() -> {
            loading = false;
            if (err != null) {
                Throwable cause = err.getCause() != null ? err.getCause() : err;
                error = gui.plugin().log().redact(String.valueOf(cause.getMessage()));
            } else {
                discovery = res;
            }
            if (isViewing()) render();
        }));
    }

    @Override protected int rows() { return 6; }

    @Override protected Component title() { return gui.config().title("server-update", pageResolvers()); }

    @Override
    protected List<ServerUpdatePlanner.TargetVersionOption> entries() {
        return discovery == null ? List.of() : discovery.options();
    }

    @Override
    protected Button button(ServerUpdatePlanner.TargetVersionOption opt) {
        String relLabel = switch (opt.relation()) {
            case INTRA_VERSION_UPDATE, SAME_BUILD -> "Aktuelle Minecraft-Reihe (Build-Update)";
            case UPGRADE -> "Minecraft-Upgrade";
            case DOWNGRADE -> "Downgrade";
            case UNSUPPORTED_VERSION -> "Nicht unterstuetzte Plattform";
            case UNKNOWN_VERSION -> "Unbekanntes Schema";
        };
        String compatLabel = gui.config().label("compat-" + opt.compat().statusKey());
        if (!opt.supported()) {
            return Button.display(gui.item("server-update-target-unsupported", Material.BARRIER,
                    ph("version", opt.mcVersion()), ph("compat", compatLabel)).build());
        }
        String key = opt.downgrade() ? "server-update-target-downgrade" : "server-update-target";
        Material fallback = opt.downgrade() ? Material.ORANGE_DYE : Material.PAPER;
        return Button.of(gui.item(key, fallback,
                ph("version", opt.mcVersion()),
                ph("relation", relLabel),
                ph("compat", compatLabel)).build(), Perm.UPDATE_SERVER,
                c -> new ServerUpdatePlanMenu(gui, viewer, opt.mcVersion(), discovery).open());
    }

    @Override
    protected Button emptyButton() {
        if (loading) {
            return Button.display(gui.item("check-progress-paper", Material.PAPER).build());
        }
        if (error != null && !error.isBlank()) {
            return Button.display(gui.item("server-update-blocked", Material.BARRIER, ph("blockers", error)).build());
        }
        return Button.display(gui.item("server-update-empty", Material.STRUCTURE_VOID).build());
    }

    @Override
    protected void extras(List<ServerUpdatePlanner.TargetVersionOption> all) {
        ServerUpdateService su = gui.plugin().serverUpdates();
        SwapLauncher.Readiness rd = su == null
                ? new SwapLauncher.Readiness(false, SwapLauncher.LaunchMode.NONE, null, "", null, "Service inaktiv")
                : su.evaluateSwapReadiness();
        set(Slots.EXTRA_LEFT, gui.item("server-update-readiness", Material.COMPARATOR,
                ph("ready", gui.config().label(rd.ready() ? "yes-label" : "no-label")),
                ph("mode", rd.mode().name()),
                ph("detail", rd.detail())).build());
        set(Slots.EXTRA_RIGHT, Button.of(gui.item("server-update-refresh", Material.SPYGLASS).build(), Perm.UPDATE_SERVER,
                c -> {
                    reloadTargets();
                    render();
                }));
    }

    @Override protected void back() { gui.openMain(viewer); }
}
