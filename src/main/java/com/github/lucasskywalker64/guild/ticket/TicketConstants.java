package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.UUID;

public final class TicketConstants {

    public static final int DEFAULT_MAX_OPEN_TICKETS = 3;
    public static final int MIN_MAX_OPEN_TICKETS = 1;
    public static final int MAX_MAX_OPEN_TICKETS = 25;

    public static final int DEFAULT_AUTO_CLOSE_HOURS = 72;
    public static final int MIN_AUTO_CLOSE_HOURS = 1;
    public static final int MAX_AUTO_CLOSE_HOURS = 720;

    public static final int MAX_INTRO_MESSAGE_LENGTH = 1500;
    public static final int MAX_PANEL_TITLE_LENGTH = 256;
    public static final int MAX_PANEL_DESCRIPTION_LENGTH = 1500;
    public static final int MAX_PARTICIPANT_BATCH_SIZE = 25;
    public static final int MAX_MEMBERS_OPTION_LENGTH = 1000;
    public static final int MAX_CLOSE_REASON_LENGTH = 1000;
    public static final int MAX_REPLY_LENGTH = 1900;

    public static final String DEFAULT_SUPPORT_ROLE_NAME = "Ticket Support";
    public static final String DEFAULT_CATEGORY_NAME = "Tickets";
    public static final String DEFAULT_LOG_CHANNEL_NAME = "ticket-log";

    public static final String DEFAULT_INTRO_MESSAGE = """
            Thank you for contacting support.
            Please describe your issue and wait patiently.
            A staff member will be with you once one is available.""";

    public static final String DEFAULT_PANEL_TITLE = "Open a ticket!";
    public static final String DEFAULT_PANEL_DESCRIPTION = "Click the button to open a new ticket.";

    public static final String CREATE_TICKET_BUTTON_ID = "createTicket";
    public static final String CREATE_TICKET_BUTTON_LABEL = "Create Ticket";
    public static final String CLOSE_TICKET_BUTTON_ID = "ticketClose";
    public static final String CLOSE_TICKET_BUTTON_LABEL = "Close";
    public static final String LEGACY_CLOSE_REASON_BUTTON_ID = "ticketCloseReason";
    public static final String CLOSE_MODAL_PREFIX = "ticketCloseModal:";
    public static final String CLOSE_REASON_INPUT_ID = "reason";
    public static final String CLAIM_TICKET_BUTTON_ID = "ticketClaim";
    public static final String CLAIM_TICKET_BUTTON_LABEL = "Claim";
    public static final String LIST_BUTTON_PREFIX = "ticketList:";

    public static final int PANEL_EMBED_COLOR = 0x5865F2;
    public static final int TICKET_EMBED_COLOR = 3066992;
    public static final int CLOSE_EMBED_COLOR = 0xED4245;

    public static final Duration RESERVATION_LEASE = Duration.ofSeconds(30);
    public static final Duration CLOSE_LEASE = Duration.ofSeconds(60);
    public static final Duration CLOSE_LEASE_RENEW_THRESHOLD = Duration.ofSeconds(20);
    public static final Duration CLOSE_ATTACHMENT_LEASE_RENEW_THRESHOLD = Duration.ofSeconds(35);
    public static final Duration CLOSE_BUTTON_PRECHECK_TIMEOUT = Duration.ofMillis(2000);
    public static final Duration CHANNEL_CREATE_TIMEOUT = Duration.ofSeconds(20);
    public static final Duration PERMISSION_UPDATE_TIMEOUT = Duration.ofSeconds(15);
    public static final Duration CLOSE_ACTION_TIMEOUT = Duration.ofSeconds(15);
    public static final int LIST_PAGE_SIZE = 10;
    public static final int CLOSE_SWEEP_BATCH_SIZE = 25;
    public static final int MAX_CLOSE_SWEEP_BATCH_SIZE = 100;
    public static final String TOPIC_CORRELATION_PREFIX = "ticket-ref:";

    public static final String RATE_LIMIT_MESSAGE =
            "You have reached the maximum number of open tickets. Please close one before opening another.";
    public static final String AUTO_CLOSE_REASON =
            "Automatically closed: no initial reply received before the deadline.";

    private TicketConstants() {}

    public static String channelName(int ticketNumber) {
        return "ticket-" + ticketNumber;
    }

    public static String correlationTopic(UUID correlationId) {
        return TOPIC_CORRELATION_PREFIX + correlationId;
    }

    public static String formatIntroDescription(@Nullable String customIntro, int autoCloseAfterHours) {
        String body = (customIntro == null || customIntro.isBlank()) ? DEFAULT_INTRO_MESSAGE : customIntro.trim();
        return body + "\n-# Note: The ticket will automatically close after "
                + autoCloseAfterHours + " hours if you do not write anything.";
    }

    public static String effectivePanelTitle(@Nullable String panelTitle) {
        return (panelTitle == null || panelTitle.isBlank()) ? DEFAULT_PANEL_TITLE : panelTitle.trim();
    }

    public static String effectivePanelDescription(@Nullable String panelDescription) {
        return (panelDescription == null || panelDescription.isBlank())
                ? DEFAULT_PANEL_DESCRIPTION
                : panelDescription.trim();
    }
}
