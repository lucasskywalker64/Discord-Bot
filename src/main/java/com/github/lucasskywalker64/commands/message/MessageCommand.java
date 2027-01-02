package com.github.lucasskywalker64.commands.message;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.commands.reaction.JdaReactionRoleGuildDirectory;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.Draft;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.PartToRemove;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler.Access;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler.MessageChange;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler.RoleEmoji;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class MessageCommand implements SubcommandModule {

    private static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "message", "Message utilities", DefaultMemberPermissions.DISABLED);

    private static final Pattern ROLE_MENTION = Pattern.compile("<@&([1-9][0-9]{0,19})>");

    public enum Action {
        CREATE, EDIT, REMOVE
    }

    private final GuildMessageHandler handler;
    private final Executor executor;
    private final Action action;

    public MessageCommand(GuildMessageHandler handler, Executor executor, Action action) {
        this.handler = handler;
        this.executor = executor;
        this.action = action;
    }

    @Override
    public CommandDefinition definition() {
        var subcommand = switch (action) {
            case CREATE -> new SubcommandData("create", "Create a message or embed with optional reaction roles");
            case EDIT -> new SubcommandData("edit", "Edit a message or embed posted by the bot");
            case REMOVE -> new SubcommandData("remove", "Remove a message and any associated reaction roles");
        };
        subcommand.addOptions(new OptionData(OptionType.CHANNEL, "channel", "Target channel", true)
                .setChannelTypes(ChannelType.TEXT, ChannelType.NEWS, ChannelType.GUILD_PUBLIC_THREAD));
        if (action != Action.CREATE) {
            subcommand.addOption(OptionType.STRING, "messageid", "Target message ID", true);
        }
        if (action != Action.REMOVE) {
            if (action == Action.EDIT) {
                subcommand.addOption(OptionType.BOOLEAN, "embed", "Whether to edit the embed", true);
            }
            subcommand.addOption(OptionType.STRING, "message", "Text content. Use \\n for newline.", action == Action.CREATE);
            if (action == Action.CREATE) {
                subcommand.addOption(OptionType.BOOLEAN, "embed", "Whether to send as an embed", true);
            }
            subcommand.addOption(OptionType.STRING, "title", "Embed title");
            if (action == Action.CREATE) {
                subcommand.addOption(OptionType.STRING, "roles", "Role mentions in the same order as the emojis");
                subcommand.addOption(OptionType.STRING, "emojis", "Emojis separated by semicolons");
            }
            subcommand.addOption(OptionType.STRING, "image", "Embed thumbnail URL");
        }
        return new CommandDefinition(ROOT, null, subcommand);
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = Objects.requireNonNull(event.getGuild());
        var channel = Objects.requireNonNull(event.getOption("channel")).getAsChannel();
        if (!context.guildId().equals(channel.getGuild().getId())) {
            return event.reply("Choose a channel in this guild.").setEphemeral(true).submit();
        }

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var access = new Access(actor, context.guildId(), context.enrollment());
        var selectedThread = channel.getType() == ChannelType.GUILD_PUBLIC_THREAD
                ? channel.asThreadChannel() : null;
        var directory = new JdaReactionRoleGuildDirectory(guild, event.getMember(), selectedThread);
        var embedOption = event.getOption("embed");
        boolean embed = embedOption != null && embedOption.getAsBoolean();
        String message = option(event, "message");
        var draft = new Draft(embed, embed ? null : message, embed ? message : null,
                option(event, "title"), option(event, "image"), false, PartToRemove.NONE);
        String channelId = channel.getId();
        String messageId = event.getOption("messageid", "", OptionMapping::getAsString);
        String roles = option(event, "roles");
        String emojis = option(event, "emojis");

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture.supplyAsync(() -> switch (action) {
            case CREATE -> create(access, directory, channelId, draft, roles, emojis);
            case EDIT -> handler.edit(access, directory, channelId, messageId, draft);
            case REMOVE -> handler.remove(access, directory, channelId, messageId);
        }, executor).thenCompose(outcome -> hook.editOriginal(render(outcome)).submit()));
    }

    private GuildOperationOutcome<MessageChange> create(
            Access access, JdaReactionRoleGuildDirectory directory, String channelId, Draft draft,
            @Nullable String roles, @Nullable String emojis) {
        var pairs = parsePairs(roles, emojis);
        if (pairs == null) {
            return new GuildOperationOutcome.ValidationFailed<>("invalid_pairs",
                    "Enter the same number of role mentions and semicolon-separated emojis.");
        }
        return handler.create(access, directory, channelId, draft, pairs);
    }

    private static @Nullable List<RoleEmoji> parsePairs(@Nullable String roles, @Nullable String emojis) {
        if (roles == null && emojis == null) {
            return List.of();
        }
        if (roles == null || emojis == null || roles.length() > 6000 || emojis.length() > 17000) {
            return null;
        }
        var mentions = ROLE_MENTION.matcher(roles);
        String[] orderedEmojis = emojis.split(";", -1);
        var pairs = new ArrayList<RoleEmoji>();
        int end = 0;
        while (mentions.find()) {
            if (!roles.substring(end, mentions.start()).isBlank() || pairs.size() == orderedEmojis.length) {
                return null;
            }
            pairs.add(new RoleEmoji(mentions.group(1), orderedEmojis[pairs.size()]));
            end = mentions.end();
        }
        return pairs.size() == orderedEmojis.length && roles.substring(end).isBlank() ? List.copyOf(pairs) : null;
    }

    private static @Nullable String option(SlashCommandInteractionEvent event, String key) {
        return event.getOption(key, OptionMapping::getAsString);
    }

    private static String render(GuildOperationOutcome<MessageChange> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var change) -> change.message() + " Message ID " + change.messageId() + ".";
            case GuildOperationOutcome.ValidationFailed(_, var message) -> message;
            case GuildOperationOutcome.Unauthenticated(_, var message) -> message;
            case GuildOperationOutcome.Forbidden(_, _, var message) -> message;
            case GuildOperationOutcome.Conflict(_, _, var message) -> message;
            case GuildOperationOutcome.Unavailable(_, _, var message) -> message;
        };
    }
}
