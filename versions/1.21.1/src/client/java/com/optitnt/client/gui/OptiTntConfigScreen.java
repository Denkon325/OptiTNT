package com.optitnt.client.gui;

import com.optitnt.config.OptiTntConfig;
import com.optitnt.config.OptiTntPreset;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Main configuration screen for OptiTNT on MC 1.21.1 (opened from Mod Menu).
 */
public final class OptiTntConfigScreen extends Screen {
	private final Screen parent;
	private HeaderAndFooterLayout layout;
	private OptiTntConfig draft;
	private ConfigListWidget list;

	public OptiTntConfigScreen(Screen parent) {
		super(Component.translatable("optitnt.config.title"));
		this.parent = parent;
		this.draft = OptiTntConfig.get().copy();
	}

	@Override
	protected void init() {
		this.layout = new HeaderAndFooterLayout(this);
		this.layout.addTitleHeader(this.title, this.font);

		this.list = this.layout.addToContents(new ConfigListWidget(this.minecraft, this.font, this.width, this.layout, 26));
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
		if (this.minecraft != null) {
			this.minecraft.setScreen(this.parent);
		}
	}

	private void populateBasicEntries() {
		list.addCategory("optitnt.config.cat.quick");

		list.addToggle("optitnt.config.enabled", "optitnt.config.enabled.tip",
				draft.enabled, v -> draft.enabled = v);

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
				.width(ConfigListWidget.ROW_WIDTH)
				.build();
		list.addWidget(presetBtn);

		list.addCategory("optitnt.config.cat.basic");

		list.addFloatSlider("optitnt.config.particle_intensity", "optitnt.config.particle_intensity.tip",
				0.0F, 3.0F, 0.05F, draft.particleIntensity,
				v -> Math.round(v * 100.0F) + "%", v -> draft.particleIntensity = v);

		list.addToggle("optitnt.config.smart_governor", "optitnt.config.smart_governor.tip",
				draft.smartParticleGovernor, v -> draft.smartParticleGovernor = v);

		list.addCycle("optitnt.config.drop_mode", "optitnt.config.drop_mode.tip",
				List.of("LIMITED", "NONE"), draft.massDropMode,
				mode -> Component.translatable("optitnt.config.drop_mode." + mode.toLowerCase()),
				v -> draft.massDropMode = v);

		list.addIntSlider("optitnt.config.max_visual_tnt", "optitnt.config.max_visual_tnt.tip",
				0, 2000, draft.maxVisualTntCount,
				String::valueOf, v -> draft.maxVisualTntCount = v);

		list.addCategory("optitnt.config.cat.advanced_link");

		Button advancedBtn = Button.builder(
						Component.translatable("optitnt.config.open_advanced").withStyle(ChatFormatting.GOLD),
						btn -> {
							if (this.minecraft != null) {
								this.minecraft.setScreen(new OptiTntAdvancedConfigScreen(this, this.draft));
							}
						})
				.tooltip(Tooltip.create(Component.translatable("optitnt.config.open_advanced.tip")))
				.width(ConfigListWidget.ROW_WIDTH)
				.build();
		list.addWidget(advancedBtn);
	}
}
