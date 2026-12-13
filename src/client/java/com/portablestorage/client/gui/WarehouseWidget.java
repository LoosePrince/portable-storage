package com.portablestorage.client.gui;

import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;
import com.portablestorage.PortableStorageClient;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.config.ModConfig;
import com.portablestorage.config.YACLConfig;
import com.portablestorage.logic.WarehouseManager;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.key.WarehouseStackKey;
import com.portablestorage.mixin.client.AbstractContainerScreenAccessor;
import com.portablestorage.mixin.client.ScreenAccessor;
import com.portablestorage.network.C2SDoubleClickQuickStorePayload;
import com.portablestorage.network.C2SDropWarehouseItemPayload;
import com.portablestorage.network.C2STogglePinnedPayload;
import com.portablestorage.network.C2SUpdateFrozenStatePayload;
import com.portablestorage.network.C2SUpgradeInteractionPayload;
import com.portablestorage.network.C2SClickWarehouseSlotPayload;
import com.portablestorage.network.OpenCraftingPayload;
import com.portablestorage.network.QuickTransferPayload;
import com.portablestorage.storage.sync.ClientWarehouseState;
import com.portablestorage.util.CompatibilityDebug;
import com.portablestorage.util.SearchInputPolicy;
import com.portablestorage.util.StoragePosition;
import com.portablestorage.util.WarehouseConstants;
import com.portablestorage.util.WarehouseRenderer;
import com.portablestorage.util.WarehouseSetting;
import com.portablestorage.util.WarehouseUtils;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

public class WarehouseWidget {
    private static final Identifier WAREHOUSE_SLOT_TEXTURE = com.portablestorage.PortableStorage.id("textures/gui/slot.png");

    private final AbstractContainerScreen<?> screen;
    private final PlayerWarehouse warehouse;

    private EditBox searchBox;
    private boolean isDraggingScrollbar = false;
    private boolean isDraggingUpgradeScrollbar = false;
    private long lastSearchUpdateTime = 0;
    private String pendingSearchText = null;
    private static final int SEARCH_PACKET_DEBOUNCE_MS = 150;

    private long lastClickTime = 0;
    private double lastClickX = -1;
    private double lastClickY = -1;
    private static final long DOUBLE_CLICK_TIME_MS = 300; 
    private static final double DOUBLE_CLICK_DISTANCE = 5.0; 

    private boolean lastWorkbenchStatus = false;
    private boolean lastEnabledStatus = false;

    public WarehouseWidget(AbstractContainerScreen<?> screen) {
        this.screen = screen;
        PlayerWarehouse snapshot = ClientWarehouseState.current();
        this.warehouse = snapshot == null ? new PlayerWarehouse(java.util.UUID.randomUUID(), __ -> {}) : snapshot;
    }

    public boolean shouldShow() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null) return false;

        if (screen instanceof net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen) {
            return false;
        }

        if (isContainerInterface() && warehouse.getUpgrade(com.portablestorage.upgrade.WorkbenchUpgrade.ID).isEmpty()) {
            return false;
        }

        return warehouse.isEnabled();
    }

    public void refreshPosition() {
        if (!shouldShow()) return;
        int rows = warehouse.isFolded() ? 0 : warehouse.getVisibleRows();
        adjustScreenPosition(rows);
    }

    public void init() {
        if (!shouldShow()) return;

        var player = Minecraft.getInstance().player;
        if (player == null) return;

        this.lastWorkbenchStatus = WarehouseUtils.is3x3Enabled(player);
        this.lastEnabledStatus = warehouse.isEnabled();

        if (warehouse.isEnabled()) {
            int rows = warehouse.isFolded() ? 0 : warehouse.getVisibleRows();
            updateSlotPositions();
            adjustScreenPosition(rows);
            initSearchBox();
        }

        if (this.lastWorkbenchStatus && screen instanceof InventoryScreen) {
            initCraftingPositions();
        }
    }

    private void initCraftingPositions() {
        boolean enabled3x3 = WarehouseUtils.is3x3Enabled(Minecraft.getInstance().player);
        int[] craftIndices = { 1, 2, 46, 3, 4, 47, 48, 49, 50 };
        for (int i = 0; i < craftIndices.length; i++) {
            if (craftIndices[i] < screen.getMenu().slots.size()) {
                var slot = screen.getMenu().slots.get(craftIndices[i]);
                if (enabled3x3) {
                    ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setX(WarehouseConstants.CRAFT_3X3_X + (i % 3) * 18);
                    ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setY(WarehouseConstants.CRAFT_3X3_Y + (i / 3) * 18);
                } else {
                    if (i == 2 || i >= 5) {
                        ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setX(-1000);
                        ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setY(-1000);
                    }
                }
            }
        }

        var resultSlot = screen.getMenu().slots.get(0);
        ((com.portablestorage.mixin.accessor.SlotAccessor) resultSlot).setX(WarehouseConstants.CRAFT_RESULT_X);
        ((com.portablestorage.mixin.accessor.SlotAccessor) resultSlot).setY(WarehouseConstants.CRAFT_RESULT_Y);
    }

    private void updateSlotPositions() {
        int imageHeight = ((AbstractContainerScreenAccessor) screen).portablestorage$getImageHeight();
        for (Slot slot : screen.getMenu().slots) {
            if (slot instanceof com.portablestorage.upgrade.UpgradeSlot upgradeSlot) {
                int index = upgradeSlot.getVisualIndex();
                int upgradeX = WarehouseConstants.getWarehouseXOffset() + WarehouseConstants.UPGRADE_SLOT_RELATIVE_X;
                int upgradeYBase = WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded()) + WarehouseConstants.UPGRADE_SLOT_RELATIVE_Y;
                ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setX(upgradeX);
                ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setY(upgradeYBase + index * WarehouseConstants.SLOT_SIZE);
            } else if (slot.container instanceof PlayerWarehouse) {
                int index = slot.getContainerSlot();
                int row = index / WarehouseConstants.SLOTS_PER_ROW;
                int col = index % WarehouseConstants.SLOTS_PER_ROW;
                ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setX(WarehouseConstants.getSlotLogicX() + col * WarehouseConstants.SLOT_SIZE);
                ((com.portablestorage.mixin.accessor.SlotAccessor) slot).setY(WarehouseConstants.getSlotLogicY(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded()) + row * WarehouseConstants.SLOT_SIZE);
            }
        }
    }

    public void adjustScreenPosition(int rows) {
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int screenWidth = screen.width;
        int screenHeight = screen.height;
        int imageWidth = screenAccessor.portablestorage$getImageWidth();
        int imageHeight = screenAccessor.portablestorage$getImageHeight();

        int defaultLeftPos = (screenWidth - imageWidth) / 2;
        int defaultTopPos = (screenHeight - imageHeight) / 2;

        int xOffset = 0;
        int yOffset = 0;

        if (ModConfig.offsetInventory && !warehouse.isFolded() && (screen instanceof InventoryScreen
                || screen instanceof com.portablestorage.screen.CraftingWarehouseScreen
                || screen instanceof com.portablestorage.screen.ToolWarehouseScreen
                || screen instanceof com.portablestorage.screen.BoundBarrelScreen)) {
            StoragePosition pos = ModConfig.storagePosition;
            boolean folded = warehouse.isFolded();
            int warehouseWidth = WarehouseConstants.getWarehouseWidth();
            int warehouseHeight = WarehouseConstants.getWarehouseHeight(rows, folded);
            int spacingX = WarehouseConstants.WAREHOUSE_X_SPACING;
            int spacingY = WarehouseConstants.WAREHOUSE_Y_SPACING;

            if (pos.isVertical()) {
                yOffset = (warehouseHeight + spacingY) / 2;
                if (pos == StoragePosition.BOTTOM) yOffset = -yOffset;
            } else {
                xOffset = (warehouseWidth + spacingX) / 2;
                if (pos == StoragePosition.RIGHT) xOffset = -xOffset;
            }
        }

        int targetLeftPos = defaultLeftPos + xOffset;
        int targetTopPos = defaultTopPos + yOffset;

        int dx = targetLeftPos - screenAccessor.portablestorage$getLeftPos();
        int dy = targetTopPos - screenAccessor.portablestorage$getTopPos();

        screenAccessor.portablestorage$setLeftPos(targetLeftPos);
        screenAccessor.portablestorage$setTopPos(targetTopPos);

        if (dx != 0 || dy != 0) {
            for (GuiEventListener child : screen.children()) {
                if (child instanceof AbstractWidget widget) {
                    widget.setX(widget.getX() + dx);
                    widget.setY(widget.getY() + dy);
                }
            }
        }
    }

    private void initSearchBox() {
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        int sbX = screenAccessor.portablestorage$getLeftPos() + WarehouseConstants.getWarehouseXOffset()
                + WarehouseConstants.getSearchBoxXOffset() + WarehouseConstants.SEARCH_BOX_INNER_OFFSET;
        int sbY = screenAccessor.portablestorage$getTopPos()
                + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded())
                + WarehouseConstants.SEARCH_BOX_Y_OFFSET + WarehouseConstants.SEARCH_BOX_INNER_OFFSET;
        int sbW = WarehouseConstants.SEARCH_BOX_WIDTH - WarehouseConstants.SEARCH_BOX_INNER_OFFSET * 2
                - WarehouseConstants.SEARCH_CLEAR_ZONE_WIDTH;
        int sbH = WarehouseConstants.SEARCH_BOX_HEIGHT - WarehouseConstants.SEARCH_BOX_INNER_OFFSET * 2;

        this.searchBox = new EditBox(((ScreenAccessor) screen).portablestorage$getFont(), sbX, sbY, sbW, sbH, Component.literal(""));
        this.searchBox.setResponder(text -> {
            this.pendingSearchText = text;
            this.lastSearchUpdateTime = System.currentTimeMillis();
            this.warehouse.setSearchText(text);
        });
        this.searchBox.setEditable(true);
        this.searchBox.setBordered(false);
        this.searchBox.setTextColor(0xFFFFFFFF);
        this.searchBox.setTextColorUneditable(0xFFFFFFFF);
        this.searchBox.setHint(Component.translatable("gui.portablestorage.search").withStyle(style -> style.withColor(0x666666)));
        this.searchBox.visible = !warehouse.isFolded();
        this.searchBox.active = !warehouse.isFolded();
        this.searchBox.setValue(warehouse.getSearchText());

        ((ScreenAccessor) screen).invokeAddRenderableWidget(this.searchBox);
    }

    public void renderBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        if (WarehouseUtils.is3x3Enabled(Minecraft.getInstance().player) && screen instanceof InventoryScreen) {
            renderCraftingBg(graphics);
        }

        if (!shouldShow()) return;

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null) return;

        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        int leftPos = screenAccessor.portablestorage$getLeftPos();
        int topPos = screenAccessor.portablestorage$getTopPos();
        int x = leftPos + WarehouseConstants.getWarehouseXOffset();
        int y = topPos + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded());

        WarehouseRenderer.renderBackground(graphics, x, y, mouseX, mouseY, warehouse, ((ScreenAccessor) screen).portablestorage$getFont());

        FoldButtonLayout foldButton = getFoldButtonLayout(leftPos, topPos, imageHeight);
        WarehouseRenderer.renderSidebarButtons(graphics, foldButton.x(), foldButton.y(),
                x + WarehouseConstants.getSidebarXOffset(),
                y + WarehouseConstants.getSidebarYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded()),
                mouseX, mouseY, warehouse, foldButton.indentSidebar());
    }

    private boolean isContainerInterface() {
        return !(screen instanceof InventoryScreen)
                && !(screen instanceof com.portablestorage.screen.CraftingWarehouseScreen)
                && !(screen instanceof com.portablestorage.screen.ToolWarehouseScreen)
                && !(screen instanceof com.portablestorage.screen.BoundBarrelScreen);
    }

    public void renderOverlays(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        if (!shouldShow()) return;

        updateFrozenMode();
        checkRefreshNeeded();
        flushDebouncedSearchPacket();
        updateSearchBoxState();
    }

    public void renderItemOverlaysBeforeCarried(GuiGraphicsExtractor graphics) {
        if (!shouldShow()) return;

        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int leftPos = screenAccessor.portablestorage$getLeftPos();
        int topPos = screenAccessor.portablestorage$getTopPos();
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        var font = ((ScreenAccessor) screen).portablestorage$getFont();

        WarehouseRenderer.renderPinnedOverlays(graphics, leftPos, topPos, warehouse, imageHeight);
        WarehouseRenderer.renderQuantityTexts(graphics, font, leftPos, topPos, warehouse, imageHeight);
    }

    public void renderTooltipOverlays(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        if (!shouldShow()) return;

        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int leftPos = screenAccessor.portablestorage$getLeftPos();
        int topPos = screenAccessor.portablestorage$getTopPos();
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        var font = ((ScreenAccessor) screen).portablestorage$getFont();

        FoldButtonLayout foldButton = getFoldButtonLayout(leftPos, topPos, imageHeight);
        WarehouseRenderer.renderAllTooltips(graphics, font, leftPos, topPos, mouseX, mouseY, warehouse, imageHeight,
                foldButton.x(), foldButton.y(), foldButton.indentSidebar());
    }

    private FoldButtonLayout getFoldButtonLayout(int leftPos, int topPos, int imageHeight) {
        if (screen instanceof com.portablestorage.screen.ToolWarehouseScreen || screen instanceof com.portablestorage.screen.BoundBarrelScreen) {
            return getInventoryTopRightFoldButtonLayout(leftPos, topPos);
        }
        if (screen instanceof com.portablestorage.screen.CraftingWarehouseScreen) {
            return new FoldButtonLayout(leftPos + 84, topPos + 53, false);
        }
        if (isContainerInterface()) {
            if (warehouse.isFolded()) {
                return new FoldButtonLayout(leftPos + 172, topPos + imageHeight - 24, false);
            }
            int warehouseX = leftPos + WarehouseConstants.getWarehouseXOffset();
            int warehouseY = topPos + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded());
            return new FoldButtonLayout(warehouseX + WarehouseConstants.getSidebarXOffset(),
                    warehouseY + WarehouseConstants.getSidebarYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded()), true);
        }
        return new FoldButtonLayout(leftPos + WarehouseConstants.FOLD_BUTTON_X_OFFSET, topPos + WarehouseConstants.FOLD_BUTTON_Y_OFFSET, false);
    }

    private FoldButtonLayout getInventoryTopRightFoldButtonLayout(int leftPos, int topPos) {
        Slot targetSlot = null;
        int inventoryTopY = Integer.MAX_VALUE;
        for (Slot slot : screen.getMenu().slots) {
            if (slot.container == Minecraft.getInstance().player.getInventory() && slot.getContainerSlot() >= 9 && slot.getContainerSlot() < 36) {
                inventoryTopY = Math.min(inventoryTopY, slot.y);
                if (slot.getContainerSlot() == 17) {
                    targetSlot = slot;
                }
            }
        }
        if (targetSlot != null) {
            return new FoldButtonLayout(leftPos + targetSlot.x - 1, topPos + inventoryTopY - 22, false);
        }
        if (inventoryTopY == Integer.MAX_VALUE) {
            inventoryTopY = 84;
        }
        return new FoldButtonLayout(leftPos + 151, topPos + inventoryTopY - 22, false);
    }

    private record FoldButtonLayout(int x, int y, boolean indentSidebar) {
        private boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + 18 && mouseY >= y && mouseY < y + 18;
        }
    }

    public void renderCraftingBg(GuiGraphicsExtractor graphics) {
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int cx = screenAccessor.portablestorage$getLeftPos() + WarehouseConstants.CRAFT_3X3_X - 1;
        int cy = screenAccessor.portablestorage$getTopPos() + WarehouseConstants.CRAFT_3X3_Y - 1;
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                graphics.blit(net.minecraft.client.renderer.RenderPipelines.GUI_TEXTURED, WAREHOUSE_SLOT_TEXTURE, cx + col * 18, cy + row * 18,
                        0, 0, 18, 18, 18, 18, 18, 18);
            }
        }
    }

    public void updateFrozenMode() {
        if (!shouldShow()) return;
        boolean isPressed = InputConstants.isKeyDown(InputConstants.KEY_LCONTROL)
                || InputConstants.isKeyDown(InputConstants.KEY_RCONTROL);
        if (isPressed != warehouse.isFrozen()) {
            warehouse.setFrozen(isPressed);
            ClientPlayNetworking.send(new C2SUpdateFrozenStatePayload(isPressed));
        }
    }

    private void checkRefreshNeeded() {
        Minecraft minecraft = Minecraft.getInstance();
        if (warehouse.isEnabled() != lastEnabledStatus || WarehouseUtils.is3x3Enabled(minecraft.player) != lastWorkbenchStatus) {
            refreshScreen();
        }
    }

    private void refreshScreen() {
        Minecraft minecraft = Minecraft.getInstance();
        if (screen instanceof InventoryScreen) {
            ClientScreens.show(minecraft, new InventoryScreen(minecraft.player));
        } else {
            screen.init(minecraft.getWindow().getGuiScaledWidth(), minecraft.getWindow().getGuiScaledHeight());
        }
    }

    public void refreshAfterFoldChange() {
        if (warehouse.isFolded()) {
            dropSearchFocus();
        }
        refreshScreen();
    }

    public void flushDebouncedSearchPacket() {
        if (pendingSearchText != null && System.currentTimeMillis() - lastSearchUpdateTime > SEARCH_PACKET_DEBOUNCE_MS) {
            sendSearchTextToServer(pendingSearchText);
            pendingSearchText = null;
        }
    }

    public boolean tryConsumeCharForSearch(CharacterEvent event) {
        if (!shouldShow() || warehouse.isFolded()) return false;
        if (this.searchBox == null || !this.searchBox.isVisible() || !this.searchBox.active || !this.searchBox.isFocused()) return false;
        return this.searchBox.charTyped(event);
    }

    /**
     * 搜索框是否在接收键盘输入。收到输入前应优先于任何屏幕/模组快捷键处理。
     */
    public boolean isSearchFocused() {
        return this.searchBox != null && this.searchBox.isVisible() && this.searchBox.active && this.searchBox.isFocused();
    }

    private void updateSearchBoxState() {
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        if (this.searchBox != null) {
            this.searchBox.setX(screenAccessor.portablestorage$getLeftPos() + WarehouseConstants.getWarehouseXOffset()
                    + WarehouseConstants.getSearchBoxXOffset() + WarehouseConstants.SEARCH_BOX_INNER_OFFSET);
            this.searchBox.setY(screenAccessor.portablestorage$getTopPos()
                    + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded())
                    + WarehouseConstants.SEARCH_BOX_Y_OFFSET + WarehouseConstants.SEARCH_BOX_INNER_OFFSET);
            this.searchBox.visible = !warehouse.isFolded();
            this.searchBox.active = !warehouse.isFolded();
        }
    }

    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (!shouldShow()) {
            unfocusSearchIfNeeded(mouseX, mouseY);
            return false;
        }

        // Left click clear cross icon logic
        if (!warehouse.isFolded() && button == 0 && isMouseOverSearchClear(mouseX, mouseY)) {
            clearSearch();
            return true;
        }

        if (this.searchBox != null && this.searchBox.isVisible() && this.searchBox.active) {
            boolean mouseOverSearch = this.searchBox.isMouseOver(mouseX, mouseY);
            if (SearchInputPolicy.shouldClearAndFocus(true, true, mouseOverSearch, button)) {
                clearSearch();
                this.searchBox.setFocused(true);
                if (screen != null) screen.setFocused(this.searchBox);
                CompatibilityDebug.log("search", () -> "right-click cleared and focused warehouse search box");
                return true;
            }
            if (mouseOverSearch) {
                return false;
            }
        }

        // 点击搜索框以外的任何位置都应退出搜索输入状态
        unfocusSearchIfNeeded(mouseX, mouseY);

        Minecraft minecraft = Minecraft.getInstance();
        Player player = minecraft.player;
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;

        // Upgrade Slot Interactions (Right or Middle click)
        if (!warehouse.isFolded() && (button == 1 || button == 2)) {
            for (Slot slot : screen.getMenu().slots) {
                if (slot instanceof com.portablestorage.upgrade.UpgradeSlot) {
                    int slotX = screenAccessor.portablestorage$getLeftPos() + slot.x;
                    int slotY = screenAccessor.portablestorage$getTopPos() + slot.y;
                    if (mouseX >= slotX && mouseX < slotX + 16 && mouseY >= slotY && mouseY < slotY + 16 && slot.hasItem()) {
                        List<com.portablestorage.upgrade.UpgradeType> all = com.portablestorage.upgrade.UpgradeRegistry.getAllUpgrades();
                        int visualIndex = ((com.portablestorage.upgrade.UpgradeSlot) slot).getVisualIndex();
                        int actualIndex = visualIndex + warehouse.getUpgradeScrollOffset();
                        if (actualIndex >= 0 && actualIndex < all.size()) {
                            ClientPlayNetworking.send(new C2SUpgradeInteractionPayload(all.get(actualIndex).getId(), button));
                            return true;
                        }
                    }
                }
            }
        }

        // Pinned Toggle (Middle Click)
        if (!warehouse.isFolded() && button == 2) {
            int baseX = screenAccessor.portablestorage$getLeftPos() + WarehouseConstants.getSlotLogicX();
            int baseY = screenAccessor.portablestorage$getTopPos() + WarehouseConstants.getSlotLogicY(warehouse.getVisibleRows(), screenAccessor.portablestorage$getImageHeight(), warehouse.isFolded());
            int gridW = WarehouseConstants.SLOTS_PER_ROW * WarehouseConstants.SLOT_SIZE;
            int gridH = warehouse.getVisibleRows() * WarehouseConstants.SLOT_SIZE;
            if (mouseX >= baseX && mouseX < baseX + gridW && mouseY >= baseY && mouseY < baseY + gridH) {
                int col = (int) ((mouseX - baseX) / WarehouseConstants.SLOT_SIZE);
                int row = (int) ((mouseY - baseY) / WarehouseConstants.SLOT_SIZE);
                int visibleIndex = row * WarehouseConstants.SLOTS_PER_ROW + col;
                // 窗口模式下 getSortedEntries() 返回的就是当前可见段，不能再叠加滚动偏移，
                // 否则滚动到第二屏之后中键收藏会全部失效（下标越界）。
                int sortedIndex = warehouse.isWindowMode()
                        ? visibleIndex
                        : visibleIndex + warehouse.getScrollOffset() * WarehouseConstants.SLOTS_PER_ROW;
                if (sortedIndex >= 0 && sortedIndex < warehouse.getSortedEntries().size()) {
                    ClientPlayNetworking.send(new C2STogglePinnedPayload(visibleIndex));
                    return true;
                }
            }
        }

        Slot clickedSlot = getHoveredSlot(mouseX, mouseY);
        if (clickedSlot != null) {
            boolean isWarehouseSlot = clickedSlot.container instanceof PlayerWarehouse;
            boolean isUpgradeSlot = clickedSlot instanceof com.portablestorage.upgrade.UpgradeSlot;
            
            if (isWarehouseSlot && !isUpgradeSlot && button == 0) {
                ItemStack stack = clickedSlot.getItem();
                var customData = stack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
                if (customData != null && customData.copyTag().getBoolean(WarehouseConstants.SMART_COLLAPSE_TAG).orElse(false)) {
                    if (warehouse.isSmartCollapse() && warehouse.getSearchText().isEmpty()) {
                        String itemId = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                        String newSearch = "!" + itemId + "!";
                        if (this.searchBox != null) {
                            this.searchBox.setValue(newSearch);
                            warehouse.setSearchText(newSearch);
                            WarehouseStateSync.sendSearchText(newSearch);
                        }
                        return true;
                    }
                }
            }

            if (InputConstants.isKeyDown(InputConstants.KEY_LSHIFT)
                    && warehouse.isQuickInteraction()
                    && !warehouse.isFolded()
                    && com.portablestorage.handler.WarehouseMenuHandler.isAdaptedMenu(screen.getMenu())) {
                
                boolean isPlayerInv = clickedSlot.container instanceof net.minecraft.world.entity.player.Inventory;
                
                if (isWarehouseSlot || isUpgradeSlot || isPlayerInv) {
                    long currentTime = System.currentTimeMillis();
                    boolean isDoubleClick = false;

                    if (button == 0 && currentTime - lastClickTime < DOUBLE_CLICK_TIME_MS) {
                        double distance = Math.sqrt(Math.pow(mouseX - lastClickX, 2) + Math.pow(mouseY - lastClickY, 2));
                        if (distance <= DOUBLE_CLICK_DISTANCE) {
                            isDoubleClick = true;
                        }
                    }

                    if (isDoubleClick) {
                        ItemStack cursorStack = screen.getMenu().getCarried();
                        if (!cursorStack.isEmpty()) {
                            ClientPlayNetworking.send(new C2SDoubleClickQuickStorePayload());
                            lastClickTime = 0;
                            lastClickX = -1;
                            lastClickY = -1;
                            return true;
                        }
                    } else {
                        ClientPlayNetworking.send(new QuickTransferPayload(clickedSlot.getContainerSlot(), isWarehouseSlot && !isUpgradeSlot, isUpgradeSlot));
                        lastClickTime = currentTime;
                        lastClickX = mouseX;
                        lastClickY = mouseY;
                        return true;
                    }
                }
            } else {
                lastClickTime = 0;
                lastClickX = -1;
                lastClickY = -1;
            }

            // Normal Left/Right click on Warehouse or Upgrade slot
            if ((isWarehouseSlot || isUpgradeSlot) && (button == 0 || button == 1)) {
                // 按需同步下客户端只持有可见窗口，不具备“从整座仓库取出物品”的能力，
                // 因此这里不再做本地乐观更新：一律交给服务端执行，结果随下一次窗口推送回来。
                // 带上物品 key 是必要的 —— 窗口内容可能在请求往返期间发生变化。
                WarehouseStackKey clickedKey = null;
                if (!isUpgradeSlot) {
                    ItemStack clicked = clickedSlot.getItem();
                    if (!clicked.isEmpty()) {
                        clickedKey = new ItemWarehouseKey(clicked);
                    }
                }
                ClientPlayNetworking.send(new C2SClickWarehouseSlotPayload(
                        clickedSlot.getContainerSlot(), button, isUpgradeSlot, clickedKey));
                lastClickTime = 0;
                lastClickX = -1;
                lastClickY = -1;
                return true;
            }
        }

        FoldButtonLayout foldButton = getFoldButtonLayout(screenAccessor.portablestorage$getLeftPos(),
                screenAccessor.portablestorage$getTopPos(), screenAccessor.portablestorage$getImageHeight());
        if (foldButton.contains(mouseX, mouseY)) {
            if (button == 2) { 
                var loader = net.fabricmc.loader.api.FabricLoader.getInstance();
                boolean hasYacl = loader.isModLoaded("yet_another_config_lib_v3");
                if (hasYacl) {
                    ClientScreens.show(minecraft, YACLConfig.create(screen));
                } else {
                    if (minecraft.player != null) {
                        minecraft.player.sendSystemMessage(
                                net.minecraft.network.chat.Component.translatable("gui.portablestorage.yacl_missing"));
                    }
                }
                return true;
            }
            if (button == 0) { 
                boolean newFolded = !warehouse.isFolded();
                warehouse.setFolded(newFolded);
                WarehouseStateSync.sendSetting(WarehouseSetting.FOLD, newFolded ? 1 : 0);
                refreshAfterFoldChange();
                return true;
            }
        }

        if (WarehouseRenderer.isOverSharingStatus(mouseX, mouseY, screenAccessor.portablestorage$getLeftPos(),
                screenAccessor.portablestorage$getTopPos(), warehouse,
                screenAccessor.portablestorage$getImageHeight())) {
            if (button == 0) {
                ClientScreens.show(minecraft, YACLConfig.createSharingManagementScreen(screen, warehouse));
                return true;
            }
        }

        return handleSidebarAndScrollbars(mouseX, mouseY, button);
    }

    private boolean handleSidebarAndScrollbars(double mouseX, double mouseY, int button) {
        if (warehouse.isFolded()) return false;

        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        int x = screenAccessor.portablestorage$getLeftPos() + WarehouseConstants.getWarehouseXOffset();
        int y = screenAccessor.portablestorage$getTopPos()
                + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight);
        int bx = x + WarehouseConstants.getSidebarXOffset();
        int by = y + WarehouseConstants.getSidebarYOffset(warehouse.getVisibleRows(), imageHeight);
        int iconSpacing = WarehouseConstants.SIDEBAR_BUTTON_SIZE + WarehouseConstants.SIDEBAR_BUTTON_SPACING;

        if (isContainerInterface()) {
            boolean horizontal = ModConfig.storagePosition.isHorizontal();
            if (horizontal) bx += iconSpacing;
            else by += iconSpacing;
        }

        if (ModConfig.showSmallIcons) {
            boolean horizontal = ModConfig.storagePosition.isHorizontal();
            for (int i = 0; i < 5; i++) {
                int curX = horizontal ? bx + i * iconSpacing : bx;
                int curY = horizontal ? by : by + i * iconSpacing;

                if (mouseX >= curX && mouseX < curX + 18 && mouseY >= curY && mouseY < curY + 18) {
                    WarehouseSetting setting = WarehouseSetting.values()[i + 1]; 
                    int newVal = WarehouseStateSync.nextSidebarSettingValue(warehouse, setting);
                    WarehouseStateSync.applySetting(warehouse, setting, newVal);
                    WarehouseStateSync.sendSetting(setting, newVal);
                    return true;
                }
            }
        }

        boolean horizontal = ModConfig.storagePosition.isHorizontal();
        int craftingX = horizontal ? (bx + (ModConfig.showSmallIcons ? (iconSpacing * 5) : 0)) : bx;
        int craftingY = horizontal ? by : (by + (ModConfig.showSmallIcons ? (iconSpacing * 5) : 0));

        if (mouseX >= craftingX && mouseX < craftingX + 18 && mouseY >= craftingY && mouseY < craftingY + 18) {
            if (!warehouse.getUpgrade(com.portablestorage.upgrade.WorkbenchUpgrade.ID).isEmpty()) {
                if (screen instanceof com.portablestorage.screen.CraftingWarehouseScreen craftingScreen) {
                    craftingScreen.returnToInventoryScreen();
                } else {
                    ClientPlayNetworking.send(new OpenCraftingPayload());
                }
            }
            return true;
        }

        int pmX = x + WarehouseConstants.getPlusMinusXOffset();
        int pmY = y + WarehouseConstants.PLUS_MINUS_Y_OFFSET;
        if (mouseX >= pmX && mouseX < pmX + WarehouseConstants.TINY_BUTTON_SIZE && mouseY >= pmY
                && mouseY < pmY + WarehouseConstants.TINY_BUTTON_SIZE) {
            warehouse.setVisibleRows(warehouse.getVisibleRows() - 1);
            WarehouseStateSync.sendRowsDelta(-1);
            refreshScreen();
            return true;
        }
        if (mouseX >= pmX + WarehouseConstants.TINY_BUTTON_SIZE + WarehouseConstants.TINY_BUTTON_SPACING
                && mouseX < pmX + WarehouseConstants.TINY_BUTTON_SIZE * 2 + WarehouseConstants.TINY_BUTTON_SPACING
                && mouseY >= pmY && mouseY < pmY + WarehouseConstants.TINY_BUTTON_SIZE) {
            warehouse.setVisibleRows(warehouse.getVisibleRows() + 1);
            WarehouseStateSync.sendRowsDelta(1);
            refreshScreen();
            return true;
        }

        int sx = x + WarehouseConstants.getScrollbarXOffset();
        int sy = y + WarehouseConstants.SCROLLBAR_Y_OFFSET;
        int sh = warehouse.getVisibleRows() * WarehouseConstants.SLOT_SIZE - WarehouseConstants.SCROLLBAR_PADDING;
        if (mouseX >= sx && mouseX <= sx + WarehouseConstants.SCROLLBAR_WIDTH && mouseY >= sy && mouseY <= sy + sh) {
            this.isDraggingScrollbar = true;
            updateScrollFromMouse(mouseY);
            return true;
        }

        int usx = x + WarehouseConstants.UPGRADE_SCROLLBAR_X_OFFSET;
        if (mouseX >= usx && mouseX <= usx + WarehouseConstants.SCROLLBAR_WIDTH && mouseY >= sy && mouseY <= sy + sh) {
            this.isDraggingUpgradeScrollbar = true;
            updateUpgradeScrollFromMouse(mouseY);
            return true;
        }

        return false;
    }

    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (!shouldShow() || warehouse.isFolded()) return false;

        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        int warehouseX = screenAccessor.portablestorage$getLeftPos() + WarehouseConstants.getWarehouseXOffset();
        int warehouseY = screenAccessor.portablestorage$getTopPos()
                + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight);
        int warehouseHeight = WarehouseConstants.WAREHOUSE_TITLE_HEIGHT
                + warehouse.getVisibleRows() * WarehouseConstants.SLOT_SIZE;

        int upgradeColumnWidth = WarehouseConstants.getUpgradeColumnWidth();
        int delta = (int) Math.signum(scrollY);

        if (mouseX >= warehouseX && mouseX < warehouseX + upgradeColumnWidth && mouseY >= warehouseY
                && mouseY < warehouseY + warehouseHeight) {
            warehouse.setUpgradeScrollOffset(warehouse.getUpgradeScrollOffset() - delta);
            WarehouseStateSync.sendUpgradeScrollDelta(delta);
            return true;
        }

        if (mouseX >= warehouseX + upgradeColumnWidth && mouseX < warehouseX + WarehouseConstants.getWarehouseWidth()
                && mouseY >= warehouseY && mouseY < warehouseY + warehouseHeight) {
            warehouse.setScrollOffset(warehouse.getScrollOffset() - delta);
            WarehouseStateSync.sendScrollDelta(delta);
            return true;
        }
        return false;
    }

    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (shouldShow()) {
            if (this.isDraggingScrollbar) {
                updateScrollFromMouse(mouseY);
                return true;
            }
            if (this.isDraggingUpgradeScrollbar) {
                updateUpgradeScrollFromMouse(mouseY);
                return true;
            }
        }
        return false;
    }

    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        this.isDraggingScrollbar = false;
        this.isDraggingUpgradeScrollbar = false;
        return false;
    }

    public boolean keyPressed(KeyEvent event) {
        if (this.searchBox != null) {
            SearchInputPolicy.KeyAction action = SearchInputPolicy.resolveKeyAction(
                    this.searchBox.isVisible(), this.searchBox.active, this.searchBox.isFocused(), event.key());
            if (action == SearchInputPolicy.KeyAction.UNFOCUS) {
                dropSearchFocus();
                CompatibilityDebug.log("search", () -> "escape unfocused warehouse search box");
                return true;
            }
            if (action == SearchInputPolicy.KeyAction.FORWARD_AND_CONSUME) {
                this.searchBox.keyPressed(event);
                CompatibilityDebug.log("search", () -> "consumed key " + event.key() + " while warehouse search box was focused");
                return true;
            }
        }

        if (shouldShow() && !warehouse.isFolded()) {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft.options.keyDrop.matches(event)) {
                Slot hSlot = ((AbstractContainerScreenAccessor) screen).portablestorage$getHoveredSlot();
                if (hSlot != null && hSlot.container instanceof PlayerWarehouse && hSlot.hasItem()) {
                    ItemStack stack = hSlot.getItem();
                    if (WarehouseManager.isVirtualFluid(stack.getItem())) {
                        return true;
                    }
                    boolean dropFullStack = InputConstants.isKeyDown(InputConstants.KEY_LCONTROL);
                    // 丢弃请求走“窗口内槽位”语义：服务端也是按窗口解析的，
                    // 因此这里不需要（也不能）再叠加服务端下发的 scrollOffset。
                    ClientPlayNetworking.send(new C2SDropWarehouseItemPayload(hSlot.getContainerSlot(), dropFullStack));
                    return true;
                }
            }
        }
        return false;
    }

    private Slot getHoveredSlot(double mouseX, double mouseY) {
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        for (Slot slot : screen.getMenu().slots) {
            int slotX = screenAccessor.portablestorage$getLeftPos() + slot.x;
            int slotY = screenAccessor.portablestorage$getTopPos() + slot.y;
            if (mouseX >= slotX && mouseX < slotX + 16 && mouseY >= slotY && mouseY < slotY + 16) {
                return slot;
            }
        }
        return null;
    }

    private void updateUpgradeScrollFromMouse(double mouseY) {
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        int scrollbarY = screenAccessor.portablestorage$getTopPos()
                + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight)
                + WarehouseConstants.SCROLLBAR_Y_OFFSET;
        int scrollbarHeight = warehouse.getVisibleRows() * WarehouseConstants.SLOT_SIZE
                - WarehouseConstants.SCROLLBAR_PADDING;
        int totalUpgrades = com.portablestorage.upgrade.UpgradeRegistry.getUpgradeCount();
        int visibleRows = warehouse.getVisibleRows();
        int maxOffset = Math.max(0, totalUpgrades - visibleRows);

        if (maxOffset > 0) {
            int thumbHeight = Math.max(10, (int) (scrollbarHeight * ((float) visibleRows / totalUpgrades)));
            double relativeY = Math.clamp(mouseY - scrollbarY - thumbHeight / 2.0, 0, scrollbarHeight - thumbHeight);
            int newOffset = (int) Math.round((relativeY * maxOffset) / (scrollbarHeight - thumbHeight));
            if (newOffset != warehouse.getUpgradeScrollOffset()) {
                int delta = warehouse.getUpgradeScrollOffset() - newOffset;
                warehouse.setUpgradeScrollOffset(newOffset);
                WarehouseStateSync.sendUpgradeScrollDelta(delta);
            }
        }
    }

    private void updateScrollFromMouse(double mouseY) {
        AbstractContainerScreenAccessor screenAccessor = (AbstractContainerScreenAccessor) screen;
        int imageHeight = screenAccessor.portablestorage$getImageHeight();
        int scrollbarY = screenAccessor.portablestorage$getTopPos()
                + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight)
                + WarehouseConstants.SCROLLBAR_Y_OFFSET;
        int scrollbarHeight = warehouse.getVisibleRows() * WarehouseConstants.SLOT_SIZE
                - WarehouseConstants.SCROLLBAR_PADDING;
        int totalRows = (int) Math.ceil(warehouse.totalDisplayEntries() / (double) WarehouseConstants.SLOTS_PER_ROW);
        int visibleRows = warehouse.getVisibleRows();
        int maxOffset = Math.max(0, totalRows - visibleRows);

        if (maxOffset > 0) {
            int thumbHeight = Math.max(10, (int) (scrollbarHeight * ((float) visibleRows / totalRows)));
            double relativeY = Math.clamp(mouseY - scrollbarY - thumbHeight / 2.0, 0, scrollbarHeight - thumbHeight);
            int newOffset = (int) Math.round((relativeY * maxOffset) / (scrollbarHeight - thumbHeight));
            if (newOffset != warehouse.getScrollOffset()) {
                int delta = warehouse.getScrollOffset() - newOffset;
                warehouse.setScrollOffset(newOffset);
                WarehouseStateSync.sendScrollDelta(delta);
            }
        }
    }

    public void removed() {
        if (pendingSearchText != null) {
            sendSearchTextToServer(pendingSearchText);
            pendingSearchText = null;
        }
        if (ModConfig.autoFoldOnClose && warehouse.isEnabled() && !warehouse.isFolded()) {
            PortableStorageClient.requestAutoFoldAfterScreenClose(warehouse);
        }
        if (warehouse.isFrozen()) {
            warehouse.setFrozen(false);
            ClientPlayNetworking.send(new C2SUpdateFrozenStatePayload(false));
        }
    }

    private boolean isMouseOverSearchClear(double mouseX, double mouseY) {
        if (searchBox == null || !searchBox.isVisible() || !searchBox.active) return false;
        AbstractContainerScreenAccessor a = (AbstractContainerScreenAccessor) screen;
        int leftPos = a.portablestorage$getLeftPos();
        int topPos = a.portablestorage$getTopPos();
        int imageHeight = a.portablestorage$getImageHeight();
        int wx = leftPos + WarehouseConstants.getWarehouseXOffset();
        int wy = topPos + WarehouseConstants.getWarehouseYOffset(warehouse.getVisibleRows(), imageHeight, warehouse.isFolded());
        int clearLeft = wx + WarehouseConstants.getSearchBoxXOffset() + WarehouseConstants.SEARCH_BOX_WIDTH - WarehouseConstants.SEARCH_BOX_INNER_OFFSET - WarehouseConstants.SEARCH_CLEAR_ZONE_WIDTH;
        int clearTop = wy + WarehouseConstants.SEARCH_BOX_Y_OFFSET + WarehouseConstants.SEARCH_BOX_INNER_OFFSET;
        int clearH = WarehouseConstants.SEARCH_BOX_HEIGHT - WarehouseConstants.SEARCH_BOX_INNER_OFFSET * 2;
        return mouseX >= clearLeft && mouseX < clearLeft + WarehouseConstants.SEARCH_CLEAR_ZONE_WIDTH && mouseY >= clearTop && mouseY < clearTop + clearH;
    }

    private void clearSearch() {
        if (searchBox != null) searchBox.setValue("");
        else warehouse.setSearchText("");
        pendingSearchText = null;
        lastSearchUpdateTime = System.currentTimeMillis();
        sendSearchTextToServer("");
    }

    /**
     * 点击搜索框之外时取消搜索框焦点，避免退出搜索状态后仍持续拦截键盘输入。
     */
    private void unfocusSearchIfNeeded(double mouseX, double mouseY) {
        if (this.searchBox == null) return;
        boolean mouseOverSearch = this.searchBox.isVisible() && this.searchBox.isMouseOver(mouseX, mouseY);
        if (!SearchInputPolicy.shouldUnfocusOnClickOutside(
                this.searchBox.isVisible(), this.searchBox.active, this.searchBox.isFocused(), mouseOverSearch)) {
            return;
        }
        dropSearchFocus();
        CompatibilityDebug.log("search", () -> "click outside unfocused warehouse search box");
    }

    /** 供屏幕级别的鼠标处理调用：点击搜索框外时取消焦点。 */
    public void dropSearchFocusIfClickedOutside(double mouseX, double mouseY) {
        unfocusSearchIfNeeded(mouseX, mouseY);
    }

    private void dropSearchFocus() {
        if (this.searchBox != null) {
            this.searchBox.setFocused(false);
        }
        if (screen != null && screen.getFocused() == this.searchBox) {
            screen.setFocused(null);
        }
    }

    private static void sendSearchTextToServer(String text) {
        WarehouseStateSync.sendSearchText(text);
    }
}