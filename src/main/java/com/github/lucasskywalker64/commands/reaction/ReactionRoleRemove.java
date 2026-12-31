package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleMapping;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.RemoveCommand;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.RemoveResult;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ReactionRoleRemove implements SubcommandModule {

    private static final Pattern ROLE_MENTION_PATTERN = Pattern.compile("^<@&(\\d{1,20})>$");
    private static final int MAX_CHOICE_NAME_LENGTH = 100;

    private final ReactionRoleHandler handler;
    private final Executor executor;

    public ReactionRoleRemove(ReactionRoleHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(ReactionRoleAdd.ROOT, null,
                new SubcommandData("remove", "Remove a configured reaction role")
                        .addOptions(
                                new OptionData(OptionType.ROLE, "role",
                                        "Live Discord role to remove", false),
                                new OptionData(OptionType.STRING, "mapping",
                                        "Configured mapping or deleted role ID to remove", false)
                                        .setAutoComplete(true)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var roleOption = event.getOption("role");
        var mappingOption = event.getOption("mapping");

        String fromRole = roleOption == null ? null
                : ReactionRoleAdd.sameGuildRoleId(guild.getId(), roleOption.getAsRole());
        String fromMapping = mappingOption == null ? null : normalizeRoleIdInput(mappingOption.getAsString());

        if (fromRole == null && (fromMapping == null || fromMapping.isBlank())) {
            return event.reply("Specify either a role or a configured mapping to remove.")
                    .setEphemeral(true)
                    .submit();
        }
        if (fromRole != null && fromMapping != null && !fromMapping.isBlank() && !fromRole.equals(fromMapping)) {
            return event.reply("Specify either the role option or the mapping option, not two different roles.")
                    .setEphemeral(true)
                    .submit();
        }

        String targetRoleId = fromRole != null ? fromRole : fromMapping;
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaReactionRoleGuildDirectory(guild, event.getMember());
        var command = new RemoveCommand(actor, context.guildId(), context.enrollment(), targetRoleId);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.remove(command, directory)), executor)
                .thenCompose(reply -> hook.editOriginal(reply).submit()));
    }

    @Override
    public CompletionStage<?> handleAutoComplete(CommandContext context, CommandAutoCompleteInteractionEvent event) {
        if (!"mapping".equals(event.getFocusedOption().getName())) {
            return event.replyChoices(List.of()).submit();
        }
        Guild guild = event.getGuild();
        if (guild == null || !isAuthorized(guild, context.actorId(), event.getMember())) {
            return event.replyChoices(List.of()).submit();
        }
        String typed = event.getFocusedOption().getValue();
        return CompletableFuture
                .supplyAsync(() -> handler.autocompleteMappings(context.guildId(), typed, 25), executor)
                .thenCompose(mappings -> event.replyChoices(
                        mappings.stream().map(m -> toChoice(guild, m)).toList()).submit());
    }

    private static boolean isAuthorized(Guild guild, String actorId, Member member) {
        if (Long.toUnsignedString(guild.getOwnerIdLong()).equals(actorId)) {
            return true;
        }
        if (member != null && actorId.equals(member.getId())) {
            return member.hasPermission(Permission.ADMINISTRATOR);
        }
        Member cached = guild.getMemberById(actorId);
        return cached != null && cached.hasPermission(Permission.ADMINISTRATOR);
    }

    private static Command.Choice toChoice(Guild guild, ReactionRoleMapping mapping) {
        var liveRole = guild.getRoleById(mapping.roleId());
        String roleLabel = liveRole != null ? liveRole.getName() : mapping.roleName() + " [deleted]";
        String label = roleLabel + " (" + mapping.emoji() + ") - " + mapping.roleId();
        if (label.length() > MAX_CHOICE_NAME_LENGTH) {
            label = label.substring(0, MAX_CHOICE_NAME_LENGTH - 3) + "...";
        }
        return new Command.Choice(label, mapping.roleId());
    }

    static String normalizeRoleIdInput(String input) {
        String trimmed = input.trim();
        Matcher mention = ROLE_MENTION_PATTERN.matcher(trimmed);
        return mention.matches() ? mention.group(1) : trimmed;
    }

    private static String render(GuildOperationOutcome<RemoveResult> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var result) -> {
                String roleName = result.removed().roleName();
                if (result.warning() != null) {
                    yield "Removed reaction role for **%s**.\nWarning: %s".formatted(roleName, result.warning());
                }
                yield "Removed reaction role for **%s**.".formatted(roleName);
            }
            case GuildOperationOutcome.ValidationFailed(_, var msg) -> msg;
            case GuildOperationOutcome.Forbidden(_, _, var msg) -> msg;
            case GuildOperationOutcome.Conflict(_, _, var msg) -> msg;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the guild owner or a Discord administrator can manage reaction roles.";
            case GuildOperationOutcome.Unavailable(_, _, var msg) -> msg;
        };
    }
}
