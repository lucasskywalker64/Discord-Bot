package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleRepository;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.entities.emoji.EmojiUnion;
import net.dv8tion.jda.api.entities.emoji.RichCustomEmoji;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionState;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.AutoCompleteQuery;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.CommandListUpdateAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.AutoCompleteCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class ReactionRoleHttpAndDiscordIntegrationTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";

    private static final String GUILD_A = "111";
    private static final String GUILD_B = "333";
    private static final String OWNER_A = "101";
    private static final String ADMIN_A = "102";
    private static final String MEMBER_A = "103";
    private static final String OWNER_B = "202";

    private static final String TEXT_A = "9001";
    private static final String NEWS_A = "9002";
    private static final String THREAD_A = "9003";
    private static final String ARCHIVED_THREAD_A = "9004";
    private static final String VOICE_A = "9005";
    private static final String TEXT_B = "9099";

    private static final String MSG_A1 = "700001";
    private static final String MSG_A2 = "700002";
    private static final String MSG_B1 = "700099";

    private static final String BOT_ROLE_A = "8000";
    private static final String HIGH_ROLE_A = "8001";
    private static final String MANAGED_ROLE_A = "8002";
    private static final String ROLE_A1 = "8010";
    private static final String ROLE_A2 = "8011";
    private static final String ROLE_A3 = "8012";
    private static final String ROLE_B1 = "8099";
    private static final String ROLE_B2 = "8098";

    private static final String CUSTOM_EMOJI_A_ID = "555555555555555555";
    private static final String ANIMATED_EMOJI_A_ID = "555555555555555556";
    private static final String FOREIGN_EMOJI_B_ID = "666666666666666666";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private ProviderTestServer providers;
    private final TestClock clock = new TestClock();

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        providers = new ProviderTestServer();
        providers.guildOwners.put(GUILD_A, OWNER_A);
        providers.guildOwners.put(GUILD_B, OWNER_B);
        providers.guildChannels.put(GUILD_A, """
                [
                  {"id":"9001","guild_id":"111","type":0,"name":"roles-channel","position":1},
                  {"id":"9002","guild_id":"111","type":5,"name":"announcements","position":2},
                  {"id":"9005","guild_id":"111","type":2,"name":"voice-room","position":3}
                ]
                """);
        providers.guildThreads.put(GUILD_A, """
                {"threads":[
                  {"id":"9003","guild_id":"111","type":11,"name":"role-thread","thread_metadata":{"archived":false}},
                  {"id":"9004","guild_id":"111","type":11,"name":"old-thread","thread_metadata":{"archived":true}}
                ]}
                """);
        providers.guildRoles.put(GUILD_A, """
                [
                  {"id":"111","name":"@everyone","position":0,"managed":false,"permissions":"0"},
                  {"id":"8001","name":"AboveBot","position":20,"managed":false,"permissions":"0"},
                  {"id":"8000","name":"BotHighest","position":10,"managed":true,"permissions":"268435456"},
                  {"id":"8002","name":"ManagedIntegration","position":5,"managed":true,"permissions":"0"},
                  {"id":"8010","name":"Gamer","position":5,"managed":false,"permissions":"0"},
                  {"id":"8011","name":"Artist","position":4,"managed":false,"permissions":"0"},
                  {"id":"8012","name":"Streamer","position":3,"managed":false,"permissions":"0"}
                ]
                """);
        providers.guildBotMembers.put(GUILD_A, "{\"roles\":[\"8000\"]}");
        providers.guildEmojis.put(GUILD_A, """
                [
                  {"id":"555555555555555555","name":"wave","animated":false,"available":true},
                  {"id":"555555555555555556","name":"party","animated":true,"available":true}
                ]
                """);
        providers.channelMessages.put(TEXT_A + ":" + MSG_A1, "{\"id\":\"700001\",\"channel_id\":\"9001\"}");
        providers.channelMessages.put(NEWS_A + ":" + MSG_A2, "{\"id\":\"700002\",\"channel_id\":\"9002\"}");
        providers.channelMessages.put(THREAD_A + ":" + MSG_A2, "{\"id\":\"700002\",\"channel_id\":\"9003\"}");

        providers.guildChannels.put(GUILD_B, """
                [{"id":"9099","guild_id":"333","type":0,"name":"other-guild","position":0}]
                """);
        providers.guildRoles.put(GUILD_B, """
                [
                  {"id":"333","name":"@everyone","position":0,"managed":false,"permissions":"0"},
                  {"id":"8090","name":"BotB","position":10,"managed":true,"permissions":"268435456"},
                  {"id":"8099","name":"OtherRole","position":5,"managed":false,"permissions":"0"},
                  {"id":"8098","name":"SecondOtherRole","position":4,"managed":false,"permissions":"0"}
                ]
                """);
        providers.guildBotMembers.put(GUILD_B, "{\"roles\":[\"8090\"]}");
        providers.guildEmojis.put(GUILD_B, """
                [{"id":"666666666666666666","name":"foreign","animated":false,"available":true}]
                """);
        providers.channelMessages.put(TEXT_B + ":" + MSG_B1, "{\"id\":\"700099\",\"channel_id\":\"9099\"}");
    }

    @AfterEach
    void tearDown() {
        if (providers != null) providers.close();
    }

    @Test
    void synchronizesDiscordAndDashboardPersistsAcrossRestartAndDispatchesRuntimeReactions() throws Exception {
        var gateway = mockGateway();
        String enrollmentA;
        try (var application = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(application)));
             var ownerA = new Browser(webServer(application).getPort())) {
            saveDiscordOAuth(admin, ownerA.port);
            var listener = awaitListener(application, gateway);
            var jdaGuildA = jdaGuildA();
            listener.onEvent(new GuildJoinEvent(gateway.jda(), 1, jdaGuildA));
            ownerA.signInAs(OWNER_A);
            enrollmentA = enrollGuild(ownerA, GUILD_A);

            // Dashboard GET exposes text + news + active public thread, assignable roles below bot, and guild emojis.
            var initial = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles");
            assertEquals(200, initial.statusCode());
            var body = JSON.readTree(initial.body());
            assertEquals(0, body.path("mappings").size());
            assertEquals(List.of(TEXT_A, NEWS_A, THREAD_A),
                    body.path("channels").valueStream().map(n -> n.path("id").asString()).toList());
            assertEquals(List.of(ROLE_A1, ROLE_A2, ROLE_A3),
                    body.path("roles").valueStream().map(n -> n.path("id").asString()).toList());
            assertEquals(2, body.path("emojis").size());

            // Dashboard POST using pasted Discord message link and Unicode emoji.
            var addViaHttp = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s",
                     "messageInput":"https://discord.com/channels/%s/%s/%s",
                     "roleId":"%s","emoji":"👍"}
                    """.formatted(enrollmentA, TEXT_A, GUILD_A, TEXT_A, MSG_A1, ROLE_A1));
            assertEquals(200, addViaHttp.statusCode(), addViaHttp::body);
            var afterHttpAdd = JSON.readTree(addViaHttp.body());
            assertEquals(1, afterHttpAdd.path("mappings").size());
            assertEquals(ROLE_A1, afterHttpAdd.path("mappings").get(0).path("roleId").asString());
            assertEquals(MSG_A1, afterHttpAdd.path("mappings").get(0).path("messageId").asString());
            assertTrue(providers.discordMutations().stream()
                    .anyMatch(m -> "PUT".equals(m.method()) && m.path().contains("/reactions/")));

            // Discord administrator (not owner) adds mapping on selected thread channel (honoring selected channel)
            // using animated guild custom emoji.
            String discordAddReply = invokeReactionAdd(gateway.jda(), listener, jdaGuildA, ADMIN_A, true, true,
                    THREAD_A, ChannelType.GUILD_PUBLIC_THREAD, MSG_A2, ROLE_A2,
                    "<a:party:" + ANIMATED_EMOJI_A_ID + ">");
            assertTrue(discordAddReply.contains("Reaction role added"), discordAddReply);
            assertTrue(discordAddReply.contains("<#" + THREAD_A + ">"), discordAddReply);

            // Non-owner Discord administrator cannot configure a role at or above their own highest role.
            String hierarchyReply = invokeReactionAdd(gateway.jda(), listener, jdaGuildA, ADMIN_A, true, false,
                    NEWS_A, ChannelType.NEWS, MSG_A2, ROLE_A3, "🔥");
            assertEquals("You cannot configure a reaction role for a role at or above your highest role.",
                    hierarchyReply);

            // Regular non-admin member is rejected on Discord.
            String nonAdminReply = invokeReactionAdd(gateway.jda(), listener, jdaGuildA, MEMBER_A, false, false,
                    NEWS_A, ChannelType.NEWS, MSG_A2, ROLE_A3, "🔥");
            assertEquals("Only the guild owner or a Discord administrator can manage reaction roles.", nonAdminReply);

            // Discord /reactionrole display shows both mappings.
            var embeds = invokeReactionDisplay(gateway.jda(), listener, jdaGuildA, ADMIN_A, true);
            assertEquals(1, embeds.size());
            String embedText = embeds.getFirst().getFields().getFirst().getValue();
            assertTrue(embedText.contains("<@&" + ROLE_A1 + ">"));
            assertTrue(embedText.contains("<@&" + ROLE_A2 + ">"));
            assertTrue(embedText.contains("<#" + THREAD_A + ">"));

            // Runtime reaction add & remove through DiscordListener (independent of dashboard sessions).
            var jdbc = application.getBean(JdbcTemplate.class);
            jdbc.update("DELETE FROM dashboard_session");

            var reactor = mock(User.class);
            when(reactor.getId()).thenReturn("77777");
            when(reactor.isBot()).thenReturn(false);
            AuditableRestAction<Void> grantAction = mock();
            when(grantAction.submit()).thenReturn(CompletableFuture.completedFuture(null));
            AuditableRestAction<Void> revokeAction = mock();
            when(revokeAction.submit()).thenReturn(CompletableFuture.completedFuture(null));
            var gamerRole = jdaGuildA.getRoleById(ROLE_A1);
            when(jdaGuildA.addRoleToMember(reactor, gamerRole)).thenReturn(grantAction);
            when(jdaGuildA.removeRoleFromMember(reactor, gamerRole)).thenReturn(revokeAction);

            CacheRestAction<PrivateChannel> openDm = mock();
            var dmChannel = mock(PrivateChannel.class);
            var sendDm = mock(MessageCreateAction.class);
            when(reactor.openPrivateChannel()).thenReturn(openDm);
            when(openDm.submit()).thenReturn(CompletableFuture.completedFuture(dmChannel));
            when(dmChannel.sendMessage(anyString())).thenReturn(sendDm);
            when(sendDm.submit()).thenReturn(CompletableFuture.completedFuture(mock(Message.class)));

            listener.onEvent(reactionAddEvent(gateway.jda(), jdaGuildA, TEXT_A, MSG_A1, reactor, "👍"));
            verify(jdaGuildA, timeout(5_000)).addRoleToMember(reactor, gamerRole);
            verify(dmChannel, timeout(5_000)).sendMessage("The role Gamer has been successfully added to you!");

            // Blocked DM on remove leaves role removal intact.
            when(openDm.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("DM blocked")));
            listener.onEvent(reactionRemoveEvent(gateway.jda(), jdaGuildA, TEXT_A, MSG_A1, reactor, "👍"));
            verify(jdaGuildA, timeout(5_000)).removeRoleFromMember(reactor, gamerRole);

            // Temporary bot kick (Bot presence pause) preserves mappings.
            listener.onEvent(new GuildLeaveEvent(gateway.jda(), 2, jdaGuildA));
            listener.onEvent(new GuildJoinEvent(gateway.jda(), 3, jdaGuildA));
            assertEquals(2, application.getBean(ReactionRoleRepository.class).findByGuild(GUILD_A).size());
        }

        // Restart application and verify mappings survived.
        var restarted = mockGateway();
        try (var application = startApplication(restarted.factory());
             var ownerA = new Browser(webServer(application).getPort())) {
            var listener = awaitListener(application, restarted);
            ownerA.signInAs(OWNER_A);

            // Simulate deleted role and deleted channel in Discord -> stale indicators returned, removal still works!
            providers.guildRoles.put(GUILD_A, """
                    [
                      {"id":"111","name":"@everyone","position":0,"managed":false,"permissions":"0"},
                      {"id":"8000","name":"BotHighest","position":10,"managed":true,"permissions":"268435456"},
                      {"id":"8011","name":"Artist","position":4,"managed":false,"permissions":"0"}
                    ]
                    """);
            providers.guildChannels.put(GUILD_A, """
                    [{"id":"9002","guild_id":"111","type":5,"name":"announcements","position":2}]
                    """);

            var afterRestart = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles");
            assertEquals(200, afterRestart.statusCode());
            var body = JSON.readTree(afterRestart.body());
            assertEquals(2, body.path("mappings").size());
            var orphaned = body.path("mappings").valueStream()
                    .filter(m -> ROLE_A1.equals(m.path("roleId").asString()))
                    .findFirst().orElseThrow();
            assertTrue(orphaned.path("roleMissing").asBoolean());
            assertTrue(orphaned.path("channelMissing").asBoolean());

            // Discord autocomplete finds orphaned mapping and /reactionrole remove deletes it even with missing role/channel.
            var jdaGuildDeleted = jdaGuildA();
            when(jdaGuildDeleted.getRoleById(ROLE_A1)).thenReturn(null);
            when(jdaGuildDeleted.getTextChannelById(TEXT_A)).thenReturn(null);
            var choices = invokeRemoveAutoComplete(restarted.jda(), listener, jdaGuildDeleted, OWNER_A, "gam");
            assertEquals(1, choices.size());
            assertEquals(ROLE_A1, choices.getFirst().getAsString());
            assertTrue(choices.getFirst().getName().contains("[deleted]"));

            String removedOrphanReply = invokeReactionRemoveByMapping(
                    restarted.jda(), listener, jdaGuildDeleted, OWNER_A, ROLE_A1);
            assertTrue(removedOrphanReply.contains("Removed reaction role for **Gamer**"), removedOrphanReply);

            // Dashboard remove when bot lacks permission to remove reaction still deletes row and returns warning.
            providers.status("DELETE /discord/channels/" + THREAD_A + "/messages/" + MSG_A2 + "/reactions", 403);
            var removeResp = ownerA.delete("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles/"
                    + ROLE_A2 + "?enrollment=" + body.path("enrollment").asString());
            assertEquals(200, removeResp.statusCode(), removeResp::body);
            var removeBody = JSON.readTree(removeResp.body());
            assertEquals(0, removeBody.path("mappings").size());
            assertFalse(removeBody.path("warning").isNull());
            assertTrue(removeBody.path("warning").asString().contains("lacked Discord permissions"));
        }
    }

    @Test
    void enforcesValidationDuplicatesIsolationCleanupAndGuildLifecycleCascade() throws Exception {
        var gateway = mockGateway();
        try (var application = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(application)));
             var ownerA = new Browser(webServer(application).getPort());
             var ownerB = new Browser(ownerA.port)) {
            saveDiscordOAuth(admin, ownerA.port);
            var listener = awaitListener(application, gateway);
            listener.onEvent(new GuildJoinEvent(gateway.jda(), 1, jdaGuildA()));

            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);

            providers.discovery = "[{\"id\":\"333\",\"name\":\"Second\",\"owner\":true}]";
            ownerB.signInAs(OWNER_B);
            String enrollmentB = enrollGuild(ownerB, GUILD_B);

            // Add valid mapping to Guild A.
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"👍"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A1)).statusCode());

            // Duplicate role -> 409 role_already_mapped.
            var dupRole = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"🔥"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A1));
            assertEquals(409, dupRole.statusCode());
            assertEquals("role_already_mapped", JSON.readTree(dupRole.body()).path("code").asString());

            // Duplicate (channel, message, emoji) -> 409 emoji_already_mapped.
            var dupEmoji = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"👍"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A2));
            assertEquals(409, dupEmoji.statusCode());
            assertEquals("emoji_already_mapped", JSON.readTree(dupEmoji.body()).path("code").asString());

            // Reject foreign custom emoji, blank/text emoji, @everyone, managed role, role above bot,
            // voice channel, archived thread, foreign channel, missing message, cross-guild link, mismatched link.
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A, MSG_A1, ROLE_A2,
                    "<:foreign:" + FOREIGN_EMOJI_B_ID + ">", "invalid_emoji");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A, MSG_A1, ROLE_A2, "not-an-emoji", "invalid_emoji");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A, MSG_A1, GUILD_A, "🔥", "invalid_role");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A, MSG_A1, MANAGED_ROLE_A, "🔥", "invalid_role");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A, MSG_A1, HIGH_ROLE_A, "🔥", "invalid_role");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, ROLE_B1, MSG_A1, ROLE_A2, "🔥", "invalid_channel");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, VOICE_A, MSG_A1, ROLE_A2, "🔥", "invalid_channel");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, ARCHIVED_THREAD_A, MSG_A2, ROLE_A2, "🔥", "invalid_channel");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_B, MSG_B1, ROLE_A2, "🔥", "invalid_channel");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A, "999999999", ROLE_A2, "🔥", "message_not_found");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A,
                    "https://discord.com/channels/" + GUILD_B + "/" + TEXT_B + "/" + MSG_B1,
                    ROLE_A2, "🔥", "cross_guild_message_link");
            assertValidationCode(ownerA, GUILD_A, enrollmentA, TEXT_A,
                    "https://discord.com/channels/" + GUILD_A + "/" + NEWS_A + "/" + MSG_A2,
                    ROLE_A2, "🔥", "message_link_channel_mismatch");

            // Reaction addition permission failure -> 409 discord_permission_denied, NO row persisted.
            providers.status("PUT /discord/channels/" + NEWS_A + "/messages/" + MSG_A2 + "/reactions", 403);
            var permFail = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"🔥"}
                    """.formatted(enrollmentA, NEWS_A, MSG_A2, ROLE_A2));
            providers.status("PUT /discord/channels/" + NEWS_A + "/messages/" + MSG_A2 + "/reactions", 204);
            assertEquals(409, permFail.statusCode());
            assertEquals("discord_permission_denied", JSON.readTree(permFail.body()).path("code").asString());

            // Bot lacking Manage Roles permission is rejected on both dashboard and Discord without persisting,
            // and marks existing mappings as unassignable.
            String originalRolesA = providers.guildRoles.get(GUILD_A);
            providers.guildRoles.put(GUILD_A, originalRolesA.replace("\"268435456\"", "\"0\""));
            var noManageRolesAdd = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"🔥"}
                    """.formatted(enrollmentA, NEWS_A, MSG_A2, ROLE_A2));
            assertEquals(409, noManageRolesAdd.statusCode());
            assertEquals("discord_permission_denied", JSON.readTree(noManageRolesAdd.body()).path("code").asString());
            var noManageRolesList = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles");
            assertEquals(200, noManageRolesList.statusCode());
            assertTrue(JSON.readTree(noManageRolesList.body()).path("mappings").get(0).path("roleUnassignable").asBoolean());
            providers.guildRoles.put(GUILD_A, originalRolesA);

            var jdaNoPerm = jdaGuildA();
            when(jdaNoPerm.getSelfMember().hasPermission(Permission.MANAGE_ROLES)).thenReturn(false);
            String jdaNoManageRoles = invokeReactionAdd(gateway.jda(), listener, jdaNoPerm, OWNER_A, true, true,
                    NEWS_A, ChannelType.NEWS, MSG_A2, ROLE_A2, "🔥");
            assertEquals("The bot lacks the Manage Roles permission in this guild.", jdaNoManageRoles);

            // Transient Discord emoji lookup 503 returns 503 discord_unavailable instead of 400 invalid_emoji.
            providers.status("/discord/guilds/" + GUILD_A + "/emojis", 503);
            var emojiUnavailable = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"<:wave:%s>"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A2, CUSTOM_EMOJI_A_ID));
            providers.status("/discord/guilds/" + GUILD_A + "/emojis", 200);
            assertEquals(503, emojiUnavailable.statusCode());
            assertEquals("discord_unavailable", JSON.readTree(emojiUnavailable.body()).path("code").asString());

            // Cross-guild authorization isolation: ownerB cannot read, add, or delete Guild A's mappings.
            assertEquals(403, ownerB.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles").statusCode());
            assertEquals(403, ownerB.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"🔥"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A2)).statusCode());
            assertEquals(403, ownerB.delete("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles/"
                    + ROLE_A1 + "?enrollment=" + enrollmentA).statusCode());

            // Guild B has its own isolated mapping; Guild A still has only ROLE_A1.
            assertEquals(200, ownerB.postJson("/dashboard/api/guilds/" + GUILD_B + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"👍"}
                    """.formatted(enrollmentB, TEXT_B, MSG_B1, ROLE_B1)).statusCode());
            var repo = application.getBean(ReactionRoleRepository.class);
            assertEquals(1, repo.findByGuild(GUILD_A).size());
            assertEquals(1, repo.findByGuild(GUILD_B).size());

            // Verify bulk removeByMessage helper for #65.
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"<:wave:%s>"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A2, CUSTOM_EMOJI_A_ID)).statusCode());
            assertEquals(2, repo.findByMessage(GUILD_A, TEXT_A, MSG_A1).size());
            var handler = application.getBean(ReactionRoleHandler.class);
            var discordActor = new GuildActor.Discord(OWNER_A, UUID.fromString(enrollmentA));
            var bulkOutcome = handler.removeByMessage(
                    new ReactionRoleOperations.RemoveByMessageCommand(
                            discordActor, GUILD_A, UUID.fromString(enrollmentA), TEXT_A, MSG_A1, false),
                    new com.github.lucasskywalker64.commands.reaction.JdaReactionRoleGuildDirectory(jdaGuildA(), null));
            var bulkSuccess = assertInstanceOf(GuildOperationOutcome.Success.class, bulkOutcome);
            var bulkResult = (ReactionRoleOperations.BulkRemoveResult) bulkSuccess.value();
            assertEquals(2, bulkResult.removed().size());
            assertEquals(0, repo.findByGuild(GUILD_A).size());

            // Re-add one mapping to Guild A, then detach Guild A -> cascade deletes Guild A mappings, keeps Guild B!
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"👍"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A1)).statusCode());
            assertEquals(1, repo.findByGuild(GUILD_A).size());
            assertEquals(204, ownerA.postEmpty("/dashboard/api/guilds/detach?id=" + GUILD_A + "&enrollment=" + enrollmentA));
            assertEquals(0, repo.findByGuild(GUILD_A).size());
            assertEquals(1, repo.findByGuild(GUILD_B).size());

            // Mid-flight session revocation after reaction PUT rolls back bot reaction and leaves no stored row.
            providers.clearDiscordMutations();
            var jdbc = application.getBean(JdbcTemplate.class);
            providers.onReactionPut = () -> jdbc.update("DELETE FROM dashboard_session WHERE account_id=("
                    + "SELECT id FROM dashboard_account WHERE discord_id=?)", OWNER_B);
            var midFlight = ownerB.postJson("/dashboard/api/guilds/" + GUILD_B + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"🔥"}
                    """.formatted(enrollmentB, TEXT_B, MSG_B1, ROLE_B2));
            providers.onReactionPut = () -> {};
            assertEquals(401, midFlight.statusCode());
            assertEquals("stale_session", JSON.readTree(midFlight.body()).path("code").asString());
            assertEquals(1, repo.findByGuild(GUILD_B).size());
            var reactionOps = providers.discordMutations().stream()
                    .filter(m -> m.path().contains("/channels/" + TEXT_B + "/messages/" + MSG_B1 + "/reactions/"))
                    .map(ProviderTestServer.Received::method)
                    .toList();
            assertEquals(List.of("PUT", "DELETE"), reactionOps);
        }
    }

    @Test
    void clearsMappingsOnGuildReplacementAndAdministratorReleaseWithoutCopyingIds() throws Exception {
        var gateway = mockGateway();
        String guildC = "444";
        providers.guildOwners.put(guildC, OWNER_A);
        providers.guildChannels.put(guildC, "[{\"id\":\"9444\",\"guild_id\":\"444\",\"type\":0,\"name\":\"new-guild\",\"position\":0}]");
        providers.guildRoles.put(guildC, """
                [
                  {"id":"444","name":"@everyone","position":0,"managed":false,"permissions":"0"},
                  {"id":"8440","name":"BotC","position":10,"managed":true,"permissions":"268435456"},
                  {"id":"8441","name":"NewRole","position":5,"managed":false,"permissions":"0"}
                ]
                """);
        providers.guildBotMembers.put(guildC, "{\"roles\":[\"8440\"]}");
        providers.discovery = "[{\"id\":\"111\",\"name\":\"First\",\"owner\":true},{\"id\":\"444\",\"name\":\"Third\",\"owner\":true}]";

        try (var application = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(application)));
             var ownerA = new Browser(webServer(application).getPort());
             var newOwner = new Browser(ownerA.port)) {
            saveDiscordOAuth(admin, ownerA.port);
            awaitListener(application, gateway);

            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);

            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"👍"}
                    """.formatted(enrollmentA, TEXT_A, MSG_A1, ROLE_A1)).statusCode());
            var repo = application.getBean(ReactionRoleRepository.class);
            assertEquals(1, repo.findByGuild(GUILD_A).size());

            // Guild replacement from Guild A to Guild C clears Guild A mappings and never copies them to Guild C.
            assertEquals(204, ownerA.postEmpty("/dashboard/api/guilds/prepare?id=" + guildC));
            String attempt = JSON.readTree(ownerA.getJson("/dashboard/api/guilds").body())
                    .path("preparation").path("attempt").asString();
            assertEquals(204, ownerA.postEmpty("/dashboard/api/guilds/confirm?attempt=" + attempt));
            assertEquals(0, repo.findByGuild(GUILD_A).size());
            assertEquals(0, repo.findByGuild(guildC).size());

            // Add a mapping on Guild C (after replacement finishes), then simulate administrator release.
            providers.channelMessages.put("9444:700444", "{\"id\":\"700444\",\"channel_id\":\"9444\"}");
            var progress = application.getBean(GuildProgress.class);
            progress.resume();
            progress.resume();
            var currentGuild = JSON.readTree(ownerA.getJson("/dashboard/api/guilds").body()).path("current");
            assertEquals(guildC, currentGuild.path("id").asString());
            assertEquals("ACTIVE", currentGuild.path("state").asString());
            String enrollmentC = currentGuild.path("enrollment").asString();
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + guildC + "/settings/reaction-roles", """
                    {"enrollment":"%s","channelId":"9444","messageInput":"700444","roleId":"8441","emoji":"⭐"}
                    """.formatted(enrollmentC)).statusCode());
            assertEquals(1, repo.findByGuild(guildC).size());

            // Ownership transfers to OWNER_B -> OWNER_B requests release -> admin approves -> mappings cleared!
            providers.guildOwners.put(guildC, OWNER_B);
            providers.discovery = "[{\"id\":\"444\",\"name\":\"Third\",\"owner\":true}]";
            newOwner.signInAs(OWNER_B);
            var reqRelease = newOwner.postForm("/dashboard/api/guilds/request-release", Map.of("id", guildC));
            assertEquals(303, reqRelease.statusCode());
            String releaseState = Arrays.stream(URI.create(reqRelease.headers().firstValue("Location").orElseThrow())
                            .getRawQuery().split("&"))
                    .filter(p -> p.startsWith("state="))
                    .map(p -> URLDecoder.decode(p.substring("state=".length()), StandardCharsets.UTF_8))
                    .findFirst().orElseThrow();
            assertEquals(303, newOwner.getJson("/dashboard/oauth/discord/callback?code=" + OWNER_B
                    + "&state=" + URLEncoder.encode(releaseState, StandardCharsets.UTF_8)).statusCode());
            var releases = JSON.readTree(admin.getJson("/admin/api/accounts/releases").body());
            String releaseId = releases.get(0).path("id").asString();
            assertEquals(204, admin.postJson("/admin/api/accounts/releases/" + releaseId,
                    "{\"approve\":true,\"password\":\"" + PASSWORD + "\",\"reason\":\"Ownership verified\"}").statusCode());
            assertEquals(0, repo.findByGuild(guildC).size());
        }
    }

    private void assertValidationCode(Browser browser, String guildId, String enrollment,
                                      String channelId, String messageInput, String roleId,
                                      String emoji, String expectedCode) throws Exception {
        var resp = browser.postJson("/dashboard/api/guilds/" + guildId + "/settings/reaction-roles", """
                {"enrollment":"%s","channelId":"%s","messageInput":"%s","roleId":"%s","emoji":"%s"}
                """.formatted(enrollment, channelId, messageInput, roleId, emoji));
        assertEquals(400, resp.statusCode(), () -> "Expected 400 for " + expectedCode + ", got: " + resp.body());
        assertEquals(expectedCode, JSON.readTree(resp.body()).path("code").asString(), resp::body);
    }

    private Guild jdaGuildA() {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(GUILD_A);
        when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(OWNER_A));
        when(guild.updateCommands()).thenReturn(mock(CommandListUpdateAction.class, RETURNS_SELF));

        var self = mock(SelfMember.class);
        when(self.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
        when(guild.getSelfMember()).thenReturn(self);

        var text = mock(TextChannel.class);
        when(text.getId()).thenReturn(TEXT_A);
        when(text.getName()).thenReturn("roles-channel");
        when(text.getPositionRaw()).thenReturn(1);
        stubMessageAndReactions(text);
        when(guild.getTextChannelById(TEXT_A)).thenReturn(text);
        when(guild.getTextChannels()).thenReturn(List.of(text));

        var news = mock(NewsChannel.class);
        when(news.getId()).thenReturn(NEWS_A);
        when(news.getName()).thenReturn("announcements");
        when(news.getPositionRaw()).thenReturn(2);
        stubMessageAndReactions(news);
        when(guild.getNewsChannelById(NEWS_A)).thenReturn(news);
        when(guild.getNewsChannels()).thenReturn(List.of(news));

        var thread = mock(ThreadChannel.class);
        when(thread.getId()).thenReturn(THREAD_A);
        when(thread.getName()).thenReturn("role-thread");
        when(thread.getType()).thenReturn(ChannelType.GUILD_PUBLIC_THREAD);
        when(thread.isArchived()).thenReturn(false);
        stubMessageAndReactions(thread);
        when(guild.getThreadChannelById(THREAD_A)).thenReturn(thread);
        when(guild.getThreadChannels()).thenReturn(List.of(thread));

        var r1 = mockRole(guild, ROLE_A1, "Gamer", 5, false, false);
        var r2 = mockRole(guild, ROLE_A2, "Artist", 4, false, false);
        var r3 = mockRole(guild, ROLE_A3, "Streamer", 3, false, false);
        when(self.canInteract(r1)).thenReturn(true);
        when(self.canInteract(r2)).thenReturn(true);
        when(self.canInteract(r3)).thenReturn(true);
        when(guild.getRoleById(ROLE_A1)).thenReturn(r1);
        when(guild.getRoleById(ROLE_A2)).thenReturn(r2);
        when(guild.getRoleById(ROLE_A3)).thenReturn(r3);
        when(guild.getRoles()).thenReturn(List.of(r1, r2, r3));

        var e1 = mock(RichCustomEmoji.class);
        when(e1.getId()).thenReturn(CUSTOM_EMOJI_A_ID);
        when(e1.getName()).thenReturn("wave");
        when(e1.isAnimated()).thenReturn(false);
        when(e1.isAvailable()).thenReturn(true);
        var e2 = mock(RichCustomEmoji.class);
        when(e2.getId()).thenReturn(ANIMATED_EMOJI_A_ID);
        when(e2.getName()).thenReturn("party");
        when(e2.isAnimated()).thenReturn(true);
        when(e2.isAvailable()).thenReturn(true);
        when(guild.getEmojiById(CUSTOM_EMOJI_A_ID)).thenReturn(e1);
        when(guild.getEmojiById(ANIMATED_EMOJI_A_ID)).thenReturn(e2);
        when(guild.getEmojis()).thenReturn(List.of(e1, e2));

        return guild;
    }

    private static void stubMessageAndReactions(net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel ch) {
        RestAction<Message> retrieve = mock();
        when(retrieve.complete()).thenReturn(mock(Message.class));
        when(ch.retrieveMessageById(anyString())).thenReturn(retrieve);

        RestAction<Void> react = mock();
        when(react.complete()).thenReturn(null);
        when(ch.addReactionById(anyString(), any(Emoji.class))).thenReturn(react);
        when(ch.removeReactionById(anyString(), any(Emoji.class))).thenReturn(react);
    }

    private static Role mockRole(Guild guild, String id, String name, int pos, boolean pub, boolean managed) {
        var role = mock(Role.class);
        when(role.getId()).thenReturn(id);
        when(role.getName()).thenReturn(name);
        when(role.getPositionRaw()).thenReturn(pos);
        when(role.isPublicRole()).thenReturn(pub);
        when(role.isManaged()).thenReturn(managed);
        when(role.getGuild()).thenReturn(guild);
        return role;
    }

    private static String invokeReactionAdd(JDA jda, EventListener listener, Guild guild, String actorId,
                                            boolean isAdmin, boolean canInteractRole, String channelId,
                                            ChannelType channelType, String messageId, String roleId,
                                            String emoji) throws Exception {
        var interaction = baseSlash(guild, "add", actorId, isAdmin);
        var role = guild.getRoleById(roleId);
        assertNotNull(role);
        when(interaction.getMember().canInteract(role)).thenReturn(canInteractRole);
        var channelUnion = mock(GuildChannelUnion.class);
        when(channelUnion.getId()).thenReturn(channelId);
        when(channelUnion.getType()).thenReturn(channelType);
        when(channelUnion.getGuild()).thenReturn(guild);
        var chOpt = mock(OptionMapping.class);
        when(chOpt.getName()).thenReturn("channel");
        when(chOpt.getAsChannel()).thenReturn(channelUnion);

        var msgOpt = mock(OptionMapping.class);
        when(msgOpt.getName()).thenReturn("messageid");
        when(msgOpt.getAsString()).thenReturn(messageId);

        var roleOpt = mock(OptionMapping.class);
        when(roleOpt.getName()).thenReturn("role");
        when(roleOpt.getAsRole()).thenReturn(role);

        var emojiOpt = mock(OptionMapping.class);
        when(emojiOpt.getName()).thenReturn("emoji");
        when(emojiOpt.getAsString()).thenReturn(emoji);

        when(interaction.getOptions()).thenReturn(List.of(chOpt, msgOpt, roleOpt, emojiOpt));
        return executeSlashStringReply(jda, listener, interaction);
    }

    private static List<MessageEmbed> invokeReactionDisplay(JDA jda, EventListener listener, Guild guild,
                                                            String actorId, boolean isAdmin) throws Exception {
        var interaction = baseSlash(guild, "display", actorId, isAdmin);
        when(interaction.getOptions()).thenReturn(List.of());
        var result = new CompletableFuture<List<MessageEmbed>>();
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(interaction.deferReply()).thenReturn(reply);
        var hook = mock(InteractionHook.class);
        when(reply.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(interaction.isAcknowledged()).thenReturn(true);
        when(interaction.getHook()).thenReturn(hook);
        WebhookMessageEditAction<Message> response = mock();
        when(hook.editOriginalEmbeds(anyCollection())).thenAnswer(call -> {
            Collection<? extends MessageEmbed> embeds = call.getArgument(0);
            when(response.submit()).thenAnswer(_ -> {
                result.complete(List.copyOf(embeds));
                return CompletableFuture.completedFuture(null);
            });
            return response;
        });
        listener.onEvent(new SlashCommandInteractionEvent(jda, 1, interaction));
        return result.get(10, TimeUnit.SECONDS);
    }

    private static String invokeReactionRemoveByMapping(JDA jda, EventListener listener, Guild guild,
                                                        String actorId, String mappingValue) throws Exception {
        var interaction = baseSlash(guild, "remove", actorId, true);
        var mapOpt = mock(OptionMapping.class);
        when(mapOpt.getName()).thenReturn("mapping");
        when(mapOpt.getAsString()).thenReturn(mappingValue);
        when(interaction.getOptions()).thenReturn(List.of(mapOpt));
        return executeSlashStringReply(jda, listener, interaction);
    }

    private static List<Command.Choice> invokeRemoveAutoComplete(JDA jda, EventListener listener, Guild guild,
                                                                 String actorId, String typed) throws Exception {
        var interaction = mock(CommandAutoCompleteInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("reactionrole");
        when(interaction.getSubcommandName()).thenReturn("remove");
        var user = mock(User.class);
        when(user.getId()).thenReturn(actorId);
        when(interaction.getUser()).thenReturn(user);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(actorId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(true);
        when(interaction.getMember()).thenReturn(member);
        var focused = mock(AutoCompleteQuery.class);
        when(focused.getName()).thenReturn("mapping");
        when(focused.getValue()).thenReturn(typed);
        when(interaction.getFocusedOption()).thenReturn(focused);

        var result = new CompletableFuture<List<Command.Choice>>();
        var callback = mock(AutoCompleteCallbackAction.class);
        when(interaction.replyChoices(anyCollection())).thenAnswer(call -> {
            Collection<Command.Choice> choices = call.getArgument(0);
            when(callback.submit()).thenAnswer(_ -> {
                result.complete(List.copyOf(choices));
                return CompletableFuture.completedFuture(null);
            });
            return callback;
        });
        listener.onEvent(new CommandAutoCompleteInteractionEvent(jda, 1, interaction));
        return result.get(10, TimeUnit.SECONDS);
    }

    private static SlashCommandInteraction baseSlash(Guild guild, String subcommand, String actorId, boolean isAdmin) {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("reactionrole");
        when(interaction.getSubcommandName()).thenReturn(subcommand);
        var user = mock(User.class);
        when(user.getId()).thenReturn(actorId);
        when(interaction.getUser()).thenReturn(user);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(actorId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(isAdmin);
        when(interaction.getMember()).thenReturn(member);
        return interaction;
    }

    private static String executeSlashStringReply(JDA jda, EventListener listener,
                                                  SlashCommandInteraction interaction) throws Exception {
        var result = new CompletableFuture<String>();
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(interaction.deferReply()).thenReturn(reply);
        doAnswer(call -> {
            result.complete(call.getArgument(0));
            return reply;
        }).when(reply).setContent(anyString());
        var hook = mock(InteractionHook.class);
        when(reply.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(interaction.isAcknowledged()).thenReturn(true);
        when(interaction.getHook()).thenReturn(hook);
        WebhookMessageEditAction<Message> response = mock();
        when(hook.editOriginal(anyString())).thenAnswer(call -> {
            String content = call.getArgument(0);
            when(response.submit()).thenAnswer(_ -> {
                result.complete(content);
                return CompletableFuture.completedFuture(null);
            });
            return response;
        });
        listener.onEvent(new SlashCommandInteractionEvent(jda, 1, interaction));
        return result.get(10, TimeUnit.SECONDS);
    }

    private static MessageReactionAddEvent reactionAddEvent(JDA jda, Guild guild, String channelId,
                                                            String messageId, User user, String emoji) {
        var event = mock(MessageReactionAddEvent.class);
        var channel = mock(MessageChannelUnion.class);
        var emojiUnion = mock(EmojiUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(emojiUnion.getFormatted()).thenReturn(emoji);
        when(event.isFromGuild()).thenReturn(true);
        when(event.getGuild()).thenReturn(guild);
        when(event.getChannel()).thenReturn(channel);
        when(event.getMessageId()).thenReturn(messageId);
        String userId = user.getId();
        when(event.getUser()).thenReturn(user);
        when(event.getUserId()).thenReturn(userId);
        when(event.getEmoji()).thenReturn(emojiUnion);
        return event;
    }

    private static MessageReactionRemoveEvent reactionRemoveEvent(JDA jda, Guild guild, String channelId,
                                                                  String messageId, User user, String emoji) {
        var event = mock(MessageReactionRemoveEvent.class);
        var channel = mock(MessageChannelUnion.class);
        var emojiUnion = mock(EmojiUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(emojiUnion.getFormatted()).thenReturn(emoji);
        when(event.isFromGuild()).thenReturn(true);
        when(event.getGuild()).thenReturn(guild);
        when(event.getChannel()).thenReturn(channel);
        when(event.getMessageId()).thenReturn(messageId);
        String userId = user.getId();
        when(event.getUser()).thenReturn(user);
        when(event.getUserId()).thenReturn(userId);
        when(event.getEmoji()).thenReturn(emojiUnion);
        return event;
    }

    private String enrollGuild(Browser browser, String guildId) throws Exception {
        assertEquals(204, browser.postEmpty("/dashboard/api/guilds/prepare?id=" + guildId));
        var guilds = JSON.readTree(browser.getJson("/dashboard/api/guilds").body());
        String attempt = guilds.path("preparation").path("attempt").asString();
        assertEquals(204, browser.postEmpty("/dashboard/api/guilds/confirm?attempt=" + attempt));
        return JSON.readTree(browser.getJson("/dashboard/api/guilds").body()).path("current").path("enrollment").asString();
    }

    private void saveDiscordOAuth(Browser admin, int publicPort) throws Exception {
        assertEquals(204, admin.postForm("/admin/api/claim",
                Map.of("username", "local-admin", "password", PASSWORD)).statusCode());
        var deployment = admin.postJson("/admin/api/setup/deployment",
                "{\"publicUrl\":\"http://127.0.0.1:" + publicPort + "\"}");
        assertEquals(200, deployment.statusCode(), deployment::body);
        var saved = admin.postJson("/admin/api/setup/providers", """
                {"discord":{"botEnabled":true,"botToken":{"action":"REPLACE","value":"%s"},
                "oauthEnabled":true,"clientId":"test-client","clientSecret":{"action":"REPLACE","value":"test-secret"}},
                "twitch":{"enabled":false,"clientSecret":{"action":"KEEP"}}}
                """.formatted(BOT_TOKEN));
        assertEquals(200, saved.statusCode(), saved::body);
    }

    private ConfigurableApplicationContext startApplication(DiscordGatewayFactory gatewayFactory) {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var registry = (GenericApplicationContext) context;
            providers.register(registry);
            registry.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            registry.registerBean("testDiscordFactory", DiscordGatewayFactory.class, () -> gatewayFactory,
                    bean -> bean.setPrimary(true));
        });
        return application.run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--installation.admin.address=127.0.0.1",
                "--installation.admin.port=0",
                "--dashboard.discord.api-base=" + providers.endpoint() + "/discord",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");
    }

    private static GatewayFixture mockGateway() throws InterruptedException {
        var jda = mock(JDA.class);
        when(jda.awaitShutdown(Duration.ofSeconds(10))).thenReturn(true);
        var builder = mock(JDABuilder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(jda);
        return new GatewayFixture(jda, builder, (_, _) -> builder);
    }

    private static EventListener awaitListener(ConfigurableApplicationContext application, GatewayFixture gateway) {
        verify(gateway.builder(), timeout(5_000)).build();
        var completed = new CompletableFuture<Void>();
        application.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(gateway.builder()).addEventListeners(captor.capture());
        var listener = (EventListener) captor.getValue();
        var ready = mock(ReadyEvent.class);
        when(ready.getState()).thenReturn(SessionState.READY);
        when(ready.getJDA()).thenReturn(gateway.jda());
        when(gateway.jda().getGuildById(anyString())).thenAnswer(call -> {
            var installed = mock(Guild.class);
            when(installed.getId()).thenReturn(call.getArgument(0));
            when(installed.updateCommands()).thenReturn(mock(CommandListUpdateAction.class, RETURNS_SELF));
            return installed;
        });
        listener.onEvent(ready);
        return listener;
    }

    private static TomcatWebServer webServer(ConfigurableApplicationContext context) {
        return (TomcatWebServer) ((WebServerApplicationContext) context).getWebServer();
    }

    private static int adminPort(TomcatWebServer server) {
        return Arrays.stream(server.getTomcat().getService().findConnectors())
                .map(Connector::getLocalPort)
                .filter(port -> port != server.getPort())
                .findFirst().orElseThrow();
    }

    private record GatewayFixture(JDA jda, JDABuilder builder, DiscordGatewayFactory factory) {}

    private final class Browser implements AutoCloseable {
        final int port;
        private final HttpClient client;

        Browser(int port) {
            this.port = port;
            this.client = HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        void signInAs(String discordUserId) throws Exception {
            var start = postForm("/dashboard/api/sign-in", Map.of());
            assertEquals(303, start.statusCode());
            String location = start.headers().firstValue("Location").orElseThrow();
            String query = URI.create(location).getRawQuery();
            String state = Arrays.stream(query.split("&"))
                    .filter(p -> p.startsWith("state="))
                    .map(p -> URLDecoder.decode(p.substring("state=".length()), StandardCharsets.UTF_8))
                    .findFirst().orElseThrow();
            String callback = "/dashboard/oauth/discord/callback?code=" + discordUserId + "&state="
                    + URLEncoder.encode(state, StandardCharsets.UTF_8);
            var finish = getJson(callback);
            assertEquals(303, finish.statusCode());
            assertEquals("/dashboard/", finish.headers().firstValue("Location").orElseThrow());
        }

        HttpResponse<String> getJson(String path) throws Exception {
            return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        int postEmpty(String path) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("X-CSRF-TOKEN", csrf(path))
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
        }

        HttpResponse<String> postForm(String path, Map<String, String> fields) throws Exception {
            String form = fields.entrySet().stream()
                    .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                            + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf(path))
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJson(String path, String json) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf(path))
                    .POST(HttpRequest.BodyPublishers.ofString(json)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> delete(String path) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("X-CSRF-TOKEN", csrf(path))
                    .DELETE().build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private String csrf(String path) throws Exception {
            String sessionPath = path.startsWith("/admin/") ? "/admin/api/session" : "/dashboard/api/session";
            JsonNode session = JSON.readTree(getJson(sessionPath).body());
            return session.path("csrfToken").asString();
        }

        private URI uri(String path) {
            return URI.create("http://127.0.0.1:" + port + path);
        }

        @Override
        public void close() {
            client.close();
        }
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-12-30T12:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
