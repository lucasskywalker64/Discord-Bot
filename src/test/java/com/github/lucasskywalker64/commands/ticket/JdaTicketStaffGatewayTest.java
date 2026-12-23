package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketStaffGateway;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.PermissionOverrideAction;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.requests.restaction.AuditableRestActionImpl;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JdaTicketStaffGatewayTest {

    @Test
    void removesOnlyClaimButtonAndClearsRowWhenEmpty() {
        var claimOnly = List.of(ActionRow.of(
                Button.success(TicketConstants.CLAIM_TICKET_BUTTON_ID, TicketConstants.CLAIM_TICKET_BUTTON_LABEL)));
        var cleared = JdaTicketStaffGateway.removeClaimButtonComponents(
                claimOnly, TicketConstants.CLAIM_TICKET_BUTTON_ID);
        assertTrue(cleared.removed());
        assertTrue(cleared.components().isEmpty());

        var mixed = List.of(ActionRow.of(
                Button.danger("ticketClose", "Close"),
                Button.success(TicketConstants.CLAIM_TICKET_BUTTON_ID, TicketConstants.CLAIM_TICKET_BUTTON_LABEL)));
        var keptClose = JdaTicketStaffGateway.removeClaimButtonComponents(
                mixed, TicketConstants.CLAIM_TICKET_BUTTON_ID);
        assertTrue(keptClose.removed());
        assertEquals(1, keptClose.components().size());
        var row = (ActionRow) keptClose.components().getFirst();
        assertEquals(1, row.getButtons().size());
        assertEquals("ticketClose", row.getButtons().getFirst().getCustomId());

        var multiRow = List.of(
                ActionRow.of(Button.danger("ticketClose", "Close")),
                ActionRow.of(Button.success(TicketConstants.CLAIM_TICKET_BUTTON_ID, TicketConstants.CLAIM_TICKET_BUTTON_LABEL)));
        var keptFirstRow = JdaTicketStaffGateway.removeClaimButtonComponents(
                multiRow, TicketConstants.CLAIM_TICKET_BUTTON_ID);
        assertTrue(keptFirstRow.removed());
        assertEquals(1, keptFirstRow.components().size());
        assertEquals("ticketClose", ((ActionRow) keptFirstRow.components().getFirst()).getButtons().getFirst().getCustomId());

        var noClaim = List.of(ActionRow.of(Button.danger("ticketClose", "Close")));
        var unchanged = JdaTicketStaffGateway.removeClaimButtonComponents(
                noClaim, TicketConstants.CLAIM_TICKET_BUTTON_ID);
        assertFalse(unchanged.removed());
        assertEquals(1, unchanged.components().size());
    }

    @Test
    void defaultDeleteOverrideTargetsUncachedMemberRoute() throws Exception {
        var jda = mock(JDAImpl.class);
        var guild = mock(Guild.class);
        var channel = mock(TextChannel.class);
        when(guild.getJDA()).thenReturn(jda);
        when(channel.getId()).thenReturn("700000000000000001");
        when(channel.getMemberPermissionOverrides()).thenReturn(List.of());

        var action = JdaTicketStaffGateway.defaultDeleteOverride(guild, channel, "300000000000000052");
        var compiled = assertInstanceOf(AuditableRestActionImpl.class, action);
        var routeField = net.dv8tion.jda.internal.requests.RestActionImpl.class.getDeclaredField("route");
        routeField.setAccessible(true);
        var route = (net.dv8tion.jda.api.requests.Route.CompiledRoute) routeField.get(compiled);
        assertEquals(net.dv8tion.jda.api.requests.Method.DELETE, route.getMethod());
        assertEquals("channels/700000000000000001/permissions/300000000000000052", route.getCompiledRoute());
    }

    @Test
    void treatsUnknownOverrideAsIdempotentAndReportsConfirmedIdsOnPartialFailure() {
        var guild = mock(Guild.class);
        var channel = mock(TextChannel.class);
        when(guild.getId()).thenReturn("100000000000000001");
        when(guild.getTextChannelById("700000000000000001")).thenReturn(channel);

        String user1 = "300000000000000051";
        String user2 = "300000000000000052";
        var deleteCall = new AtomicInteger();
        var gateway = new JdaTicketStaffGateway(guild, null, null, (_, _, _) -> {
            RestAction<Void> action = mock(RETURNS_SELF);
            if (deleteCall.incrementAndGet() == 1) {
                var response = new Response(new IOException("unknown override"), Set.of());
                when(action.complete()).thenThrow(ErrorResponseException.create(
                        ErrorResponse.UNKNOWN_OVERRIDE, response));
            } else {
                when(action.complete()).thenThrow(new RuntimeException("boom"));
            }
            return action;
        });

        var removeFailure = assertInstanceOf(TicketStaffGateway.PermissionUpdateResult.Unavailable.class,
                gateway.removeParticipantOverrides("700000000000000001", List.of(user1, user2)));
        assertEquals(List.of(user1), removeFailure.confirmedUserIds());

        var member1 = mockMember(user1);
        var member2 = mockMember(user2);
        when(guild.getMemberById(user1)).thenReturn(member1);
        when(guild.getMemberById(user2)).thenReturn(member2);
        var okAction = mock(PermissionOverrideAction.class, RETURNS_SELF);
        var failAction = mock(PermissionOverrideAction.class, RETURNS_SELF);
        when(failAction.complete()).thenThrow(new RuntimeException("boom"));
        when(channel.upsertPermissionOverride(member1)).thenReturn(okAction);
        when(channel.upsertPermissionOverride(member2)).thenReturn(failAction);
        when(okAction.setPermissions(anyCollection(), anyCollection())).thenReturn(okAction);
        when(failAction.setPermissions(anyCollection(), anyCollection())).thenReturn(failAction);

        var addFailure = assertInstanceOf(TicketStaffGateway.PermissionUpdateResult.Unavailable.class,
                gateway.addParticipantOverrides("700000000000000001", List.of(user1, user2)));
        assertEquals(List.of(user1), addFailure.confirmedUserIds());
    }

    private static Member mockMember(String id) {
        var member = mock(Member.class);
        var user = mock(User.class);
        when(user.isBot()).thenReturn(false);
        when(member.getId()).thenReturn(id);
        when(member.getUser()).thenReturn(user);
        return member;
    }
}
