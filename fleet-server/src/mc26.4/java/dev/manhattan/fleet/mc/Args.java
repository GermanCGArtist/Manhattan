package dev.manhattan.fleet.mc;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestLiteralString;

/** The kinds of command arguments used here. 26.4 sends commands as data: Brigadier's own kinds compile, and crash when a world loads. */
public final class Args {
    private Args() {}

    public static ArgumentType<String> word() { return StringArgument.word(); }
    public static ArgumentType<String> string() { return StringArgument.string(); }
    public static ArgumentType<String> greedyString() { return StringArgument.greedyString(); }
    public static ArgumentType<Integer> integer() { return IntegerArgument.integer(); }
    public static ArgumentType<Integer> integer(int min) { return IntegerArgument.integer(min); }
    public static ArgumentType<Integer> integer(int min, int max) { return IntegerArgument.integer(min, max); }

    /** Suggests these words. (A lambda compiles too, and the world does not load.) */
    public static SuggestionProvider<CommandSourceStack> oneOf(String... words) { return SuggestLiteralString.suggestLiteral(words); }
}
