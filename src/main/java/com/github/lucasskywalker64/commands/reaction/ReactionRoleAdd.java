package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.AddCommand;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.AddResult;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class ReactionRoleAdd implements SubcommandModule {

    static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "reactionrole",
            "Manage reaction roles for this guild",
            DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR));

    private final ReactionRoleHandler handler;
    private final Executor executor;

    public ReactionRoleAdd(ReactionRoleHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(ROOT, null,
                new SubcommandData("add", "Add a reaction-role mapping to a message")
                        .addOptions(
                                new OptionData(OptionType.CHANNEL, "channel",
                                        "Channel or active public thread containing the message", true)
                                        .setChannelTypes(ChannelType.TEXT, ChannelType.NEWS,
                                                ChannelType.GUILD_PUBLIC_THREAD),
                                new OptionData(OptionType.STRING, "messageid",
                                        "Target message ID or Discord message link", true),
                                new OptionData(OptionType.ROLE, "role",
                                        "Assignable role that this reaction should grant", true),
                                new OptionData(OptionType.STRING, "emoji",
                                        "Unicode emoji or custom emoji from this guild", true)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        String channelId = sameGuildChannelId(guild.getId(), event.getOption("channel").getAsChannel());
        String messageInput = event.getOption("messageid").getAsString();
        String roleId = sameGuildRoleId(guild.getId(), event.getOption("role").getAsRole());
        String emoji = event.getOption("emoji").getAsString();

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaReactionRoleGuildDirectory(guild, event.getMember());
        var command = new AddCommand(
                actor, context.guildId(), context.enrollment(), channelId, messageInput, roleId, emoji);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.add(command, directory)), executor)
                .thenCompose(reply -> hook.editOriginal(reply).submit()));
    }

    static String sameGuildChannelId(String guildId, GuildChannelUnion channel) {
        return guildId.equals(channel.getGuild().getId()) ? channel.getId() : "foreign:" + channel.getId();
    }

    static String sameGuildRoleId(String guildId, Role role) {
        return guildId.equals(role.getGuild().getId()) ? role.getId() : "foreign:" + role.getId();
    }

    private static String render(GuildOperationOutcome<AddResult> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var result) -> {
                var added = result.added();
                yield "Reaction role added: %s -> <@&%s> on message `%s` in <#%s>."
                        .formatted(added.emoji(), added.roleId(), added.messageId(), added.channelId());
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
