package com.optitnt.client.gui;

import com.optitnt.client.compat.ClientVersionCompat;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Shared scrollable configuration list and sliders for MC 26.x config screens.
 */
final class ConfigListWidget extends ContainerObjectSelectionList<ConfigListWidget.ConfigEntry> {
	static final int ROW_WIDTH = 310;
	private final Font font;

	ConfigListWidget(Minecraft mc, Font font, int width, HeaderAndFooterLayout layout, int itemHeight) {
		super(mc, width, layout.getContentHeight(), layout.getHeaderHeight(), itemHeight);
		this.font = font;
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

	abstract static class ConfigEntry extends ClientVersionCompat.CompatListEntry<ConfigEntry> {
	}

	private final class CategoryEntry extends ConfigEntry {
		private final Component title;

		CategoryEntry(Component title) {
			this.title = title;
		}

		@Override
		protected void extractCompatContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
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

	private static final class WidgetEntry extends ConfigEntry {
		private final AbstractWidget widget;

		WidgetEntry(AbstractWidget widget) {
			this.widget = widget;
		}

		@Override
		protected void extractCompatContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
			this.widget.setX(this.getContentX());
			this.widget.setY(this.getContentY());
			this.widget.setWidth(this.getContentWidth());
			ClientVersionCompat.extractWidgetRenderState(this.widget, graphics, mouseX, mouseY, partialTick);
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

	private static final class IntSlider extends AbstractSliderButton {
		private final String labelKey;
		private final int min;
		private final int max;
		private final Function<Integer, String> formatter;
		private final Consumer<Integer> onChange;

		IntSlider(int width, String labelKey, int min, int max, int initial,
		          Function<Integer, String> formatter, Consumer<Integer> onChange) {
			super(0, 0, width, 20, CommonComponents.EMPTY,
					(double) (Math.clamp(initial, min, max) - min) / (double) Math.max(1, max - min));
			this.labelKey = labelKey;
			this.min = min;
			this.max = max;
			this.formatter = formatter;
			this.onChange = onChange;
			updateMessage();
		}

		private int currentInt() {
			return Math.clamp((int) Math.round(min + value * (max - min)), min, max);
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

	private static final class FloatSlider extends AbstractSliderButton {
		private final String labelKey;
		private final float min;
		private final float max;
		private final float step;
		private final Function<Float, String> formatter;
		private final Consumer<Float> onChange;

		FloatSlider(int width, String labelKey, float min, float max, float step, float initial,
		            Function<Float, String> formatter, Consumer<Float> onChange) {
			super(0, 0, width, 20, CommonComponents.EMPTY,
					(Math.clamp(initial, min, max) - min) / Math.max(1.0E-4F, max - min));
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
			return Math.clamp(snapped, min, max);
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
