package com.optitnt.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;

/**
 * Command argument adapter for Minecraft 26.3.
 */
final class CommandArgumentCompat {
	private CommandArgumentCompat() {
	}

	static ArgumentType<Integer> integer(int min, int max) {
		return IntegerArgumentType.integer(min, max);
	}

	static int getInteger(CommandContext<?> ctx, String name) {
		return IntegerArgumentType.getInteger(ctx, name);
	}
}
