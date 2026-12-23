package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
