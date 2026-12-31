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
    private static final int MAX_EMBED_LENGTH = MessageEmbed.EMBED_MAX_LENGTH_BOT;
    private static final int MAX_FIELDS_PER_EMBED = MessageEmbed.MAX_FIELD_AMOUNT;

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
        List<String> lines = new ArrayList<>(view.mappings().size());
        for (MappingView mapping : view.mappings()) {
            lines.add(formatLine(view.guildId(), mapping));
        }

        String title = "Reaction roles (" + view.mappings().size() + ")";
        List<MessageEmbed> embeds = new ArrayList<>();
        EmbedBuilder current = new EmbedBuilder().setTitle(title);
        StringBuilder chunk = new StringBuilder();
        int currentFields = 0;
        int currentChars = title.length();
        boolean firstField = true;

        for (String line : lines) {
            String safeLine = line.length() > MAX_FIELD_VALUE_LENGTH
                    ? line.substring(0, MAX_FIELD_VALUE_LENGTH - 3) + "..."
                    : line;
            if (!chunk.isEmpty() && chunk.length() + 1 + safeLine.length() > MAX_FIELD_VALUE_LENGTH) {
                String fieldName = firstField ? "Mappings" : "Mappings (cont.)";
                if (currentFields >= MAX_FIELDS_PER_EMBED
                        || currentChars + fieldName.length() + chunk.length() > MAX_EMBED_LENGTH) {
                    embeds.add(current.build());
                    current = new EmbedBuilder().setTitle("Reaction roles (cont.)");
                    currentFields = 0;
                    currentChars = "Reaction roles (cont.)".length();
                }
                current.addField(fieldName, chunk.toString(), false);
                currentFields++;
                currentChars += fieldName.length() + chunk.length();
                chunk.setLength(0);
                firstField = false;
            }
            if (!chunk.isEmpty()) {
                chunk.append('\n');
            }
            chunk.append(safeLine);
        }

        if (!chunk.isEmpty()) {
            String fieldName = firstField ? "Mappings" : "Mappings (cont.)";
            if (currentFields >= MAX_FIELDS_PER_EMBED
                    || currentChars + fieldName.length() + chunk.length() > MAX_EMBED_LENGTH) {
                embeds.add(current.build());
                current = new EmbedBuilder().setTitle("Reaction roles (cont.)");
            }
            current.addField(fieldName, chunk.toString(), false);
            embeds.add(current.build());
        }
        return List.copyOf(embeds);
    }

    private static String formatLine(String guildId, MappingView mapping) {
        String rolePart;
        if (mapping.roleMissing()) {
            rolePart = mapping.roleName() + " (`" + mapping.roleId() + "`, deleted role)";
        } else if (mapping.roleUnassignable()) {
            rolePart = "<@&" + mapping.roleId() + "> (cannot assign: above bot role)";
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
