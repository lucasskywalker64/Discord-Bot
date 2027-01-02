package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.twitch.checkin.CheckInConstants;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardHandler;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.AddCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.EditCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.RemoveCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.SettingsView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.VipStatus;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.SelectOption;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

public class TwitchCheckInInteractionHandler {

    private static final Logger log = LoggerFactory.getLogger(TwitchCheckInInteractionHandler.class);
    private static final int MAX_PENDING_SELECTS = 512;
    private static final int MAX_PENDING_MODALS = 512;
    private static final int MAX_PENDING_SELECTS_PER_GUILD = 32;
    private static final int MAX_PENDING_MODALS_PER_GUILD = 32;
    private static final int MAX_SELECT_OPTIONS = 25;
    private static final int MAX_SELECT_ROWS = 5;
    private static final int MAX_SELECT_LABEL = 100;
    private static final int MAX_SELECT_DESCRIPTION = 100;

    private final CheckInRewardHandler handler;
    private final Executor executor;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, PendingInteraction> pending = new ConcurrentHashMap<>();

    public TwitchCheckInInteractionHandler(CheckInRewardHandler handler, Executor executor, Clock clock) {
        this.handler = Objects.requireNonNull(handler, "handler");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    static OptionData modeOption() {
        return new OptionData(OptionType.STRING, "mode", "Tracking mode (defaults to Check-in)")
                .addChoice("FIRST / Leaderboard", TrackingMode.FIRST.name())
                .addChoice("Check-in (VIP settings)", TrackingMode.CHECK_IN.name());
    }

    static OptionData vipOption() {
        return new OptionData(OptionType.BOOLEAN, "vip",
                "Enable VIP awards on check-in thresholds (Check-in mode only)");
    }

    static TrackingMode selectedMode(SlashCommandInteractionEvent event) {
        var option = event.getOption("mode");
        return option == null ? TrackingMode.CHECK_IN : TrackingMode.valueOf(option.getAsString());
    }

    static @Nullable Boolean selectedVipEnabled(SlashCommandInteractionEvent event) {
        var option = event.getOption("vip");
        return option == null ? null : option.getAsBoolean();
    }

    static String describeMode(TrackingMode mode, boolean vipEnabled,
                               @Nullable Integer requiredCount, @Nullable Integer durationDays) {
        if (mode == TrackingMode.FIRST) {
            return "FIRST / Leaderboard";
        }
        String vipState = vipEnabled ? "VIP: " + durationDays + "d" : "VIP: off (" + durationDays + "d)";
        return "Check-in · Threshold: " + requiredCount + ", " + vipState;
    }

    public List<ActionRow> createSelectPrompt(Action action,
                                              TrackingMode mode,
                                              @Nullable Boolean vipEnabled,
                                              String guildId,
                                              String actorId,
                                              UUID enrollment,
                                              UUID streamerBindingId,
                                              List<RewardChoice> choices,
                                              String placeholder) {
        if (choices.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        pruneExpired(now);
        evictActorPrompts(guildId, actorId, false);
        if (countForGuild(guildId, false) >= MAX_PENDING_SELECTS_PER_GUILD
                || countPending(false) >= MAX_PENDING_SELECTS) {
            return List.of();
        }
        int maxChoices = MAX_SELECT_OPTIONS * MAX_SELECT_ROWS;
        List<RewardChoice> bounded = choices.size() <= maxChoices
                ? choices
                : choices.subList(0, maxChoices);
        Map<String, RewardChoice> byId = new LinkedHashMap<>();
        for (RewardChoice choice : bounded) {
            byId.put(choice.rewardId(), choice);
        }
        String token = nextToken(now, action, mode, vipEnabled, guildId, actorId, enrollment, streamerBindingId,
                Map.copyOf(byId), null);
        int pages = (bounded.size() + MAX_SELECT_OPTIONS - 1) / MAX_SELECT_OPTIONS;
        var rows = new java.util.ArrayList<ActionRow>(pages);
        for (int page = 0; page < pages; page++) {
            int from = page * MAX_SELECT_OPTIONS;
            int to = Math.min(from + MAX_SELECT_OPTIONS, bounded.size());
            String customId = pages == 1
                    ? CheckInConstants.SELECT_CUSTOM_ID_PREFIX + token
                    : CheckInConstants.SELECT_CUSTOM_ID_PREFIX + token + ":" + page;
            String pagePlaceholder = pages == 1
                    ? placeholder
                    : placeholder + " (" + (from + 1) + "-" + to + " of " + bounded.size() + ")";
            var menu = StringSelectMenu.create(customId)
                    .setPlaceholder(truncate(pagePlaceholder, 150))
                    .setRequiredRange(1, 1);
            for (RewardChoice choice : bounded.subList(from, to)) {
                var option = SelectOption.of(truncate(choice.title(), MAX_SELECT_LABEL), choice.rewardId());
                if (choice.description() != null && !choice.description().isBlank()) {
                    option = option.withDescription(truncate(choice.description(), MAX_SELECT_DESCRIPTION));
                }
                menu.addOptions(option);
            }
            rows.add(ActionRow.of(menu.build()));
        }
        return List.copyOf(rows);
    }

    public boolean handleStringSelect(StringSelectInteractionEvent event, UUID currentEnrollment) {
        String componentId = event.getComponentId();
        if (!componentId.startsWith(CheckInConstants.SELECT_CUSTOM_ID_PREFIX)) {
            return false;
        }
        String rawToken = componentId.substring(CheckInConstants.SELECT_CUSTOM_ID_PREFIX.length());
        int pageSep = rawToken.indexOf(':');
        String token = pageSep >= 0 ? rawToken.substring(0, pageSep) : rawToken;
        PendingInteraction state = pending.get(token);
        Instant now = clock.instant();
        if (state == null || state.selected() != null || !state.expiresAt().isAfter(now)) {
            if (state != null && !state.expiresAt().isAfter(now)) {
                pending.remove(token, state);
            }
            event.reply("This reward tracking prompt has expired. Run the command again.").setEphemeral(true).queue();
            return true;
        }
        Guild guild = event.getGuild();
        if (guild == null || !state.guildId().equals(guild.getId())) {
            event.reply("This reward tracking prompt belongs to another guild.").setEphemeral(true).queue();
            return true;
        }
        if (!state.actorId().equals(event.getUser().getId())) {
            event.reply("Only the user who started this reward tracking command can use this menu.")
                    .setEphemeral(true).queue();
            return true;
        }
        if (!state.enrollment().equals(currentEnrollment)) {
            pending.remove(token, state);
            event.reply("Guild enrollment changed. Run the command again.").setEphemeral(true).queue();
            return true;
        }
        if (!isAuthorizedMember(guild, event.getUser().getId(), event.getMember())) {
            event.reply("Only the guild owner or a Discord administrator can manage Twitch reward tracking.")
                    .setEphemeral(true).queue();
            return true;
        }

        List<String> values = event.getValues();
        if (values.isEmpty()) {
            event.reply("Select a reward first.").setEphemeral(true).queue();
            return true;
        }
        RewardChoice chosen = state.choices().get(values.getFirst());
        if (chosen == null) {
            event.reply("That reward selection is no longer valid. Run the command again.").setEphemeral(true).queue();
            return true;
        }

        if (state.action() == Action.REMOVE || state.mode() == TrackingMode.FIRST) {
            if (!pending.remove(token, state)) {
                event.reply("This reward tracking change was already submitted.").setEphemeral(true).queue();
                return true;
            }
            event.deferReply(true).submit()
                    .thenCompose(hook -> CompletableFuture
                            .supplyAsync(() -> submitChange(state, guild, event.getMember(), chosen, null, null), executor)
                            .thenCompose(reply -> hook.editOriginal(reply).submit()))
                    .exceptionally(failure -> {
                        log.warn("Failed handling reward tracking select guildId={}", guild.getId(), failure);
                        if (event.isAcknowledged()) {
                            event.getHook().editOriginal("Command failed. Please try again.").queue();
                        }
                        return null;
                    });
            return true;
        }

        pruneExpired(now);
        evictActorPrompts(state.guildId(), state.actorId(), true);
        if (countForGuild(state.guildId(), true) >= MAX_PENDING_MODALS_PER_GUILD
                || countPending(true) >= MAX_PENDING_MODALS) {
            event.reply("Too many check-in prompts are active right now. Try again shortly.").setEphemeral(true).queue();
            return true;
        }
        String modalToken = nextToken(now, state.action(), state.mode(), state.vipEnabled(),
                state.guildId(), state.actorId(), state.enrollment(), state.streamerBindingId(), Map.of(), chosen);
        Modal modal = buildConfigModal(modalToken, state.action(), chosen);
        event.replyModal(modal).queue(
                _ -> {},
                failure -> {
                    pending.remove(modalToken);
                    log.warn("Failed opening check-in config modal guildId={}", guild.getId(), failure);
                });
        return true;
    }

    public boolean handleModal(ModalInteractionEvent event, UUID currentEnrollment) {
        String modalId = event.getModalId();
        if (!modalId.startsWith(CheckInConstants.MODAL_CUSTOM_ID_PREFIX)) {
            return false;
        }
        String token = modalId.substring(CheckInConstants.MODAL_CUSTOM_ID_PREFIX.length());
        PendingInteraction state = pending.get(token);
        Instant now = clock.instant();
        if (state == null || state.selected() == null || !state.expiresAt().isAfter(now)) {
            if (state != null && !state.expiresAt().isAfter(now)) {
                pending.remove(token, state);
            }
            event.reply("This reward tracking form has expired. Run the command again.").setEphemeral(true).queue();
            return true;
        }
        Guild guild = event.getGuild();
        if (guild == null || !state.guildId().equals(guild.getId())) {
            event.reply("This reward tracking form belongs to another guild.").setEphemeral(true).queue();
            return true;
        }
        if (!state.actorId().equals(event.getUser().getId())) {
            event.reply("Only the user who started this reward tracking command can submit this form.")
                    .setEphemeral(true).queue();
            return true;
        }
        if (!state.enrollment().equals(currentEnrollment)) {
            pending.remove(token, state);
            event.reply("Guild enrollment changed. Run the command again.").setEphemeral(true).queue();
            return true;
        }
        if (!pending.remove(token, state)) {
            event.reply("This reward tracking form was already submitted.").setEphemeral(true).queue();
            return true;
        }

        var requiredMapping = event.getValue(CheckInConstants.MODAL_REQUIRED_COUNT_INPUT_ID);
        var durationMapping = event.getValue(CheckInConstants.MODAL_DURATION_DAYS_INPUT_ID);
        Integer requiredCount = parsePositiveInt(requiredMapping == null ? null : requiredMapping.getAsString());
        Integer durationDays = parsePositiveInt(durationMapping == null ? null : durationMapping.getAsString());
        if (requiredCount == null) {
            event.reply("Required redemptions must be a positive whole number (at least 1).")
                    .setEphemeral(true).queue();
            return true;
        }
        if (durationDays == null) {
            event.reply("VIP duration in days must be a positive whole number (at least 1).")
                    .setEphemeral(true).queue();
            return true;
        }

        RewardChoice selected = state.selected();
        event.deferReply(true).submit()
                .thenCompose(hook -> CompletableFuture.supplyAsync(
                        () -> submitChange(state, guild, event.getMember(), selected, requiredCount, durationDays),
                        executor).thenCompose(reply -> hook.editOriginal(reply).submit()))
                .exceptionally(failure -> {
                    log.warn("Failed handling check-in modal guildId={}", guild.getId(), failure);
                    if (event.isAcknowledged()) {
                        event.getHook().editOriginal("Command failed. Please try again.").queue();
                    }
                    return null;
                });
        return true;
    }

    private String submitChange(PendingInteraction state, Guild guild, @Nullable Member member, RewardChoice reward,
                                @Nullable Integer requiredCount, @Nullable Integer durationDays) {
        var actor = new GuildActor.Discord(state.actorId(), state.enrollment());
        var directory = new JdaCheckInGuildDirectory(guild, member);
        Boolean effectiveVipEnabled = resolveVipEnabled(state, reward);
        return switch (state.action()) {
            case ADD -> renderConfiguration(handler.add(new AddCommand(
                    actor, guild.getId(), state.enrollment(), state.streamerBindingId(), reward.rewardId(),
                    state.mode(), effectiveVipEnabled, requiredCount, durationDays), directory),
                    state, reward, effectiveVipEnabled, requiredCount, durationDays);
            case EDIT -> renderConfiguration(handler.edit(new EditCommand(
                    actor, guild.getId(), state.enrollment(), state.streamerBindingId(), reward.rewardId(),
                    Objects.requireNonNull(reward.version()), state.mode(), effectiveVipEnabled, requiredCount,
                    durationDays), directory),
                    state, reward, effectiveVipEnabled, requiredCount, durationDays);
            case REMOVE -> renderRemove(handler.remove(new RemoveCommand(
                    actor, guild.getId(), state.enrollment(), state.streamerBindingId(), reward.rewardId(),
                    Objects.requireNonNull(reward.version())), directory), reward.title());
        };
    }

    private static @Nullable Boolean resolveVipEnabled(PendingInteraction state, RewardChoice reward) {
        if (state.mode() == TrackingMode.FIRST) {
            return state.vipEnabled();
        }
        if (state.vipEnabled() != null) {
            return state.vipEnabled();
        }
        if (state.action() == Action.EDIT && reward.currentMode() == TrackingMode.CHECK_IN) {
            return reward.currentVipEnabled();
        }
        return Boolean.TRUE;
    }

    private Modal buildConfigModal(String modalToken, Action action, RewardChoice reward) {
        var requiredBuilder = TextInput.create(CheckInConstants.MODAL_REQUIRED_COUNT_INPUT_ID, TextInputStyle.SHORT)
                .setRequired(true)
                .setMaxLength(10)
                .setPlaceholder("e.g. 5");
        var durationBuilder = TextInput.create(CheckInConstants.MODAL_DURATION_DAYS_INPUT_ID, TextInputStyle.SHORT)
                .setRequired(true)
                .setMaxLength(10)
                .setPlaceholder("e.g. 7");
        if (action == Action.EDIT && reward.currentRequiredCount() != null && reward.currentDurationDays() != null) {
            requiredBuilder.setValue(Integer.toString(reward.currentRequiredCount()));
            durationBuilder.setValue(Integer.toString(reward.currentDurationDays()));
        }
        String modalTitle = truncate((action == Action.ADD ? "Add: " : "Edit: ") + reward.title(), 45);
        return Modal.create(CheckInConstants.MODAL_CUSTOM_ID_PREFIX + modalToken, modalTitle)
                .addComponents(
                        Label.of("Required redemptions", requiredBuilder.build()),
                        Label.of("VIP duration (days)", durationBuilder.build()))
                .build();
    }

    private String nextToken(Instant now,
                             Action action,
                             TrackingMode mode,
                             @Nullable Boolean vipEnabled,
                             String guildId,
                             String actorId,
                             UUID enrollment,
                             UUID streamerBindingId,
                             Map<String, RewardChoice> choices,
                             @Nullable RewardChoice selected) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        pending.put(token, new PendingInteraction(
                action, mode, vipEnabled, guildId, actorId, enrollment, streamerBindingId, choices, selected,
                now.plus(CheckInConstants.INTERACTION_LIFETIME)));
        return token;
    }

    private void pruneExpired(Instant now) {
        pending.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
    }

    private void evictActorPrompts(String guildId, String actorId, boolean modalOnly) {
        pending.entrySet().removeIf(entry -> {
            PendingInteraction value = entry.getValue();
            boolean isModal = value.selected() != null;
            return value.guildId().equals(guildId)
                    && value.actorId().equals(actorId)
                    && isModal == modalOnly;
        });
    }

    private int countPending(boolean modalOnly) {
        int count = 0;
        for (PendingInteraction value : pending.values()) {
            boolean isModal = value.selected() != null;
            if (isModal == modalOnly) {
                count++;
            }
        }
        return count;
    }

    private int countForGuild(String guildId, boolean modalOnly) {
        int count = 0;
        for (PendingInteraction value : pending.values()) {
            boolean isModal = value.selected() != null;
            if (isModal == modalOnly && value.guildId().equals(guildId)) {
                count++;
            }
        }
        return count;
    }

    static String renderOutcomeFailure(GuildOperationOutcome<SettingsView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.ValidationFailed(_, var msg) -> msg;
            case GuildOperationOutcome.Forbidden(_, _, var msg) -> msg;
            case GuildOperationOutcome.Conflict(_, _, var msg) -> msg;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the guild owner or a Discord administrator can manage Twitch reward tracking.";
            case GuildOperationOutcome.Unavailable(_, _, var msg) -> msg;
            case GuildOperationOutcome.Success _ -> throw new IllegalStateException("Unexpected success outcome");
        };
    }

    private static boolean isAuthorizedMember(Guild guild, String discordId, @Nullable Member member) {
        if (Long.toUnsignedString(guild.getOwnerIdLong()).equals(discordId)) {
            return true;
        }
        Member resolved = member != null ? member : guild.getMemberById(discordId);
        return resolved != null && resolved.hasPermission(Permission.ADMINISTRATOR);
    }

    private static @Nullable Integer parsePositiveInt(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            return parsed >= 1 ? parsed : null;
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static String renderConfiguration(GuildOperationOutcome<SettingsView> outcome, PendingInteraction state,
                                              RewardChoice reward, @Nullable Boolean vipEnabled,
                                              @Nullable Integer requiredCount, @Nullable Integer durationDays) {
        if (outcome instanceof GuildOperationOutcome.Success(var view)) {
            boolean adding = state.action() == Action.ADD;
            boolean vipOn = !Boolean.FALSE.equals(vipEnabled);
            String base = state.mode() == TrackingMode.FIRST
                    ? (adding ? "Setup complete! Added leaderboard tracking for this reward."
                              : "Updated **%s** to FIRST / Leaderboard tracking.".formatted(reward.title()))
                    : "%s check-in reward **%s** (VIP: %s, threshold: %d %s, VIP duration: %d %s)."
                        .formatted(adding ? "Configured" : "Updated", reward.title(),
                                vipOn ? "enabled" : "disabled",
                                requiredCount, Integer.valueOf(1).equals(requiredCount) ? "redemption" : "redemptions",
                                durationDays, Integer.valueOf(1).equals(durationDays) ? "day" : "days");
            var reply = new StringBuilder(base);
            if (adding && view.chatDetail() != null) {
                reply.append("\nNote: ").append(view.chatDetail());
            }
            if (state.mode() == TrackingMode.CHECK_IN && vipOn
                    && (view.vipStatus().status() == VipStatus.CAPABILITY_MISSING
                            || view.vipStatus().status() == VipStatus.REAUTHORIZATION_REQUIRED)
                    && view.vipStatus().detail() != null) {
                reply.append("\nVIP note: ").append(view.vipStatus().detail());
            }
            return reply.toString();
        }
        return renderOutcomeFailure(outcome);
    }

    private static String renderRemove(GuildOperationOutcome<SettingsView> outcome, String rewardTitle) {
        if (outcome instanceof GuildOperationOutcome.Success) {
            return "Removed tracked reward **%s**. Future redemptions will not be counted; historical totals are retained."
                    .formatted(rewardTitle);
        }
        return renderOutcomeFailure(outcome);
    }

    private static String truncate(String text, int maxLength) {
        if (text.length() <= maxLength) {
            return text;
        }
        return maxLength <= 3 ? text.substring(0, Math.max(0, maxLength)) : text.substring(0, maxLength - 3) + "...";
    }

    public enum Action { ADD, EDIT, REMOVE }

    public record RewardChoice(
            String rewardId,
            String title,
            @Nullable String description,
            @Nullable TrackingMode currentMode,
            boolean currentVipEnabled,
            @Nullable Integer currentRequiredCount,
            @Nullable Integer currentDurationDays,
            @Nullable Integer version
    ) {}

    private record PendingInteraction(
            Action action,
            TrackingMode mode,
            @Nullable Boolean vipEnabled,
            String guildId,
            String actorId,
            UUID enrollment,
            UUID streamerBindingId,
            Map<String, RewardChoice> choices,
            @Nullable RewardChoice selected,
            Instant expiresAt
    ) {}
}
