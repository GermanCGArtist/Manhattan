package dev.manhattan;

import com.mojang.blaze3d.platform.InputConstants;
import dev.liskov.core.SemanticColor;
import dev.liskov.ui.host.InputMap;
import dev.liskov.ui.host.LiskovUiHost;
import dev.liskov.ui.host.UiLayer;
import dev.liskov.ui.theme.MubTheme;
import dev.liskov.ui.theme.MubWidgets;
import imgui.ImDrawList;
import imgui.ImGui;
import imgui.ImVec2;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiCond;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImInt;
import imgui.type.ImString;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The Quick tasks page (key G): small jobs one bot does right now, such as trading with villagers, crafting, or
 * clearing one spot. Tasks on the left, what the chosen one does in the middle, its chests and places, survival
 * settings and a check whether it can run on the right. Each task is a {@link JobPreset} compiled to a script.
 */
public final class QuickTasks {
    private static final QuickTasks INSTANCE = new QuickTasks();

    private enum DetailTab { JOB, LOCATIONS, SAFETY, SCRIPT }

    /** Offers of the villager whose trade window was open last, as picker rows. */
    private static List<VillagerTradeCatalog.TradeEntry> seenTrades = List.of();
    private static String seenProfession = "";
    private static final String SEEN = "\u0000seen";

    private boolean show3dPreview = true;

    private JobPreset.Template templateFilter = null; // null = ALL
    private DetailTab activeTab = DetailTab.JOB;
    private String selectedId = null;
    private String selectedDriveId = null;
    private JobPreset workingCopy = null;
    private boolean dirty = false;
    private String saveTargetFolderId = ""; // "" = Local, otherwise server folder id
    private String professionFilter = ""; // "" = ALL

    // Live input buffers synced to workingCopy
    private final ImString searchBuf = new ImString(128);
    private final ImString nameBuf = new ImString(128);
    private final ImString descBuf = new ImString(256);
    private final ImString payItemBuf = new ImString(128);
    private final ImString payItemBBuf = new ImString(128);
    private final ImString receiveItemBuf = new ImString(128);
    private final ImString enchantBuf = new ImString(128);
    private final ImString fillBlockBuf = new ImString(128);
    private final ImString scaffoldBlockBuf = new ImString(128);
    private final ImString foodItemBuf = new ImString(128);
    private final ImString craftTargetBuf = new ImString(128);
    private final ImString craftAddBuf = new ImString(128);
    private final ImInt craftGoalInt = new ImInt(5000);
    private final ImInt craftBatchInt = new ImInt(0);
    private final ImInt craftWaitInt = new ImInt(1);

    private final ImInt lowPayInt = new ImInt(64);
    private final ImInt minPayInt = new ImInt(1);
    private final ImInt stopAfterReceivedInt = new ImInt(0);
    private final ImInt layersPerPassInt = new ImInt(4);
    private final ImInt insetHorizInt = new ImInt(0);
    private final ImInt expandHorizInt = new ImInt(0);
    private final ImInt eatBelowInt = new ImInt(14);
    private final ImInt foodTakeInt = new ImInt(32);
    private final ImInt defendMinHealthInt = new ImInt(8);
    private final ImInt defendRadiusInt = new ImInt(8);
    private final ImInt bedLeadInt = new ImInt(400);

    // Cached preflight & compile
    private PresetWorldBridge.PreflightReport cachedPreflight = null;
    private long lastPreflightMs = 0L;
    private boolean preflightDirty = true;

    private QuickTasks() {}

    public static QuickTasks get() {
        return INSTANCE;
    }

    public static boolean showPreview() {
        return INSTANCE.show3dPreview;
    }

    public static JobPreset selectedPreset() {
        return INSTANCE.workingCopy;
    }

    public static void openPreset(JobPreset preset) {
        if (preset != null) {
            INSTANCE.selectPreset(preset);
        }
        ImGuiManager.openShell(Shell.Page.QUICK);
    }

    public static void openFromPath(Path path) {
        if (path == null) return;
        JobPreset loaded = JobPresetStore.loadFromPath(path);
        if (loaded != null) {
            JobPresetStore.reload();
            INSTANCE.selectPreset(loaded);
            ImGuiManager.openShell(Shell.Page.QUICK);
        } else {
            MubWidgets.ToastHost.push("Could not load " + path.getFileName(), SemanticColor.DANGER);
        }
    }

    /** Called when the page opens (and when it comes back after aiming): tasks may have changed on disk. */
    static void shown() {
        JobPresetStore.reload();
        INSTANCE.ensureSelection();
        INSTANCE.preflightDirty = true;
    }

    /** Client tick: remembers what the villager whose window is open sells, for "Read from villager". */
    static void tick(Minecraft mc) {
        if (mc.player == null || !(mc.player.containerMenu instanceof net.minecraft.world.inventory.MerchantMenu m)
                || m.getOffers().isEmpty() || mc.player.tickCount % 20 != 0) return;
        List<VillagerTradeCatalog.TradeEntry> out = new ArrayList<>();
        for (var o : m.getOffers()) {
            String a = itemId(o.getCostA()), b = o.getCostB().isEmpty() ? null : itemId(o.getCostB()), r = itemId(o.getResult());
            out.add(new VillagerTradeCatalog.TradeEntry("seen:" + a + "+" + b + "->" + r, "",
                    o.getCostA().getCount() + " " + prettyItem(a) + (b == null ? "" : " + " + o.getCostB().getCount() + " " + prettyItem(b))
                            + " gives " + o.getResult().getCount() + " " + prettyItem(r) + (o.isOutOfStock() ? " (sold out)" : ""),
                    a, b, r, r.equals("enchanted_book"), 1));
        }
        seenTrades = out;
        if (mc.hitResult instanceof net.minecraft.world.phys.EntityHitResult hit) seenProfession = professionOf(hit.getEntity());
    }

    private static String itemId(net.minecraft.world.item.ItemStack st) {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
    }

    private static String professionOf(net.minecraft.world.entity.Entity e) {
        if (!(e instanceof net.minecraft.world.entity.npc.villager.Villager v)) return "";
        return v.getVillagerData().profession().unwrapKey().map(k -> k.identifier().getPath()).orElse("");
    }

    /** The trades of the villager opened last; without one, the usual trades of the villager in front of the player. */
    private void readFromVillager() {
        if (!seenTrades.isEmpty()) {
            professionFilter = SEEN;
            MubWidgets.ToastHost.push("Showing the trades of the villager you opened last", SemanticColor.MR);
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        String prof = mc.hitResult instanceof net.minecraft.world.phys.EntityHitResult hit ? professionOf(hit.getEntity()) : "";
        if (VillagerTradeCatalog.professions().contains(prof)) {
            professionFilter = prof;
            MubWidgets.ToastHost.push("Looking at a " + prof + ": its usual trades. Open its window once to read the exact ones.", SemanticColor.MR);
        } else {
            MubWidgets.ToastHost.push("Open a villager's trade window once, or look at one, then press this again", SemanticColor.WARN);
        }
    }

    static void renderPage(float x, float w, float h) {
        INSTANCE.page(x, w, h);
    }

    private void page(float x, float w, float h) {
        ensureSelection();
        Ui.page("quick", x, w, h, "Quick tasks", "Small jobs one bot does right now", this::pageActions, () -> {
            float s = Ui.s(), gap = 14f * s;
            float aw = ImGui.getContentRegionAvailX(), ah = ImGui.getContentRegionAvailY();
            float listW = Math.min(330f * s, Math.max(220f * s, aw * 0.24f));
            boolean wide = aw > 1000f * s;
            float sideW = wide ? Math.min(420f * s, Math.max(340f * s, aw * 0.29f)) : 0f;
            Ui.tile("##quickList", null, listW, ah, () -> drawLeftRail(s));
            ImGui.sameLine(0f, gap);
            Ui.tile("##quickDetail", null, aw - listW - gap - (wide ? sideW + gap : 0f), ah, () -> drawRightDetail(s, wide));
            if (wide) {
                ImGui.sameLine(0f, gap);
                if (ImGui.beginChild("##quickSide", 0f, ah, false)) {
                    if (workingCopy != null) {
                        ImGui.pushStyleVar(ImGuiStyleVar.ItemSpacing, 8f * s, 6f * s);
                        float ready = readyHeight(s);
                        float rest = ah - ready - 2f * gap;
                        Ui.tile("##quickPlaces", "Containers and places", this::copyFromAnother, 0f, rest * 0.55f,
                                () -> Ui.scroll("##qp", 0f, () -> drawLocationsTab(s)));
                        Ui.gap(4f);
                        Ui.tile("##quickSafety", "Looking after itself", 0f, rest * 0.45f,
                                () -> Ui.scroll("##qs", 0f, () -> drawSafetyTab(s)));
                        Ui.gap(4f);
                        Ui.tile("##quickReady", readyTitle(), 0f, 0f, () -> drawReady(s));
                        ImGui.popStyleVar();
                    }
                }
                ImGui.endChild();
            }
        });
    }

    private void pageActions() {
        if (ImGui.checkbox("Show places in the world##q3d", show3dPreview)) show3dPreview = !show3dPreview;
        Ui.sameLine();
        if (Ui.button("New quick task##preset_new", Ui.PRIMARY)) ImGui.openPopup("##new_preset_popup");
        if (ImGui.beginPopup("##new_preset_popup")) {
            for (JobPreset.Template t : JobPreset.Template.values()) {
                if (ImGui.menuItem(templateDisplayName(t) + "##new_t_" + t.name())) createAndSelectPreset(t);
            }
            ImGui.endPopup();
        }
    }

    // ------------------------------------------------------------------ can it run?

    private void refreshPreflight() {
        long now = System.currentTimeMillis();
        if (!preflightDirty && cachedPreflight != null && now - lastPreflightMs < 500L) return;
        syncBuffersToWorkingCopy();
        cachedPreflight = PresetWorldBridge.evaluatePreflight(workingCopy);
        lastPreflightMs = now;
        preflightDirty = false;
    }

    private String readyTitle() {
        refreshPreflight();
        return cachedPreflight == null || cachedPreflight.canRun() ? "Ready to run" : "Not ready yet";
    }

    private float readyHeight(float s) {
        refreshPreflight();
        int n = cachedPreflight == null || cachedPreflight.items() == null ? 1 : cachedPreflight.items().size();
        return Math.min(260f * s, 56f * s + Math.max(1, n) * (ImGui.getTextLineHeight() + 7f * s));
    }

    private void drawReady(float s) {
        if (cachedPreflight == null || cachedPreflight.items() == null || cachedPreflight.items().isEmpty()) {
            Ui.note("Nothing to check.");
            return;
        }
        Ui.scroll("##readyList", 0f, () -> {
            for (PresetWorldBridge.CheckItem item : cachedPreflight.items()) {
                int col = switch (item.severity()) {
                    case OK -> UiTheme.OK;
                    case WARN -> UiTheme.WARN;
                    case ERROR -> UiTheme.ERR;
                };
                float px = ImGui.getCursorScreenPosX(), py = ImGui.getCursorScreenPosY();
                ImGui.getWindowDrawList().addCircleFilled(px + 5f * s, py + ImGui.getTextLineHeight() / 2f, 4f * s, UiTheme.u32(col));
                ImGui.setCursorScreenPos(px + 18f * s, py);
                String text = item.label() + (item.detail() == null || item.detail().isBlank() ? "" : ": " + item.detail());
                UiTheme.textColored(item.severity() == PresetWorldBridge.CheckSeverity.OK ? UiTheme.DIM : col,
                        Widgets.fit(text, ImGui.getContentRegionAvailX()));
                Ui.tooltip(text);
            }
        });
    }

    /** True while this task is the script that runs. */
    private static boolean isRunning(JobPreset p) {
        return p != null && QueueMod.runner.running() && ("preset:" + p.id).equals(runningSource);
    }

    private static String runningSource = "";
    // ------------------------------------------------------------------ the list

    private void drawLeftRail(float s) {
        ImGui.setNextItemWidth(-1f);
        ImGui.inputTextWithHint("##preset_search", "Search quick tasks", searchBuf);
        filterChip("All", null);
        filterChip("Trade", JobPreset.Template.VILLAGER_TRADE);
        filterChip("Craft", JobPreset.Template.CRAFT);
        filterChip("Mine", JobPreset.Template.AREA_MINE);
        filterChip("Fill", JobPreset.Template.FILL_WATER);
        filterChip("Trees", JobPreset.Template.CLEAR_TREES);
        Ui.gap(4f);
        Ui.scroll("##preset_cards", 0f, () -> {
            List<JobPreset> pinned = new ArrayList<>(), local = new ArrayList<>(), shared = new ArrayList<>();
            for (JobPreset p : filteredPresets()) {
                if (Config.cfg.pinnedQuickTasks.contains(pinKey(p))) pinned.add(p);
                else if (p.isServerDrive()) shared.add(p);
                else local.add(p);
            }
            List<String> recent = Config.cfg.recentQuickTasks;
            local.sort(java.util.Comparator.comparingInt(p -> {
                int i = recent.indexOf(pinKey(p));
                return i < 0 ? Integer.MAX_VALUE : i;
            }));
            if (pinned.isEmpty() && local.isEmpty() && shared.isEmpty()) {
                Ui.empty("No quick task here", "Create one with \"New quick task\" at the top right.");
                return;
            }
            group("Pinned", pinned, s);
            group("Recent", local, s);
            group("Shared by the server", shared, s);
        });
    }

    private void filterChip(String label, JobPreset.Template tpl) {
        if (tpl != null) Ui.flow(label);
        if (Ui.chip(label + "##flt", templateFilter == tpl)) templateFilter = tpl;
    }

    private void group(String title, List<JobPreset> tasks, float s) {
        if (tasks.isEmpty()) return;
        UiTheme.textColored(UiTheme.DIM, title);
        for (JobPreset p : tasks) drawPresetCard(p, s);
        Ui.gap(4f);
    }

    private static String pinKey(JobPreset p) {
        return p.driveId + "/" + p.id;
    }

    private void drawPresetCard(JobPreset preset, float s) {
        ImGui.pushID(pinKey(preset));
        boolean running = isRunning(preset);
        String act = running ? "Stop" : "Run";
        float h = 54f * s, btnW = Ui.buttonW(act);
        Ui.Card c = Ui.card("##card", ImGui.getContentRegionAvailX(), h, isSamePreset(preset, workingCopy), btnW + 16f * s);
        if (c.clicked()) selectPreset(preset);
        float icon = 26f * s, ix = c.x() + 12f * s, iy = c.y() + (h - icon) / 2f;
        drawItemIconOrBox(c.dl(), preset.primaryIconItem(), ix, iy, icon);
        String title = preset.name == null || preset.name.isBlank() ? preset.id : preset.name;
        float tx = ix + icon + 12f * s, tw = c.x() + c.w() - btnW - 20f * s - tx;
        MubTheme.push(MubTheme.uiBold());
        c.dl().addText(tx, c.y() + 9f * s, UiTheme.u32(UiTheme.FG), Widgets.fit(title, tw));
        ImGui.popFont();
        UiTheme.push(UiTheme.small);
        c.dl().addText(tx, c.y() + 30f * s, UiTheme.u32(running ? UiTheme.ACCENT : UiTheme.DIM),
                Widgets.fit(running ? "Running" : presetSubtitle(preset), tw));
        ImGui.popFont();
        ImGui.setCursorScreenPos(c.x() + c.w() - btnW - 8f * s, c.y() + (h - ImGui.getFrameHeight()) / 2f);
        if (Ui.button(act, running ? Ui.DANGER : Ui.NORMAL)) {
            if (running) {
                ImGuiManager.triggerStop();
            } else {
                selectPreset(preset);
                runWorkingCopy();
            }
        }
        c.done(6f);
        ImGui.popID();
    }

    // ------------------------------------------------------------------ Right Detail Pane

    private void drawRightDetail(float s, boolean wide) {
        if (workingCopy == null) {
            Ui.empty("No quick task chosen", "A quick task is one small job: trade with villagers, craft, mine a spot.");
            if (Ui.button("New villager trade", Ui.PRIMARY)) createAndSelectPreset(JobPreset.Template.VILLAGER_TRADE);
            return;
        }
        workingCopy.ensureInitialized();
        drawActionHeader(s);
        Ui.gap(4f);
        if (wide && (activeTab == DetailTab.LOCATIONS || activeTab == DetailTab.SAFETY)) activeTab = DetailTab.JOB;
        tab("What it does", DetailTab.JOB);
        if (!wide) {
            tab("Containers and places", DetailTab.LOCATIONS);
            tab("Looking after itself", DetailTab.SAFETY);
        }
        tab("Script", DetailTab.SCRIPT);
        Ui.gap(4f);
        Ui.scroll("##preset_tab_body", 0f, () -> {
            switch (activeTab) {
                case JOB -> drawJobTab(s);
                case LOCATIONS -> {
                    copyFromAnother();
                    drawLocationsTab(s);
                    Ui.gap(8f);
                    Ui.heading(readyTitle());
                    drawReady(s);
                }
                case SAFETY -> drawSafetyTab(s);
                case SCRIPT -> drawScriptTab(s);
            }
        });
    }

    private void tab(String label, DetailTab t) {
        if (t != DetailTab.JOB) Ui.flow(label);
        if (Ui.chip(label + "##qtab", activeTab == t)) activeTab = t;
    }

    private void drawActionHeader(float s) {
        boolean running = isRunning(workingCopy);
        String act = running ? "Stop" : "Run";
        float w = ImGui.getContentRegionAvailX(), x0 = ImGui.getCursorPosX(), y0 = ImGui.getCursorPosY();
        float right = Ui.buttonW(act) + Ui.buttonW("Save") + Ui.buttonW("More") + 16f * s;
        ImGui.setNextItemWidth(Math.max(100f * s, Math.min(360f * s, w - right - 24f * s)));
        if (ImGui.inputText("##preset_name", nameBuf)) {
            workingCopy.name = nameBuf.get();
            markDirty();
        }
        Ui.tooltip("The task's name");
        ImGui.setCursorPos(x0 + w - right, y0);
        if (!dirty) ImGui.beginDisabled();
        if (Ui.button("Save##hdr_save", Ui.NORMAL)) saveWorkingCopy();
        if (!dirty) ImGui.endDisabled();
        Ui.sameLine();
        if (Ui.button("More##hdr_more", Ui.NORMAL)) ImGui.openPopup("##quick_more");
        moreMenu();
        Ui.sameLine();
        if (Ui.button(act + "##hdr_run", running ? Ui.DANGER : Ui.PRIMARY)) {
            if (running) ImGuiManager.triggerStop();
            else runWorkingCopy();
        }

        String kind = templateDisplayName(workingCopy.template) + ", "
                + (workingCopy.isServerDrive() ? "shared by the server" : "saved on this computer") + (dirty ? ", not saved yet" : "");
        UiTheme.textColored(dirty ? UiTheme.WARN : UiTheme.DIM, kind);
        if (running) {
            ProgressModel.Snapshot snap = ProgressModel.snapshot();
            int got = workingCopy.template == JobPreset.Template.VILLAGER_TRADE ? workingCopy.villager.stopAfterReceived : 0;
            String now = Widgets.runningStepText(snap);
            UiTheme.textColored(UiTheme.ACCENT, Widgets.fit(snap.overallPercent() + "%" + (got > 0 ? " of " + got : "")
                    + (now.isEmpty() ? "" : ", " + now), w));
            Widgets.bar(w, 5f * s, snap.overallPercent() / 100.0, UiTheme.ACCENT);
        }
    }

    private void moreMenu() {
        boolean askDelete = false;
        if (ImGui.beginPopup("##quick_more")) {
            boolean pinned = Config.cfg.pinnedQuickTasks.contains(pinKey(workingCopy));
            if (ImGui.menuItem(pinned ? "Unpin" : "Pin to the top")) {
                if (pinned) Config.cfg.pinnedQuickTasks.remove(pinKey(workingCopy));
                else Config.cfg.pinnedQuickTasks.add(pinKey(workingCopy));
                Config.save();
            }
            if (ImGui.menuItem("Duplicate")) duplicate();
            if (ImGui.menuItem("Edit as script")) openCompiledInEditor();
            if (workingCopy.isServerDrive()) {
                if (ImGui.menuItem("Copy to this computer")) {
                    syncBuffersToWorkingCopy();
                    JobPreset copied = JobPresetStore.copyServerToLocal(workingCopy);
                    if (copied != null) selectPreset(copied);
                    MubWidgets.ToastHost.push(copied != null ? "Copied to this computer" : "Could not copy the task",
                            copied != null ? SemanticColor.PLAYER : SemanticColor.DANGER);
                }
            } else if (JobPresetStore.isServerConnected()) {
                List<JobPresetStore.ServerFolderInfo> folders = JobPresetStore.serverFolders();
                if (folders.size() <= 1) {
                    if (ImGui.menuItem("Share on the server")) pushToServerFolder(folders.isEmpty() ? "" : folders.get(0).id());
                } else if (ImGui.beginMenu("Share on the server")) {
                    for (JobPresetStore.ServerFolderInfo f : folders) {
                        if (ImGui.menuItem(f.name() + "##push_" + f.id())) pushToServerFolder(f.id());
                    }
                    ImGui.endMenu();
                }
            }
            if (ImGui.menuItem("Reload from disk")) {
                JobPresetStore.reload();
                reselectAfterReload();
            }
            ImGui.separator();
            if (ImGui.menuItem("Delete...")) askDelete = true;
            ImGui.endPopup();
        }
        if (askDelete) ImGui.openPopup("##del_preset_confirm");
        if (ImGui.beginPopup("##del_preset_confirm")) {
            ImGui.textUnformatted("Delete \"" + (workingCopy != null ? workingCopy.name : "") + "\"?");
            if (Ui.button("Delete##confirm_del", Ui.DANGER)) {
                if (workingCopy != null && JobPresetStore.delete(workingCopy)) {
                    selectPreset(null);
                    JobPresetStore.reload();
                    ensureSelection();
                } else {
                    MubWidgets.ToastHost.push("Could not delete the task", SemanticColor.DANGER);
                }
                ImGui.closeCurrentPopup();
            }
            Ui.sameLine();
            if (Ui.button("Keep it##cancel_del", Ui.NORMAL)) ImGui.closeCurrentPopup();
            ImGui.endPopup();
        }
    }

    private void duplicate() {
        syncBuffersToWorkingCopy();
        String copyName = (workingCopy.name == null ? "Task" : workingCopy.name) + " copy";
        JobPreset dup = workingCopy.deepCopy(JobPresetStore.sanitizeId(copyName + "_" + (System.currentTimeMillis() % 10000)), copyName);
        JobPreset saved = JobPresetStore.saveLocal(dup);
        selectPreset(saved != null ? saved : dup);
    }

    /** "Copy from another task": its chests, places and survival settings. */
    private void copyFromAnother() {
        if (Ui.button("Copy from another task##hdr_copysetup", Ui.GHOST)) ImGui.openPopup("##copy_setup_popup");
        Ui.tooltip("Takes over the chests, beds, areas and survival settings of another quick task.");
        if (!ImGui.beginPopup("##copy_setup_popup")) return;
        boolean any = false;
        for (JobPreset other : JobPresetStore.listAll()) {
            if (isSamePreset(other, workingCopy)) continue;
            any = true;
            String name = other.name == null || other.name.isBlank() ? other.id : other.name;
            if (ImGui.menuItem(name + ", " + templateDisplayName(other.template) + "##cs_" + pinKey(other))) {
                workingCopy.copyLocationsAndSafetyFrom(other);
                syncWorkingCopyToBuffers();
                markDirty();
            }
        }
        if (!any) UiTheme.textColored(UiTheme.DIM, "There is no other quick task yet.");
        ImGui.endPopup();
    }

    // ------------------------------------------------------------------ Tab 1: JOB

    private void drawJobTab(float s) {
        Ui.heading("Notes");
        ImGui.setNextItemWidth(-1f);
        if (ImGui.inputTextWithHint("##preset_desc", "What this task is for (optional)", descBuf)) {
            workingCopy.description = descBuf.get();
            markDirty();
        }
        ImGui.dummy(1f, 4f * s);

        switch (workingCopy.template) {
            case VILLAGER_TRADE -> drawVillagerJobForm(s);
            case AREA_MINE -> drawAreaMineJobForm(s);
            case FILL_WATER -> drawFillWaterJobForm(s);
            case CLEAR_TREES -> drawClearTreesJobForm(s);
            case CRAFT -> drawCraftJobForm(s);
        }
    }

    private void drawVillagerJobForm(float s) {
        JobPreset.VillagerTradeConfig v = workingCopy.villager;
        Ui.heading("Trade", () -> {
            if (Ui.button("Read from villager##read_villager", Ui.NORMAL)) readFromVillager();
            Ui.tooltip("Shows the trades of the villager whose window you opened last,\nor the usual trades of the villager in front of you.");
        }, "trade");

        // Profession filter row
        List<String> profs = VillagerTradeCatalog.professions();
        if (Ui.chip("All##prof_all", professionFilter.isEmpty())) {
            professionFilter = "";
        }
        float maxRight = ImGui.getWindowPosX() + ImGui.getWindowContentRegionMaxX();
        for (String p : profs) {
            String disp = VillagerTradeCatalog.professionDisplayName(p);
            float bw = ImGui.calcTextSizeX(disp) + 20f * s;
            if (ImGui.getItemRectMaxX() + 4f * s + bw < maxRight) {
                ImGui.sameLine(0f, 4f * s);
            }
            boolean sel = p.equalsIgnoreCase(professionFilter);
            if (Ui.chip(disp + "##prof_" + p, sel)) {
                professionFilter = p;
            }
        }

        // Trade list
        List<VillagerTradeCatalog.TradeEntry> trades = new ArrayList<>();
        if (!seenTrades.isEmpty()) {
            String seen = "This villager" + (seenProfession.isEmpty() ? "" : " (" + seenProfession + ")");
            Ui.flow(seen);
            if (Ui.chip(seen + "##prof_seen", professionFilter.equals(SEEN))) professionFilter = SEEN;
        }
        if (professionFilter.equals(SEEN)) {
            trades.addAll(seenTrades);
        } else if (professionFilter.isEmpty()) {
            for (String p : profs) trades.addAll(VillagerTradeCatalog.tradesFor(p));
        } else {
            trades.addAll(VillagerTradeCatalog.tradesFor(professionFilter));
        }

        float pickerH = Math.max(150f * s, Math.min(320f * s, ImGui.getContentRegionAvailY() * 0.5f));
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##trade_picker", 0f, pickerH, true)) {
            ImDrawList dl = ImGui.getWindowDrawList();
            float availW = ImGui.getContentRegionAvailX();
            float rowH = 28f * s;
            float iconSz = 18f * s;
            for (int i = 0; i < trades.size(); i++) {
                VillagerTradeCatalog.TradeEntry te = trades.get(i);
                String teCostB = te.costB() == null ? "" : te.costB();
                boolean samePay = te.costA().equals(v.payItem) && teCostB.equals(v.payItemB);
                boolean chosen = te.id().equals(v.tradeId) || (samePay && v.allReceiveItems().contains(te.result()));
                float rx = ImGui.getCursorScreenPosX();
                float ry = ImGui.getCursorScreenPosY();

                if (chosen) {
                    dl.addRectFilled(rx, ry, rx + availW, ry + rowH, UiTheme.u32(UiTheme.SEL));
                    dl.addRect(rx, ry, rx + availW, ry + rowH, UiTheme.u32(UiTheme.ACCENT));
                }

                if (ImGui.invisibleButton("##tr_" + i + "_" + te.id(), availW, rowH)) {
                    if (ImGui.getIO().getKeyCtrl() && samePay) {
                        List<String> cur = new ArrayList<>(v.allReceiveItems());
                        if (cur.contains(te.result())) {
                            if (cur.size() > 1) {
                                cur.remove(te.result());
                                v.receiveItem = cur.get(0);
                                v.extraReceiveItems = new ArrayList<>(cur.subList(1, cur.size()));
                            }
                        } else {
                            if (!v.extraReceiveItems.contains(te.result()) && !te.result().equals(v.receiveItem)) {
                                v.extraReceiveItems.add(te.result());
                            }
                        }
                    } else {
                        v.tradeId = te.id();
                        v.profession = te.profession();
                        v.payItem = te.costA();
                        v.payItemB = teCostB;
                        v.receiveItem = te.result();
                        v.extraReceiveItems.clear();
                        if (!te.enchantable()) v.requiredEnchant = "";
                    }
                    syncWorkingCopyToBuffers();
                    markDirty();
                }
                if (ImGui.isItemHovered() && !chosen) {
                    dl.addRectFilled(rx, ry, rx + availW, ry + rowH, UiTheme.u32(UiTheme.SURFACE, 0.7f));
                }

                float cx = rx + 6f * s;
                float iy = ry + (rowH - iconSz) * 0.5f;
                drawItemIconOrBox(dl, te.costA(), cx, iy, iconSz);
                cx += iconSz + 4f * s;

                if (te.costB() != null && !te.costB().isBlank()) {
                    dl.addText(cx, ry + 6f * s, UiTheme.u32(UiTheme.DIM), "+");
                    cx += 11f * s;
                    drawItemIconOrBox(dl, te.costB(), cx, iy, iconSz);
                    cx += iconSz + 4f * s;
                }

                dl.addText(cx, ry + 6f * s, UiTheme.u32(UiTheme.ACCENT), "->");
                cx += 20f * s;
                drawItemIconOrBox(dl, te.result(), cx, iy, iconSz);
                cx += iconSz + 8f * s;

                String tierTxt = "T" + te.tier();
                float tierW = 28f * s;
                float lblMaxW = Math.max(40f * s, availW - (cx - rx) - tierW - 10f * s);
                String profTag = professionFilter.isEmpty() ? (VillagerTradeCatalog.professionDisplayName(te.profession()) + ": ") : "";
                dl.addText(cx, ry + 6f * s, UiTheme.u32(chosen ? UiTheme.FG : UiTheme.DIM), Widgets.fit(profTag + te.label(), lblMaxW));

                // Tier badge
                float tx = rx + availW - tierW - 4f * s;
                float ty = ry + 5f * s;
                int tCol = te.tier() >= 4 ? UiTheme.META : (te.tier() >= 2 ? UiTheme.PLAYER : UiTheme.GUTTER);
                dl.addRectFilled(tx, ty, tx + tierW, ty + 18f * s, UiTheme.u32(tCol, 0.16f));
                dl.addRect(tx, ty, tx + tierW, ty + 18f * s, UiTheme.u32(tCol, 0.7f));
                MubTheme.push(MubTheme.monoS());
                ImVec2 tsz = ImGui.calcTextSize(tierTxt);
                dl.addText(tx + (tierW - tsz.x) * 0.5f, ty + (18f * s - tsz.y) * 0.5f, UiTheme.u32(tCol), tierTxt);
                ImGui.popFont();
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
        UiTheme.textColored(UiTheme.DIM, "Click: select trade  |  Ctrl+Click (same pay): toggle multiple receive items");

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Items and enchantment");

        drawItemInputRow("Pay Item A", "##payA", payItemBuf, val -> v.payItem = val, s);
        drawItemInputRow("Pay Item B", "##payB", payItemBBuf, val -> v.payItemB = val, s);
        drawItemInputRow("Receive Item", "##recv", receiveItemBuf, val -> v.receiveItem = val, s);
        List<String> activeRecv = v.allReceiveItems();
        if (activeRecv.size() > 1) {
            UiTheme.textColored(UiTheme.ACCENT, "Multi-trade (" + activeRecv.size() + "): " + String.join(", ", activeRecv));
            if (!v.extraReceiveItems.isEmpty()) {
                ImGui.sameLine(0f, 8f * s);
                if (Ui.button("Clear extras##clr_recv", Ui.NORMAL)) {
                    v.extraReceiveItems.clear();
                    markDirty();
                }
            }
        }

        VillagerTradeCatalog.TradeEntry curEntry = VillagerTradeCatalog.byId(v.tradeId);
        boolean showEnchant = (curEntry != null && curEntry.enchantable())
                || (v.requiredEnchant != null && !v.requiredEnchant.isBlank())
                || "enchanted_book".equalsIgnoreCase(v.receiveItem);
        if (showEnchant) {
            ImGui.textUnformatted("Enchantment");
            ImGui.sameLine(130f * s);
            ImGui.setNextItemWidth(170f * s);
            String curEnch = v.requiredEnchant == null || v.requiredEnchant.isBlank() ? "(any)" : v.requiredEnchant;
            if (ImGui.beginCombo("##ench_combo", curEnch)) {
                if (ImGui.selectable("(any)", v.requiredEnchant == null || v.requiredEnchant.isBlank())) {
                    v.requiredEnchant = "";
                    enchantBuf.set("");
                    markDirty();
                }
                for (String e : VillagerTradeCatalog.commonEnchantments()) {
                    if (ImGui.selectable(e, e.equalsIgnoreCase(v.requiredEnchant))) {
                        v.requiredEnchant = e;
                        enchantBuf.set(e);
                        markDirty();
                    }
                }
                ImGui.endCombo();
            }
            ImGui.sameLine(0f, 6f * s);
            ImGui.setNextItemWidth(170f * s);
            if (ImGui.inputTextWithHint("##ench_text", "e.g. mending", enchantBuf)) {
                v.requiredEnchant = enchantBuf.get().trim();
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Amounts");

        if (Ui.check("Repeat until stopped" + "##repeat_forever", v.repeatForever)) {
            v.repeatForever = !v.repeatForever;
            markDirty();
        }
        if (v.repeatForever) {
            UiTheme.textColored(UiTheme.DIM, "Out of pay items or all sold out: waits for a refill / restock instead of stopping.");
        }

        String payBlock = VillagerTradeCatalog.storageBlockOf(v.payItem);
        if (Ui.check("Unpack pay item from storage block"
                + (payBlock != null ? " (" + payBlock + ")" : "") + "##unpack_pay", v.unpackPayFromBlock)) {
            v.unpackPayFromBlock = !v.unpackPayFromBlock;
            markDirty();
        }
        if (v.unpackPayFromBlock) {
            // Own row: next to the toggle the field was squeezed to ~1 digit and ran off narrow windows.
            ImGui.textUnformatted("Fetch more below");
            ImGui.sameLine(150f * s);
            ImGui.setNextItemWidth(120f * s);
            if (ImGui.inputInt("##low_pay", lowPayInt)) {
                lowPayInt.set(Math.max(1, lowPayInt.get()));
                v.lowPayThreshold = lowPayInt.get();
                markDirty();
            }
        }

        ImGui.textUnformatted("Minimum price");
        ImGui.sameLine(150f * s);
        ImGui.setNextItemWidth(120f * s);
        if (ImGui.inputInt("##min_pay", minPayInt)) {
            minPayInt.set(Math.max(1, minPayInt.get()));
            v.minPayPerTrade = minPayInt.get();
            markDirty();
        }

        ImGui.textUnformatted("Stop after");
        ImGui.sameLine(150f * s);
        ImGui.setNextItemWidth(120f * s);
        if (v.repeatForever) ImGui.beginDisabled();
        if (ImGui.inputInt("##stop_after_recv", stopAfterReceivedInt)) {
            stopAfterReceivedInt.set(Math.max(0, stopAfterReceivedInt.get()));
            v.stopAfterReceived = stopAfterReceivedInt.get();
            markDirty();
        }
        if (v.repeatForever) ImGui.endDisabled();
        ImGui.sameLine(0f, 8f * s);
        UiTheme.textColored(UiTheme.DIM, v.repeatForever ? "(ignored: repeating infinitely)" : "(0 = until chests empty)");

        String resBlock = VillagerTradeCatalog.storageBlockOf(v.receiveItem);
        if (Ui.check("Compact result into storage block"
                + (resBlock != null ? " (" + resBlock + ")" : "") + "##compact_res", v.compactResult)) {
            v.compactResult = !v.compactResult;
            markDirty();
        }
        if (Ui.check("Wait for sold-out trades" + "##wait_soldout", v.waitOnSoldOut)) {
            v.waitOnSoldOut = !v.waitOnSoldOut;
            markDirty();
        }
    }

    private void drawAreaMineJobForm(float s) {
        JobPreset.AreaMineConfig m = workingCopy.areaMine;
        Ui.heading("Area mining options");

        ImGui.textUnformatted("Layers per pass");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(90f * s);
        if (ImGui.inputInt("##mine_layers", layersPerPassInt)) {
            layersPerPassInt.set(Math.max(1, Math.min(32, layersPerPassInt.get())));
            m.layersPerPass = layersPerPassInt.get();
            markDirty();
        }

        ImGui.textUnformatted("Horizontal inset");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(90f * s);
        if (ImGui.inputInt("##mine_inset", insetHorizInt)) {
            insetHorizInt.set(Math.max(0, Math.min(16, insetHorizInt.get())));
            m.insetHorizontal = insetHorizInt.get();
            markDirty();
        }

        ImGui.dummy(1f, 4f * s);
        if (Ui.check("Collect scaffold" + "##mine_scaf", m.collectScaffold)) {
            m.collectScaffold = !m.collectScaffold;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (Ui.check("Pickup drops" + "##mine_drops", m.pickupDrops)) {
            m.pickupDrops = !m.pickupDrops;
            markDirty();
        }
        if (Ui.check("Dump on full inventory" + "##mine_dump", m.dumpOnFull)) {
            m.dumpOnFull = !m.dumpOnFull;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (Ui.check("Restock tools" + "##mine_tools", m.restockTools)) {
            m.restockTools = !m.restockTools;
            markDirty();
        }
    }

    private void drawFillWaterJobForm(float s) {
        JobPreset.FillWaterConfig f = workingCopy.fillWater;
        Ui.heading("Fill water options");

        drawItemInputRow("Fill Block", "##fill_blk", fillBlockBuf, val -> f.fillBlock = val, s);
        ImGui.textUnformatted("Quick pick:");
        for (String blk : new String[]{"sand", "gravel", "dirt", "cobblestone"}) {
            ImGui.sameLine(0f, 4f * s);
            if (Ui.chip(blk + "##qfill_" + blk, blk.equalsIgnoreCase(f.fillBlock))) {
                f.fillBlock = blk;
                fillBlockBuf.set(blk);
                markDirty();
            }
        }

        ImGui.textUnformatted("Expand horizontal");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(90f * s);
        if (ImGui.inputInt("##fill_expand", expandHorizInt)) {
            expandHorizInt.set(Math.max(0, Math.min(32, expandHorizInt.get())));
            f.expandHorizontal = expandHorizInt.get();
            markDirty();
        }

        ImGui.dummy(1f, 4f * s);
        if (Ui.check("Put leftover blocks back in material chest" + "##fill_leftover", f.putLeftoverBack)) {
            f.putLeftoverBack = !f.putLeftoverBack;
            markDirty();
        }
    }

    private void drawClearTreesJobForm(float s) {
        JobPreset.ClearTreesConfig c = workingCopy.clearTrees;
        Ui.heading("Clear trees options");

        drawItemInputRow("Scaffold Block", "##tree_scaf", scaffoldBlockBuf, val -> c.scaffoldBlock = val, s);
        ImGui.textUnformatted("Quick pick:");
        for (String blk : new String[]{"dirt", "cobblestone", "netherrack", "oak_planks"}) {
            ImGui.sameLine(0f, 4f * s);
            if (Ui.chip(blk + "##qtree_" + blk, blk.equalsIgnoreCase(c.scaffoldBlock))) {
                c.scaffoldBlock = blk;
                scaffoldBlockBuf.set(blk);
                markDirty();
            }
        }
    }

    // ------------------------------------------------------------------ Crafting: chain graph

    private String craftNodeMenu = null;          // the node whose menu is open
    private String craftAmountsKey = null;        // what the cached amounts were planned for
    private java.util.Map<String, Integer> craftAmounts = java.util.Map.of();
    private String craftAmountsNote = "";
    private String craftUsesFor = null;
    private List<String[]> craftUses = List.of();   // {output, label} of recipes that use craftUsesFor

    private static String fullId(String id) {
        String t = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        return t.isEmpty() || t.contains(":") ? t : "minecraft:" + t;
    }

    private static String bareId(String id) {
        if (id == null) return "";
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    private java.util.Set<String> craftChainFull(JobPreset.CraftConfig c) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String id : c.chain) if (id != null && !id.isBlank()) out.add(fullId(id));
        if (c.target != null && !c.target.isBlank()) out.add(fullId(c.target));
        return out;
    }

    private void setCraftChain(JobPreset.CraftConfig c, java.util.Collection<String> full) {
        c.chain = new ArrayList<>();
        for (String id : full) c.chain.add(bareId(id));
        markDirty();
    }

    private void setCraftTarget(JobPreset.CraftConfig c, String target) {
        String t = bareId(fullId(target));
        if (t.equals(c.target)) return;
        c.target = t;
        if (!c.chain.contains(t)) c.chain = new ArrayList<>(List.of(t));
        craftTargetBuf.set(t);
        markDirty();
    }

    private void drawCraftJobForm(float s) {
        JobPreset.CraftConfig c = workingCopy.craft;
        java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes = dev.westside.recipe.Recipes.byOutput();

        Ui.heading("What to make");
        drawItemInputRow("Target", "##craft_target", craftTargetBuf, val -> {
            String t = bareId(fullId(val));
            c.target = t;
            if (!t.isEmpty() && !c.chain.contains(t)) c.chain = new ArrayList<>(List.of(t));
        }, s);
        ImGui.textUnformatted("Quick pick:");
        for (String q : new String[]{"piston", "sticky_piston", "dispenser", "observer", "hopper", "torch"}) {
            ImGui.sameLine(0f, 4f * s);
            if (Ui.chip(q + "##qcraft_" + q, q.equals(c.target))) {
                setCraftTarget(c, q);
            }
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Crafting chain");
        UiTheme.textColored(UiTheme.DIM, "Top: what is fetched. Bottom: the target. Click a node to expand, swap or remove it.");
        drawCraftGraph(c, recipes, s);

        // add an item by hand
        ImGui.setNextItemWidth(200f * s);
        ImGui.inputTextWithHint("##craft_add", "item id, e.g. iron_block", craftAddBuf);
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("+ Add##craft_add_btn", Ui.NORMAL)) {
            String id = bareId(fullId(craftAddBuf.get()));
            if (!id.isEmpty() && !c.chain.contains(id)) {
                c.chain.add(id);
                markDirty();
            }
            craftAddBuf.set("");
        }
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Auto##craft_auto", Ui.NORMAL)) {
            // expand every crafted-capable node once with its first recipe, a few levels deep
            java.util.Set<String> chain = craftChainFull(c);
            String t = fullId(c.target);
            if (recipes.containsKey(t) && !dev.westside.plan.Chain.crafted(recipes, chain, t).contains(t)) {
                chain.addAll(dev.westside.plan.Chain.expand(recipes.get(t).get(0), chain, dev.westside.plan.Chain::preferred));
                setCraftChain(c, chain);
            }
        }
        if (ImGui.isItemHovered()) ImGui.setTooltip("Fill in what the target is made of (one level).");
        ImGui.sameLine(0f, 4f * s);
        if (Ui.button("Reset##craft_reset", Ui.DANGER)) {
            c.chain = new ArrayList<>(List.of(c.target));
            markDirty();
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Goal");
        for (JobPreset.CraftConfig.Goal g : JobPreset.CraftConfig.Goal.values()) {
            if (Ui.chip(g.label + "##craft_goal_" + g.name(), c.goal == g)) {
                c.goal = g;
                markDirty();
            }
            ImGui.sameLine(0f, 4f * s);
        }
        ImGui.newLine();
        UiTheme.textColored(UiTheme.DIM, c.goal.help);
        if (c.goal != JobPreset.CraftConfig.Goal.FILL) {
            ImGui.textUnformatted(c.goal == JobPreset.CraftConfig.Goal.KEEP ? "Keep in stock" : "Make");
            ImGui.sameLine(160f * s);
            ImGui.setNextItemWidth(110f * s);
            if (ImGui.inputInt("##craft_goal_n", craftGoalInt, 64, 576)) {
                craftGoalInt.set(Math.max(1, craftGoalInt.get()));
                c.goalCount = craftGoalInt.get();
                markDirty();
            }
            for (int q : new int[]{64, 576, 1000, 5000}) {
                ImGui.sameLine(0f, 4f * s);
                if (Ui.chip(q + "##craft_q" + q, c.goalCount == q)) {
                    c.goalCount = q;
                    craftGoalInt.set(q);
                    markDirty();
                }
            }
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Options");
        ImGui.textUnformatted("Batch cap");
        ImGui.sameLine(160f * s);
        ImGui.setNextItemWidth(110f * s);
        if (ImGui.inputInt("##craft_batch", craftBatchInt, 16, 64)) {
            craftBatchInt.set(Math.max(0, craftBatchInt.get()));
            c.batchCap = craftBatchInt.get();
            markDirty();
        }
        ImGui.sameLine(0f, 6f * s);
        UiTheme.textColored(UiTheme.DIM, c.batchCap == 0 ? "0 = as much as fits" : "most per round, stores after each");

        if (Ui.check("Out of ingredients: wait for the supply chests instead of stopping" + "##craft_wait", c.waitForSupply)) {
            c.waitForSupply = !c.waitForSupply;
            markDirty();
        }
        if (c.waitForSupply || c.goal == JobPreset.CraftConfig.Goal.KEEP) {
            ImGui.textUnformatted("Check every (min)");
            ImGui.sameLine(160f * s);
            ImGui.setNextItemWidth(110f * s);
            if (ImGui.inputInt("##craft_waitmin", craftWaitInt)) {
                craftWaitInt.set(Math.max(1, Math.min(60, craftWaitInt.get())));
                c.waitMinutes = craftWaitInt.get();
                markDirty();
            }
        }
        if (Ui.check("Use what the bot picks up while the job runs" + "##craft_pickups", c.ownPickups)) {
            c.ownPickups = !c.ownPickups;
            markDirty();
        }
        UiTheme.textColored(UiTheme.GUTTER, "Items the bot had before the job are never used; fetched and crafted ones always are.");
    }

    /** Raw needs and crafts for the goal, planned as if the supply had everything (cached per chain and goal). */
    private void refreshCraftAmounts(JobPreset.CraftConfig c, java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes,
                                     java.util.Set<String> chain) {
        int n = c.goal == JobPreset.CraftConfig.Goal.FILL ? 1 : Math.max(1, c.goalCount);
        String key = chain + "|" + c.target + "|" + n + "|" + recipes.size();
        if (key.equals(craftAmountsKey)) return;
        craftAmountsKey = key;
        craftAmounts = java.util.Map.of();
        craftAmountsNote = "";
        String t = fullId(c.target);
        java.util.Set<String> crafted = dev.westside.plan.Chain.crafted(recipes, chain, t);
        if (!crafted.contains(t)) return;
        try {
            java.util.Map<String, Integer> supply = new java.util.HashMap<>();
            for (String id : chain) if (!crafted.contains(id)) supply.put(id, 1 << 28);
            var pl = new dev.westside.plan.CraftPlanner(dev.westside.plan.Chain.restrict(recipes, chain, t), id -> {
                var it = dev.westside.recipe.Recipes.item(id);
                return it == null ? 64 : new net.minecraft.world.item.ItemStack(it).getMaxStackSize();
            }, java.util.Set.of());
            var plan = pl.plan(t, n, java.util.Map.of(), supply);
            java.util.Map<String, Integer> m = new java.util.HashMap<>(plan.fetch());
            for (var st : plan.steps()) m.merge(st.recipe().output(), st.made(), Integer::sum);
            craftAmounts = m;
            if (!plan.missing().isEmpty()) craftAmountsNote = "Cannot be made from this chain: " + dev.westside.Westside.describe(plan.missing());
        } catch (Exception e) {
            craftAmountsNote = "Could not plan: " + e.getMessage();
        }
    }

    private void drawCraftGraph(JobPreset.CraftConfig c, java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes, float s) {
        java.util.Set<String> chain = craftChainFull(c);
        String target = fullId(c.target);
        if (chain.isEmpty()) {
            UiTheme.textColored(UiTheme.WARN, "Pick a target first.");
            return;
        }
        refreshCraftAmounts(c, recipes, chain);
        java.util.Set<String> crafted = dev.westside.plan.Chain.crafted(recipes, chain, target);
        List<List<String>> rows = dev.westside.plan.Chain.rows(recipes, chain, target);
        List<dev.westside.plan.Chain.Edge> edges = dev.westside.plan.Chain.edges(recipes, chain, target);

        float fs = ImGui.getFontSize();
        float nodeH = fs * 2f + 12f * s;
        float vgap = 30f * s;
        float hgap = 12f * s;
        float pad = 10f * s;
        float graphH = pad * 2f + rows.size() * nodeH + Math.max(0, rows.size() - 1) * vgap + ImGui.getStyle().getWindowPaddingY() * 2f;

        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##craft_graph", 0f, graphH, true, ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse)) {
            ImDrawList dl = ImGui.getWindowDrawList();
            float ox = ImGui.getCursorScreenPosX();
            float oy = ImGui.getCursorScreenPosY();
            float availW = ImGui.getContentRegionAvailX();

            java.util.Map<String, float[]> box = new java.util.HashMap<>();   // id -> x0, y0, x1, y1
            for (int r = 0; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                float nodeW = Math.min(150f * s, (availW - hgap * (row.size() - 1) - pad * 2f) / row.size());
                float rowW = nodeW * row.size() + hgap * (row.size() - 1);
                float x = ox + Math.max(pad, (availW - rowW) / 2f);
                float y = oy + pad + r * (nodeH + vgap);
                for (String id : row) {
                    box.put(id, new float[]{x, y, x + nodeW, y + nodeH});
                    x += nodeW + hgap;
                }
            }

            // arrows first, under the nodes: down from the source, across, down into the product
            int arrowCol = UiTheme.u32(UiTheme.DIM, 0.85f);
            for (dev.westside.plan.Chain.Edge e : edges) {
                float[] a = box.get(e.from()), b = box.get(e.to());
                if (a == null || b == null) continue;
                float sx = (a[0] + a[2]) / 2f, sy = a[3];
                float tx = (b[0] + b[2]) / 2f, ty = b[1];
                if (ty <= sy) {   // same or higher row (a loop): a short side hook
                    dl.addLine(a[2], (a[1] + a[3]) / 2f, b[0], (b[1] + b[3]) / 2f, arrowCol, 1.5f * s);
                    continue;
                }
                float midY = ty - vgap / 2f;
                dl.addLine(sx, sy, sx, midY, arrowCol, 1.5f * s);
                dl.addLine(sx, midY, tx, midY, arrowCol, 1.5f * s);
                dl.addLine(tx, midY, tx, ty - 5f * s, arrowCol, 1.5f * s);
                dl.addTriangleFilled(tx - 4f * s, ty - 6f * s, tx + 4f * s, ty - 6f * s, tx, ty, arrowCol);
            }

            for (var en : box.entrySet()) {
                String id = en.getKey();
                float[] b = en.getValue();
                boolean isTarget = id.equals(target);
                boolean isCrafted = crafted.contains(id);
                int border = isTarget ? UiTheme.PLAYER : isCrafted ? UiTheme.ACCENT : UiTheme.LINE2;
                ImGui.setCursorScreenPos(b[0], b[1]);
                ImGui.invisibleButton("##node_" + id, b[2] - b[0], b[3] - b[1]);
                boolean hover = ImGui.isItemHovered();
                if (ImGui.isItemClicked()) {
                    craftNodeMenu = id;
                    ImGui.openPopup("##craft_node_menu");
                }
                if (hover) ImGui.setTooltip(isTarget ? "The target" : isCrafted ? "Crafted in the chain" : "Fetched from the supply chests");
                dl.addRectFilled(b[0], b[1], b[2], b[3], UiTheme.u32(hover ? UiTheme.SEL : UiTheme.SURFACE), 4f * s);
                dl.addRect(b[0], b[1], b[2], b[3], UiTheme.u32(border), 4f * s, 0, isTarget ? 2.2f * s : 1.3f * s);
                float isz = fs + 6f * s;
                drawItemIconOrBox(dl, bareId(id), b[0] + 5f * s, (b[1] + b[3] - isz) / 2f, isz);
                float tx = b[0] + 10f * s + isz;
                String name = clip(prettyItem(id), b[2] - tx - 4f * s);
                dl.addText(tx, b[1] + 5f * s, UiTheme.u32(UiTheme.FG), name);
                Integer amt = craftAmounts.get(id);
                String sub = (isCrafted ? "craft" : "fetch") + (amt != null && c.goal != JobPreset.CraftConfig.Goal.FILL ? " " + String.format(Locale.ROOT, "%,d", amt) : "");
                dl.addText(tx, b[1] + 7f * s + fs, UiTheme.u32(isCrafted ? UiTheme.ACCENT : UiTheme.DIM), clip(sub, b[2] - tx - 4f * s));
            }

            if (ImGui.beginPopup("##craft_node_menu")) {
                if (craftNodeMenu != null && chain.contains(craftNodeMenu)) drawCraftNodeMenu(c, recipes, chain, craftNodeMenu, s);
                ImGui.endPopup();
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
        if (!crafted.contains(target)) {
            UiTheme.textColored(UiTheme.WARN, "Nothing makes " + prettyItem(target) + " yet: click it and pick what it is made from.");
        } else if (!craftAmountsNote.isEmpty()) {
            UiTheme.textColored(UiTheme.WARN, craftAmountsNote);
        }
    }

    private void drawCraftNodeMenu(JobPreset.CraftConfig c, java.util.Map<String, List<dev.westside.recipe.Recipe>> recipes,
                                   java.util.Set<String> chain, String id, float s) {
        String target = fullId(c.target);
        java.util.Set<String> crafted = dev.westside.plan.Chain.crafted(recipes, chain, target);
        Ui.heading(prettyItem(id).toUpperCase(Locale.ROOT));

        // made from: one entry per distinct way to make it
        List<dev.westside.recipe.Recipe> rs = recipes.getOrDefault(id, List.of());
        if (!rs.isEmpty()) {
            UiTheme.textColored(UiTheme.DIM, "Made from");
            java.util.Set<String> seen = new java.util.HashSet<>();
            int shown = 0;
            for (dev.westside.recipe.Recipe r : rs) {
                List<String> add = dev.westside.plan.Chain.expand(r, chain, dev.westside.plan.Chain::preferred);
                add.remove(id);
                if (add.isEmpty()) continue;
                String label = String.join(" + ", add.stream().map(QuickTasks::prettyItem).toList());
                if (!seen.add(label) || shown >= 12) continue;
                shown++;
                boolean inUse = chain.containsAll(add);
                if (ImGui.selectable((inUse ? "[x] " : "      ") + label + "##mk_" + shown)) {
                    java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                    if (inUse) next.removeAll(add);
                    else next.addAll(add);
                    next = dev.westside.plan.Chain.prune(recipes, next, target);
                    setCraftChain(c, next);
                    ImGui.closeCurrentPopup();
                }
            }
        } else {
            UiTheme.textColored(UiTheme.DIM, "No recipe: always fetched.");
        }

        // stand-ins: spruce planks for oak planks
        List<String> alts = dev.westside.plan.Chain.alternatives(recipes, chain, target, id);
        if (!alts.isEmpty() && !id.equals(target)) {
            ImGui.separator();
            UiTheme.textColored(UiTheme.DIM, "Use instead");
            int n = 0;
            for (String alt : alts) {
                if (n++ >= 16) break;
                if (ImGui.selectable(prettyItem(alt) + "##alt_" + alt)) {
                    List<String> next = new ArrayList<>();
                    for (String x : chain) next.add(x.equals(id) ? alt : x);
                    setCraftChain(c, dev.westside.plan.Chain.prune(recipes, new java.util.LinkedHashSet<>(next), target));
                    ImGui.closeCurrentPopup();
                }
            }
        }

        // going further down: what the target can be crafted into (pistons -> sticky pistons)
        if (id.equals(target)) {
            if (!id.equals(craftUsesFor)) {
                craftUsesFor = id;
                List<String[]> uses = new ArrayList<>();
                java.util.Set<String> seenOut = new java.util.HashSet<>();
                for (var e : recipes.entrySet()) {
                    for (dev.westside.recipe.Recipe r : e.getValue()) {
                        boolean uses1 = false;
                        for (java.util.Set<String> cell : r.ingredients().keySet()) if (cell.contains(id)) uses1 = true;
                        if (uses1 && seenOut.add(e.getKey())) uses.add(new String[]{e.getKey(), prettyItem(e.getKey())});
                    }
                }
                uses.sort(java.util.Comparator.comparing(a -> a[1]));
                craftUses = uses;
            }
            if (!craftUses.isEmpty()) {
                ImGui.separator();
                UiTheme.textColored(UiTheme.DIM, "Craft further into");
                if (ImGui.beginChild("##craft_uses", 240f * s, Math.min(craftUses.size(), 8) * (ImGui.getFontSize() + 6f * s) + 4f * s, false)) {
                    for (String[] u : craftUses) {
                        if (ImGui.selectable(u[1] + "##use_" + u[0])) {
                            java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                            next.add(u[0]);
                            for (dev.westside.recipe.Recipe r : recipes.getOrDefault(u[0], List.of())) {
                                boolean uses1 = false;
                                for (java.util.Set<String> cell : r.ingredients().keySet()) if (cell.contains(id)) uses1 = true;
                                if (!uses1) continue;
                                next.addAll(dev.westside.plan.Chain.expand(r, next, dev.westside.plan.Chain::preferred));
                                break;
                            }
                            c.target = bareId(u[0]);
                            craftTargetBuf.set(c.target);
                            setCraftChain(c, next);
                            ImGui.closeCurrentPopup();
                        }
                    }
                }
                ImGui.endChild();
            }
        }

        ImGui.separator();
        if (!id.equals(target)) {
            if (crafted.contains(id) && ImGui.selectable("Fetch it, do not craft it##node_fetch")) {
                java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                List<dev.westside.plan.Chain.Edge> edges = dev.westside.plan.Chain.edges(recipes, chain, target);
                for (dev.westside.plan.Chain.Edge e : edges) {
                    if (!e.to().equals(id)) continue;
                    boolean elsewhere = false;
                    for (dev.westside.plan.Chain.Edge o : edges) if (o.from().equals(e.from()) && !o.to().equals(id)) elsewhere = true;
                    if (!elsewhere) next.remove(e.from());
                }
                setCraftChain(c, dev.westside.plan.Chain.prune(recipes, next, target));
                ImGui.closeCurrentPopup();
            }
            if (ImGui.selectable("Make this the target##node_target")) {
                c.target = bareId(id);
                craftTargetBuf.set(c.target);
                setCraftChain(c, dev.westside.plan.Chain.prune(recipes, chain, id));
                ImGui.closeCurrentPopup();
            }
            if (ImGui.selectable("Remove##node_remove")) {
                java.util.Set<String> next = new java.util.LinkedHashSet<>(chain);
                next.remove(id);
                setCraftChain(c, dev.westside.plan.Chain.prune(recipes, next, target));
                ImGui.closeCurrentPopup();
            }
        }
    }

    /** {@code text} cut with ".." to fit {@code w} pixels. */
    private static String clip(String text, float w) {
        if (ImGui.calcTextSizeX(text) <= w) return text;
        String t = text;
        while (t.length() > 1 && ImGui.calcTextSizeX(t + "..") > w) t = t.substring(0, t.length() - 1);
        return t + "..";
    }

    // ------------------------------------------------------------------ Tab 2: LOCATIONS

    private void drawLocationsTab(float s) {
        switch (workingCopy.template) {
            case VILLAGER_TRADE -> {
                JobPreset.VillagerTradeConfig v = workingCopy.villager;
                Ui.heading("Trading hall & workstations");
                drawAreaRow("v_hall", "Villagers (trading hall)", v.tradeHall, s);
                drawPosRow("v_craft", "Crafting table", v.craftingTable, s);

                ImGui.dummy(1f, 6f * s);
                Ui.heading("Chest areas");
                drawAreaRow("v_src", "Input chests: " + prettyItem(v.payItem), v.sourceChests, s);

                if ((v.payItemB != null && !v.payItemB.isBlank()) || v.secondarySourceChests.isSet()) {
                    drawAreaRow("v_src2", "Input chests: " + prettyItem(v.payItemB), v.secondarySourceChests, s);
                }

                drawAreaRow("v_ret", "Output chests: " + prettyItem(v.receiveItem), v.returnChests, s);
            }
            case AREA_MINE -> {
                JobPreset.AreaMineConfig m = workingCopy.areaMine;
                Ui.heading("Mining area & chests");
                drawAreaRow("m_area", "Work area", m.workArea, s);
                drawPosRow("m_dump", "Chest for what is dug", m.dumpChest, s);
                drawPosRow("m_tool", "Tool chest", m.toolChest, s);
                drawPosRow("m_ret", "Chest for worn tools", m.returnChest, s);
            }
            case FILL_WATER -> {
                JobPreset.FillWaterConfig f = workingCopy.fillWater;
                Ui.heading("Water fill area & chest");
                drawAreaRow("f_area", "Work area", f.workArea, s);
                drawPosRow("f_mat", "Chest with fill blocks", f.materialChest, s);
            }
            case CLEAR_TREES -> {
                JobPreset.ClearTreesConfig c = workingCopy.clearTrees;
                Ui.heading("Tree clearing area & chest");
                drawAreaRow("c_area", "Work area", c.workArea, s);
                drawPosRow("c_wood", "Chest for wood", c.woodChest, s);
            }
            case CRAFT -> {
                JobPreset.CraftConfig c = workingCopy.craft;
                Ui.heading("Crafting table & chests");
                drawPosRow("cr_table", "Crafting table", c.craftingTable, s);
                drawAreaRow("cr_supply", "Input chests", c.supplyChests, s);
                drawAreaRow("cr_out", "Output chests: " + prettyItem(c.target), c.outputChests, s);
            }
        }
    }

    private void drawAreaRow(String id, String title, JobPreset.AreaRef ref, float s) {
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##arow_" + id, 0f, (ImGui.getTextLineHeight() + ImGui.getFrameHeight() + 28f * s), true)) {
            UiTheme.textColored(ref.isSet() ? UiTheme.OK : UiTheme.WARN, title);
            ImGui.sameLine(0f, 10f * s);
            UiTheme.textColored(UiTheme.DIM, Widgets.fit(ref.summary(), ImGui.getContentRegionAvailX()));

            if (Ui.button("Pick##aim_" + id, Ui.NORMAL)) {
                PresetWorldBridge.startAimArea(title, picked -> {
                    if (picked != null && picked.isSet()) {
                        ref.setBoxes(picked.boxes, picked.label);
                        markDirty();
                    }
                });
            }
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Selection##sel_" + id, Ui.NORMAL)) {
                JobPreset.AreaRef sel = PresetWorldBridge.fetchCurrentSelectionArea();
                if (sel != null && sel.isSet()) {
                    ref.setBoxes(sel.boxes, sel.label);
                    markDirty();
                    MubWidgets.ToastHost.push("Captured the selection into " + title, SemanticColor.MR);
                } else {
                    MubWidgets.ToastHost.push("Nothing is selected", SemanticColor.WARN);
                }
            }
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Saved##sav_" + id, Ui.NORMAL)) {
                ImGui.openPopup("##sav_area_" + id);
            }
            if (ImGui.beginPopup("##sav_area_" + id)) {
                List<PresetWorldBridge.SavedAreaChoice> choices = PresetWorldBridge.listSavedAreas();
                if (choices.isEmpty()) {
                    UiTheme.textColored(UiTheme.DIM, "No saved areas found.");
                } else {
                    for (PresetWorldBridge.SavedAreaChoice ch : choices) {
                        if (ImGui.selectable(ch.name() + " (" + ch.summary() + ")##sa_" + ch.name())) {
                            ref.setBoxes(ch.boxes(), ch.name());
                            markDirty();
                            ImGui.closeCurrentPopup();
                        }
                    }
                }
                ImGui.endPopup();
            }
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Clear##clr_" + id, Ui.DANGER)) {
                ref.clear();
                markDirty();
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
    }

    private void drawPosRow(String id, String title, JobPreset.PosRef ref, float s) {
        drawPosRow(id, title, ref, s, false);
    }

    private boolean drawPosRow(String id, String title, JobPreset.PosRef ref, float s, boolean removable) {
        boolean removeClicked = false;
        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##prow_" + id, 0f, (ImGui.getTextLineHeight() + ImGui.getFrameHeight() + 28f * s), true)) {
            UiTheme.textColored(ref.set ? UiTheme.OK : UiTheme.WARN, title);
            ImGui.sameLine(0f, 10f * s);
            UiTheme.textColored(UiTheme.DIM, Widgets.fit(ref.summary(), ImGui.getContentRegionAvailX()));

            if (Ui.button("Pick##aim_" + id, Ui.NORMAL)) {
                PresetWorldBridge.startAimBlock(title, picked -> {
                    if (picked != null && picked.set) {
                        ref.setPos(picked.x, picked.y, picked.z, picked.label);
                        markDirty();
                    }
                });
            }
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("In front##look_" + id, Ui.NORMAL)) {
                JobPreset.PosRef looked = PresetWorldBridge.fetchLookedAtBlock();
                if (looked != null && looked.set) {
                    ref.setPos(looked.x, looked.y, looked.z, looked.label);
                    markDirty();
                    MubWidgets.ToastHost.push("Set " + title + " to " + ref.summary(), SemanticColor.MR);
                } else {
                    MubWidgets.ToastHost.push("Not looking at a block", SemanticColor.WARN);
                }
            }
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Saved##sav_" + id, Ui.NORMAL)) {
                ImGui.openPopup("##sav_pos_" + id);
            }
            if (ImGui.beginPopup("##sav_pos_" + id)) {
                List<PresetWorldBridge.SavedSpotChoice> spots = PresetWorldBridge.listSavedSpots();
                if (spots.isEmpty()) {
                    UiTheme.textColored(UiTheme.DIM, "No saved spots found.");
                } else {
                    for (int i = 0; i < spots.size(); i++) {
                        PresetWorldBridge.SavedSpotChoice sp = spots.get(i);
                        String lbl = sp.name() + " [" + sp.kind() + "] (" + sp.x() + ", " + sp.y() + ", " + sp.z() + ")";
                        if (ImGui.selectable(lbl + "##sp_" + i)) {
                            ref.setPos(sp.x(), sp.y(), sp.z(), sp.name());
                            markDirty();
                            ImGui.closeCurrentPopup();
                        }
                    }
                }
                ImGui.endPopup();
            }
            ImGui.sameLine(0f, 4f * s);
            if (Ui.button("Clear##clr_" + id, Ui.NORMAL)) {
                ref.clear();
                markDirty();
            }
            if (removable) {
                ImGui.sameLine(0f, 4f * s);
                if (Ui.button("X##rm_" + id, Ui.DANGER)) {
                    removeClicked = true;
                }
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
        return removeClicked;
    }

    // ------------------------------------------------------------------ Tab 3: SAFETY

    private void drawSafetyTab(float s) {
        JobPreset.SafetyConfig sf = workingCopy.safety;

        Ui.heading("Food");
        if (Ui.check("Eat when hungry" + "##sf_eat", sf.autoEat)) {
            sf.autoEat = !sf.autoEat;
            markDirty();
        }
        if (sf.autoEat) {
            ImGui.textUnformatted("Eat below food level");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_eat_below", eatBelowInt)) {
                eatBelowInt.set(Math.max(1, Math.min(19, eatBelowInt.get())));
                sf.eatBelow = eatBelowInt.get();
                markDirty();
            }
            boolean anyFood = sf.foodItem == null || sf.foodItem.isBlank() || sf.foodItem.trim().equalsIgnoreCase("food");
            if (Ui.check("Use any food from the food chest" + "##sf_any_food", anyFood)) {
                sf.foodItem = anyFood ? "bread" : "food";
                foodItemBuf.set(sf.foodItem);
                markDirty();
                anyFood = !anyFood;
            }
            if (anyFood) {
                UiTheme.textColored(UiTheme.DIM, "Takes whatever good food the chest has (not rotten flesh, spider eyes ...).");
            } else {
                drawItemInputRow("Food Item", "##sf_food_item", foodItemBuf, val -> sf.foodItem = val, s);
                UiTheme.textColored(UiTheme.DIM, "When it runs out, any other good food in the chest is taken.");
            }
            ImGui.textUnformatted("Take at a time");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_food_take", foodTakeInt)) {
                foodTakeInt.set(Math.max(1, Math.min(64, foodTakeInt.get())));
                sf.foodTakeCount = foodTakeInt.get();
                markDirty();
            }
            drawPosRow("sf_food_chest", "Food chest", sf.foodChest, s);
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Mobs");
        if (Ui.check("Fight mobs" + "##sf_def", sf.defendMobs)) {
            sf.defendMobs = !sf.defendMobs;
            markDirty();
        }
        if (sf.defendMobs) {
            ImGui.textUnformatted("Only with health above");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_def_hp", defendMinHealthInt)) {
                defendMinHealthInt.set(Math.max(1, Math.min(20, defendMinHealthInt.get())));
                sf.defendMinHealth = defendMinHealthInt.get();
                markDirty();
            }
            ImGui.textUnformatted("Within (blocks)");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(80f * s);
            if (ImGui.inputInt("##sf_def_rad", defendRadiusInt)) {
                defendRadiusInt.set(Math.max(1, Math.min(32, defendRadiusInt.get())));
                sf.defendRadius = defendRadiusInt.get();
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Roads");
        ImGui.textUnformatted("Use roads");
        ImGui.sameLine(170f * s);
        ImGui.setNextItemWidth(120f * s);
        String roadsMode = sf.roads == null ? "auto" : sf.roads;
        if (ImGui.beginCombo("##sf_roads", roadsMode)) {
            for (String m : new String[]{"auto", "always", "never"}) {
                if (ImGui.selectable(m, m.equalsIgnoreCase(roadsMode))) {
                    sf.roads = m;
                    markDirty();
                }
            }
            ImGui.endCombo();
        }
        UiTheme.textColored(UiTheme.DIM, "auto: a road when it is cheaper than walking straight. The road decides about breaking and fighting on it.");
        if (!"never".equalsIgnoreCase(roadsMode)) {
            if (Ui.check("Autobahn" + "##sf_road_a", sf.roadsAutobahn)) {
                sf.roadsAutobahn = !sf.roadsAutobahn;
                markDirty();
            }
            if (Ui.check("Bundesstrasse" + "##sf_road_b", sf.roadsBundesstrasse)) {
                sf.roadsBundesstrasse = !sf.roadsBundesstrasse;
                markDirty();
            }
            if (Ui.check("Strasse" + "##sf_road_s", sf.roadsStrasse)) {
                sf.roadsStrasse = !sf.roadsStrasse;
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Sleep");
        if (Ui.check("Sleep at night" + "##sf_sleep", sf.autoSleep)) {
            sf.autoSleep = !sf.autoSleep;
            markDirty();
        }
        if (sf.autoSleep) {
            drawPosRow("sf_bed", "Bed", sf.bed, s);
            ImGui.textUnformatted("Bed lead (ticks)");
            ImGui.sameLine(170f * s);
            ImGui.setNextItemWidth(90f * s);
            if (ImGui.inputInt("##sf_bed_lead", bedLeadInt)) {
                bedLeadInt.set(Math.max(0, Math.min(4000, bedLeadInt.get())));
                sf.bedLead = bedLeadInt.get();
                markDirty();
            }
            if (Ui.check("Log off when the bed is missing" + "##sf_missbed", sf.logoffOnMissingBed)) {
                sf.logoffOnMissingBed = !sf.logoffOnMissingBed;
                markDirty();
            }
        }

        ImGui.dummy(1f, 6f * s);
        Ui.heading("Limits");
        if (Ui.check("Stay in the work area" + "##sf_confine", sf.confineToWorkArea)) {
            sf.confineToWorkArea = !sf.confineToWorkArea;
            markDirty();
        }
        drawAreaRow("sf_protect", "Never break blocks in", sf.protectArea, s);

        if (Ui.check("May break blocks" + "##sf_break", sf.allowBreak)) {
            sf.allowBreak = !sf.allowBreak;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (Ui.check("May place blocks" + "##sf_place", sf.allowPlace)) {
            sf.allowPlace = !sf.allowPlace;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (Ui.check("Collect XP" + "##sf_xp", sf.collectXp)) {
            sf.collectXp = !sf.collectXp;
            markDirty();
        }

        if (Ui.check("Log off when done" + "##sf_logdone", sf.logoffOnDone)) {
            sf.logoffOnDone = !sf.logoffOnDone;
            markDirty();
        }
        ImGui.sameLine(0f, 8f * s);
        if (Ui.check("Log off on an error" + "##sf_logerr", sf.logoffOnError)) {
            sf.logoffOnError = !sf.logoffOnError;
            markDirty();
        }
    }

    // ------------------------------------------------------------------ Tab 4: SCRIPT

    private void drawScriptTab(float s) {
        syncBuffersToWorkingCopy();
        JobPresetCompiler.CompileResult res = JobPresetCompiler.compile(workingCopy);

        if (!res.errors().isEmpty()) {
            ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.ERR), UiTheme.g(UiTheme.ERR), UiTheme.b(UiTheme.ERR), 0.14f);
            ImGui.pushStyleColor(ImGuiCol.Border, UiTheme.r(UiTheme.ERR), UiTheme.g(UiTheme.ERR), UiTheme.b(UiTheme.ERR), 0.85f);
            if (ImGui.beginChild("##script_errs", 0f, (res.errors().size() * 18f + 16f) * s, true)) {
                for (String err : res.errors()) {
                    UiTheme.textColored(UiTheme.ERR, "[ERROR] " + err);
                }
            }
            ImGui.endChild();
            ImGui.popStyleColor(2);
        }
        if (!res.warnings().isEmpty()) {
            ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.WARN), UiTheme.g(UiTheme.WARN), UiTheme.b(UiTheme.WARN), 0.12f);
            ImGui.pushStyleColor(ImGuiCol.Border, UiTheme.r(UiTheme.WARN), UiTheme.g(UiTheme.WARN), UiTheme.b(UiTheme.WARN), 0.8f);
            if (ImGui.beginChild("##script_warns", 0f, (res.warnings().size() * 18f + 16f) * s, true)) {
                for (String w : res.warnings()) {
                    UiTheme.textColored(UiTheme.WARN, "[WARN] " + w);
                }
            }
            ImGui.endChild();
            ImGui.popStyleColor(2);
        }

        if (Ui.button("Copy script##scr_copy", Ui.NORMAL)) {
            ImGui.setClipboardText(res.text());
            MubWidgets.ToastHost.push("Copied compiled script to clipboard", SemanticColor.PLAYER);
        }
        ImGui.sameLine(0f, 6f * s);
        if (Ui.button("Open in the script editor##scr_open", Ui.NORMAL)) {
            openCompiledInEditor();
        }
        ImGui.sameLine(0f, 10f * s);
        UiTheme.textColored(UiTheme.DIM, res.lines().size() + " lines");

        ImGui.pushStyleColor(ImGuiCol.ChildBg, UiTheme.r(UiTheme.BG), UiTheme.g(UiTheme.BG), UiTheme.b(UiTheme.BG), 1f);
        if (ImGui.beginChild("##script_preview", 0f, 0f, true)) {
            MubTheme.push(MubTheme.mono());
            List<String> lines = res.lines();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                UiTheme.textColored(UiTheme.GUTTER, String.format("%3d  ", i + 1));
                ImGui.sameLine(0f, 0f);
                String trimmed = line.trim();
                int col = trimmed.startsWith("//") ? UiTheme.GUTTER
                        : trimmed.startsWith("on ") ? UiTheme.BOT
                        : trimmed.startsWith("let ") ? UiTheme.META
                        : UiTheme.FG;
                UiTheme.textColored(col, line);
            }
            ImGui.popFont();
        }
        ImGui.endChild();
        ImGui.popStyleColor();
    }

    // ------------------------------------------------------------------ Helpers

    private void drawItemInputRow(String label, String id, ImString buf, java.util.function.Consumer<String> setter, float s) {
        ImGui.textUnformatted(label);
        ImGui.sameLine(130f * s);
        float iconSz = 18f * s;
        float ix = ImGui.getCursorScreenPosX();
        float iy = ImGui.getCursorScreenPosY() + 2f * s;
        drawItemIconOrBox(ImGui.getWindowDrawList(), buf.get().trim(), ix, iy, iconSz);
        ImGui.dummy(iconSz, iconSz);
        ImGui.sameLine(0f, 6f * s);
        ImGui.setNextItemWidth(220f * s);
        if (ImGui.inputText(id, buf)) {
            setter.accept(buf.get().trim());
            markDirty();
        }
    }

    private static void drawItemIconOrBox(ImDrawList dl, String itemId, float x, float y, float sz) {
        if (itemId == null || itemId.isBlank() || !ItemIcons.draw(dl, itemId, x, y, x + sz, y + sz)) {
            dl.addRectFilled(x, y, x + sz, y + sz, UiTheme.u32(UiTheme.SLOT));
            dl.addRect(x, y, x + sz, y + sz, UiTheme.u32(UiTheme.LINE));
        }
    }

    private void createAndSelectPreset(JobPreset.Template template) {
        String baseName = templateDisplayName(template);
        JobPreset created = JobPreset.newDefault(template, baseName);
        JobPreset saved = JobPresetStore.saveLocal(created);
        selectPreset(saved != null ? saved : created);
        activeTab = DetailTab.JOB;
        MubWidgets.ToastHost.push("Created " + baseName, SemanticColor.MR);
    }

    private void saveWorkingCopy() {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPreset saved;
        if (saveTargetFolderId == null || saveTargetFolderId.isEmpty() || !JobPresetStore.isServerConnected()) {
            saved = JobPresetStore.saveLocal(workingCopy);
            MubWidgets.ToastHost.push("Saved", SemanticColor.MR);
        } else {
            saved = JobPresetStore.saveToServer(workingCopy, saveTargetFolderId);
            MubWidgets.ToastHost.push("Saved on the server", SemanticColor.PLAYER);
        }
        if (saved != null) {
            selectPreset(saved);
        } else {
            dirty = false;
        }
    }

    private void pushToServerFolder(String folderId) {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPreset pushed = JobPresetStore.publishLocalToServer(workingCopy, folderId);
        if (pushed != null) {
            selectPreset(pushed);
            MubWidgets.ToastHost.push("Shared on the server", SemanticColor.PLAYER);
        } else {
            MubWidgets.ToastHost.push("Could not share the task on the server", SemanticColor.DANGER);
        }
    }

    private void runWorkingCopy() {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPresetCompiler.CompileResult res = JobPresetCompiler.compile(workingCopy);
        if (!res.ok()) {
            activeTab = DetailTab.SCRIPT;
            MubWidgets.ToastHost.push("Not started: " + res.errors().get(0), SemanticColor.DANGER);
            return;
        }
        String err = QueueMod.runner.start(res.lines(), "preset:" + workingCopy.id);
        if (err != null) {
            MubWidgets.ToastHost.push(err, SemanticColor.DANGER);
        } else {
            runningSource = "preset:" + workingCopy.id;
            Config.cfg.recentQuickTasks.remove(pinKey(workingCopy));
            Config.cfg.recentQuickTasks.add(0, pinKey(workingCopy));
            while (Config.cfg.recentQuickTasks.size() > 20) Config.cfg.recentQuickTasks.remove(20);
            Config.save();
            MubWidgets.ToastHost.push("Running " + workingCopy.name, SemanticColor.MR);
        }
    }

    private void openCompiledInEditor() {
        if (workingCopy == null) return;
        syncBuffersToWorkingCopy();
        JobPresetCompiler.CompileResult res = JobPresetCompiler.compile(workingCopy);
        String tabName = JobPresetStore.sanitizeId(workingCopy.id != null ? workingCopy.id : workingCopy.name);
        DockedPanels.addScriptTab(tabName, res.text());
        ImGuiManager.openShell(Shell.Page.SCRIPTS);
    }

    private void ensureSelection() {
        if (workingCopy != null) return;
        List<JobPreset> all = filteredPresets();
        if (all.isEmpty()) all = JobPresetStore.listAll();
        if (!all.isEmpty()) {
            selectPreset(all.get(0));
        }
    }

    private void reselectAfterReload() {
        List<JobPreset> all = JobPresetStore.listAll();
        if (selectedId != null) {
            for (JobPreset p : all) {
                if (selectedId.equals(p.id) && (selectedDriveId == null || selectedDriveId.equals(p.driveId))) {
                    selectPreset(p);
                    return;
                }
            }
        }
        workingCopy = null;
        ensureSelection();
    }

    private void selectPreset(JobPreset preset) {
        if (preset == null) {
            workingCopy = null;
            selectedId = null;
            selectedDriveId = null;
            return;
        }
        preset.ensureInitialized();
        workingCopy = preset.deepCopy(preset.id, preset.name);
        workingCopy.driveId = preset.driveId;
        workingCopy.serverFolderId = preset.serverFolderId;
        workingCopy.relativePath = preset.relativePath;
        workingCopy.sourceFile = preset.sourceFile;
        workingCopy.cloudOnly = preset.cloudOnly;
        workingCopy.cloudEntry = preset.cloudEntry;

        selectedId = preset.id;
        selectedDriveId = preset.driveId;
        saveTargetFolderId = (preset.isServerDrive() && preset.serverFolderId != null) ? preset.serverFolderId : "";
        dirty = false;
        preflightDirty = true;
        syncWorkingCopyToBuffers();
    }

    private void syncWorkingCopyToBuffers() {
        if (workingCopy == null) return;
        workingCopy.ensureInitialized();
        nameBuf.set(nonNull(workingCopy.name));
        descBuf.set(nonNull(workingCopy.description));

        payItemBuf.set(nonNull(workingCopy.villager.payItem));
        payItemBBuf.set(nonNull(workingCopy.villager.payItemB));
        receiveItemBuf.set(nonNull(workingCopy.villager.receiveItem));
        enchantBuf.set(nonNull(workingCopy.villager.requiredEnchant));
        lowPayInt.set(workingCopy.villager.lowPayThreshold);
        minPayInt.set(workingCopy.villager.minPayPerTrade);
        stopAfterReceivedInt.set(Math.max(0, workingCopy.villager.stopAfterReceived));

        layersPerPassInt.set(workingCopy.areaMine.layersPerPass);
        insetHorizInt.set(workingCopy.areaMine.insetHorizontal);

        fillBlockBuf.set(nonNull(workingCopy.fillWater.fillBlock));
        expandHorizInt.set(workingCopy.fillWater.expandHorizontal);

        scaffoldBlockBuf.set(nonNull(workingCopy.clearTrees.scaffoldBlock));

        craftTargetBuf.set(nonNull(workingCopy.craft.target));
        craftGoalInt.set(workingCopy.craft.goalCount);
        craftBatchInt.set(workingCopy.craft.batchCap);
        craftWaitInt.set(workingCopy.craft.waitMinutes);
        craftNodeMenu = null;

        eatBelowInt.set(workingCopy.safety.eatBelow);
        foodItemBuf.set(nonNull(workingCopy.safety.foodItem));
        foodTakeInt.set(workingCopy.safety.foodTakeCount);
        defendMinHealthInt.set(workingCopy.safety.defendMinHealth);
        defendRadiusInt.set(workingCopy.safety.defendRadius);
        bedLeadInt.set(workingCopy.safety.bedLead);
    }

    private void syncBuffersToWorkingCopy() {
        if (workingCopy == null) return;
        workingCopy.ensureInitialized();
        workingCopy.name = nameBuf.get().trim();
        workingCopy.description = descBuf.get();

        workingCopy.villager.payItem = payItemBuf.get().trim();
        workingCopy.villager.payItemB = payItemBBuf.get().trim();
        workingCopy.villager.receiveItem = receiveItemBuf.get().trim();
        workingCopy.villager.requiredEnchant = enchantBuf.get().trim();
        workingCopy.villager.lowPayThreshold = lowPayInt.get();
        workingCopy.villager.minPayPerTrade = minPayInt.get();
        workingCopy.villager.stopAfterReceived = Math.max(0, stopAfterReceivedInt.get());

        workingCopy.areaMine.layersPerPass = layersPerPassInt.get();
        workingCopy.areaMine.insetHorizontal = insetHorizInt.get();

        workingCopy.fillWater.fillBlock = fillBlockBuf.get().trim();
        workingCopy.fillWater.expandHorizontal = expandHorizInt.get();

        workingCopy.clearTrees.scaffoldBlock = scaffoldBlockBuf.get().trim();

        workingCopy.craft.goalCount = Math.max(1, craftGoalInt.get());
        workingCopy.craft.batchCap = Math.max(0, craftBatchInt.get());
        workingCopy.craft.waitMinutes = Math.max(1, craftWaitInt.get());

        workingCopy.safety.eatBelow = eatBelowInt.get();
        workingCopy.safety.foodItem = foodItemBuf.get().trim();
        workingCopy.safety.foodTakeCount = foodTakeInt.get();
        workingCopy.safety.defendMinHealth = defendMinHealthInt.get();
        workingCopy.safety.defendRadius = defendRadiusInt.get();
        workingCopy.safety.bedLead = bedLeadInt.get();
    }

    private void markDirty() {
        dirty = true;
        preflightDirty = true;
    }

    private List<JobPreset> filteredPresets() {
        List<JobPreset> source = JobPresetStore.listAll();
        String q = searchBuf.get().trim().toLowerCase(Locale.ROOT);
        List<JobPreset> out = new ArrayList<>();
        for (JobPreset p : source) {
            if (p == null) continue;
            if (templateFilter != null && p.template != templateFilter) continue;
            if (!q.isEmpty()) {
                String hay = (nonNull(p.name) + " " + nonNull(p.id) + " " + nonNull(p.description)
                        + " " + presetSubtitle(p)).toLowerCase(Locale.ROOT);
                if (!hay.contains(q)) continue;
            }
            out.add(p);
        }
        return out;
    }

    private static boolean isSamePreset(JobPreset a, JobPreset b) {
        if (a == null || b == null) return false;
        if (a.id == null || !a.id.equals(b.id)) return false;
        if (a.driveId == null && b.driveId == null) return true;
        return a.driveId != null && a.driveId.equals(b.driveId);
    }

    private static String presetSubtitle(JobPreset p) {
        if (p == null || p.template == null) return "";
        if (p.template == JobPreset.Template.VILLAGER_TRADE && p.villager != null) {
            return prettyItem(p.villager.payItem) + " for " + prettyItem(p.villager.receiveItem);
        }
        if (p.template == JobPreset.Template.CRAFT && p.craft != null) {
            return prettyItem(p.craft.target) + " x" + p.craft.goalCount;
        }
        return templateDisplayName(p.template);
    }

    private static String templateDisplayName(JobPreset.Template t) {
        if (t == null) return "Preset";
        return switch (t) {
            case VILLAGER_TRADE -> "Villager trade";
            case AREA_MINE -> "Mine an area";
            case FILL_WATER -> "Fill water";
            case CLEAR_TREES -> "Clear trees";
            case CRAFT -> "Crafting";
        };
    }

    private static String prettyItem(String id) {
        if (id == null || id.isBlank()) return "?";
        String clean = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        return clean.replace('_', ' ');
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
