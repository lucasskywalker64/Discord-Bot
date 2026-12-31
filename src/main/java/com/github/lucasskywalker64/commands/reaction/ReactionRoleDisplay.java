package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.ListQuery;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.MappingView;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.SettingsView;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class ReactionRoleDisplay implements SubcommandModule {

    private static final int MAX_FIELD_VALUE_LENGTH = MessageEmbed.VALUE_MAX_LENGTH;
    private static final int MAX_TOTAL_EMBED_CHARS = MessageEmbed.EMBED_MAX_LENGTH_BOT;
    private static final int MAX_EMBED_CHARS = 4000;
    private static final int MAX_FIELDS_PER_EMBED = MessageEmbed.MAX_FIELD_AMOUNT;
    private static final int MAX_EMBEDS_PER_MESSAGE = 10;
    private static final String CONT_TITLE = "Reaction roles (cont.)";
    private static final String FOOTER_RESERVE = "Showing 9999 of 9999 reaction roles. Open the dashboard to view all mappings.";

    private final ReactionRoleHandler handler;
    private final Executor executor;

    public ReactionRoleDisplay(ReactionRoleHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(ReactionRoleAdd.ROOT, null,
                new SubcommandData("display", "Display all configured reaction roles for this guild"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaReactionRoleGuildDirectory(guild, event.getMember());
        var query = new ListQuery(actor, context.guildId());

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> handler.list(query, directory), executor)
                .thenCompose(outcome -> switch (outcome) {
                    case GuildOperationOutcome.Success(var view) -> {
                        if (view.mappings().isEmpty()) {
                            yield hook.editOriginal("No reaction roles are configured for this guild.").submit();
                        }
                        yield hook.editOriginalEmbeds(buildEmbeds(view)).submit();
                    }
                    case GuildOperationOutcome.ValidationFailed(_, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Forbidden(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Conflict(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Unauthenticated _ ->
                            hook.editOriginal("Only the guild owner or a Discord administrator can manage reaction roles.")
                                    .submit();
                    case GuildOperationOutcome.Unavailable(_, _, var msg) -> hook.editOriginal(msg).submit();
                }));
    }

    static List<MessageEmbed> buildEmbeds(SettingsView view) {
        int totalMappings = view.mappings().size();
        String title = "Reaction roles (" + totalMappings + ")";
        int totalBudget = MAX_TOTAL_EMBED_CHARS - FOOTER_RESERVE.length();

        List<MessageEmbed> embeds = new ArrayList<>();
        EmbedBuilder current = new EmbedBuilder().setTitle(title);
        StringBuilder chunk = new StringBuilder();
        int currentFields = 0;
        int currentChars = title.length();
        int totalChars = title.length();
        boolean firstField = true;
        int shownMappings = 0;
        boolean truncated = false;

        for (MappingView mapping : view.mappings()) {
            String rawLine = formatLine(view.guildId(), mapping);
            String safeLine = rawLine.length() > MAX_FIELD_VALUE_LENGTH
                    ? rawLine.substring(0, MAX_FIELD_VALUE_LENGTH - 3) + "..."
                    : rawLine;

            boolean chunkFull = !chunk.isEmpty() && chunk.length() + 1 + safeLine.length() > MAX_FIELD_VALUE_LENGTH;
            if (chunkFull) {
                String fieldName = firstField ? "Mappings" : "Mappings (cont.)";
                int fieldChars = fieldName.length() + chunk.length();
                if (currentFields >= MAX_FIELDS_PER_EMBED || currentChars + fieldChars > MAX_EMBED_CHARS) {
                    if (embeds.size() + 1 >= MAX_EMBEDS_PER_MESSAGE
                            || totalChars + CONT_TITLE.length() + fieldChars > totalBudget) {
                        truncated = true;
                        chunk.setLength(0);
                        break;
                    }
                    embeds.add(current.build());
                    current = new EmbedBuilder().setTitle(CONT_TITLE);
                    currentFields = 0;
                    currentChars = CONT_TITLE.length();
                    totalChars += CONT_TITLE.length();
                }
                current.addField(fieldName, chunk.toString(), false);
                currentFields++;
                currentChars += fieldChars;
                totalChars += fieldChars;
                chunk.setLength(0);
                firstField = false;
            }

            String nextFieldName = firstField ? "Mappings" : "Mappings (cont.)";
            int projectedChunk = chunk.isEmpty() ? safeLine.length() : chunk.length() + 1 + safeLine.length();
            int projectedFieldChars = nextFieldName.length() + projectedChunk;
            boolean wouldNeedNewEmbed = currentFields > 0
                    && (currentFields >= MAX_FIELDS_PER_EMBED || currentChars + projectedFieldChars > MAX_EMBED_CHARS);
            int extraTitle = wouldNeedNewEmbed ? CONT_TITLE.length() : 0;
            if ((wouldNeedNewEmbed && embeds.size() + 1 >= MAX_EMBEDS_PER_MESSAGE)
                    || totalChars + extraTitle + projectedFieldChars > totalBudget) {
                truncated = true;
                break;
            }

            if (!chunk.isEmpty()) {
                chunk.append('\n');
            }
            chunk.append(safeLine);
            shownMappings++;
        }

        if (!chunk.isEmpty()) {
            String fieldName = firstField ? "Mappings" : "Mappings (cont.)";
            int fieldChars = fieldName.length() + chunk.length();
            if (currentFields > 0
                    && (currentFields >= MAX_FIELDS_PER_EMBED || currentChars + fieldChars > MAX_EMBED_CHARS)) {
                embeds.add(current.build());
                current = new EmbedBuilder().setTitle(CONT_TITLE);
            }
            current.addField(fieldName, chunk.toString(), false);
        }

        if (truncated) {
            current.setFooter("Showing %d of %d reaction roles. Open the dashboard to view all mappings."
                    .formatted(shownMappings, totalMappings));
        }
        if (!current.getFields().isEmpty() || embeds.isEmpty()) {
            embeds.add(current.build());
        }
        return List.copyOf(embeds);
    }

    private static String formatLine(String guildId, MappingView mapping) {
        String rolePart;
        if (mapping.roleMissing()) {
            rolePart = mapping.roleName() + " (`" + mapping.roleId() + "`, deleted role)";
        } else if (mapping.roleUnassignable()) {
            rolePart = "<@&" + mapping.roleId() + "> (cannot assign: missing Manage Roles permission or above bot role)";
        } else {
            rolePart = "<@&" + mapping.roleId() + ">";
        }
        String channelPart = mapping.channelMissing()
                ? "deleted channel (`" + mapping.channelId() + "`)"
                : "<#" + mapping.channelId() + ">";
        String messageLink = "https://discord.com/channels/" + guildId + "/"
                + mapping.channelId() + "/" + mapping.messageId();
        return "%s -> %s in %s ([message](%s))".formatted(
                mapping.emoji(), rolePart, channelPart, messageLink);
    }
}
