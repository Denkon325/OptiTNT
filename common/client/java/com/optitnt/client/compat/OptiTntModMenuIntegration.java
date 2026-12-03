package com.optitnt.client.compat;

import com.optitnt.client.gui.OptiTntConfigScreen;
import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

public final class OptiTntModMenuIntegration implements ModMenuApi {
	@Override
	public ConfigScreenFactory<?> getModConfigScreenFactory() {
		return OptiTntConfigScreen::new;
	}
}
