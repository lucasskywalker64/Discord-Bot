package com.github.lucasskywalker64.commands.general;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.GuildCommandCatalog;
import com.github.lucasskywalker64.commands.SubcommandModule;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

public class GeneralHelp implements SubcommandModule {

    private static final Logger log = LoggerFactory.getLogger(GeneralHelp.class);
    private static final String EMBED_TITLE = "Help";
    private static final String EMBED_TITLE_CONT = "Help (cont.)";
    private static final String CONTINUATION_SUFFIX = " (cont.)";
    private static final String ELLIPSIS = "...";
    private static final String TRUNCATED_FOOTER = "Some commands were omitted due to Discord message size limits.";
    private static final int MAX_FIELD_NAME_LENGTH = MessageEmbed.TITLE_MAX_LENGTH;
    private static final int MAX_FIELD_VALUE_LENGTH = MessageEmbed.VALUE_MAX_LENGTH;
    private static final int MAX_FIELDS_PER_EMBED = MessageEmbed.MAX_FIELD_AMOUNT;
    private static final int MAX_EMBED_CHARS = 4000;
    private static final int MAX_TOTAL_CHARS = MessageEmbed.EMBED_MAX_LENGTH_BOT;
    private static final int MAX_EMBEDS_PER_MESSAGE = 10;

    private final Supplier<GuildCommandCatalog> catalogProvider;

    public GeneralHelp(Supplier<GuildCommandCatalog> catalogProvider) {
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider");
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(
                GeneralPing.ROOT,
                null,
                new SubcommandData("help", "Displays a categorized list of commands"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        GuildCommandCatalog catalog = catalogProvider.get();
        List<SlashCommandData> roots = slashRoots(catalog.definitions());
        Guild guild = event.getGuild();
        return event.deferReply(true).submit()
                .thenCompose(hook -> resolveCommandIds(guild, context.guildId(), catalog, roots)
                        .thenCompose(commandIds -> hook.editOriginalEmbeds(buildEmbeds(roots, commandIds)).submit()));
    }

    static List<MessageEmbed> buildEmbeds(List<SlashCommandData> roots, Map<String, String> commandIds) {
        List<FieldSpec> fields = new ArrayList<>();
        for (SlashCommandData root : roots) {
            String rootTitle = formatRootTitle(root);
            String commandId = commandIds.get(root.getName());
            List<String> lines = formatRootLines(root, commandId);
            appendChunkedFields(fields, rootTitle, lines);
        }
        if (fields.isEmpty()) {
            return List.of(new EmbedBuilder()
                    .setTitle(EMBED_TITLE)
                    .setColor(Color.GREEN)
                    .setDescription("No commands are registered in this guild.")
                    .build());
        }
        return packEmbeds(fields);
    }

    private static List<SlashCommandData> slashRoots(List<CommandData> definitions) {
        return definitions.stream()
                .filter(SlashCommandData.class::isInstance)
                .map(SlashCommandData.class::cast)
                .sorted(Comparator.comparing(CommandData::getName))
                .toList();
    }

    private CompletionStage<Map<String, String>> resolveCommandIds(Guild guild, String guildId,
                                                                   GuildCommandCatalog catalog,
                                                                   List<SlashCommandData> roots) {
        Map<String, String> cached = catalog.commandIds(guildId);
        boolean allPresent = !roots.isEmpty() && roots.stream()
                .allMatch(root -> hasId(cached.get(root.getName())));
        if (allPresent || roots.isEmpty()) {
            return CompletableFuture.completedFuture(cached);
        }
        var retrieveAction = guild.retrieveCommands();
        if (retrieveAction == null) {
            return CompletableFuture.completedFuture(cached);
        }
        return retrieveAction.submit().handle((commands, failure) -> {
            if (failure != null) {
                log.warn("Failed to retrieve guild commands for help in guild {}; falling back to cached IDs",
                        guildId, failure);
                return cached;
            }
            Map<String, String> merged = new HashMap<>(cached);
            if (commands != null) {
                for (Command command : commands) {
                    if (command != null && command.getName() != null && !command.getName().isBlank()
                            && hasId(command.getId())) {
                        merged.putIfAbsent(command.getName(), command.getId());
                    }
                }
            }
            return Map.copyOf(merged);
        });
    }

    private static String formatRootTitle(SlashCommandData root) {
        String description = root.getDescription();
        String raw = description.isBlank()
                ? "/" + root.getName()
                : "/" + root.getName() + " - " + description;
        return truncate(raw, MAX_FIELD_NAME_LENGTH);
    }

    private static List<String> formatRootLines(SlashCommandData root, @Nullable String commandId) {
        List<String> lines = new ArrayList<>();

        List<SubcommandData> ungrouped = new ArrayList<>(root.getSubcommands());
        ungrouped.sort(Comparator.comparing(SubcommandData::getName));
        for (SubcommandData sub : ungrouped) {
            String mention = mention(root.getName(), null, sub.getName(), commandId);
            lines.add("- " + mention + descriptionSuffix(sub.getDescription()));
        }

        List<SubcommandGroupData> groups = new ArrayList<>(root.getSubcommandGroups());
        groups.sort(Comparator.comparing(SubcommandGroupData::getName));
        for (SubcommandGroupData group : groups) {
            if (!lines.isEmpty()) {
                lines.add("");
            }
            lines.add("[" + group.getName() + "]" + descriptionSuffix(group.getDescription()));

            List<SubcommandData> grouped = new ArrayList<>(group.getSubcommands());
            grouped.sort(Comparator.comparing(SubcommandData::getName));
            for (SubcommandData sub : grouped) {
                String mention = mention(root.getName(), group.getName(), sub.getName(), commandId);
                lines.add("  - " + mention + descriptionSuffix(sub.getDescription()));
            }
        }

        if (lines.isEmpty()) {
            lines.add("- " + mention(root.getName(), null, null, commandId));
        }
        return lines;
    }

    private static String mention(String root, @Nullable String group, @Nullable String subcommand,
                                  @Nullable String commandId) {
        StringBuilder path = new StringBuilder("/").append(root);
        if (group != null && !group.isBlank()) {
            path.append(' ').append(group);
        }
        if (subcommand != null && !subcommand.isBlank()) {
            path.append(' ').append(subcommand);
        }
        if (hasId(commandId)) {
            return "<" + path + ":" + commandId + ">";
        }
        return "`" + path + "`";
    }

    private static String descriptionSuffix(@Nullable String description) {
        return description == null || description.isBlank() ? "" : " - " + description;
    }

    private static void appendChunkedFields(List<FieldSpec> out, String title, List<String> lines) {
        String contTitle = truncate(title, MAX_FIELD_NAME_LENGTH - CONTINUATION_SUFFIX.length()) + CONTINUATION_SUFFIX;
        StringBuilder chunk = new StringBuilder();
        boolean firstChunk = true;

        for (String rawLine : lines) {
            String line = truncate(rawLine, MAX_FIELD_VALUE_LENGTH);
            if (chunk.isEmpty() && line.isEmpty()) {
                continue;
            }
            int projected = chunk.isEmpty() ? line.length() : chunk.length() + 1 + line.length();
            if (projected > MAX_FIELD_VALUE_LENGTH) {
                out.add(new FieldSpec(firstChunk ? title : contTitle, chunk.toString()));
                firstChunk = false;
                chunk.setLength(0);
                if (line.isEmpty()) {
                    continue;
                }
            }
            if (!chunk.isEmpty()) {
                chunk.append('\n');
            }
            chunk.append(line);
        }

        if (!chunk.isEmpty()) {
            out.add(new FieldSpec(firstChunk ? title : contTitle, chunk.toString()));
        }
    }

    private static List<MessageEmbed> packEmbeds(List<FieldSpec> fields) {
        int effectiveBudget = MAX_TOTAL_CHARS - TRUNCATED_FOOTER.length();
        List<MessageEmbed> embeds = new ArrayList<>();
        EmbedBuilder current = new EmbedBuilder().setTitle(EMBED_TITLE).setColor(Color.GREEN);
        int currentFields = 0;
        int currentChars = EMBED_TITLE.length();
        int totalChars = EMBED_TITLE.length();
        boolean truncated = false;

        for (FieldSpec field : fields) {
            int fieldChars = field.name().length() + field.value().length();
            boolean overflowsCurrent = currentFields >= MAX_FIELDS_PER_EMBED
                    || currentChars + fieldChars > MAX_EMBED_CHARS;
            if (overflowsCurrent && currentFields > 0) {
                if (embeds.size() + 1 >= MAX_EMBEDS_PER_MESSAGE
                        || totalChars + EMBED_TITLE_CONT.length() + fieldChars > effectiveBudget) {
                    truncated = true;
                    break;
                }
                embeds.add(current.build());
                current = new EmbedBuilder().setTitle(EMBED_TITLE_CONT).setColor(Color.GREEN);
                currentFields = 0;
                currentChars = EMBED_TITLE_CONT.length();
                totalChars += EMBED_TITLE_CONT.length();
            }
            if (totalChars + fieldChars > effectiveBudget) {
                truncated = true;
                break;
            }
            current.addField(field.name(), field.value(), false);
            currentFields++;
            currentChars += fieldChars;
            totalChars += fieldChars;
        }

        if (truncated) {
            current.setFooter(TRUNCATED_FOOTER);
        }
        if (currentFields > 0 || embeds.isEmpty()) {
            embeds.add(current.build());
        }
        return List.copyOf(embeds);
    }

    private static boolean hasId(@Nullable String id) {
        return id != null && !id.isBlank();
    }

    private static String truncate(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, Math.max(0, maxLength - ELLIPSIS.length())) + ELLIPSIS;
    }

    private record FieldSpec(String name, String value) {}
}
