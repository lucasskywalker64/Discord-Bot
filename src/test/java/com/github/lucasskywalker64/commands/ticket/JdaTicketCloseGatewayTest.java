package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketCloseGateway;
import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import com.github.lucasskywalker64.guild.ticket.TicketStatus;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.requests.restaction.AuditableRestActionImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdaTicketCloseGatewayTest {

    @Test
    void buildsCloseEmbedForHumanCloserAndSystemAutoCloseAndChannelDeletedBeforeCapture() {
        var humanTicket = sampleTicket("9002", "9003", "Resolved");
        MessageEmbed humanEmbed = JdaTicketCloseGateway.buildCloseEmbed(humanTicket, false);
        assertEquals("Ticket Closed", humanEmbed.getTitle());
        assertNull(humanEmbed.getDescription());
        assertEquals("#7", fieldValue(humanEmbed, "Ticket ID"));
        assertEquals("<@9001>", fieldValue(humanEmbed, "Created By"));
        assertEquals("<@9003>", fieldValue(humanEmbed, "Closed By"));
        assertEquals("<@9002>", fieldValue(humanEmbed, "Claimed By"));
        assertEquals("Resolved", fieldValue(humanEmbed, "Reason"));

        var autoTicket = sampleTicket(null, null, null);
        MessageEmbed autoEmbed = JdaTicketCloseGateway.buildCloseEmbed(autoTicket, true);
        assertEquals("Automatic", fieldValue(autoEmbed, "Closed By"));
        assertEquals("Not claimed", fieldValue(autoEmbed, "Claimed By"));
        assertEquals("No reason specified", fieldValue(autoEmbed, "Reason"));
        assertTrue(autoEmbed.getDescription().contains("already deleted"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void logsClosureWithAndWithoutTranscriptButtonAndHandlesClosedOpenerDm() {
        var jda = mock(JDAImpl.class);
        var guild = mock(Guild.class);
        var logChannel = mock(TextChannel.class);
        when(guild.getId()).thenReturn("100");
        when(guild.getJDA()).thenReturn(jda);
        when(guild.getTextChannelById("600")).thenReturn(logChannel);

        var sendAction = mock(MessageCreateAction.class, RETURNS_SELF);
        when(logChannel.sendMessageEmbeds(any(MessageEmbed.class))).thenReturn(sendAction);

        var gateway = new JdaTicketCloseGateway(guild);
        var ticket = sampleTicket(null, "9003", "Done");

        gateway.logTicketClosed("600", ticket, "https://bot.example.test/transcripts/guilds/100/tickets/7", false);
        var rowCaptor = ArgumentCaptor.forClass(ActionRow.class);
        verify(sendAction).setComponents(rowCaptor.capture());
        assertEquals("View Online Transcript", rowCaptor.getValue().getButtons().getFirst().getLabel());

        // When transcriptUrl is null, no link button component is added.
        var sendNoLink = mock(MessageCreateAction.class, RETURNS_SELF);
        when(logChannel.sendMessageEmbeds(any(MessageEmbed.class))).thenReturn(sendNoLink);
        gateway.logTicketClosed("600", ticket, null, false);
        verify(sendNoLink, never()).setComponents(any(ActionRow.class));

        // Opener DM with CANNOT_SEND_TO_USER returns cleanly without throwing.
        var user = mock(User.class);
        CacheRestAction<User> retrieveUser = mock(CacheRestAction.class, RETURNS_SELF);
        when(retrieveUser.complete()).thenReturn(user);
        when(jda.retrieveUserById("9001")).thenReturn(retrieveUser);

        CacheRestAction<PrivateChannel> openDm = mock(CacheRestAction.class, RETURNS_SELF);
        var response = new Response(new IOException("cannot DM"), Set.of());
        when(openDm.complete()).thenThrow(ErrorResponseException.create(ErrorResponse.CANNOT_SEND_TO_USER, response));
        when(user.openPrivateChannel()).thenReturn(openDm);

        gateway.sendOpenerCloseDm(ticket, "https://bot.example.test/transcripts/guilds/100/tickets/7", false);
    }

    @Test
    void mapsDeleteChannelOutcomesAndUsesRestFallbackWhenUncached() throws Exception {
        var jda = mock(JDAImpl.class);
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn("100");
        when(guild.getJDA()).thenReturn(jda);
        when(guild.getTextChannelById("700")).thenReturn(null);

        var fallbackAction = JdaTicketCloseGateway.defaultDeleteChannel(guild, "700");
        var compiled = assertInstanceOf(AuditableRestActionImpl.class, fallbackAction);
        var routeField = net.dv8tion.jda.internal.requests.RestActionImpl.class.getDeclaredField("route");
        routeField.setAccessible(true);
        var route = (net.dv8tion.jda.api.requests.Route.CompiledRoute) routeField.get(compiled);
        assertEquals(net.dv8tion.jda.api.requests.Method.DELETE, route.getMethod());
        assertEquals("channels/700", route.getCompiledRoute());

        var unknownChannel = new JdaTicketCloseGateway(guild, (_, _) -> {
            RestAction<Void> action = mock(RETURNS_SELF);
            var response = new Response(new IOException("gone"), Set.of());
            when(action.complete()).thenThrow(ErrorResponseException.create(ErrorResponse.UNKNOWN_CHANNEL, response));
            return action;
        });
        assertInstanceOf(TicketCloseGateway.ChannelDeleteResult.AlreadyAbsent.class,
                unknownChannel.deleteTicketChannel("700"));

        var insufficientPerm = new InsufficientPermissionException(guild, Permission.MANAGE_CHANNEL);
        var missingPerms = new JdaTicketCloseGateway(guild, (_, _) -> {
            RestAction<Void> action = mock(RETURNS_SELF);
            when(action.complete()).thenThrow(insufficientPerm);
            return action;
        });
        assertInstanceOf(TicketCloseGateway.ChannelDeleteResult.MissingPermissions.class,
                missingPerms.deleteTicketChannel("700"));

        var restMissingPerms = new JdaTicketCloseGateway(guild, (_, _) -> {
            RestAction<Void> action = mock(RETURNS_SELF);
            var response = new Response(new IOException("forbidden"), Set.of());
            when(action.complete()).thenThrow(ErrorResponseException.create(ErrorResponse.MISSING_PERMISSIONS, response));
            return action;
        });
        assertInstanceOf(TicketCloseGateway.ChannelDeleteResult.MissingPermissions.class,
                restMissingPerms.deleteTicketChannel("700"));

        var unavailable = new JdaTicketCloseGateway(guild, (_, _) -> {
            RestAction<Void> action = mock(RETURNS_SELF);
            when(action.complete()).thenThrow(new RuntimeException("503"));
            return action;
        });
        assertInstanceOf(TicketCloseGateway.ChannelDeleteResult.Unavailable.class,
                unavailable.deleteTicketChannel("700"));
    }

    @Test
    void closeActorReflectsLiveChannelViewPermission() {
        var guild = mock(Guild.class);
        var member = mock(Member.class);
        var channel = mock(TextChannel.class);
        when(guild.getOwnerIdLong()).thenReturn(1L);
        when(member.isOwner()).thenReturn(false);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(false);
        when(member.getRoles()).thenReturn(List.of());
        when(member.hasPermission(channel, Permission.VIEW_CHANNEL)).thenReturn(true);

        var withView = JdaTicketCloseGateway.closeActorFrom(guild, "200", member, channel);
        assertTrue(withView.canViewChannel());

        when(member.hasPermission(channel, Permission.VIEW_CHANNEL)).thenReturn(false);
        var withoutView = JdaTicketCloseGateway.closeActorFrom(guild, "200", member, channel);
        assertFalse(withoutView.canViewChannel());
    }

    private static TicketRecord sampleTicket(String claimerId, String closerId, String reason) {
        Instant t = Instant.parse("2026-12-21T12:00:00Z");
        return new TicketRecord(
                UUID.randomUUID(), "100", 7, "9001", "700", TicketStatus.CLOSING,
                UUID.randomUUID(), null, t, null, t, t, claimerId, claimerId == null ? null : t,
                closerId, reason, TicketStatus.OPEN, t, true, false, false, false, null, false);
    }

    private static String fieldValue(MessageEmbed embed, String name) {
        return embed.getFields().stream()
                .filter(f -> name.equals(f.getName()))
                .findFirst()
                .orElseThrow()
                .getValue();
    }
}
