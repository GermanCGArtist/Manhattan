package dev.manhattan.fleet.mc;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;

/** The kinds of command arguments used here: Brigadier's own in 26.3. */
public final class Args {
    private Args() {}

    public static ArgumentType<String> word() { return StringArgumentType.word(); }
    public static ArgumentType<String> string() { return StringArgumentType.string(); }
    public static ArgumentType<String> greedyString() { return StringArgumentType.greedyString(); }
    public static ArgumentType<Integer> integer() { return IntegerArgumentType.integer(); }
    public static ArgumentType<Integer> integer(int min) { return IntegerArgumentType.integer(min); }
    public static ArgumentType<Integer> integer(int min, int max) { return IntegerArgumentType.integer(min, max); }

    /** Suggests these words. */
    public static SuggestionProvider<CommandSourceStack> oneOf(String... words) { return (c, b) -> SharedSuggestionProvider.suggest(words, b); }
}
