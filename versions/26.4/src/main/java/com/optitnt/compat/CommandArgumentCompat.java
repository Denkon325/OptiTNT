package com.optitnt.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.arguments.IntegerArgument;

/**
 * Command argument adapter for Minecraft 26.4 (uses vanilla SerializableArgument wrappers).
 */
final class CommandArgumentCompat {
	private CommandArgumentCompat() {
	}

	static ArgumentType<Integer> integer(int min, int max) {
		return IntegerArgument.integer(min, max);
	}

	static int getInteger(CommandContext<?> ctx, String name) {
		return IntegerArgument.getInteger(ctx, name);
	}
}
