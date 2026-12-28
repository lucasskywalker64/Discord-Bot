package com.github.lucasskywalker64.commands.general;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.GuildCommandCatalog;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GeneralHelpTest {

    @Test
    void rendersCategorizedClickableMentionsFromCachedGuildCommandIdsWithoutRestCall() throws Exception {
        List<CommandData> definitions = List.of(
                Commands.slash("ticket", "Ticket utilities")
                        .addSubcommands(
                                new SubcommandData("list", "List your tickets"),
                                new SubcommandData("create", "Create a ticket")),
                Commands.slash("general", "General utilities")
                        .addSubcommands(
                                new SubcommandData("ping", "Check latency"),
                                new SubcommandData("help", "Show help"))
                        .addSubcommandGroups(
                                new SubcommandGroupData("notif", "Notifications")
                                        .addSubcommands(
                                                new SubcommandData("twitch", "Twitch alerts"),
                                                new SubcommandData("add", "Add alert"))));
        GuildCommandCatalog catalog = new StubCatalog(definitions, Map.of(
                "general", "111111111111111111",
                "ticket", "222222222222222222"));

        var guild = mock(Guild.class);
        var embeds = invokeHelp(new GeneralHelp(() -> catalog), guild, "guild-1");

        verify(guild, never()).retrieveCommands();
        assertEquals(1, embeds.size());
        MessageEmbed embed = embeds.getFirst();
        assertEquals("Help", embed.getTitle());
        assertEquals(2, embed.getFields().size());

        var generalField = embed.getFields().get(0);
        assertEquals("/general - General utilities", generalField.getName());
        assertEquals("""
                - </general help:111111111111111111> - Show help
                - </general ping:111111111111111111> - Check latency

                [notif] - Notifications
                  - </general notif add:111111111111111111> - Add alert
                  - </general notif twitch:111111111111111111> - Twitch alerts""", generalField.getValue());

        var ticketField = embed.getFields().get(1);
        assertEquals("/ticket - Ticket utilities", ticketField.getName());
        assertEquals("""
                - </ticket create:222222222222222222> - Create a ticket
                - </ticket list:222222222222222222> - List your tickets""", ticketField.getValue());
    }

    @Test
    void fallsBackToRetrieveCommandsWhenCacheMissesAndUsesPlainTextWhenIdStillMissing() throws Exception {
        List<CommandData> definitions = List.of(
                Commands.slash("general", "General utilities")
                        .addSubcommands(new SubcommandData("help", "Show help")),
                Commands.slash("ticket", "Ticket utilities")
                        .addSubcommands(new SubcommandData("create", "Create a ticket")));
        GuildCommandCatalog catalog = new StubCatalog(definitions, Map.of());

        var guild = mock(Guild.class);
        var generalCmd = mock(Command.class);
        when(generalCmd.getName()).thenReturn("general");
        when(generalCmd.getId()).thenReturn("555555555555555555");
        RestAction<List<Command>> retrieveAction = mock();
        when(guild.retrieveCommands()).thenReturn(retrieveAction);
        when(retrieveAction.submit()).thenReturn(CompletableFuture.completedFuture(List.of(generalCmd)));

        var embeds = invokeHelp(new GeneralHelp(() -> catalog), guild, "guild-1");

        verify(guild).retrieveCommands();
        assertEquals(1, embeds.size());
        assertEquals("- </general help:555555555555555555> - Show help", embeds.getFirst().getFields().get(0).getValue());
        assertEquals("- `/ticket create` - Create a ticket", embeds.getFirst().getFields().get(1).getValue());
    }

    @Test
    void fallsBackGracefullyToPlainMentionsWhenRetrieveCommandsFails() throws Exception {
        List<CommandData> definitions = List.of(
                Commands.slash("general", "General utilities")
                        .addSubcommands(new SubcommandData("help", "Show help")));
        GuildCommandCatalog catalog = new StubCatalog(definitions, Map.of());

        var guild = mock(Guild.class);
        RestAction<List<Command>> retrieveAction = mock();
        when(guild.retrieveCommands()).thenReturn(retrieveAction);
        when(retrieveAction.submit()).thenReturn(CompletableFuture.failedFuture(new IOException("discord down")));

        var embeds = invokeHelp(new GeneralHelp(() -> catalog), guild, "guild-1");

        assertEquals(1, embeds.size());
        assertEquals("- `/general help` - Show help", embeds.getFirst().getFields().getFirst().getValue());
    }

    @Test
    void splitsOversizedCategoriesAcrossFieldsAndEmbedsWithinDiscordLimits() {
        List<SlashCommandData> roots = new ArrayList<>();
        for (int r = 0; r < 6; r++) {
            SlashCommandData root = Commands.slash("cat" + r, "Category " + r);
            for (int s = 0; s < 15; s++) {
                root.addSubcommands(new SubcommandData(
                        "sub" + String.format("%02d", s),
                        "A detailed command description explaining usage number " + s + " for testing embed limits"));
            }
            roots.add(root);
        }

        List<MessageEmbed> embeds = GeneralHelp.buildEmbeds(roots, Map.of("cat0", "100000000000000001"));

        assertTrue(embeds.size() >= 2, "Expected multiple embeds when total chars exceed single-embed budget");
        assertTrue(embeds.size() <= 10);
        assertEquals("Help", embeds.getFirst().getTitle());
        assertEquals("Help (cont.)", embeds.get(1).getTitle());

        int totalChars = 0;
        boolean sawContinuationField = false;
        for (MessageEmbed embed : embeds) {
            assertTrue(embed.getFields().size() <= MessageEmbed.MAX_FIELD_AMOUNT);
            assertTrue(embed.getLength() <= MessageEmbed.EMBED_MAX_LENGTH_BOT);
            totalChars += embed.getLength();
            for (MessageEmbed.Field field : embed.getFields()) {
                assertFalse(field.getName().isBlank());
                assertTrue(field.getName().length() <= MessageEmbed.TITLE_MAX_LENGTH);
                assertTrue(field.getValue().length() <= MessageEmbed.VALUE_MAX_LENGTH);
                if (field.getName().endsWith(" (cont.)")) {
                    sawContinuationField = true;
                }
            }
        }
        assertTrue(sawContinuationField, "Expected long category to split into continuation field");
        assertTrue(totalChars <= MessageEmbed.EMBED_MAX_LENGTH_BOT);
        assertEquals("Some commands were omitted due to Discord message size limits.",
                embeds.getLast().getFooter().getText());
    }

    @SuppressWarnings("unchecked")
    private static List<MessageEmbed> invokeHelp(GeneralHelp help, Guild guild, String guildId) throws Exception {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        var hook = mock(InteractionHook.class);
        when(interaction.deferReply()).thenReturn(reply);
        when(reply.submit()).thenReturn(CompletableFuture.completedFuture(hook));

        WebhookMessageEditAction<Message> editAction = mock();
        ArgumentCaptor<Collection<? extends MessageEmbed>> captor = ArgumentCaptor.forClass(Collection.class);
        when(hook.editOriginalEmbeds(captor.capture())).thenReturn(editAction);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));

        var event = new SlashCommandInteractionEvent(mock(JDA.class), 1, interaction);
        help.handle(new CommandContext(guildId, "user-1", UUID.randomUUID()), event)
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        verify(reply).setEphemeral(true);
        return List.copyOf(captor.getValue());
    }

    private record StubCatalog(List<CommandData> definitions, Map<String, String> ids) implements GuildCommandCatalog {
        @Override
        public Map<String, String> commandIds(String guildId) {
            return ids;
        }
    }
}
