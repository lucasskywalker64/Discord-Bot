package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.guild.message.GuildMessageDirectory;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.EmbedType;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class JdaReactionRoleGuildDirectory implements GuildMessageDirectory {

    private static final Logger log = LoggerFactory.getLogger(JdaReactionRoleGuildDirectory.class);

    private final Guild guild;
    private final @Nullable Member invokingMember;
    private final @Nullable ThreadChannel selectedThread;

    public JdaReactionRoleGuildDirectory(Guild guild, @Nullable Member invokingMember) {
        this(guild, invokingMember, null);
    }

    public JdaReactionRoleGuildDirectory(Guild guild, @Nullable Member invokingMember, @Nullable ThreadChannel selectedThread) {
        this.guild = Objects.requireNonNull(guild, "guild");
        this.invokingMember = invokingMember;
        this.selectedThread = selectedThread;
    }

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
        if (!guild.getId().equals(guildId)) {
            return new LookupResult.Absent();
        }
        if (expectedApplicationId != null && !expectedApplicationId.equals(guild.getJDA().getSelfUser().getApplicationId())) {
            return new LookupResult.Unavailable();
        }
        String archivedSelection = selectedThread != null && selectedThread.isArchived() ? selectedThread.getId() : null;
        return new LookupResult.Present(new JdaGuildView(guild, invokingMember, archivedSelection));
    }

    @Override
    public MessageCheckResult verifyMessage(String guildId, @Nullable String expectedApplicationId,
                                            String channelId, String messageId) {
        if (!guild.getId().equals(guildId)) {
            return new MessageCheckResult.Absent();
        }
        GuildMessageChannel channel = resolveSupportedChannel(guild, channelId);
        if (channel == null) {
            return new MessageCheckResult.NotFound();
        }
        try {
            channel.retrieveMessageById(messageId).complete();
            return new MessageCheckResult.Exists();
        } catch (RuntimeException failure) {
            return mapMessageFailure(failure);
        }
    }

    @Override
    public ReactionResult addReaction(String guildId, @Nullable String expectedApplicationId,
                                      String channelId, String messageId, String formattedEmoji) {
        if (!guild.getId().equals(guildId)) {
            return new ReactionResult.Absent();
        }
        GuildMessageChannel channel = resolveSupportedChannel(guild, channelId);
        if (channel == null) {
            return new ReactionResult.NotFound();
        }
        try {
            channel.addReactionById(messageId, Emoji.fromFormatted(formattedEmoji)).complete();
            return new ReactionResult.Succeeded();
        } catch (RuntimeException failure) {
            return mapReactionFailure(failure);
        }
    }

    @Override
    public ReactionResult removeOwnReaction(String guildId, @Nullable String expectedApplicationId,
                                            String channelId, String messageId, String formattedEmoji) {
        if (!guild.getId().equals(guildId)) {
            return new ReactionResult.Absent();
        }
        GuildMessageChannel channel = resolveMessageChannelForCleanup(guild, channelId);
        if (channel == null) {
            return new ReactionResult.NotFound();
        }
        try {
            channel.removeReactionById(messageId, Emoji.fromFormatted(formattedEmoji)).complete();
            return new ReactionResult.Succeeded();
        } catch (RuntimeException failure) {
            return mapReactionFailure(failure);
        }
    }

    @Override
    public boolean canUseMessageChannel(String guildId, String channelId, String actorId) {
        var channel = messageChannel(guildId, channelId);
        return channel != null && canViewChannel(channel, guildId, actorId);
    }

    private boolean canViewChannel(GuildMessageChannel channel, String guildId, String actorId) {
        // Discord grants access to the slash command before delivery, including guild command overrides.
        return invokingMember != null && actorId.equals(invokingMember.getId())
                && guildId.equals(invokingMember.getGuild().getId())
                && invokingMember.hasPermission(channel, Permission.VIEW_CHANNEL);
    }

    @Override
    public Result createMessage(String guildId, @Nullable String applicationId, String channelId, Draft draft) {
        var channel = messageChannel(guildId, channelId);
        if (channel == null) {
            return Result.Failure.CHANNEL_ABSENT;
        }
        try {
            var action = draft.text() == null
                    ? channel.sendMessageEmbeds(applyDraft(new EmbedBuilder(), draft, null))
                    : channel.sendMessage(draft.text());
            if (draft.text() != null && draft.embed()) {
                action.setEmbeds(applyDraft(new EmbedBuilder(), draft, null));
            }
            var posted = action.complete();
            return channelId.equals(posted.getChannelId()) && GuildMessageHandler.isId(posted.getId())
                    ? new Result.Success(posted.getId()) : Result.Failure.UNAVAILABLE;
        } catch (RuntimeException failure) {
            return classifyMessageFailure(failure);
        }
    }

    @Override
    public Result editMessage(String guildId, @Nullable String applicationId, String channelId,
                              String messageId, Draft draft) {
        var channel = messageChannel(guildId, channelId);
        if (channel == null) {
            return Result.Failure.CHANNEL_ABSENT;
        }
        try {
            var message = channel.retrieveMessageById(messageId).complete();
            if (!messageId.equals(message.getId()) || !channelId.equals(message.getChannelId())) {
                return Result.Failure.UNAVAILABLE;
            }
            if (!guild.getSelfMember().getId().equals(message.getAuthor().getId())) {
                return Result.Failure.NOT_BOT_MESSAGE;
            }
            if (draft.hasEmbedChanges()) {
                var embeds = new ArrayList<>(message.getEmbeds());
                if (embeds.isEmpty()) {
                    embeds.add(applyDraft(new EmbedBuilder(), draft, null));
                } else {
                    if (embeds.stream().anyMatch(embed -> embed.getType() != EmbedType.RICH)) {
                        return Result.Failure.INVALID_CONTENT;
                    }
                    embeds.set(0, applyDraft(new EmbedBuilder(embeds.getFirst()), draft, embeds.getFirst().getUrl()));
                }
                if (draft.text() == null) {
                    channel.editMessageEmbedsById(messageId, embeds).complete();
                } else {
                    channel.editMessageById(messageId, draft.text()).setEmbeds(embeds).complete();
                }
            } else {
                channel.editMessageById(messageId, Objects.requireNonNull(draft.text())).complete();
            }
            return new Result.Success(messageId);
        } catch (RuntimeException failure) {
            return classifyMessageFailure(failure);
        }
    }

    @Override
    public Result deleteMessage(String guildId, @Nullable String applicationId, String channelId, String messageId) {
        var channel = messageChannel(guildId, channelId);
        if (channel == null) {
            return Result.Failure.CHANNEL_ABSENT;
        }
        try {
            channel.deleteMessageById(messageId).complete();
            return new Result.Success(messageId);
        } catch (RuntimeException failure) {
            return classifyMessageFailure(failure);
        }
    }

    @Override
    public Result.Failure checkArchivedMessage(
            String guildId, @Nullable String applicationId, String channelId, String messageId, String actorId) {
        // The channel resolved by Discord for this interaction can be an archived thread outside the gateway cache.
        if (selectedThread == null || !guildId.equals(guild.getId())
                || !guildId.equals(selectedThread.getGuild().getId()) || !channelId.equals(selectedThread.getId())
                || selectedThread.getType() != ChannelType.GUILD_PUBLIC_THREAD || !selectedThread.isArchived()) {
            return Result.Failure.CHANNEL_ABSENT;
        }
        if (!canViewChannel(selectedThread, guildId, actorId)) {
            return Result.Failure.ACTOR_DENIED;
        }
        try {
            var message = selectedThread.retrieveMessageById(messageId).complete();
            return message != null && messageId.equals(message.getId()) && channelId.equals(message.getChannelId())
                    ? Result.Failure.ARCHIVED_MESSAGE_EXISTS : Result.Failure.UNAVAILABLE;
        } catch (RuntimeException failure) {
            return classifyMessageFailure(failure);
        }
    }

    private @Nullable GuildMessageChannel messageChannel(String guildId, String channelId) {
        return guild.getId().equals(guildId) ? resolveSupportedChannel(guild, channelId) : null;
    }

    private static MessageEmbed applyDraft(EmbedBuilder builder, Draft draft, @Nullable String titleUrl) {
        if (draft.description() != null) {
            builder.setDescription(draft.description());
        }
        if (draft.title() != null) {
            builder.setTitle(draft.title(), titleUrl);
        }
        if (draft.image() != null) {
            builder.setThumbnail(draft.image());
        }
        if (!builder.isValidLength()) {
            throw new IllegalArgumentException("Embed exceeds the Discord message limit");
        }
        return builder.build();
    }

    private static Result.Failure classifyMessageFailure(RuntimeException failure) {
        if (failure instanceof InsufficientPermissionException) {
            return Result.Failure.PERMISSION_DENIED;
        }
        if (failure instanceof ErrorResponseException discord) {
            return switch (discord.getErrorResponse()) {
                case UNKNOWN_MESSAGE -> Result.Failure.MESSAGE_ABSENT;
                case UNKNOWN_CHANNEL -> Result.Failure.CHANNEL_ABSENT;
                case MISSING_ACCESS, MISSING_PERMISSIONS -> Result.Failure.PERMISSION_DENIED;
                case INVALID_FORM_BODY -> Result.Failure.INVALID_CONTENT;
                default -> Result.Failure.UNAVAILABLE;
            };
        }
        if (failure instanceof IllegalArgumentException) {
            return Result.Failure.INVALID_CONTENT;
        }
        return Result.Failure.UNAVAILABLE;
    }

    static @Nullable GuildMessageChannel resolveSupportedChannel(Guild guild, String channelId) {
        var text = guild.getTextChannelById(channelId);
        if (text != null) {
            return text;
        }
        var news = guild.getNewsChannelById(channelId);
        if (news != null) {
            return news;
        }
        var thread = guild.getThreadChannelById(channelId);
        return isActivePublicThread(thread) ? thread : null;
    }

    private static @Nullable GuildMessageChannel resolveMessageChannelForCleanup(Guild guild, String channelId) {
        GuildMessageChannel supported = resolveSupportedChannel(guild, channelId);
        if (supported != null) {
            return supported;
        }
        var thread = guild.getThreadChannelById(channelId);
        if (thread != null && thread.getType() == ChannelType.GUILD_PUBLIC_THREAD) {
            return thread;
        }
        return guild.getChannelById(GuildMessageChannel.class, channelId);
    }

    private static boolean isActivePublicThread(@Nullable ThreadChannel thread) {
        return thread != null && thread.getType() == ChannelType.GUILD_PUBLIC_THREAD && !thread.isArchived();
    }

    private static MessageCheckResult mapMessageFailure(RuntimeException failure) {
        if (failure instanceof InsufficientPermissionException) {
            return new MessageCheckResult.MissingPermissions();
        }
        if (failure instanceof ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.MISSING_PERMISSIONS || response == ErrorResponse.MISSING_ACCESS) {
                return new MessageCheckResult.MissingPermissions();
            }
            if (response == ErrorResponse.UNKNOWN_CHANNEL || response == ErrorResponse.UNKNOWN_MESSAGE) {
                return new MessageCheckResult.NotFound();
            }
            if (response == ErrorResponse.UNKNOWN_GUILD) {
                return new MessageCheckResult.Absent();
            }
        }
        log.warn("Discord message verification failed", failure);
        return new MessageCheckResult.Unavailable();
    }

    private static ReactionResult mapReactionFailure(RuntimeException failure) {
        if (failure instanceof InsufficientPermissionException) {
            return new ReactionResult.MissingPermissions();
        }
        if (failure instanceof ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.UNKNOWN_EMOJI) {
                return new ReactionResult.InvalidEmoji();
            }
            if (response == ErrorResponse.MISSING_PERMISSIONS
                    || response == ErrorResponse.MISSING_ACCESS
                    || response == ErrorResponse.REACTION_BLOCKED) {
                return new ReactionResult.MissingPermissions();
            }
            if (response == ErrorResponse.UNKNOWN_CHANNEL || response == ErrorResponse.UNKNOWN_MESSAGE) {
                return new ReactionResult.NotFound();
            }
            if (response == ErrorResponse.UNKNOWN_GUILD) {
                return new ReactionResult.Absent();
            }
        }
        log.warn("Discord reaction mutation failed", failure);
        return new ReactionResult.Unavailable();
    }

    private static boolean isAssignableByBot(Guild guild, Role role) {
        if (role.isPublicRole() || role.isManaged()) {
            return false;
        }
        Member self = guild.getSelfMember();
        return self != null && self.canInteract(role);
    }

    private record JdaGuildView(Guild guild, @Nullable Member invokingMember, @Nullable String archivedSelection)
            implements GuildView {
        @Override
        public String ownerId() {
            return Long.toUnsignedString(guild.getOwnerIdLong());
        }

        @Override
        public boolean isAdministrator(String discordId) {
            if (invokingMember != null && discordId.equals(invokingMember.getId())) {
                return invokingMember.hasPermission(Permission.ADMINISTRATOR);
            }
            Member member = guild.getMemberById(discordId);
            return member != null && member.hasPermission(Permission.ADMINISTRATOR);
        }

        @Override
        public boolean hasTargetChannel(String channelId) {
            return !channelId.equals(archivedSelection) && resolveSupportedChannel(guild, channelId) != null;
        }

        @Override
        public Optional<String> findChannelName(String channelId) {
            GuildMessageChannel channel = resolveSupportedChannel(guild, channelId);
            return channel == null ? Optional.empty() : Optional.of(channel.getName());
        }

        @Override
        public boolean hasRole(String roleId) {
            return guild.getRoleById(roleId) != null;
        }

        @Override
        public boolean botCanManageRoles() {
            Member self = guild.getSelfMember();
            return self != null && self.hasPermission(Permission.MANAGE_ROLES);
        }

        @Override
        public boolean hasAssignableRole(String roleId) {
            Role role = guild.getRoleById(roleId);
            return role != null && isAssignableByBot(guild, role);
        }

        @Override
        public boolean canActorManageRole(String actorDiscordId, String roleId) {
            if (ownerId().equals(actorDiscordId)) {
                return true;
            }
            Role role = guild.getRoleById(roleId);
            if (role == null) {
                return false;
            }
            Member actorMember = invokingMember != null && actorDiscordId.equals(invokingMember.getId())
                    ? invokingMember
                    : guild.getMemberById(actorDiscordId);
            return actorMember != null && actorMember.canInteract(role);
        }

        @Override
        public Optional<String> findRoleName(String roleId) {
            Role role = guild.getRoleById(roleId);
            return role == null ? Optional.empty() : Optional.of(role.getName());
        }

        @Override
        public Optional<GuildEmoji> findEmojiById(String emojiId) {
            var emoji = guild.getEmojiById(emojiId);
            if (emoji == null || !emoji.isAvailable() || emoji.getName().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new GuildEmoji(emoji.getId(), emoji.getName(), emoji.isAnimated()));
        }

        @Override
        public List<TargetChannel> channels() {
            var list = new ArrayList<TargetChannel>();
            for (var text : guild.getTextChannels()) {
                list.add(new TargetChannel(text.getId(), text.getName(), text.getPositionRaw(), ChannelKind.TEXT));
            }
            for (var news : guild.getNewsChannels()) {
                list.add(new TargetChannel(news.getId(), news.getName(), news.getPositionRaw(), ChannelKind.ANNOUNCEMENT));
            }
            for (var thread : guild.getThreadChannels()) {
                if (isActivePublicThread(thread)) {
                    list.add(new TargetChannel(
                            thread.getId(), thread.getName(), Integer.MAX_VALUE, ChannelKind.PUBLIC_THREAD));
                }
            }
            list.sort(Comparator.comparingInt(TargetChannel::position)
                    .thenComparing(TargetChannel::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(TargetChannel::id));
            return List.copyOf(list);
        }

        @Override
        public List<AssignableRole> roles() {
            return guild.getRoles().stream()
                    .filter(role -> isAssignableByBot(guild, role))
                    .map(role -> new AssignableRole(role.getId(), role.getName(), role.getPositionRaw()))
                    .sorted(Comparator.comparingInt(AssignableRole::position).reversed()
                            .thenComparing(AssignableRole::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(AssignableRole::id))
                    .toList();
        }

        @Override
        public List<GuildEmoji> emojis() {
            return guild.getEmojis().stream()
                    .filter(e -> e.isAvailable() && !e.getName().isBlank())
                    .map(e -> new GuildEmoji(e.getId(), e.getName(), e.isAnimated()))
                    .sorted(Comparator.comparing(GuildEmoji::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(GuildEmoji::id))
                    .toList();
        }
    }
}
