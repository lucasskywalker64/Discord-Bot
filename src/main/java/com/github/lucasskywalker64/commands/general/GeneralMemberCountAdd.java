package com.github.lucasskywalker64.commands.general;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.general.GeneralSettingsHandler;
import com.github.lucasskywalker64.guild.general.GeneralSettingsView;
import com.github.lucasskywalker64.guild.general.GetGeneralSettingsQuery;
import com.github.lucasskywalker64.guild.general.MemberCountStatus;
import com.github.lucasskywalker64.guild.general.SetMemberCountChannelCommand;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class GeneralMemberCountAdd implements SubcommandModule {

    private final GeneralSettingsHandler handler;
    private final Executor executor;

    public GeneralMemberCountAdd(GeneralSettingsHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(
                GeneralPing.ROOT,
                null, new SubcommandData("addmembercount", "Read or set the member-count voice channel")
                .addOptions(new OptionData(OptionType.CHANNEL, "channel", "Voice channel to store; omit to read", false)
                        .setChannelTypes(ChannelType.VOICE)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var option = event.getOption("channel");
        var selectedChannel = option == null ? null : option.getAsChannel();
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        GuildDirectory directory = (_, _) -> new GuildDirectory.LookupResult.Present(
                new JdaGuildView(guild, selectedChannel));
        var renameGateway = new JdaMemberCountGateway(guild);
        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> execute(actor, context.guildId(), selectedChannel, directory, renameGateway), executor)
                .thenCompose(message -> hook.editOriginal(message).submit()));
    }

    private String execute(GuildActor.Discord actor, String guildId, @Nullable GuildChannelUnion selectedChannel,
                           GuildDirectory directory, JdaMemberCountGateway renameGateway) {
        boolean write = selectedChannel != null;
        var outcome = write
                ? handler.setMemberCountChannel(
                        new SetMemberCountChannelCommand(actor, guildId, actor.enrollment(), selectedChannel.getId()),
                        directory,
                        renameGateway)
                : handler.get(new GetGeneralSettingsQuery(actor, guildId), directory);
        return render(outcome, write);
    }

    private static String render(GuildOperationOutcome<GeneralSettingsView> outcome, boolean write) {
        return renderOutcome(outcome, view -> {
            if (write) {
                String base = "Member-count voice channel set to <#%s>.".formatted(view.memberCountChannelId());
                MemberCountStatus status = view.memberCountStatus();
                if (status.failureReason() != null) {
                    return base + " Warning: " + status.failureReason();
                }
                if (status.state() == MemberCountStatus.State.PENDING) {
                    return base + " Initial sync is pending.";
                }
                return base;
            }
            var stored = view.memberCountChannelId();
            return stored == null
                    ? "Member-count voice channel is not set."
                    : "Member-count voice channel: <#%s>.".formatted(stored);
        });
    }

    static String renderOutcome(GuildOperationOutcome<GeneralSettingsView> outcome,
                                java.util.function.Function<GeneralSettingsView, String> onSuccess) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> onSuccess.apply(view);
            case GuildOperationOutcome.ValidationFailed(_, var message) -> message;
            case GuildOperationOutcome.Forbidden(_, _, var message) -> message;
            case GuildOperationOutcome.Conflict(_, _, var message) -> message;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the current guild owner can read or change this setting.";
            case GuildOperationOutcome.Unavailable _ -> "Command failed. Please try again.";
        };
    }

    record JdaGuildView(Guild guild, @Nullable GuildChannelUnion selectedChannel)
            implements GuildDirectory.GuildView {
        @Override
        public String ownerId() {
            return Long.toUnsignedString(guild.getOwnerIdLong());
        }

        @Override
        public boolean hasVoiceChannel(String channelId) {
            if (selectedChannel != null && channelId.equals(selectedChannel.getId())) {
                return selectedChannel.getType() == ChannelType.VOICE
                        && guild.getId().equals(selectedChannel.getGuild().getId())
                        && guild.getVoiceChannelById(channelId) != null;
            }
            return guild.getVoiceChannelById(channelId) != null;
        }

        @Override
        public List<GuildDirectory.VoiceChannel> voiceChannels() {
            return List.of();
        }
    }
}
