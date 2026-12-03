package com.optitnt.client.gui;

import com.optitnt.client.compat.ClientVersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.config.OptiTntPreset;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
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
import net.minecraft.util.Mth;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Simple, user-friendly main configuration screen for OptiTNT (opened from Mod Menu).
 * Offers one-click performance presets, essential everyday controls, and an "Advanced Settings..."
 * sub-screen for fine-tuning every technical parameter.
 */
public final class OptiTntConfigScreen extends Screen {
	private final Screen parent;
	private HeaderAndFooterLayout layout;
	private OptiTntConfig draft;
	private SimpleConfigList list;

	public OptiTntConfigScreen(Screen parent) {
		super(Component.translatable("optitnt.config.title"));
		this.parent = parent;
		this.draft = OptiTntConfig.get().copy();
	}

	@Override
	protected void init() {
		this.layout = new HeaderAndFooterLayout(this);
		this.layout.addTitleHeader(this.title, this.font);

		this.list = this.layout.addToContents(new SimpleConfigList(this.minecraft, this.width, this.layout));
		populateBasicEntries();

		LinearLayout footer = this.layout.addToFooter(LinearLayout.horizontal().spacing(8));
		footer.addChild(Button.builder(Component.translatable("optitnt.config.reset"), btn -> {
			this.draft = OptiTntConfig.createDefaults();
			this.rebuildWidgets();
		}).width(96).build());

		footer.addChild(Button.builder(CommonComponents.GUI_CANCEL, btn -> this.onClose())
				.width(96).build());

		footer.addChild(Button.builder(Component.translatable("optitnt.config.save"), btn -> {
			OptiTntConfig.setAndSave(this.draft);
			this.onClose();
		}).width(108).build());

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

	private void populateBasicEntries() {
		// === Quick Preset Section ===
		list.addCategory("optitnt.config.cat.quick");

		list.addToggle("optitnt.config.enabled", "optitnt.config.enabled.tip",
				draft.enabled, v -> draft.enabled = v);

		// Calculation mode cycle: ACCURATE, ACCURATE_WAVEFRONT, FAST
		list.addCycle("optitnt.config.sim_mode", "optitnt.config.sim_mode.tip",
				List.of("ACCURATE", "ACCURATE_WAVEFRONT", "FAST"), draft.simulationMode,
				mode -> {
					ChatFormatting color = switch (mode) {
						case "FAST" -> ChatFormatting.LIGHT_PURPLE;
						case "ACCURATE_WAVEFRONT" -> ChatFormatting.AQUA;
						default -> ChatFormatting.GREEN;
					};
					return Component.translatable("optitnt.config.sim_mode." + mode.toLowerCase()).withStyle(color);
				},
				v -> draft.simulationMode = v);

		// Preset selector button: cycles through curated presets and updates all sliders immediately
		OptiTntPreset currentPreset = OptiTntPreset.detect(draft);
		Component presetValueText = currentPreset != null
				? Component.translatable("optitnt.config.preset." + currentPreset.getId()).withStyle(ChatFormatting.AQUA)
				: Component.translatable("optitnt.config.preset.custom").withStyle(ChatFormatting.YELLOW);
		Component presetButtonLabel = Component.translatable("optitnt.config.preset")
				.append(": ")
				.append(presetValueText);

		Button presetBtn = Button.builder(presetButtonLabel, btn -> {
					OptiTntPreset detected = OptiTntPreset.detect(draft);
					OptiTntPreset[] all = OptiTntPreset.values();
					OptiTntPreset next = detected == null ? OptiTntPreset.BALANCED : all[(detected.ordinal() + 1) % all.length];
					next.applyTo(draft);
					this.rebuildWidgets();
				})
				.tooltip(Tooltip.create(Component.translatable(
						currentPreset != null
								? "optitnt.config.preset." + currentPreset.getId() + ".tip"
								: "optitnt.config.preset.custom.tip")))
				.width(SimpleConfigList.ROW_WIDTH)
				.build();
		list.addWidget(presetBtn);

		// === Essential Everyday Settings ===
		list.addCategory("optitnt.config.cat.basic");

		list.addFloatSlider("optitnt.config.particle_intensity", "optitnt.config.particle_intensity.tip",
				0.0F, 3.0F, 0.05F, draft.particleIntensity,
				v -> Math.round(v * 100.0F) + "%", v -> draft.particleIntensity = v);

		list.addToggle("optitnt.config.smart_governor", "optitnt.config.smart_governor.tip",
				draft.smartParticleGovernor, v -> draft.smartParticleGovernor = v);

		list.addCycle("optitnt.config.drop_mode", "optitnt.config.drop_mode.tip",
				List.of("LIMITED", "REDUCED", "NONE"), draft.massDropMode,
				mode -> Component.translatable("optitnt.config.drop_mode." + mode.toLowerCase()),
				v -> draft.massDropMode = v);

		list.addIntSlider("optitnt.config.max_visual_tnt", "optitnt.config.max_visual_tnt.tip",
				0, 2000, draft.maxVisualTntCount,
				String::valueOf, v -> draft.maxVisualTntCount = v);

		// === Advanced Settings Sub-Screen ===
		list.addCategory("optitnt.config.cat.advanced_link");

		Button advancedBtn = Button.builder(
						Component.translatable("optitnt.config.open_advanced").withStyle(ChatFormatting.GOLD),
						btn -> ClientVersionCompat.setScreen(this.minecraft, new OptiTntAdvancedConfigScreen(this, this.draft)))
				.tooltip(Tooltip.create(Component.translatable("optitnt.config.open_advanced.tip")))
				.width(SimpleConfigList.ROW_WIDTH)
				.build();
		list.addWidget(advancedBtn);
	}

	private final class SimpleConfigList extends ContainerObjectSelectionList<SimpleEntry> {
		static final int ROW_WIDTH = 310;

		SimpleConfigList(Minecraft mc, int width, HeaderAndFooterLayout layout) {
			super(mc, width, layout.getContentHeight(), layout.getHeaderHeight(), 26);
		}

		@Override
		public int getRowWidth() {
			return ROW_WIDTH;
		}

		void addCategory(String langKey) {
			this.addEntry(new CategoryEntry(Component.translatable(langKey).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)));
		}

		void addWidget(AbstractWidget widget) {
			this.addEntry(new WidgetEntry(widget));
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
			IntSlider widget = new IntSlider(ROW_WIDTH, labelKey, min, max, initial, formatter, onChange);
			widget.setTooltip(Tooltip.create(Component.translatable(tipKey)));
			this.addEntry(new WidgetEntry(widget));
		}

		void addFloatSlider(String labelKey, String tipKey, float min, float max, float step, float initial,
		                    Function<Float, String> formatter, Consumer<Float> onChange) {
			FloatSlider widget = new FloatSlider(ROW_WIDTH, labelKey, min, max, step, initial, formatter, onChange);
			widget.setTooltip(Tooltip.create(Component.translatable(tipKey)));
			this.addEntry(new WidgetEntry(widget));
		}
	}

	private abstract static class SimpleEntry extends ContainerObjectSelectionList.Entry<SimpleEntry> {
	}

	private final class CategoryEntry extends SimpleEntry {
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

	private static final class WidgetEntry extends SimpleEntry {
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

	static final class IntSlider extends AbstractSliderButton {
		private final String labelKey;
		private final int min;
		private final int max;
		private final Function<Integer, String> formatter;
		private final Consumer<Integer> onChange;

		IntSlider(int width, String labelKey, int min, int max, int initial,
		          Function<Integer, String> formatter, Consumer<Integer> onChange) {
			super(0, 0, width, 20, CommonComponents.EMPTY,
					(double) (Mth.clamp(initial, min, max) - min) / (double) Math.max(1, max - min));
			this.labelKey = labelKey;
			this.min = min;
			this.max = max;
			this.formatter = formatter;
			this.onChange = onChange;
			updateMessage();
		}

		private int currentInt() {
			return Mth.clamp((int) Math.round(min + value * (max - min)), min, max);
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.translatable(labelKey).append(": ").append(formatter.apply(currentInt())));
		}

		@Override
		protected void applyValue() {
			onChange.accept(currentInt());
		}
	}

	static final class FloatSlider extends AbstractSliderButton {
		private final String labelKey;
		private final float min;
		private final float max;
		private final float step;
		private final Function<Float, String> formatter;
		private final Consumer<Float> onChange;

		FloatSlider(int width, String labelKey, float min, float max, float step, float initial,
		            Function<Float, String> formatter, Consumer<Float> onChange) {
			super(0, 0, width, 20, CommonComponents.EMPTY,
					(Mth.clamp(initial, min, max) - min) / Math.max(1.0E-4F, max - min));
			this.labelKey = labelKey;
			this.min = min;
			this.max = max;
			this.step = step;
			this.formatter = formatter;
			this.onChange = onChange;
			updateMessage();
		}

		private float currentFloat() {
			float raw = (float) (min + value * (max - min));
			float snapped = Math.round(raw / step) * step;
			return Mth.clamp(snapped, min, max);
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.translatable(labelKey).append(": ").append(formatter.apply(currentFloat())));
		}

		@Override
		protected void applyValue() {
			onChange.accept(currentFloat());
		}
	}
}
