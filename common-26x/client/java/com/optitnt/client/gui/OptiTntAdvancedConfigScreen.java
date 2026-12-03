package com.optitnt.client.gui;

import com.optitnt.client.compat.ClientVersionCompat;
import com.optitnt.config.OptiTntConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Full technical configuration sub-screen ("Advanced Settings") for power users.
 * Mutates the shared draft config owned by OptiTntConfigScreen.
 */
public final class OptiTntAdvancedConfigScreen extends Screen {
	private final Screen parent;
	private final OptiTntConfig draft;
	private HeaderAndFooterLayout layout;
	private AdvancedConfigList list;

	public OptiTntAdvancedConfigScreen(Screen parent, OptiTntConfig sharedDraft) {
		super(Component.translatable("optitnt.config.advanced.title"));
		this.parent = parent;
		this.draft = sharedDraft;
	}

	@Override
	protected void init() {
		this.layout = new HeaderAndFooterLayout(this);
		this.layout.addTitleHeader(this.title, this.font);

		this.list = this.layout.addToContents(new AdvancedConfigList(this.minecraft, this.width, this.layout));
		populateEntries();

		LinearLayout footer = this.layout.addToFooter(LinearLayout.horizontal().spacing(8));
		footer.addChild(Button.builder(CommonComponents.GUI_DONE, btn -> this.onClose())
				.width(160).build());

		this.layout.visitWidgets(this::addRenderableWidget);
		this.repositionElements();
	}

	@Override
	protected void repositionElements() {
		if (this.layout != null) {
			this.layout.arrangeElements();
		}
		if (this.list != null && this.layout != null) {
			this.list.updateSize(this.width, this.layout);
		}
	}

	@Override
	public void onClose() {
		ClientVersionCompat.setScreen(this.minecraft, this.parent);
	}

	private void populateEntries() {
		// === Section 1: General & Radar ===
		list.addCategory("optitnt.config.cat.general");
		list.addToggle("optitnt.config.optimize_vanilla", "optitnt.config.optimize_vanilla.tip",
				draft.optimizeVanillaExplosions, v -> draft.optimizeVanillaExplosions = v);
		list.addToggle("optitnt.config.radar_enabled", "optitnt.config.radar_enabled.tip",
				draft.radarEnabled, v -> draft.radarEnabled = v);
		list.addIntSlider("optitnt.config.radar_radius", "optitnt.config.radar_radius.tip",
				2, 24, draft.radarRadius, v -> v + " blk", v -> draft.radarRadius = v);
		list.addIntSlider("optitnt.config.radar_threshold", "optitnt.config.radar_threshold.tip",
				2, 128, draft.radarThreshold, v -> v + " TNT", v -> draft.radarThreshold = v);
		list.addIntSlider("optitnt.config.entity_threshold", "optitnt.config.entity_threshold.tip",
				4, 256, draft.entityThreshold, v -> v + " TNT", v -> draft.entityThreshold = v);
		list.addToggle("optitnt.config.preserve_contraptions", "optitnt.config.preserve_contraptions.tip",
				draft.preserveRedstoneContraptions, v -> draft.preserveRedstoneContraptions = v);
		list.addIntSlider("optitnt.config.contraption_limit", "optitnt.config.contraption_limit.tip",
				32, 512, draft.redstoneContraptionLimit, v -> v + " TNT", v -> draft.redstoneContraptionLimit = v);

		// === Section 2: Particles & Smart Governor ===
		list.addCategory("optitnt.config.cat.particles");
		list.addFloatSlider("optitnt.config.particle_intensity", "optitnt.config.particle_intensity.tip",
				0.0F, 3.0F, 0.05F, draft.particleIntensity,
				v -> Math.round(v * 100.0F) + "%", v -> draft.particleIntensity = v);
		list.addIntSlider("optitnt.config.max_particles_tick", "optitnt.config.max_particles_tick.tip",
				0, 1500, draft.maxExplosionParticlesPerTick,
				v -> v + "/t", v -> draft.maxExplosionParticlesPerTick = v);
		list.addToggle("optitnt.config.smart_governor", "optitnt.config.smart_governor.tip",
				draft.smartParticleGovernor, v -> draft.smartParticleGovernor = v);
		list.addIntSlider("optitnt.config.smart_active_limit", "optitnt.config.smart_active_limit.tip",
				300, 5000, draft.smartParticleActiveLimit,
				String::valueOf, v -> draft.smartParticleActiveLimit = v);
		list.addIntSlider("optitnt.config.smart_target_fps", "optitnt.config.smart_target_fps.tip",
				20, 120, draft.smartParticleTargetFps,
				v -> v + " FPS", v -> draft.smartParticleTargetFps = v);
		list.addToggle("optitnt.config.fuse_smoke", "optitnt.config.fuse_smoke.tip",
				draft.fuseSmokeParticles, v -> draft.fuseSmokeParticles = v);
		list.addIntSlider("optitnt.config.max_sounds_tick", "optitnt.config.max_sounds_tick.tip",
				0, 16, draft.maxSoundsPerTick,
				v -> v + "/t", v -> draft.maxSoundsPerTick = v);

		// === Section 3: Performance & Budgets ===
		list.addCategory("optitnt.config.cat.performance");
		list.addFloatSlider("optitnt.config.cpu_budget", "optitnt.config.cpu_budget.tip",
				1.0F, 30.0F, 0.5F, (float) draft.maxExplosionBudgetMs,
				v -> String.format("%.1f ms", v), v -> draft.maxExplosionBudgetMs = v);
		list.addIntSlider("optitnt.config.max_visual_tnt", "optitnt.config.max_visual_tnt.tip",
				0, 2000, draft.maxVisualTntCount,
				String::valueOf, v -> draft.maxVisualTntCount = v);
		list.addIntSlider("optitnt.config.section_syncs_tick", "optitnt.config.section_syncs_tick.tip",
				4, 128, draft.maxSectionSyncsPerTick,
				v -> v + "/t", v -> draft.maxSectionSyncsPerTick = v);
		list.addFloatSlider("optitnt.config.dedup_cluster", "optitnt.config.dedup_cluster.tip",
				0.25F, 2.0F, 0.05F, (float) draft.dedupClusterSize,
				v -> String.format("%.2f blk", v), v -> draft.dedupClusterSize = v);
		list.addIntSlider("optitnt.config.max_virtual_tnt", "optitnt.config.max_virtual_tnt.tip",
				10_000, 250_000, draft.maxVirtualTnt,
				v -> (v / 1000) + "k", v -> draft.maxVirtualTnt = (v / 5000) * 5000);

		// === Section 4: Drops & World ===
		list.addCategory("optitnt.config.cat.world");
		list.addCycle("optitnt.config.drop_mode", "optitnt.config.drop_mode.tip",
				List.of("LIMITED", "REDUCED", "NONE"), draft.massDropMode,
				mode -> Component.translatable("optitnt.config.drop_mode." + mode.toLowerCase()),
				v -> draft.massDropMode = v);
		list.addFloatSlider("optitnt.config.drop_chance", "optitnt.config.drop_chance.tip",
				0.0F, 0.5F, 0.01F, draft.massDropChance,
				v -> Math.round(v * 100.0F) + "%", v -> draft.massDropChance = v);
		list.addIntSlider("optitnt.config.max_drops_sec", "optitnt.config.max_drops_sec.tip",
				0, 256, draft.maxDropsPerSecond,
				v -> v + "/s", v -> draft.maxDropsPerSecond = v);
		list.addIntSlider("optitnt.config.border_budget", "optitnt.config.border_budget.tip",
				0, 1024, draft.borderUpdateBudgetPerTick,
				v -> v + "/t", v -> draft.borderUpdateBudgetPerTick = v);
		list.addIntSlider("optitnt.config.light_budget", "optitnt.config.light_budget.tip",
				0, 2048, draft.lightUpdateBudgetPerTick,
				v -> v + "/t", v -> draft.lightUpdateBudgetPerTick = v);
	}

	private final class AdvancedConfigList extends ContainerObjectSelectionList<AdvEntry> {
		private static final int ROW_WIDTH = 310;

		AdvancedConfigList(Minecraft mc, int width, HeaderAndFooterLayout layout) {
			super(mc, width, layout.getContentHeight(), layout.getHeaderHeight(), 25);
		}

		@Override
		public int getRowWidth() {
			return ROW_WIDTH;
		}

		void addCategory(String langKey) {
			this.addEntry(new CategoryEntry(Component.translatable(langKey).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)));
		}

		void addToggle(String labelKey, String tipKey, boolean initial, Consumer<Boolean> onChange) {
			CycleButton<Boolean> widget = CycleButton.onOffBuilder(initial)
					.withTooltip(val -> Tooltip.create(Component.translatable(tipKey)))
					.create(0, 0, ROW_WIDTH, 20, Component.translatable(labelKey), (btn, val) -> onChange.accept(val));
			this.addEntry(new WidgetEntry(widget));
		}

		<T> void addCycle(String labelKey, String tipKey, List<T> values, T initial,
		                  Function<T, Component> valueFormatter, Consumer<T> onChange) {
			CycleButton<T> widget = CycleButton.builder(valueFormatter, initial)
					.withValues(values)
					.withTooltip(val -> Tooltip.create(Component.translatable(tipKey)))
					.create(0, 0, ROW_WIDTH, 20, Component.translatable(labelKey), (btn, val) -> onChange.accept(val));
			this.addEntry(new WidgetEntry(widget));
		}

		void addIntSlider(String labelKey, String tipKey, int min, int max, int initial,
		                  Function<Integer, String> formatter, Consumer<Integer> onChange) {
			OptiTntConfigScreen.IntSlider widget = new OptiTntConfigScreen.IntSlider(
					ROW_WIDTH, labelKey, min, max, initial, formatter, onChange);
			widget.setTooltip(Tooltip.create(Component.translatable(tipKey)));
			this.addEntry(new WidgetEntry(widget));
		}

		void addFloatSlider(String labelKey, String tipKey, float min, float max, float step, float initial,
		                    Function<Float, String> formatter, Consumer<Float> onChange) {
			OptiTntConfigScreen.FloatSlider widget = new OptiTntConfigScreen.FloatSlider(
					ROW_WIDTH, labelKey, min, max, step, initial, formatter, onChange);
			widget.setTooltip(Tooltip.create(Component.translatable(tipKey)));
			this.addEntry(new WidgetEntry(widget));
		}
	}

	private abstract static class AdvEntry extends ContainerObjectSelectionList.Entry<AdvEntry> {
	}

	private final class CategoryEntry extends AdvEntry {
		private final Component title;

		CategoryEntry(Component title) {
			this.title = title;
		}

		@Override
		public void extractContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
			graphics.centeredText(font, this.title, this.getContentXMiddle(), this.getContentY() + 6, 0xFFFFFFFF);
		}

		@Override
		public List<? extends GuiEventListener> children() {
			return List.of();
		}

		@Override
		public List<? extends NarratableEntry> narratables() {
			return List.of();
		}
	}

	private static final class WidgetEntry extends AdvEntry {
		private final AbstractWidget widget;

		WidgetEntry(AbstractWidget widget) {
			this.widget = widget;
		}

		@Override
		public void extractContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
			this.widget.setX(this.getContentX());
			this.widget.setY(this.getContentY());
			this.widget.setWidth(this.getContentWidth());
			this.widget.extractRenderState(graphics, mouseX, mouseY, partialTick);
		}

		@Override
		public List<? extends GuiEventListener> children() {
			return List.of(this.widget);
		}

		@Override
		public List<? extends NarratableEntry> narratables() {
			return List.of(this.widget);
		}
	}
}
