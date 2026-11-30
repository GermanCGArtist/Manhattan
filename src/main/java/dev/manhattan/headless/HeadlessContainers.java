package dev.manhattan.headless;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;

/**
 * Containers the bot opens without a screen. A bot process {@link #arm arms} a ticket right before it clicks a chest,
 * a crafting table or a villager; the server's open-screen packet that follows then builds the menu and makes it the
 * player's {@code containerMenu} without {@code setScreen}, so whatever the user has open (chat, a map, the
 * workspace) stays open and the mouse is never taken. Closing it (the bot's {@code closeContainer()} or the server's
 * close packet) leaves the user's screen alone too. {@link ContainerPreviewHud} draws a small live view of it.
 * <p>
 * While the user has a container screen of their own open (the inventory, a chest they opened), the bot must not hold
 * a menu: the server knows only one open container, and the user's clicks would go to the wrong one. {@link #tick}
 * closes the bot's menu then, and {@link #userBusy} tells a process to wait before it opens one.
 */
public final class HeadlessContainers {
    private HeadlessContainers() {}

    private static final int ARM_TICKS = 20 * 5;   // the server answers a click within a few ticks; then it is stale

    private static boolean enabled = true;
    private static int armedFor;           // ticks left on the ticket, 0 = not armed
    private static String armedLabel = "";
    private static AbstractContainerMenu hidden;   // the menu opened without a screen, or null
    private static String label = "";      // what the bot does with it ("Chest: dump", "Trading with Armorer")
    private static String detail = "";     // a second line (the offer, the progress)
    private static boolean closedForUser;  // the last hidden menu was closed because the user opened a container
    private static boolean closingHidden;  // set between clientSideCloseContainer's start and its setScreen call

    /** Hidden containers on or off (option "headless"); off = vanilla screens as before. */
    public static void setEnabled(boolean on) {
        enabled = on;
    }

    public static boolean enabled() {
        return enabled;
    }

    /** The next container the server opens is the bot's: open it without a screen. */
    public static void arm(String what) {
        if (!enabled) return;
        armedFor = ARM_TICKS;
        armedLabel = what == null ? "" : what;
    }

    public static void disarm() {
        armedFor = 0;
    }

    /** The menu the bot holds open without a screen, or null. */
    public static AbstractContainerMenu current() {
        LocalPlayer p = player();
        if (hidden != null && (p == null || p.containerMenu != hidden)) hidden = null;   // closed some other way
        return hidden;
    }

    public static boolean isHidden(AbstractContainerMenu menu) {
        return menu != null && menu == current();
    }

    public static String label() {
        return label;
    }

    public static String detail() {
        return detail;
    }

    /** The second line of the corner preview (the offer and how often it was traded, say). */
    public static void setDetail(String text) {
        detail = text == null ? "" : text;
    }

    /**
     * True while the user has a container of their own open (a chest, a furnace ...): the bot waits before opening one,
     * since the server knows only one open container. The player's inventory (survival or creative) does not count: it
     * is no container on the server, and while the bot works the clicks into it wait ({@link #blocksUserClick}).
     */
    public static boolean userBusy() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gui == null) return false;
        var s = mc.gui.screen();
        return s instanceof AbstractContainerScreen<?>
                && !(s instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen)
                && !(s instanceof net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen);
    }

    private static boolean inventoryBusy;   // the bot is crafting in the player's 2x2 grid

    /** CraftProcess crafts in the 2x2 grid of the inventory: the user's clicks into the inventory wait meanwhile. */
    public static void setInventoryBusy(boolean b) {
        inventoryBusy = b;
    }

    /** Whether a click of the user into {@code screenMenu} has to wait for the bot (see ContainerScreenGuardMixin). */
    public static boolean blocksUserClick(AbstractContainerMenu screenMenu) {
        boolean block = (current() != null && screenMenu != current()) || inventoryBusy;
        if (block) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                mc.player.sendOverlayMessage(net.minecraft.network.chat.Component.literal("The bot is using a container - one moment"));
            }
        }
        return block;
    }

    /** The user holds something on the cursor in their own inventory screen: the bot's 2x2 crafting must wait. */
    public static boolean userCarrying() {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && mc.player != null && !mc.player.inventoryMenu.getCarried().isEmpty();
    }

    /** Whether the bot's last hidden menu was closed because the user opened a container (then a reopen is free). */
    public static boolean consumeClosedForUser() {
        boolean b = closedForUser;
        closedForUser = false;
        return b;
    }

    /** Called every client tick. */
    public static void tick(Minecraft mc) {
        if (armedFor > 0) armedFor--;
        if (mc == null || mc.player == null) {
            hidden = null;
            armedFor = 0;
            return;
        }
        AbstractContainerMenu h = current();
        if (h != null && userBusy()) {
            closedForUser = true;
            mc.player.closeContainer();   // the user's own screen wins; the bot opens it again later
        }
    }

    // ------------------------------------------------------------------ called by the mixins

    /**
     * From {@code MenuScreens.create}: when a ticket is armed, builds the menu without a screen and returns true
     * (vanilla's screen is then skipped).
     */
    public static <T extends AbstractContainerMenu> boolean openHidden(MenuType<T> type, Minecraft mc, int containerId) {
        if (!enabled || armedFor <= 0 || mc == null || mc.player == null || type == null) return false;
        if (userBusy()) return false;   // the user opened a container this very moment: theirs is shown as usual
        T menu = type.create(containerId, mc.player.getInventory());
        mc.player.containerMenu = menu;
        hidden = menu;
        label = armedLabel;
        detail = "";
        armedFor = 0;
        return true;
    }

    /** From the start of {@code LocalPlayer.clientSideCloseContainer}: remembers whether the menu being closed is hidden. */
    public static void beforeClientClose(LocalPlayer p) {
        closingHidden = p != null && hidden != null && p.containerMenu == hidden;
        if (closingHidden) hidden = null;
    }

    /** From the {@code setScreen(null)} call in {@code clientSideCloseContainer}: false keeps the user's screen. */
    public static boolean shouldCloseScreen() {
        boolean keep = closingHidden;
        closingHidden = false;
        return !keep;
    }

    private static LocalPlayer player() {
        Minecraft mc = Minecraft.getInstance();
        return mc == null ? null : mc.player;
    }
}
