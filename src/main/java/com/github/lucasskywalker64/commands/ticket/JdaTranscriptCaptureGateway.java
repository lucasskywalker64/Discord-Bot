package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Attachment;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.ContentFormat;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Embed;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.EmbedAuthor;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.EmbedField;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.EmbedFooter;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Mentions;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.ReplyReference;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.MessageType;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Color;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class JdaTranscriptCaptureGateway implements TranscriptCaptureGateway {

    private static final Logger log = LoggerFactory.getLogger(JdaTranscriptCaptureGateway.class);
    private static final long DISCORD_EPOCH_MILLIS = 1420070400000L;
    private static final int DISCORD_SNOWFLAKE_TIMESTAMP_SHIFT = 22;
    private static final int PAGE_SIZE = 100;
    private static final int MAX_REPLY_PREVIEW_LENGTH = 160;
    private static final int OVERWRITE_TYPE_ROLE = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final Pattern USER_MENTION_PATTERN = Pattern.compile("<@!?([1-9][0-9]{0,19})>");
    private static final Pattern ROLE_MENTION_PATTERN = Pattern.compile("<@&([1-9][0-9]{0,19})>");
    private static final Pattern CHANNEL_MENTION_PATTERN = Pattern.compile("<#([1-9][0-9]{0,19})>");

    private final Guild guild;
    private final ChannelOverwriteFetcher overwriteFetcher;

    public JdaTranscriptCaptureGateway(Guild guild) {
        this(guild, JdaTranscriptCaptureGateway::fetchOverwritesViaRest);
    }

    JdaTranscriptCaptureGateway(Guild guild, ChannelOverwriteFetcher overwriteFetcher) {
        this.guild = Objects.requireNonNull(guild, "guild");
        this.overwriteFetcher = Objects.requireNonNull(overwriteFetcher, "overwriteFetcher");
    }

    @Override
    public CaptureOutcome capture(String guildId, String channelId, int ticketNumber, @Nullable Instant cutoffAt) {
        return capture(guildId, channelId, ticketNumber, cutoffAt, () -> true);
    }

    @Override
    public CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                  @Nullable Instant cutoffAt, BooleanSupplier keepAlive) {
        Objects.requireNonNull(keepAlive, "keepAlive");
        if (!guild.getId().equals(guildId)) {
            return new CaptureOutcome.Failed("Guild mismatch during transcript capture");
        }
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return verifyMissingChannel(channelId);
        }

        List<Message> rawMessages;
        try {
            rawMessages = fetchChronologicalHistory(channel, cutoffAt, keepAlive);
        } catch (CaptureAbortedException _) {
            return new CaptureOutcome.Aborted();
        } catch (ErrorResponseException err) {
            if (err.getErrorResponse() == ErrorResponse.UNKNOWN_CHANNEL) {
                return new CaptureOutcome.ChannelMissing();
            }
            log.warn("Failed capturing message history guildId={} channelId={} ticketNumber={}",
                    guildId, channelId, ticketNumber, err);
            return new CaptureOutcome.Failed("Failed to retrieve complete ticket message history from Discord");
        } catch (RuntimeException failure) {
            log.warn("Failed capturing message history guildId={} channelId={} ticketNumber={}",
                    guildId, channelId, ticketNumber, failure);
            return new CaptureOutcome.Failed("Failed to retrieve complete ticket message history from Discord");
        }

        if (!keepAlive.getAsBoolean()) {
            return new CaptureOutcome.Aborted();
        }

        Map<String, String> knownUserNames = new HashMap<>();
        Set<String> channelViewers;
        try {
            channelViewers = resolveChannelViewers(channel, knownUserNames);
        } catch (ErrorResponseException err) {
            if (err.getErrorResponse() == ErrorResponse.UNKNOWN_CHANNEL) {
                return new CaptureOutcome.ChannelMissing();
            }
            log.warn("Failed resolving channel viewers guildId={} channelId={} ticketNumber={}",
                    guildId, channelId, ticketNumber, err);
            return new CaptureOutcome.Failed("Failed to resolve ticket channel access overrides from Discord");
        } catch (RuntimeException failure) {
            log.warn("Failed resolving channel viewers guildId={} channelId={} ticketNumber={}",
                    guildId, channelId, ticketNumber, failure);
            return new CaptureOutcome.Failed("Failed to resolve ticket channel access overrides from Discord");
        }

        List<TranscriptSnapshot.Message> mappedMessages = new ArrayList<>(rawMessages.size());
        Map<String, AttachmentDownloader> attachmentSources = new LinkedHashMap<>();
        Set<String> systemMessageIds = new HashSet<>();
        for (Message msg : rawMessages) {
            mappedMessages.add(mapMessage(msg, knownUserNames));
            MessageType type = msg.getType();
            if (type != null && type.isSystem() && msg.getId() != null) {
                systemMessageIds.add(msg.getId());
            }
            for (Message.Attachment att : msg.getAttachments()) {
                attachmentSources.putIfAbsent(att.getId(), toDownloader(att));
            }
        }

        String ownerId = guild.getOwnerIdLong() > 0 ? guild.getOwnerId() : null;
        String botUserId = resolveBotUserId();
        return new CaptureOutcome.Captured(
                channel.getName(), ownerId, botUserId, mappedMessages, channelViewers, attachmentSources, systemMessageIds);
    }

    @Override
    public AttachmentSourceLookup fetchAttachmentSources(String guildId, String channelId, Set<String> messageIds) {
        return fetchAttachmentSources(guildId, channelId, messageIds, () -> true);
    }

    @Override
    public AttachmentSourceLookup fetchAttachmentSources(String guildId, String channelId,
                                                         Set<String> messageIds, BooleanSupplier keepAlive) {
        return fetchAttachmentSources(guildId, channelId, messageIds, keepAlive, REQUEST_TIMEOUT::toMillis);
    }

    @Override
    public AttachmentSourceLookup fetchAttachmentSources(String guildId, String channelId,
                                                         Set<String> messageIds, BooleanSupplier keepAlive,
                                                         LongSupplier remainingBudgetMs) {
        Objects.requireNonNull(keepAlive, "keepAlive");
        Objects.requireNonNull(remainingBudgetMs, "remainingBudgetMs");
        if (!guild.getId().equals(guildId)) {
            return new AttachmentSourceLookup.Unavailable("Guild mismatch during attachment lookup");
        }
        if (messageIds == null || messageIds.isEmpty()) {
            return new AttachmentSourceLookup.Found(Map.of());
        }
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return verifyMissingChannel(channelId) instanceof CaptureOutcome.ChannelMissing
                    ? new AttachmentSourceLookup.ChannelMissing()
                    : new AttachmentSourceLookup.Unavailable("Ticket channel is unavailable");
        }
        Map<String, AttachmentDownloader> sources = new LinkedHashMap<>();
        long maxTimeoutMs = REQUEST_TIMEOUT.toMillis();
        for (String messageId : messageIds) {
            if (!keepAlive.getAsBoolean()) {
                return new AttachmentSourceLookup.Aborted();
            }
            if (!TranscriptUrls.isValidDiscordId(messageId)) {
                continue;
            }
            long remainingMs = remainingBudgetMs.getAsLong();
            if (remainingMs <= 0L) {
                return new AttachmentSourceLookup.Aborted();
            }
            long timeoutMs = Math.min(maxTimeoutMs, remainingMs);
            try {
                Message msg = channel.retrieveMessageById(messageId)
                        .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .complete();
                if (msg != null) {
                    for (Message.Attachment att : msg.getAttachments()) {
                        sources.putIfAbsent(att.getId(), toDownloader(att));
                    }
                }
            } catch (ErrorResponseException err) {
                ErrorResponse response = err.getErrorResponse();
                if (response == ErrorResponse.UNKNOWN_CHANNEL) {
                    return new AttachmentSourceLookup.ChannelMissing();
                }
                if (response == ErrorResponse.UNKNOWN_MESSAGE) {
                    continue;
                }
                log.warn("Failed retrieving message attachments guildId={} channelId={} messageId={}",
                        guildId, channelId, messageId, err);
                return new AttachmentSourceLookup.Unavailable("Failed retrieving message attachments from Discord");
            } catch (RuntimeException failure) {
                if (Thread.currentThread().isInterrupted() || remainingBudgetMs.getAsLong() <= 0L) {
                    return new AttachmentSourceLookup.Aborted();
                }
                log.warn("Failed retrieving message attachments guildId={} channelId={} messageId={}",
                        guildId, channelId, messageId, failure);
                return new AttachmentSourceLookup.Unavailable("Failed retrieving message attachments from Discord");
            }
        }
        return new AttachmentSourceLookup.Found(sources);
    }

    private static AttachmentDownloader toDownloader(Message.Attachment attachment) {
        return timeout -> {
            CompletableFuture<java.io.InputStream> downloadFuture = attachment.getProxy().download();
            try {
                return downloadFuture.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                closeLateStream(downloadFuture);
                throw new IOException("Timed out opening Discord attachment download stream", ex);
            } catch (InterruptedException ex) {
                closeLateStream(downloadFuture);
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted opening Discord attachment download stream", ex);
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IOException("Failed opening Discord attachment download stream",
                        cause == null ? ex : cause);
            }
        };
    }

    private static void closeLateStream(CompletableFuture<java.io.InputStream> future) {
        future.whenComplete((stream, _) -> {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException failure) {
                    log.debug("Failed closing late Discord attachment stream", failure);
                }
            }
        });
        future.cancel(true);
    }

    private CaptureOutcome verifyMissingChannel(String channelId) {
        var jda = guild.getJDA();
        if (jda == null) {
            return new CaptureOutcome.Failed("Ticket channel is unavailable");
        }
        try {
            RestAction<DataObject> action = new RestActionImpl<>(
                    jda,
                    Route.Channels.GET_CHANNEL.compile(channelId),
                    (response, _) -> response.getObject());
            action.timeout(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).complete();
            return new CaptureOutcome.Failed("Ticket channel is unavailable in gateway cache");
        } catch (ErrorResponseException err) {
            if (err.getErrorResponse() == ErrorResponse.UNKNOWN_CHANNEL) {
                return new CaptureOutcome.ChannelMissing();
            }
            log.warn("Failed verifying missing ticket channel guildId={} channelId={}", guild.getId(), channelId, err);
            return new CaptureOutcome.Failed("Ticket channel is unavailable");
        } catch (RuntimeException failure) {
            log.warn("Failed verifying missing ticket channel guildId={} channelId={}", guild.getId(), channelId, failure);
            return new CaptureOutcome.Failed("Ticket channel is unavailable");
        }
    }

    private List<Message> fetchChronologicalHistory(TextChannel channel, @Nullable Instant cutoffAt,
                                                    BooleanSupplier keepAlive) {
        long timeoutMs = REQUEST_TIMEOUT.toMillis();
        List<Message> newestFirst = new ArrayList<>();
        List<Message> page;
        if (cutoffAt == null) {
            page = channel.getHistory()
                    .retrievePast(PAGE_SIZE)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .complete();
        } else {
            long cutoffMs = cutoffAt.toEpochMilli();
            if (cutoffMs < DISCORD_EPOCH_MILLIS) {
                return List.of();
            }
            long exclusiveUpperBound = ((cutoffMs + 1L) - DISCORD_EPOCH_MILLIS) << DISCORD_SNOWFLAKE_TIMESTAMP_SHIFT;
            var initialHistory = channel.getHistoryBefore(exclusiveUpperBound, PAGE_SIZE)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .complete();
            page = initialHistory == null ? List.of() : initialHistory.getRetrievedHistory();
        }
        if (page == null || page.isEmpty()) {
            return List.of();
        }
        appendWithinCutoff(newestFirst, page, cutoffAt);
        while (page.size() == PAGE_SIZE) {
            if (!keepAlive.getAsBoolean()) {
                throw new CaptureAbortedException();
            }
            String oldestId = page.getLast().getId();
            var olderHistory = channel.getHistoryBefore(oldestId, PAGE_SIZE)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .complete();
            page = olderHistory == null ? List.of() : olderHistory.getRetrievedHistory();
            if (page.isEmpty()) {
                break;
            }
            appendWithinCutoff(newestFirst, page, cutoffAt);
        }
        Collections.reverse(newestFirst);
        return newestFirst;
    }

    private static final class CaptureAbortedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static void appendWithinCutoff(List<Message> target, List<Message> page, @Nullable Instant cutoffAt) {
        if (cutoffAt == null) {
            target.addAll(page);
            return;
        }
        for (Message msg : page) {
            if (!msg.getTimeCreated().toInstant().isAfter(cutoffAt)) {
                target.add(msg);
            }
        }
    }

    private Set<String> resolveChannelViewers(TextChannel channel, Map<String, String> knownUserNames) {
        List<ChannelOverwrite> overwrites = overwriteFetcher.fetch(guild, channel);
        long publicRoleId = guild.getPublicRole().getIdLong();
        Set<Long> allowedRoleIds = new HashSet<>();
        Set<String> explicitMemberIds = new LinkedHashSet<>();
        Set<String> deniedMemberIds = new HashSet<>();

        for (ChannelOverwrite overwrite : overwrites) {
            if (!overwrite.role() && deniesViewChannel(overwrite)) {
                deniedMemberIds.add(overwrite.id());
                continue;
            }
            if (!allowsViewChannel(overwrite)) {
                continue;
            }
            if (overwrite.role()) {
                long roleId = Long.parseUnsignedLong(overwrite.id());
                if (roleId != publicRoleId) {
                    allowedRoleIds.add(roleId);
                }
            } else {
                explicitMemberIds.add(overwrite.id());
            }
        }

        Map<String, Boolean> memberBotFlags = new HashMap<>();
        Set<String> viewers = new LinkedHashSet<>();

        if (!allowedRoleIds.isEmpty()) {
            List<Member> members = findGuildMembers();
            for (Member member : members) {
                String memberId = member.getId();
                boolean isBot = member.getUser().isBot();
                memberBotFlags.put(memberId, isBot);
                knownUserNames.putIfAbsent(memberId, member.getEffectiveName());
                if (!isBot && !deniedMemberIds.contains(memberId) && hasAnyRole(member, allowedRoleIds)) {
                    viewers.add(memberId);
                }
            }
        }

        String botUserId = resolveBotUserId();
        for (String memberId : explicitMemberIds) {
            if (memberId.equals(botUserId)) {
                continue;
            }
            Boolean botFlag = memberBotFlags.get(memberId);
            if (botFlag == null) {
                botFlag = resolveBotFlag(memberId, knownUserNames);
            }
            if (!Boolean.TRUE.equals(botFlag)) {
                viewers.add(memberId);
            }
        }
        return Set.copyOf(viewers);
    }

    private @Nullable Boolean resolveBotFlag(String userId, Map<String, String> knownUserNames) {
        User cachedUser = findCachedUser(userId, knownUserNames);
        if (cachedUser != null) {
            return cachedUser.isBot();
        }
        var retrieveAction = guild.retrieveMemberById(userId);
        if (retrieveAction == null) {
            return null;
        }
        try {
            Member member = retrieveAction.timeout(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).complete();
            if (member == null) {
                return null;
            }
            knownUserNames.putIfAbsent(userId, member.getEffectiveName());
            return member.getUser().isBot();
        } catch (ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.UNKNOWN_MEMBER || response == ErrorResponse.UNKNOWN_USER) {
                return false;
            }
            throw err;
        }
    }

    private @Nullable User findCachedUser(String userId, Map<String, String> knownUserNames) {
        Member cachedMember = guild.getMemberById(userId);
        if (cachedMember != null) {
            knownUserNames.putIfAbsent(userId, cachedMember.getEffectiveName());
            return cachedMember.getUser();
        }
        var jda = guild.getJDA();
        User cachedUser = jda == null ? null : jda.getUserById(userId);
        if (cachedUser != null) {
            knownUserNames.putIfAbsent(userId, cachedUser.getEffectiveName());
        }
        return cachedUser;
    }

    private List<Member> findGuildMembers() {
        var future = new CompletableFuture<List<Member>>();
        var task = guild.findMembers(_ -> true);
        task.onSuccess(future::complete).onError(future::completeExceptionally);
        try {
            List<Member> result = future.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return result == null ? List.of() : result;
        } catch (InterruptedException ex) {
            task.cancel();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while expanding guild role members", ex);
        } catch (Exception ex) {
            task.cancel();
            throw new IllegalStateException("Failed expanding guild role members", ex);
        }
    }

    private static boolean hasAnyRole(Member member, Set<Long> allowedRoleIds) {
        for (Role role : member.getRoles()) {
            if (allowedRoleIds.contains(role.getIdLong())) {
                return true;
            }
        }
        return false;
    }

    private static boolean allowsViewChannel(ChannelOverwrite overwrite) {
        long viewMask = Permission.VIEW_CHANNEL.getRawValue();
        return (overwrite.allow() & viewMask) != 0L && (overwrite.deny() & viewMask) == 0L;
    }

    private static boolean deniesViewChannel(ChannelOverwrite overwrite) {
        return (overwrite.deny() & Permission.VIEW_CHANNEL.getRawValue()) != 0L;
    }

    private TranscriptSnapshot.Message mapMessage(Message msg, Map<String, String> knownUserNames) {
        User author = msg.getAuthor();
        Member member = msg.getMember();
        String authorId = author.getId();
        String authorName = member != null ? member.getEffectiveName() : author.getEffectiveName();
        knownUserNames.put(authorId, authorName);

        Map<String, String> userMentions = new LinkedHashMap<>();
        Map<String, String> roleMentions = new LinkedHashMap<>();
        Map<String, String> channelMentions = new LinkedHashMap<>();

        var mentions = msg.getMentions();
        for (Member mentionedMember : mentions.getMembers()) {
            userMentions.put(mentionedMember.getId(), mentionedMember.getEffectiveName());
            knownUserNames.put(mentionedMember.getId(), mentionedMember.getEffectiveName());
        }
        for (User mentionedUser : mentions.getUsers()) {
            userMentions.putIfAbsent(mentionedUser.getId(), mentionedUser.getEffectiveName());
            knownUserNames.putIfAbsent(mentionedUser.getId(), mentionedUser.getEffectiveName());
        }
        for (Role role : mentions.getRoles()) {
            roleMentions.put(role.getId(), role.getName());
        }
        for (GuildChannel mentionedChannel : mentions.getChannels()) {
            channelMentions.put(mentionedChannel.getId(), mentionedChannel.getName());
        }

        List<Embed> embeds = new ArrayList<>();
        for (MessageEmbed embed : msg.getEmbeds()) {
            if (embed.getDescription() != null) {
                resolveInlineMentions(embed.getDescription(), userMentions, roleMentions, channelMentions, knownUserNames);
            }
            for (MessageEmbed.Field field : embed.getFields()) {
                if (field.getValue() != null) {
                    resolveInlineMentions(field.getValue(), userMentions, roleMentions, channelMentions, knownUserNames);
                }
            }
            embeds.add(mapEmbed(embed));
        }
        if (!msg.getContentRaw().isEmpty()) {
            resolveInlineMentions(msg.getContentRaw(), userMentions, roleMentions, channelMentions, knownUserNames);
        }

        List<Attachment> attachments = msg.getAttachments().stream()
                .map(att -> new Attachment(att.getId(), att.getFileName(), att.getContentType(), att.getSize()))
                .toList();

        ReplyReference replyTo = mapReply(msg);
        String contentRaw = msg.getContentRaw();
        String systemNotice = resolveSystemNotice(msg, contentRaw, embeds, attachments);

        return new TranscriptSnapshot.Message(
                msg.getId(),
                authorId,
                authorName,
                author.getEffectiveAvatarUrl(),
                author.isBot() || msg.isWebhookMessage(),
                msg.getTimeCreated().toInstant(),
                msg.isEdited() && msg.getTimeEdited() != null ? msg.getTimeEdited().toInstant() : null,
                ContentFormat.MARKDOWN,
                contentRaw,
                new Mentions(userMentions, roleMentions, channelMentions),
                replyTo,
                embeds,
                attachments,
                systemNotice
        );
    }

    private void resolveInlineMentions(String text, Map<String, String> userMentions,
                                       Map<String, String> roleMentions, Map<String, String> channelMentions,
                                       Map<String, String> knownUserNames) {
        Matcher userMatcher = USER_MENTION_PATTERN.matcher(text);
        while (userMatcher.find()) {
            String userId = userMatcher.group(1);
            if (userMentions.containsKey(userId) || !TranscriptUrls.isValidDiscordId(userId)) {
                continue;
            }
            String name = knownUserNames.get(userId);
            if (name == null) {
                findCachedUser(userId, knownUserNames);
                name = knownUserNames.get(userId);
            }
            if (name != null) {
                userMentions.put(userId, name);
            }
        }
        Matcher roleMatcher = ROLE_MENTION_PATTERN.matcher(text);
        while (roleMatcher.find()) {
            String roleId = roleMatcher.group(1);
            if (!roleMentions.containsKey(roleId) && TranscriptUrls.isValidDiscordId(roleId)) {
                Role role = guild.getRoleById(roleId);
                if (role != null) {
                    roleMentions.put(roleId, role.getName());
                }
            }
        }
        Matcher channelMatcher = CHANNEL_MENTION_PATTERN.matcher(text);
        while (channelMatcher.find()) {
            String channelId = channelMatcher.group(1);
            if (!channelMentions.containsKey(channelId) && TranscriptUrls.isValidDiscordId(channelId)) {
                GuildChannel mentioned = guild.getGuildChannelById(channelId);
                if (mentioned != null) {
                    channelMentions.put(channelId, mentioned.getName());
                }
            }
        }
    }

    private static @Nullable ReplyReference mapReply(Message msg) {
        Message referenced = msg.getReferencedMessage();
        if (referenced == null) {
            return null;
        }
        User refAuthor = referenced.getAuthor();
        Member refMember = referenced.getMember();
        String refAuthorName = refMember != null ? refMember.getEffectiveName() : refAuthor.getEffectiveName();
        String preview = referenced.getContentRaw().replaceAll("\\s+", " ").strip();
        if (preview.isEmpty()) {
            if (!referenced.getAttachments().isEmpty()) {
                preview = "[Attachment]";
            } else if (!referenced.getEmbeds().isEmpty()) {
                preview = "[Embed]";
            } else {
                preview = "[Message]";
            }
        } else if (preview.length() > MAX_REPLY_PREVIEW_LENGTH) {
            preview = preview.substring(0, MAX_REPLY_PREVIEW_LENGTH - 3) + "...";
        }
        return new ReplyReference(referenced.getId(), refAuthorName, preview);
    }

    private static Embed mapEmbed(MessageEmbed embed) {
        Color color = embed.getColor();
        String hexColor = color == null ? null : String.format("#%06x", color.getRGB() & 0xFFFFFF);
        EmbedAuthor author = embed.getAuthor() == null ? null
                : new EmbedAuthor(embed.getAuthor().getName(), embed.getAuthor().getUrl(), embed.getAuthor().getIconUrl());
        EmbedFooter footer = embed.getFooter() == null ? null
                : new EmbedFooter(embed.getFooter().getText(), embed.getFooter().getIconUrl());
        String thumbnailUrl = embed.getThumbnail() == null ? null : embed.getThumbnail().getUrl();
        String imageUrl = embed.getImage() == null ? null : embed.getImage().getUrl();
        List<EmbedField> fields = embed.getFields().stream()
                .map(field -> new EmbedField(field.getName(), field.getValue(), field.isInline()))
                .toList();
        return new Embed(
                embed.getTitle(),
                embed.getUrl(),
                embed.getDescription(),
                hexColor,
                author,
                footer,
                thumbnailUrl,
                imageUrl,
                embed.getTimestamp() == null ? null : embed.getTimestamp().toInstant(),
                fields
        );
    }

    private static @Nullable String resolveSystemNotice(Message msg, String contentRaw,
                                                        List<Embed> embeds, List<Attachment> attachments) {
        if (!contentRaw.isBlank() || !embeds.isEmpty() || !attachments.isEmpty()) {
            return null;
        }
        if (msg.getType() == MessageType.CHANNEL_PINNED_ADD) {
            return "Pinned a message to this channel.";
        }
        if (!msg.getStickers().isEmpty()) {
            return "Sent a sticker: " + msg.getStickers().getFirst().getName();
        }
        if (msg.getType().isSystem()) {
            return "System message (" + msg.getType().name().toLowerCase().replace('_', ' ') + ").";
        }
        return "Non-text message content.";
    }

    private @Nullable String resolveBotUserId() {
        Member self = guild.getSelfMember();
        if (self != null) {
            return self.getId();
        }
        var jda = guild.getJDA();
        var selfUser = jda == null ? null : jda.getSelfUser();
        return selfUser == null ? null : selfUser.getId();
    }

    private static List<ChannelOverwrite> fetchOverwritesViaRest(Guild guild, TextChannel channel) {
        RestAction<DataObject> action = new RestActionImpl<>(
                guild.getJDA(),
                Route.Channels.GET_CHANNEL.compile(channel.getId()),
                (response, _) -> response.getObject());
        DataObject payload = action.timeout(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).complete();
        if (payload == null) {
            throw new IllegalStateException("Discord returned empty channel payload");
        }
        DataArray overwrites = payload.optArray("permission_overwrites").orElseGet(DataArray::empty);
        List<ChannelOverwrite> parsed = new ArrayList<>(overwrites.length());
        for (int i = 0; i < overwrites.length(); i++) {
            DataObject item = overwrites.getObject(i);
            String id = item.getString("id");
            int type = item.getInt("type");
            long allow = Long.parseUnsignedLong(item.getString("allow", "0"));
            long deny = Long.parseUnsignedLong(item.getString("deny", "0"));
            parsed.add(new ChannelOverwrite(id, type == OVERWRITE_TYPE_ROLE, allow, deny));
        }
        return parsed;
    }

    @FunctionalInterface
    interface ChannelOverwriteFetcher {
        List<ChannelOverwrite> fetch(Guild guild, TextChannel channel);
    }

    record ChannelOverwrite(String id, boolean role, long allow, long deny) {
    }
}
