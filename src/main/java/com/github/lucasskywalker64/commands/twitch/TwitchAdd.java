package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.JdaNotificationGuildDirectory;
import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationConstants;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationHandler;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.AddCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SettingsView;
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

public class TwitchAdd implements SubcommandModule {

    static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "twitch",
            "Manage Twitch notifications and check-in rewards",
            DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR));

    private final TwitchNotificationHandler handler;
    private final Executor executor;

    public TwitchAdd(TwitchNotificationHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(ROOT, null,
                new SubcommandData("add", "Follow a Twitch channel for live announcements")
                        .addOptions(
                                new OptionData(OptionType.STRING, "username", "Twitch username", true)
                                        .setMaxLength(25),
                                new OptionData(OptionType.CHANNEL, "channel",
                                        "Target Discord text or announcement channel", true)
                                        .setChannelTypes(ChannelType.TEXT, ChannelType.NEWS),
                                new OptionData(OptionType.STRING, "message",
                                        "Optional announcement message (use \\n for newlines)", false)
                                        .setMaxLength(TwitchNotificationConstants.MAX_MESSAGE_LENGTH),
                                new OptionData(OptionType.ROLE, "role", "Optional role to ping", false)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        String username = event.getOption("username").getAsString();
        String channelId = sameGuildChannelId(guild.getId(), event.getOption("channel").getAsChannel());
        var messageOpt = event.getOption("message");
        String message = messageOpt == null ? "" : messageOpt.getAsString();
        var roleOpt = event.getOption("role");
        String roleId = roleOpt == null ? null : sameGuildRoleId(guild.getId(), roleOpt.getAsRole());

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaNotificationGuildDirectory(guild, event.getMember());
        var command = new AddCommand(actor, context.guildId(), context.enrollment(), username, channelId, message, roleId);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.add(command, directory), username, channelId, roleId, guild.getId()), executor)
                .thenCompose(reply -> hook.editOriginal(reply).submit()));
    }

    static String sameGuildChannelId(String guildId, GuildChannelUnion channel) {
        return guildId.equals(channel.getGuild().getId()) ? channel.getId() : "foreign:" + channel.getId();
    }

    static String sameGuildRoleId(String guildId, Role role) {
        return guildId.equals(role.getGuild().getId()) ? role.getId() : "foreign:" + role.getId();
    }

    static String formatRoleMention(String guildId, String roleId) {
        if (roleId == null) {
            return "None";
        }
        return guildId.equals(roleId) ? "@everyone" : "<@&" + roleId + ">";
    }

    private static String render(GuildOperationOutcome<SettingsView> outcome, String username,
                                 String channelId, String roleId, String guildId) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> {
                String login = view.follows().stream()
                        .filter(f -> f.login().equalsIgnoreCase(username.trim().replaceFirst("^@", "")))
                        .map(f -> f.login())
                        .findFirst()
                        .orElse(username.trim());
                yield "Now following Twitch channel **%s** in <#%s> (ping: %s)."
                        .formatted(login, channelId, formatRoleMention(guildId, roleId));
            }
            case GuildOperationOutcome.ValidationFailed(_, var msg) -> msg;
            case GuildOperationOutcome.Forbidden(_, _, var msg) -> msg;
            case GuildOperationOutcome.Conflict(_, _, var msg) -> msg;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the guild owner or a Discord administrator can manage Twitch notifications.";
            case GuildOperationOutcome.Unavailable(_, _, var msg) -> msg;
        };
    }
}
