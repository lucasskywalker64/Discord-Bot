import { useEffect, useMemo, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";
import { DiscordComposer } from "./discordComposer";
import type { GuildEmoji } from "./emojiCatalog";

type ResourceItem = { id: string; name: string };
type TicketConfig = {
  categoryId: string;
  supportRoleId: string;
  logChannelId: string;
  maxOpenTicketsPerUser: number;
  autoCloseAfterHours: number;
  introMessage: string | null;
  panelTitle: string | null;
  panelDescription: string | null;
  version: number;
};
type TicketSettings = {
  guildId: string;
  enrollment: string;
  configured: boolean;
  configuration: TicketConfig | null;
  categoryMissing: boolean;
  supportRoleMissing: boolean;
  logChannelMissing: boolean;
  categories: ResourceItem[];
  textChannels: ResourceItem[];
  roles: ResourceItem[];
  emojis?: GuildEmoji[];
};
type GuildSummary = {
  owned: { id: string; name: string }[];
  current: { id: string; enrollment: string; state: string } | null;
};
type ErrorBody = { code?: string; message?: string };

async function readError(response: Response): Promise<ErrorBody> {
  try {
    return await response.json() as ErrorBody;
  } catch {
    return {};
  }
}

function errorMessage(status: number, body: ErrorBody, fallback: string): string {
  switch (body.code) {
    case "bot_absent":
      return "Bot is not installed in this guild. Invite it again from Guild to manage ticket settings.";
    case "not_guild_owner":
      return "Only the current Discord guild owner can read or change ticket settings from the dashboard.";
    case "guild_not_enrolled":
    case "guild_not_active":
      return "No active enrolled guild is available. Review your guild enrollment first.";
    case "stale_enrollment":
      return "Guild enrollment changed. Reload ticket settings before saving again.";
    case "stale_settings":
      return "Ticket settings changed since you loaded them. Refresh resources and try again.";
    case "already_configured":
      return "Ticket settings are already configured. Refresh to edit them.";
    case "not_configured":
      return "Ticket system is not configured yet. Complete setup first.";
    case "discord_permission_denied":
      return body.message || "The bot lacks Discord permissions for that action. Check the bot's guild permissions.";
    case "invalid_category":
      return "Choose an existing category in this guild.";
    case "invalid_support_role":
      return "Choose an existing assignable role in this guild.";
    case "invalid_log_channel":
    case "invalid_channel":
      return "Choose an existing text channel in this guild.";
    case "invalid_max_open_tickets":
      return "Maximum active tickets per user must be between 1 and 25.";
    case "invalid_auto_close_hours":
      return "First-reply deadline must be between 1 and 720 hours.";
    case "invalid_intro_message":
      return "Introduction message must be at most 1500 characters.";
    case "invalid_panel_title":
      return "Panel title must be at most 256 characters.";
    case "invalid_panel_description":
      return "Panel description must be at most 1500 characters.";
    case "discord_unavailable":
      return "Discord is temporarily unavailable. Try again in a moment.";
    case "storage_unavailable":
      return "Settings storage is temporarily unavailable. Try again.";
    default:
      if (status === 403) return body.message || "Your session or security token changed. Reload the page and try again.";
      if (status === 409) return body.message || "Guild state changed. Reload and try again.";
      return body.message || fallback;
  }
}

function nullableText(value: string): string | null {
  const trimmed = value.trim();
  return trimmed === "" ? null : trimmed;
}

export function TicketsSettingsPanel({ csrf, onManageGuild, onBusyChange }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const [guildName, setGuildName] = useState("");
  const [guildState, setGuildState] = useState<"loading" | "none" | "leaving" | "active" | "error">("loading");
  const [settings, setSettings] = useState<TicketSettings>();
  const [loadError, setLoadError] = useState("");
  const [loadErrorCode, setLoadErrorCode] = useState("");
  const [revision, setRevision] = useState(0);

  const [categoryId, setCategoryId] = useState("");
  const [supportRoleId, setSupportRoleId] = useState("");
  const [logChannelId, setLogChannelId] = useState("");
  const [maxOpenTickets, setMaxOpenTickets] = useState("3");
  const [autoCloseHours, setAutoCloseHours] = useState("72");
  const [introMessage, setIntroMessage] = useState("");
  const [panelTitle, setPanelTitle] = useState("");
  const [panelDescription, setPanelDescription] = useState("");

  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState("");
  const [saved, setSaved] = useState("");

  const [panelChannelId, setPanelChannelId] = useState("");
  const [postingPanel, setPostingPanel] = useState(false);
  const [panelError, setPanelError] = useState("");
  const [panelStatus, setPanelStatus] = useState("");
  const mentionRoles = useMemo(
    () => Object.fromEntries(settings?.roles.map(role => [role.id, role.name]) ?? []),
    [settings?.roles],
  );

  function applyLoaded(loaded: TicketSettings) {
    setSettings(loaded);
    if (loaded.configured && loaded.configuration) {
      const c = loaded.configuration;
      setCategoryId(c.categoryId);
      setSupportRoleId(c.supportRoleId);
      setLogChannelId(c.logChannelId);
      setMaxOpenTickets(String(c.maxOpenTicketsPerUser));
      setAutoCloseHours(String(c.autoCloseAfterHours));
      setIntroMessage(c.introMessage ?? "");
      setPanelTitle(c.panelTitle ?? "");
      setPanelDescription(c.panelDescription ?? "");
    } else {
      setCategoryId("");
      setSupportRoleId("");
      setLogChannelId("");
      setMaxOpenTickets("3");
      setAutoCloseHours("72");
      setIntroMessage("");
      setPanelTitle("");
      setPanelDescription("");
    }
    setPanelChannelId(current => {
      if (current && loaded.textChannels.some(c => c.id === current)) return current;
      return loaded.textChannels[0]?.id ?? "";
    });
  }

  useEffect(() => {
    let active = true;
    async function load() {
      setGuildState("loading");
      setLoadError("");
      setLoadErrorCode("");
      setSaveError("");
      setSaved("");
      setPanelError("");
      setPanelStatus("");
      try {
        const guildResponse = await fetch("/dashboard/api/guilds");
        if (!active) return;
        if (guildResponse.status === 401) return location.reload();
        if (!guildResponse.ok) throw new Error();
        const summary = await guildResponse.json() as GuildSummary;
        if (!active) return;
        const current = summary.current;
        if (!current) {
          setSettings(undefined);
          setGuildName("");
          setGuildState("none");
          return;
        }
        const matched = summary.owned.find(guild => guild.id === current.id);
        setGuildName(matched ? `${matched.name} (${current.id})` : current.id);
        if (current.state !== "ACTIVE") {
          setSettings(undefined);
          setGuildState("leaving");
          return;
        }
        const settingsResponse = await fetch(`/dashboard/api/guilds/${encodeURIComponent(current.id)}/settings/tickets`);
        if (!active) return;
        if (settingsResponse.status === 401) return location.reload();
        if (!settingsResponse.ok) {
          const body = await readError(settingsResponse);
          setSettings(undefined);
          setLoadErrorCode(body.code ?? "");
          setLoadError(errorMessage(settingsResponse.status, body, "Ticket settings could not be loaded. Try again."));
          setGuildState("error");
          return;
        }
        const loaded = await settingsResponse.json() as TicketSettings;
        if (!active) return;
        applyLoaded(loaded);
        setGuildState("active");
      } catch {
        if (!active) return;
        setSettings(undefined);
        setLoadErrorCode("");
        setLoadError("Ticket settings could not be loaded. Try again.");
        setGuildState("error");
      }
    }
    void load();
    return () => { active = false; };
  }, [revision]);

  useEffect(() => () => onBusyChange?.(false), [onBusyChange]);

  async function submitConfig(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings) return;
    const parsedMax = Number(maxOpenTickets);
    const parsedHours = Number(autoCloseHours);
    if (!Number.isInteger(parsedMax) || parsedMax < 1 || parsedMax > 25) {
      setSaveError("Maximum active tickets per user must be between 1 and 25.");
      return;
    }
    if (!Number.isInteger(parsedHours) || parsedHours < 1 || parsedHours > 720) {
      setSaveError("First-reply deadline must be between 1 and 720 hours.");
      return;
    }
    if (panelDescription.trim().length > 1500) {
      setSaveError("Panel description must be at most 1500 characters.");
      return;
    }
    if (introMessage.trim().length > 1500) {
      setSaveError("Introduction message must be at most 1500 characters.");
      return;
    }

    setSaving(true);
    onBusyChange?.(true);
    setSaveError("");
    setSaved("");
    try {
      const isSetup = !settings.configured;
      const endpoint = isSetup
        ? `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/tickets/setup`
        : `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/tickets`;
      const response = await fetch(endpoint, {
        method: isSetup ? "POST" : "PUT",
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-TOKEN": csrf,
        },
        body: JSON.stringify({
          enrollment: settings.enrollment,
          version: settings.configuration?.version ?? null,
          categoryId: categoryId === "" ? null : categoryId,
          supportRoleId: supportRoleId === "" ? null : supportRoleId,
          logChannelId: logChannelId === "" ? null : logChannelId,
          maxOpenTicketsPerUser: parsedMax,
          autoCloseAfterHours: parsedHours,
          introMessage: nullableText(introMessage),
          panelTitle: nullableText(panelTitle),
          panelDescription: nullableText(panelDescription),
        }),
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setSaveError(errorMessage(response.status, body, "Ticket settings could not be saved. Try again."));
        return;
      }
      const updated = await response.json() as TicketSettings;
      applyLoaded(updated);
      setSaved(isSetup ? "Ticket system configured." : "Ticket settings saved.");
    } catch {
      setSaveError("Ticket settings could not be saved. Try again.");
    } finally {
      setSaving(false);
      onBusyChange?.(false);
    }
  }

  async function submitPanel(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings || !panelChannelId) return;
    setPostingPanel(true);
    onBusyChange?.(true);
    setPanelError("");
    setPanelStatus("");
    try {
      const response = await fetch(`/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/tickets/panel`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-TOKEN": csrf,
        },
        body: JSON.stringify({
          enrollment: settings.enrollment,
          channelId: panelChannelId,
        }),
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setPanelError(errorMessage(response.status, body, "The ticket panel could not be posted. Try again."));
        return;
      }
      const posted = await response.json() as { channelId: string; messageId: string };
      const channelName = settings.textChannels.find(c => c.id === posted.channelId)?.name ?? posted.channelId;
      setPanelStatus(`Ticket panel posted to #${channelName}.`);
    } catch {
      setPanelError("The ticket panel could not be posted. Try again.");
    } finally {
      setPostingPanel(false);
      onBusyChange?.(false);
    }
  }

  if (guildState === "loading") {
    return <Panel title="Ticket configuration"><p role="status">Loading ticket settings…</p></Panel>;
  }

  if (guildState === "none") {
    return <Panel title="Ticket configuration" description="Enroll a Discord guild before configuring support tickets.">
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "leaving") {
    return <Panel title="Ticket configuration" description={`Managed guild: ${guildName}`}>
      <p role="status">Your managed guild is currently being detached. Return to Guild to finish or enroll another guild.</p>
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "error" || !settings) {
    const showManageGuild = loadErrorCode === "bot_absent"
      || loadErrorCode === "guild_not_enrolled"
      || loadErrorCode === "guild_not_active";
    return <Panel title="Ticket configuration" description={guildName ? `Managed guild: ${guildName}` : undefined}>
      <p role="alert" className="form-error">{loadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => setRevision(value => value + 1)}>Try again</button>
        {showManageGuild && <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>}
      </div>
    </Panel>;
  }

  const busy = saving || postingPanel;
  const config = settings.configuration;
  const hasChanges = !settings.configured || !config || (
    categoryId !== config.categoryId
    || supportRoleId !== config.supportRoleId
    || logChannelId !== config.logChannelId
    || maxOpenTickets !== String(config.maxOpenTicketsPerUser)
    || autoCloseHours !== String(config.autoCloseAfterHours)
    || nullableText(introMessage) !== config.introMessage
    || nullableText(panelTitle) !== config.panelTitle
    || nullableText(panelDescription) !== config.panelDescription
  );

  return <>
    <Panel title="Ticket configuration"
      description={settings.configured
        ? `Manage support ticket resources, limits, and messages for ${guildName}.`
        : `Set up support tickets for ${guildName}. Choose existing Discord resources or let the bot create defaults.`}>
      {settings.configured && config && <>
        {settings.categoryMissing && (
          <p role="alert" className="form-error">
            Stored ticket category ({config.categoryId}) no longer exists in Discord. Choose a replacement category.
          </p>
        )}
        {settings.supportRoleMissing && (
          <p role="alert" className="form-error">
            Stored support role ({config.supportRoleId}) no longer exists in Discord. Choose a replacement role.
          </p>
        )}
        {settings.logChannelMissing && (
          <p role="alert" className="form-error">
            Stored log channel ({config.logChannelId}) no longer exists in Discord. Choose a replacement text channel.
          </p>
        )}
      </>}
      <form onSubmit={submitConfig}>
        <div className="field-grid">
          <label className="field" htmlFor="ticketCategoryId">
            <span>Ticket category</span>
            <select id="ticketCategoryId" name="categoryId" value={categoryId} disabled={busy}
              onChange={event => { setCategoryId(event.currentTarget.value); setSaved(""); setSaveError(""); }}>
              {!settings.configured && <option value="">Create default (Tickets)</option>}
              {settings.categoryMissing && config && (
                <option value={config.categoryId} disabled>Unavailable category ({config.categoryId})</option>
              )}
              {settings.categories.map(item => (
                <option key={item.id} value={item.id}>{item.name}</option>
              ))}
            </select>
          </label>

          <label className="field" htmlFor="ticketSupportRoleId">
            <span>Support role</span>
            <select id="ticketSupportRoleId" name="supportRoleId" value={supportRoleId} disabled={busy}
              onChange={event => { setSupportRoleId(event.currentTarget.value); setSaved(""); setSaveError(""); }}>
              {!settings.configured && <option value="">Create default (Ticket Support)</option>}
              {settings.supportRoleMissing && config && (
                <option value={config.supportRoleId} disabled>Unavailable role ({config.supportRoleId})</option>
              )}
              {settings.roles.map(item => (
                <option key={item.id} value={item.id}>{item.name}</option>
              ))}
            </select>
          </label>

          <label className="field" htmlFor="ticketLogChannelId">
            <span>Log channel</span>
            <select id="ticketLogChannelId" name="logChannelId" value={logChannelId} disabled={busy}
              onChange={event => { setLogChannelId(event.currentTarget.value); setSaved(""); setSaveError(""); }}>
              {!settings.configured && <option value="">Create default (ticket-log)</option>}
              {settings.logChannelMissing && config && (
                <option value={config.logChannelId} disabled>Unavailable channel ({config.logChannelId})</option>
              )}
              {settings.textChannels.map(item => (
                <option key={item.id} value={item.id}>#{item.name}</option>
              ))}
            </select>
          </label>

          <label className="field" htmlFor="ticketMaxOpen">
            <span>Max active tickets per user (1-25)</span>
            <input id="ticketMaxOpen" name="maxOpenTicketsPerUser" type="number" min={1} max={25} required
              value={maxOpenTickets} disabled={busy}
              onChange={event => { setMaxOpenTickets(event.currentTarget.value); setSaved(""); setSaveError(""); }} />
          </label>

          <label className="field" htmlFor="ticketAutoCloseHours">
            <span>First-reply deadline in hours (1-720)</span>
            <input id="ticketAutoCloseHours" name="autoCloseAfterHours" type="number" min={1} max={720} required
              value={autoCloseHours} disabled={busy}
              onChange={event => { setAutoCloseHours(event.currentTarget.value); setSaved(""); setSaveError(""); }} />
          </label>

          <label className="field" htmlFor="ticketPanelTitle">
            <span>Panel title (optional)</span>
            <input id="ticketPanelTitle" name="panelTitle" type="text" maxLength={256}
              placeholder="Open a ticket!" value={panelTitle} disabled={busy}
              onChange={event => { setPanelTitle(event.currentTarget.value); setSaved(""); setSaveError(""); }} />
          </label>
        </div>

        <DiscordComposer
          label="Panel description (optional)"
          maxLength={1500}
          placeholder="Click the button to open a new ticket."
          value={panelDescription}
          disabled={busy}
          emojis={settings.emojis ?? []}
          roles={mentionRoles}
          onChange={value => { setPanelDescription(value); setSaved(""); setSaveError(""); }}
        />

        <DiscordComposer
          label="Introduction message (optional)"
          maxLength={1500}
          placeholder="Leave blank to use the default support introduction. The first-reply deadline note is always appended."
          value={introMessage}
          disabled={busy}
          emojis={settings.emojis ?? []}
          roles={mentionRoles}
          onChange={value => { setIntroMessage(value); setSaved(""); setSaveError(""); }}
        />
        <small className="muted">Type <code>:emoji:</code> or <code>@role</code> for suggestions.</small>

        {saveError && <p role="alert" className="form-error">{saveError}</p>}
        <div className="form-actions">
          <button className="primary" type="submit" disabled={busy || !hasChanges}>
            {saving ? (settings.configured ? "Saving…" : "Setting up…") : (settings.configured ? "Save" : "Set up tickets")}
          </button>
          <button className="secondary" type="button" disabled={busy}
            onClick={() => setRevision(value => value + 1)}>Refresh resources</button>
          {saved && <span role="status" className="saved">{saved}</span>}
        </div>
      </form>
    </Panel>

    {settings.configured && (
      <Panel title="Ticket panel"
        description="Post the Create Ticket button message to a text channel in this guild using your saved panel title and description.">
        <form onSubmit={submitPanel}>
          <label className="field" htmlFor="ticketPanelChannelId">
            <span>Target text channel</span>
            <select id="ticketPanelChannelId" name="panelChannelId" value={panelChannelId} disabled={busy}
              onChange={event => { setPanelChannelId(event.currentTarget.value); setPanelStatus(""); setPanelError(""); }}>
              {settings.textChannels.length === 0 && <option value="">No text channels available</option>}
              {settings.textChannels.map(item => (
                <option key={item.id} value={item.id}>#{item.name}</option>
              ))}
            </select>
          </label>
          {hasChanges && (
            <p className="muted">Save your configuration changes first if you edited the panel title or description.</p>
          )}
          {panelError && <p role="alert" className="form-error">{panelError}</p>}
          <div className="form-actions">
            <button className="primary" type="submit" disabled={busy || !panelChannelId}>
              {postingPanel ? "Posting…" : "Post panel"}
            </button>
            {panelStatus && <span role="status" className="saved">{panelStatus}</span>}
          </div>
        </form>
      </Panel>
    )}
  </>;
}
