import { test, expect, type Page } from "@playwright/test";

const PUBLIC_URL = process.env.E2E_PUBLIC_URL ?? "http://127.0.0.1:18080";
const ADMIN_URL = process.env.E2E_ADMIN_URL ?? "http://127.0.0.1:18081";
const ADMIN_USER = "e2e-admin";
const ADMIN_PASS = "e2e-admin-passphrase-123";

function trackPageHealth(page: Page, allowHttpStatuses: number[] = []) {
  const consoleErrors: string[] = [];
  const pageErrors: string[] = [];
  const unexpectedStatuses: string[] = [];

  page.on("console", msg => {
    if (msg.type() !== "error") return;
    const text = msg.text();
    const expectedResourceError = allowHttpStatuses.some(code =>
      text.includes(`Failed to load resource: the server responded with a status of ${code}`),
    );
    if (!expectedResourceError) consoleErrors.push(text);
  });
  page.on("pageerror", err => {
    pageErrors.push(err.message);
  });
  page.on("response", resp => {
    const status = resp.status();
    if (status >= 400 && !allowHttpStatuses.includes(status)) {
      unexpectedStatuses.push(`${status} ${resp.request().method()} ${resp.url()}`);
    }
  });

  return {
    assertClean() {
      expect(consoleErrors, "Unexpected browser console errors").toEqual([]);
      expect(pageErrors, "Unexpected uncaught page errors").toEqual([]);
      expect(unexpectedStatuses, "Unexpected 4xx/5xx HTTP responses").toEqual([]);
    },
  };
}

test.describe.serial("Discord-Bot E2E regression suite", () => {
  test("enforces public vs private admin listener isolation", async ({ request }) => {
    expect((await request.get(`${PUBLIC_URL}/actuator/health/readiness`)).status()).toBe(200);
    expect((await request.get(`${ADMIN_URL}/actuator/health/readiness`)).status()).toBe(404);
    expect((await request.get(`${ADMIN_URL}/admin/api/session`)).status()).toBe(200);
    expect((await request.get(`${PUBLIC_URL}/admin/api/session`)).status()).toBe(404);
    expect((await request.get(`${PUBLIC_URL}/admin/`)).status()).toBe(404);
    expect((await request.get(`${ADMIN_URL}/dashboard/`)).status()).toBe(404);
  });

  test("claims first-run local administrator, saves server public URL, and navigates tabs", async ({ page }) => {
    const health = trackPageHealth(page);
    await page.goto(`${ADMIN_URL}/admin/`);

    await expect(page.getByRole("heading", { name: "Create your administrator account" })).toBeVisible();
    await page.getByLabel("Username").fill(ADMIN_USER);
    await page.getByLabel("Password").fill(ADMIN_PASS);
    await page.getByRole("button", { name: "Create account" }).click();

    await expect(page.getByRole("heading", { name: "Installation setup" })).toBeVisible();
    await page.getByLabel("Public base URL").fill(PUBLIC_URL);
    await page.getByRole("button", { name: "Save and continue" }).first().click();

    await expect(page.getByRole("heading", { name: "Discord", exact: true })).toBeVisible();

    await page.getByRole("button", { name: "Accounts" }).click();
    await expect(page.getByRole("heading", { name: "Dashboard accounts" })).toBeVisible();

    await page.getByRole("button", { name: "Password" }).click();
    await expect(page.getByRole("heading", { name: "Change password" })).toBeVisible();

    health.assertClean();
  });

  test("rejects wrong admin password cleanly and allows re-login", async ({ page }) => {
    const health = trackPageHealth(page, [401]);
    await page.goto(`${ADMIN_URL}/admin/`);

    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
    await page.getByLabel("Username").fill(ADMIN_USER);
    await page.getByLabel("Password").fill("wrong-passphrase-123");
    await page.getByRole("button", { name: "Sign in" }).click();

    const alert = page.getByRole("alert");
    await expect(alert).toContainText("The username or password was rejected");
    await expect(alert).not.toContainText("Exception");

    await page.getByLabel("Password").fill(ADMIN_PASS);
    await page.getByRole("button", { name: "Sign in" }).click();
    await expect(page.getByRole("heading", { name: "Installation setup" })).toBeVisible();

    // Sign out cleanly
    await page.getByRole("button", { name: "Sign out" }).click();
    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();

    health.assertClean();
  });

  test("rejects missing CSRF token on admin mutations and surfaces readable 403 copy in UI", async ({ page, request }) => {
    const noCsrf = await request.post(`${ADMIN_URL}/admin/api/logout`);
    expect(noCsrf.status()).toBe(403);

    const health = trackPageHealth(page, [403]);
    await page.goto(`${ADMIN_URL}/admin/`);
    await page.getByLabel("Username").fill(ADMIN_USER);
    await page.getByLabel("Password").fill(ADMIN_PASS);
    await page.getByRole("button", { name: "Sign in" }).click();
    await expect(page.getByRole("heading", { name: "Installation setup" })).toBeVisible();

    await page.route("**/admin/api/setup/deployment", route => {
      const headers = { ...route.request().headers() };
      for (const key of Object.keys(headers)) {
        if (key.toLowerCase().includes("csrf") || key.toLowerCase().includes("xsrf")) {
          delete headers[key];
        }
      }
      return route.continue({ headers });
    });
    await page.getByRole("button", { name: "Server" }).click();
    await page.getByRole("button", { name: "Save and continue" }).first().click();

    await expect(page.getByRole("alert")).toContainText("The form expired. Reload the console and try again.");
    health.assertClean();
  });

  test("renders public dashboard unconfigured state and OAuth error copy cleanly", async ({ page }) => {
    const health = trackPageHealth(page);
    await page.goto(`${PUBLIC_URL}/dashboard/`);

    await expect(page.getByRole("heading", { name: "Discord dashboard" })).toBeVisible();
    await expect(page.getByText("Discord sign-in is currently unavailable.")).toBeVisible();

    await page.goto(`${PUBLIC_URL}/dashboard/?oauth=expired`);
    await expect(page.getByRole("alert")).toContainText(
      "This Discord authorization attempt expired or was already used. Start again.",
    );

    health.assertClean();
  });

  test("enforces transcript OAuth-unavailable boundary without leaking internals", async ({ page }) => {
    const health = trackPageHealth(page, [503]);
    const resp = await page.goto(`${PUBLIC_URL}/transcripts/guilds/111111111111111111/tickets/1`);
    expect(resp?.status()).toBe(503);

    const text = await page.locator("main").textContent();
    expect(text ?? "").not.toContain("Exception");
    expect(text ?? "").not.toContain("at com.github.");
    health.assertClean();
  });
});

test("composes inline Discord tokens and assigns each reaction directly to a role", async ({ page }) => {
  const health = trackPageHealth(page);
  await page.setViewportSize({ width: 390, height: 900 });
  const settings = "/dashboard/api/guilds/111/settings/messages";
  const target = settings + "/9001/700001";
  const customTag = "<:guild_wave:555555555555555555>";
  let message = "";
  let description: string | null = null;
  await page.route("**/dashboard/api/session", route =>
    route.fulfill({ json: { authenticated: true, discordAvailable: true, recent: true, csrfToken: "test-csrf" } }));
  await page.route("**/dashboard/api/account", route => route.fulfill({ json: { discordUsername: "tester" } }));
  await page.route("**/dashboard/api/guilds", route =>
    route.fulfill({ json: { current: { id: "111", state: "ACTIVE" }, owned: [{ id: "111", name: "Test guild" }] } }));
  await page.route(`**${settings}`, route => {
    if (route.request().method() === "GET") return route.fulfill({ json: {
      enrollment: "test-enrollment",
      channels: [{ id: "9001", name: "general", kind: "TEXT" }],
      roles: [{ id: "8010", name: "Gamer" }, { id: "8011", name: "Artist" }],
      mentionRoles: { "8010": "Gamer", "8011": "Artist", "8001": "AboveBot" },
      emojis: [{ id: "555555555555555555", name: "guild_wave", animated: false }],
    } });
    const draft = route.request().postDataJSON();
    message = draft.text;
    description = draft.message;
    return route.fulfill({ json: { messageId: "700001", message: "Message created." } });
  });
  await page.route(`**${target}*`, route => {
    switch (route.request().method()) {
      case "GET": return route.fulfill({ json: { editable: true, absent: false, content: message,
        embed: description === null ? null : { description, title: null, thumbnailUrl: null } } });
      case "PATCH": {
        const draft = route.request().postDataJSON();
        message = draft.removePart === "TEXT" ? "" : (draft.embed ? draft.text : draft.message) ?? message;
        description = draft.removePart === "EMBEDS" ? null : (draft.embed ? draft.message : undefined) ?? description;
        return route.fulfill({ json: { messageId: "700001", message: "Message edited." } });
      }
      default: return route.fulfill({ json: { messageId: "700001", message: "Message removed." } });
    }
  });
  await page.route("https://cdn.discordapp.com/emojis/**", route => route.fulfill({
    contentType: "image/png",
    body: Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZcAAAAASUVORK5CYII=", "base64"),
  }));

  await page.goto(`${PUBLIC_URL}/dashboard/?section=messages`);
  await page.getByRole("combobox", { name: "Post to", exact: true }).selectOption("9001");
  const format = page.getByRole("combobox", { name: "Format", exact: true });
  await format.selectOption("both");
  const embed = page.getByRole("textbox", { name: "Embed description" });
  await embed.fill("More details in the embed.");
  const composer = page.getByRole("textbox", { name: "Message text" });
  await composer.pressSequentially("Hello :guild");
  await expect(page.getByRole("option", { name: ":guild_wave:" })).toBeVisible();
  await composer.press("Enter");
  await expect(composer.getByRole("img", { name: ":guild_wave:" })).toBeVisible();
  await composer.pressSequentially("@art");
  await page.getByRole("option", { name: "@Artist" }).click();
  await expect(composer).toContainText("@Artist");
  await format.selectOption("text");
  await expect(embed).toHaveCount(0);
  await format.selectOption("both");
  await expect(embed).toContainText("More details in the embed.");
  await expect(composer).toContainText("@Artist");

  await page.getByRole("button", { name: "Show preview" }).click();
  const preview = page.getByRole("region", { name: "Message preview" });
  await expect(preview.getByRole("img", { name: ":guild_wave:" })).toBeVisible();
  await expect(preview).toContainText("@Artist");
  await expect(preview).toContainText("More details in the embed.");

  await page.getByRole("button", { name: "+ Add pair" }).click();
  await page.getByRole("button", { name: "Choose emoji for pair 1" }).click();
  const reactionPicker = page.getByRole("dialog", { name: "Choose emoji for pair 1" });
  await reactionPicker.getByRole("searchbox").fill("thumbs up");
  await reactionPicker.getByLabel("Emoji skin tone").selectOption("3");
  await reactionPicker.getByRole("button", { name: "thumbs up", exact: true }).click();
  await page.getByRole("combobox", { name: "Role granted by reaction 1" }).selectOption("8010");

  await page.getByRole("button", { name: "+ Add pair" }).click();
  await page.getByRole("combobox", { name: "Role granted by reaction 2" }).selectOption("8011");
  await page.getByRole("button", { name: "Choose emoji for pair 2" }).click();
  await page.getByRole("dialog", { name: "Choose emoji for pair 2" }).getByRole("button", { name: "Server", exact: true }).click();
  await page.getByRole("dialog", { name: "Choose emoji for pair 2" }).getByRole("button", { name: ":guild_wave:" }).click();

  await expect(page.getByRole("checkbox", { name: "Notify mentioned roles" })).not.toBeChecked();
  const submitted = page.waitForRequest(request => request.url().endsWith(settings) && request.method() === "POST");
  await page.getByRole("button", { name: "Post message" }).click();
  expect((await submitted).postDataJSON()).toMatchObject({
    embed: true,
    text: `Hello ${customTag} <@&8011> `,
    message: "More details in the embed.",
    notifyRoles: false,
    pairs: [{ roleId: "8010", emoji: "👍🏽" }, { roleId: "8011", emoji: customTag }],
  });
  await expect(page.getByRole("status")).toContainText("Message created");

  await page.getByRole("button", { name: "Edit or remove" }).click();
  await page.getByLabel("Discord message link").fill("https://discord.com/channels/111/9001/700001");
  await page.getByRole("button", { name: "Load message" }).click();
  await page.getByRole("button", { name: "Open in editor" }).click();
  await expect(format).toHaveValue("both");
  await expect(embed).toContainText("More details in the embed.");
  await expect(composer.getByRole("img", { name: ":guild_wave:" })).toBeVisible();
  await composer.press("Control+End");
  await composer.pressSequentially("update :guild_wave:");
  await expect(composer.getByRole("img", { name: ":guild_wave:" })).toHaveCount(2);
  const updated = page.waitForRequest(request => request.url().endsWith(target) && request.method() === "PATCH");
  await page.getByRole("button", { name: "Save changes" }).click();
  const edited = (await updated).postDataJSON();
  expect(edited.text).toContain(`update ${customTag}`);
  expect(edited.message).toBeUndefined();

  await page.getByRole("button", { name: "Load message" }).click();
  await page.getByRole("button", { name: "Open in editor" }).click();
  await format.selectOption("embed");
  await expect(page.getByText("Saving as Embed removes the message text.")).toBeVisible();
  await expect(preview).not.toContainText("@Artist");
  await expect(preview).toContainText("More details in the embed.");
  const removeText = page.waitForRequest(request => request.url().endsWith(target) && request.method() === "PATCH");
  await page.getByRole("button", { name: "Save changes" }).click();
  expect((await removeText).postDataJSON()).toMatchObject({ removePart: "TEXT", embed: true });

  await page.getByRole("button", { name: "Load message" }).click();
  await page.getByRole("button", { name: "Open in editor" }).click();
  await expect(format).toHaveValue("embed");
  await expect(embed).toContainText("More details in the embed.");
  await format.selectOption("both");
  await composer.fill("Text to keep");
  await page.getByRole("button", { name: "Save changes" }).click();

  await page.getByRole("button", { name: "Load message" }).click();
  await page.getByRole("button", { name: "Open in editor" }).click();
  await format.selectOption("text");
  await expect(page.getByText("Saving as Text removes all embeds from this message.")).toBeVisible();
  await expect(preview).toContainText("Text to keep");
  await expect(preview).not.toContainText("More details in the embed.");
  const removeEmbed = page.waitForRequest(request => request.url().endsWith(target) && request.method() === "PATCH");
  await page.getByRole("button", { name: "Save changes" }).click();
  expect((await removeEmbed).postDataJSON()).toMatchObject({ removePart: "EMBEDS", embed: false });

  await page.getByRole("button", { name: "Load message" }).click();
  await expect(page.getByRole("region", { name: "Verified message" })).toContainText("Text to keep");
  await expect(page.getByRole("region", { name: "Verified message" })).not.toContainText("More details in the embed.");
  await page.getByRole("button", { name: "Review removal" }).click();
  const confirmation = page.getByRole("region", { name: "Confirm message removal" });
  await expect(confirmation).toContainText("700001");
  const removed = page.waitForRequest(request => request.url().includes(target + "?") && request.method() === "DELETE");
  await confirmation.getByRole("button", { name: "Remove message", exact: true }).click();
  expect(new URL((await removed).url()).searchParams.get("enrollment")).toBe("test-enrollment");
  await expect(page.getByRole("status")).toContainText("Message removed");
  health.assertClean();
});

test("uses shared Discord composer and emoji picker across reaction roles, tickets, Twitch, and YouTube", async ({ page }) => {
  const health = trackPageHealth(page);
  const customTag = "<:guild_wave:555555555555555555>";
  const guildEmojis = [{ id: "555555555555555555", name: "guild_wave", animated: false }];

  let reactionMappings: Array<{
    roleId: string; roleName: string; channelId: string; channelName: string;
    messageId: string; emoji: string; channelMissing: boolean; roleMissing: boolean; roleUnassignable: boolean;
  }> = [];
  let twitchFollows: Array<{
    twitchUserId: string; login: string; channelId: string; channelMissing: boolean;
    message: string; roleId: string | null; roleMissing: boolean; version: number; syncStatus: string; syncError: string | null;
  }> = [];
  let youtubeFollows: Array<{
    channelId: string; name: string; destinationId: string; message: string; roleId: string | null;
    version: number; status: string; problem: string | null; uncertainDelivery: boolean;
  }> = [];

  await page.route("**/dashboard/api/session", route =>
    route.fulfill({ json: { authenticated: true, discordAvailable: true, recent: true, csrfToken: "test-csrf" } }));
  await page.route("**/dashboard/api/account", route => route.fulfill({ json: { discordUsername: "tester" } }));
  await page.route("**/dashboard/api/guilds", route =>
    route.fulfill({ json: { current: { id: "111", enrollment: "test-enrollment", state: "ACTIVE" }, owned: [{ id: "111", name: "Test guild" }] } }));
  await page.route("https://cdn.discordapp.com/emojis/**", route => route.fulfill({
    contentType: "image/png",
    body: Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZcAAAAASUVORK5CYII=", "base64"),
  }));

  await page.route("**/dashboard/api/guilds/111/settings/reaction-roles", route => {
    if (route.request().method() === "POST") {
      const body = route.request().postDataJSON();
      reactionMappings = [{
        roleId: body.roleId, roleName: "Gamer", channelId: body.channelId, channelName: "general",
        messageId: "700001", emoji: body.emoji, channelMissing: false, roleMissing: false, roleUnassignable: false,
      }];
    }
    return route.fulfill({ json: {
      guildId: "111", enrollment: "test-enrollment", warning: null, mappings: reactionMappings,
      channels: [{ id: "9001", name: "general", kind: "TEXT" }],
      roles: [{ id: "8010", name: "Gamer" }],
      emojis: guildEmojis,
    } });
  });

  await page.route("**/dashboard/api/guilds/111/settings/tickets**", route => {
    const method = route.request().method();
    if (method === "POST") {
      const body = route.request().postDataJSON();
      return route.fulfill({ json: {
        guildId: "111", enrollment: "test-enrollment", configured: true,
        configuration: {
          categoryId: "4001", supportRoleId: "8010", logChannelId: "9001",
          maxOpenTicketsPerUser: body.maxOpenTicketsPerUser, autoCloseAfterHours: body.autoCloseAfterHours,
          introMessage: body.introMessage, panelTitle: body.panelTitle, panelDescription: body.panelDescription, version: 1,
        },
        categoryMissing: false, supportRoleMissing: false, logChannelMissing: false,
        categories: [{ id: "4001", name: "Support" }],
        textChannels: [{ id: "9001", name: "general" }],
        roles: [{ id: "8010", name: "Support" }],
        emojis: guildEmojis,
      } });
    }
    return route.fulfill({ json: {
      guildId: "111", enrollment: "test-enrollment", configured: false, configuration: null,
      categoryMissing: false, supportRoleMissing: false, logChannelMissing: false,
      categories: [{ id: "4001", name: "Support" }],
      textChannels: [{ id: "9001", name: "general" }],
      roles: [{ id: "8010", name: "Support" }],
      emojis: guildEmojis,
    } });
  });

  await page.route("**/dashboard/api/guilds/111/settings/twitch/notifications*", route => {
    if (route.request().method() === "POST") {
      const body = route.request().postDataJSON();
      twitchFollows = [{
        twitchUserId: "tw-1", login: body.username, channelId: body.channelId, channelMissing: false,
        message: body.message, roleId: body.roleId, roleMissing: false, version: 1, syncStatus: "ACTIVE", syncError: null,
      }];
    }
    return route.fulfill({ json: {
      guildId: "111", enrollment: "test-enrollment", twitchEnabled: true, follows: twitchFollows,
      channels: [{ id: "9001", name: "alerts", announcement: false }],
      roles: [{ id: "111", name: "@everyone", everyone: true }, { id: "8010", name: "Alerts", everyone: false }],
      emojis: guildEmojis,
    } });
  });
  await page.route("**/dashboard/api/twitch", route => route.fulfill({ json: {
    twitchAvailable: true, current: null, pending: null, chat: null,
    sharedChat: { configured: false, enabled: false, available: false, userId: null, login: null, reauthorizationRequired: false },
    chatNotice: null, hasPendingConfirmation: false, lastCancellation: null,
  } }));
  await page.route("**/dashboard/api/guilds/111/settings/twitch/check-in", route => route.fulfill({ json: {
    guildId: "111", enrollment: "test-enrollment", twitchEnabled: true, streamerState: "NONE", streamer: null,
    chatStatus: "NOT_CONFIGURED", chatDetail: null, eventSubStatus: "DISABLED", eventSubError: null,
    catalogStatus: "NO_STREAMER", catalogMessage: null,
    vipStatus: { status: "NO_STREAMER", detail: null, activeManagedVipCount: 0, pendingGrantRetries: 0, pendingExpirationRetries: 0, lastFailureCode: null, lastFailureMessage: null, lastFailureAt: null },
    availableRewards: [], configuredRewards: [],
  } }));
  await page.route("**/dashboard/api/guilds/111/settings/twitch/shoutouts", route => route.fulfill({ json: {
    streamerLinked: false, chatReadReady: false, raidShoutoutsReady: false, chatMode: null, chatStatus: "NOT_CONFIGURED", names: [],
  } }));

  await page.route("**/dashboard/api/guilds/111/settings/youtube/notifications*", route => {
    if (route.request().method() === "POST") {
      const body = route.request().postDataJSON();
      youtubeFollows = [{
        channelId: "UC123", name: "Creator", destinationId: body.destinationId,
        message: body.message, roleId: body.roleId, version: 1, status: "ACTIVE", problem: null, uncertainDelivery: false,
      }];
    }
    return route.fulfill({ json: {
      guildId: "111", enrollment: "test-enrollment", configured: true, follows: youtubeFollows,
      channels: [{ id: "9001", name: "uploads", announcement: false }],
      roles: [{ id: "111", name: "@everyone", everyone: true }, { id: "8010", name: "Alerts", everyone: false }],
      emojis: guildEmojis,
    } });
  });

  // 1. Reaction roles: new MessageEmojiPicker with Server emoji + rendered mapping
  await page.goto(`${PUBLIC_URL}/dashboard/?section=reaction-roles`);
  await page.getByLabel("Target message ID or Discord message link").fill("700001");
  await page.getByRole("button", { name: "Choose emoji" }).click();
  const rrPicker = page.getByRole("dialog", { name: "Choose emoji" });
  await rrPicker.getByRole("button", { name: "Server", exact: true }).click();
  await rrPicker.getByRole("button", { name: ":guild_wave:" }).click();
  const rrSubmit = page.waitForRequest(req => req.url().endsWith("/settings/reaction-roles") && req.method() === "POST");
  await page.getByRole("button", { name: "Add reaction role" }).click();
  expect((await rrSubmit).postDataJSON()).toMatchObject({ emoji: customTag, roleId: "8010" });
  await expect(page.locator(".guild-list").getByRole("img", { name: ":guild_wave:" })).toBeVisible();

  // 2. Tickets: DiscordComposer for Panel description + Introduction message
  await page.getByRole("button", { name: "Tickets" }).click();
  const panelDesc = page.getByRole("textbox", { name: "Panel description (optional)" });
  await panelDesc.pressSequentially("Need help :guild");
  await page.getByRole("option", { name: ":guild_wave:" }).click();
  const intro = page.getByRole("textbox", { name: "Introduction message (optional)" });
  await intro.pressSequentially("Welcome @Sup");
  await page.getByRole("option", { name: "@Support" }).click();
  const ticketSubmit = page.waitForRequest(req => req.url().endsWith("/settings/tickets/setup") && req.method() === "POST");
  await page.getByRole("button", { name: "Set up tickets" }).click();
  expect((await ticketSubmit).postDataJSON()).toMatchObject({
    panelDescription: `Need help ${customTag}`,
    introMessage: "Welcome <@&8010>",
  });
  await expect(page.getByRole("status")).toContainText("Ticket system configured.");

  // 3. Twitch notifications: DiscordComposer + DiscordContent display
  await page.getByRole("button", { name: "Twitch" }).click();
  await page.getByLabel("Twitch username").fill("streamer");
  const twitchComposer = page.getByRole("textbox", { name: "Optional announcement message" });
  await twitchComposer.pressSequentially("Live :guild");
  await page.getByRole("option", { name: ":guild_wave:" }).click();
  await twitchComposer.pressSequentially("@Ale");
  await page.getByRole("listbox", { name: "Message suggestions" }).getByRole("option", { name: "@Alerts" }).click();
  const twitchSubmit = page.waitForRequest(req => req.url().endsWith("/settings/twitch/notifications") && req.method() === "POST");
  await page.getByRole("button", { name: "Add followed channel" }).click();
  expect((await twitchSubmit).postDataJSON()).toMatchObject({ message: `Live ${customTag} <@&8010>` });
  await expect(page.locator(".discord-message-text").getByRole("img", { name: ":guild_wave:" })).toBeVisible();
  await expect(page.locator(".discord-message-text")).toContainText("@Alerts");

  // 4. YouTube notifications: DiscordComposer + DiscordContent display
  await page.getByRole("button", { name: "YouTube" }).click();
  await page.getByLabel("YouTube @handle, username, or channel ID").fill("@creator");
  const ytComposer = page.getByRole("textbox", { name: "Optional announcement message" });
  await ytComposer.pressSequentially("New video :guild");
  await page.getByRole("option", { name: ":guild_wave:" }).click();
  await ytComposer.pressSequentially("@Ale");
  await page.getByRole("listbox", { name: "Message suggestions" }).getByRole("option", { name: "@Alerts" }).click();
  const ytSubmit = page.waitForRequest(req => req.url().endsWith("/settings/youtube/notifications") && req.method() === "POST");
  await page.getByRole("button", { name: "Add followed channel" }).click();
  expect((await ytSubmit).postDataJSON()).toMatchObject({ message: `New video ${customTag} <@&8010>` });
  await expect(page.locator(".discord-message-text").getByRole("img", { name: ":guild_wave:" })).toBeVisible();
  await expect(page.locator(".discord-message-text")).toContainText("@Alerts");

  health.assertClean();
});

test("configures FIRST and switches reward tracking modes", async ({ page }) => {
  const health = trackPageHealth(page);
  const rewardSettings = "/dashboard/api/guilds/111/settings/twitch/check-in";
  const reward = { rewardId: "rew-first", title: "First In Chat", cost: 100, enabled: true, paused: false };
  let configured: {
    mode: string; vipEnabled: boolean; requiredCount: number | null; durationDays: number | null; version: number;
  } | null = null;
  await page.route("**/dashboard/api/session", route =>
    route.fulfill({ json: { authenticated: true, discordAvailable: true, recent: true, csrfToken: "test-csrf" } }));
  await page.route("**/dashboard/api/account", route => route.fulfill({ json: { discordUsername: "tester" } }));
  await page.route("**/dashboard/api/guilds", route => route.fulfill({ json: {
    current: { id: "111", enrollment: "test-enrollment", state: "ACTIVE" }, owned: [{ id: "111", name: "Test guild" }],
  } }));
  await page.route("**/dashboard/api/twitch", route => route.fulfill({ json: {
    twitchAvailable: true, current: null, pending: null, chat: null,
    sharedChat: { configured: false, enabled: false, available: false, userId: null, login: null, reauthorizationRequired: false },
    chatNotice: null, hasPendingConfirmation: false, lastCancellation: null,
  } }));
  await page.route("**/dashboard/api/guilds/111/settings/twitch/notifications", route => route.fulfill({ json: {
    guildId: "111", enrollment: "test-enrollment", twitchEnabled: true, follows: [], channels: [], roles: [], emojis: [],
  } }));
  await page.route("**/dashboard/api/guilds/111/settings/twitch/shoutouts", route => route.fulfill({ json: {
    streamerLinked: false, chatReadReady: false, raidShoutoutsReady: false, chatMode: null, chatStatus: "NOT_CONFIGURED", names: [],
  } }));
  await page.route(`**${rewardSettings}**`, route => {
    const request = route.request();
    if (request.method() === "POST" || request.method() === "PUT") {
      const body = request.postDataJSON();
      expect(request.headers()["x-csrf-token"]).toBe("test-csrf");
      expect(body).toMatchObject({ enrollment: "test-enrollment", streamerBindingId: "streamer-binding" });
      if (request.method() === "PUT") expect(body.version).toBe(configured?.version);
      configured = {
        mode: body.mode,
        vipEnabled: body.mode === "CHECK_IN" ? (body.vipEnabled ?? true) : false,
        requiredCount: body.requiredCount ?? null,
        durationDays: body.durationDays ?? null,
        version: (configured?.version ?? 0) + 1,
      };
    }
    return route.fulfill({ json: {
      guildId: "111", enrollment: "test-enrollment", twitchEnabled: true, streamerState: "ACTIVE",
      streamer: { bindingId: "streamer-binding", twitchUserId: "5001", login: "streamer", reauthorizationRequired: false, reauthorizationReason: null, redemptionsCapabilityReady: true, vipManagementCapabilityReady: true },
      chatStatus: "READY", chatDetail: null, eventSubStatus: "ACTIVE", eventSubError: null,
      catalogStatus: "AVAILABLE", catalogMessage: null,
      vipStatus: { status: "READY", detail: null, activeManagedVipCount: 0, pendingGrantRetries: 0, pendingExpirationRetries: 0, lastFailureCode: null, lastFailureMessage: null, lastFailureAt: null },
      availableRewards: [{ ...reward, configured: configured !== null }],
      configuredRewards: configured ? [{
        ...reward, ...configured, missingOnTwitch: false, twitchEnabled: true, twitchPaused: false,
      }] : [],
    } });
  });

  await page.goto(`${PUBLIC_URL}/dashboard/?section=twitch`);
  await page.getByLabel("Channel Points reward").selectOption("rew-first");
  await page.getByLabel("Tracking mode").selectOption("FIRST");
  await expect(page.getByLabel("Enable VIP rewards")).toHaveCount(0);
  await expect(page.getByLabel("Required redemptions")).toHaveCount(0);
  await expect(page.getByLabel("VIP duration (days)")).toHaveCount(0);
  const added = page.waitForRequest(req => req.url().endsWith(rewardSettings) && req.method() === "POST");
  await page.getByRole("button", { name: "Add reward", exact: true }).click();
  expect((await added).postDataJSON()).toEqual({
    enrollment: "test-enrollment", streamerBindingId: "streamer-binding", rewardId: "rew-first", mode: "FIRST",
  });
  const row = page.locator(".guild-block").filter({ hasText: "First In Chat" });
  await expect(row).toContainText("FIRST / Leaderboard");

  await row.getByRole("button", { name: "Edit" }).click();
  await row.getByLabel("Tracking mode").selectOption("CHECK_IN");
  await expect(row.getByLabel("Enable VIP rewards")).toBeChecked();
  await row.getByLabel("Required redemptions").fill("3");
  await row.getByLabel("VIP duration (days)").fill("9");
  const checkIn = page.waitForRequest(req => req.url().endsWith(`${rewardSettings}/rew-first`) && req.method() === "PUT");
  await row.getByRole("button", { name: "Save changes" }).click();
  expect((await checkIn).postDataJSON()).toMatchObject({ mode: "CHECK_IN", vipEnabled: true, requiredCount: 3, durationDays: 9 });
  await expect(row).toContainText("VIP enabled");
  await expect(row).toContainText("Threshold: 3 redemptions");
  await expect(row).toContainText("VIP duration: 9 days");

  await row.getByRole("button", { name: "Edit" }).click();
  await row.getByLabel("Enable VIP rewards").uncheck();
  const disabledVip = page.waitForRequest(req => req.url().endsWith(`${rewardSettings}/rew-first`) && req.method() === "PUT");
  await row.getByRole("button", { name: "Save changes" }).click();
  expect((await disabledVip).postDataJSON()).toMatchObject({ mode: "CHECK_IN", vipEnabled: false, requiredCount: 3, durationDays: 9 });
  await expect(row).toContainText("VIP disabled");

  await row.getByRole("button", { name: "Edit" }).click();
  await row.getByLabel("Tracking mode").selectOption("FIRST");
  const first = page.waitForRequest(req => req.url().endsWith(`${rewardSettings}/rew-first`) && req.method() === "PUT");
  await row.getByRole("button", { name: "Save changes" }).click();
  expect((await first).postDataJSON()).toEqual({
    enrollment: "test-enrollment", streamerBindingId: "streamer-binding", version: 3, mode: "FIRST",
  });
  await expect(row.locator(".guild-row small")).toContainText("FIRST / Leaderboard");
  await expect(row.getByLabel("Tracking mode")).toHaveCount(0);
  health.assertClean();
});

test("surfaces VIP capability, retry state, and permanent failure status without leaking credentials", async ({ page }) => {
  const health = trackPageHealth(page);
  const rewardSettings = "/dashboard/api/guilds/111/settings/twitch/check-in";
  let scenario: "missing_capability" | "retrying" | "slots_full" = "missing_capability";

  await page.route("**/dashboard/api/session", route =>
    route.fulfill({ json: { authenticated: true, discordAvailable: true, recent: true, csrfToken: "test-csrf" } }));
  await page.route("**/dashboard/api/account", route => route.fulfill({ json: { discordUsername: "tester" } }));
  await page.route("**/dashboard/api/guilds", route => route.fulfill({ json: {
    current: { id: "111", enrollment: "test-enrollment", state: "ACTIVE" }, owned: [{ id: "111", name: "Test guild" }],
  } }));
  await page.route("**/dashboard/api/twitch", route => route.fulfill({ json: {
    twitchAvailable: true, current: null, pending: null, chat: null,
    sharedChat: { configured: false, enabled: false, available: false, userId: null, login: null, reauthorizationRequired: false },
    chatNotice: null, hasPendingConfirmation: false, lastCancellation: null,
  } }));
  await page.route("**/dashboard/api/guilds/111/settings/twitch/notifications", route => route.fulfill({ json: {
    guildId: "111", enrollment: "test-enrollment", twitchEnabled: true, follows: [], channels: [], roles: [], emojis: [],
  } }));
  await page.route("**/dashboard/api/guilds/111/settings/twitch/shoutouts", route => route.fulfill({ json: {
    streamerLinked: false, chatReadReady: false, raidShoutoutsReady: false, chatMode: null, chatStatus: "NOT_CONFIGURED", names: [],
  } }));
  await page.route(`**${rewardSettings}**`, route => {
    const vipStatus = scenario === "missing_capability"
      ? {
          status: "CAPABILITY_MISSING",
          detail: "Primary Twitch streamer is missing the VIP management permissions (channel:manage:vips, moderation:read). Reauthorize to grant and expire check-in VIPs.",
          activeManagedVipCount: 2,
          pendingGrantRetries: 0,
          pendingExpirationRetries: 1,
          lastFailureCode: "MISSING_CAPABILITY",
          lastFailureMessage: "Primary Twitch streamer is missing the VIP management permissions (channel:manage:vips, moderation:read). Reauthorize to grant and expire check-in VIPs.",
          lastFailureAt: null,
        }
      : scenario === "retrying"
        ? {
            status: "RETRYING",
            detail: "Pending VIP actions are retrying automatically after a temporary Twitch failure.",
            activeManagedVipCount: 2,
            pendingGrantRetries: 1,
            pendingExpirationRetries: 1,
            lastFailureCode: null,
            lastFailureMessage: null,
            lastFailureAt: null,
          }
        : {
            status: "FAILED",
            detail: "Your Twitch channel has no available VIP slots. Free a VIP slot before new check-in VIPs can be granted.",
            activeManagedVipCount: 5,
            pendingGrantRetries: 0,
            pendingExpirationRetries: 0,
            lastFailureCode: "VIP_SLOTS_FULL",
            lastFailureMessage: "Your Twitch channel has no available VIP slots. Free a VIP slot before new check-in VIPs can be granted.",
            lastFailureAt: "2026-12-30T12:00:00Z",
          };
    return route.fulfill({ json: {
      guildId: "111", enrollment: "test-enrollment", twitchEnabled: true, streamerState: "ACTIVE",
      streamer: {
        bindingId: "streamer-binding", twitchUserId: "5001", login: "streamer",
        reauthorizationRequired: scenario === "missing_capability",
        reauthorizationReason: null,
        redemptionsCapabilityReady: true,
        vipManagementCapabilityReady: scenario !== "missing_capability",
      },
      chatStatus: "READY", chatDetail: null, eventSubStatus: "ACTIVE", eventSubError: null,
      catalogStatus: "AVAILABLE", catalogMessage: null,
      vipStatus,
      availableRewards: [{ rewardId: "rew-ci", title: "Daily Check-In", cost: 100, enabled: true, paused: false, configured: true }],
      configuredRewards: [{
        rewardId: "rew-ci", title: "Daily Check-In", mode: "CHECK_IN", vipEnabled: true,
        requiredCount: 5, durationDays: 7, version: 1, missingOnTwitch: false, twitchEnabled: true, twitchPaused: false,
      }],
    } });
  });

  await page.goto(`${PUBLIC_URL}/dashboard/?section=twitch`);
  const panel = page.locator("section.panel").filter({ hasText: "Reward tracking" });
  await expect(panel.getByText("VIP permission missing")).toBeVisible();
  await expect(panel.getByRole("alert")).toContainText("missing the VIP management permissions");
  await expect(panel).toContainText("Active managed VIPs: 2");
  await expect(panel).toContainText("1 pending VIP expiration");

  scenario = "retrying";
  await panel.getByRole("button", { name: "Refresh rewards" }).click();
  await expect(panel.getByText("VIP retrying")).toBeVisible();
  await expect(panel).toContainText("1 pending VIP grant, 1 pending VIP expiration");

  scenario = "slots_full";
  await panel.getByRole("button", { name: "Refresh rewards" }).click();
  await expect(panel.getByText("VIP action failed")).toBeVisible();
  await expect(panel.getByRole("alert")).toContainText("no available VIP slots");
  await expect(panel).toContainText("Active managed VIPs: 5");
  await expect(panel).not.toContainText("Bearer ");
  await expect(panel).not.toContainText("access_token");
  health.assertClean();
});
