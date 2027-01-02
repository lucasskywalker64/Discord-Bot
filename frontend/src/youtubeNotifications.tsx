import { useEffect, useMemo, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";
import { DiscordComposer, DiscordContent } from "./discordComposer";
import type { GuildEmoji } from "./emojiCatalog";

type ChannelItem = { id: string; name: string; announcement: boolean };
type RoleItem = { id: string; name: string; everyone: boolean };
type Source = {
  channelId: string;
  name: string;
  destinationId: string;
  message: string;
  roleId: string | null;
  version: number;
  status: "ACTIVE" | "PENDING" | "FAILED" | "DISABLED";
  problem: string | null;
  uncertainDelivery: boolean;
};
type Settings = {
  guildId: string;
  enrollment: string;
  configured: boolean;
  follows: Source[];
  channels: ChannelItem[];
  roles: RoleItem[];
  emojis?: GuildEmoji[];
};
type GuildSummary = {
  owned: { id: string; name: string }[];
  current: { id: string; enrollment: string; state: string } | null;
};
type ErrorBody = { code?: string; message?: string };

const MAX_MESSAGE_LENGTH = 1900;

function settingsUrl(guild: string) {
  return `/dashboard/api/guilds/${encodeURIComponent(guild)}/settings/youtube/notifications`;
}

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
      return "Bot is not installed in this guild. Invite it again from Guild to manage YouTube notifications.";
    case "not_owner":
      return "Only the current Discord guild owner can manage YouTube notifications from the dashboard.";
    case "guild_not_enrolled":
      return "No active enrolled guild is available. Review your guild enrollment first.";
    case "enrollment_changed":
      return "Guild enrollment changed. Reload YouTube notifications before saving again.";
    case "stale_source":
      return "Followed channel settings changed since you loaded them. Refresh and try again.";
    case "already_followed":
      return body.message || "That YouTube channel is already followed in this guild.";
    case "unknown_source":
      return body.message || "That YouTube channel is no longer followed in this guild.";
    case "unknown_youtube_channel":
      return body.message || "YouTube channel was not found.";
    case "youtube_unconfigured":
      return "YouTube integration is currently disabled by the installation administrator.";
    case "youtube_unavailable":
      return body.message || "YouTube is temporarily unavailable. Try again.";
    case "invalid_source":
      return "Enter a YouTube @handle, username, or channel ID.";
    case "invalid_destination":
      return "Choose an existing text channel, announcement channel, or public thread in this guild.";
    case "invalid_role":
      return "Choose an existing guild role or @everyone.";
    case "invalid_message":
      return body.message || `Enter an announcement message up to ${MAX_MESSAGE_LENGTH} characters.`;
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

function syncBadge(status: Source["status"]): { label: string; className: string } {
  switch (status) {
    case "ACTIVE":
      return { label: "Active", className: "connected" };
    case "PENDING":
      return { label: "Setting up", className: "configured" };
    case "FAILED":
      return { label: "Paused", className: "unavailable" };
    case "DISABLED":
      return { label: "YouTube disabled", className: "disabled" };
  }
}

function formatChannelLabel(channel: ChannelItem): string {
  return channel.announcement ? `#${channel.name} (announcement)` : `#${channel.name}`;
}

function formatRoleLabel(role: RoleItem): string {
  return role.everyone ? "@everyone" : `@${role.name}`;
}

export function YouTubeNotificationsPanel({ csrf, onManageGuild, onBusyChange }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const [guildName, setGuildName] = useState("");
  const [guildState, setGuildState] = useState<"loading" | "none" | "leaving" | "active" | "error">("loading");
  const [settings, setSettings] = useState<Settings>();
  const [loadError, setLoadError] = useState("");
  const [loadErrorCode, setLoadErrorCode] = useState("");
  const [revision, setRevision] = useState(0);

  const [sourceInput, setSourceInput] = useState("");
  const [destinationId, setDestinationId] = useState("");
  const [roleId, setRoleId] = useState("");
  const [message, setMessage] = useState("");

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editDestinationId, setEditDestinationId] = useState("");
  const [editRoleId, setEditRoleId] = useState("");
  const [editMessage, setEditMessage] = useState("");
  const [confirmRemoveId, setConfirmRemoveId] = useState<string | null>(null);

  const [busy, setBusy] = useState(false);
  const [actionError, setActionError] = useState("");
  const [notice, setNotice] = useState("");
  const mentionRoles = useMemo(
    () => Object.fromEntries(settings?.roles.filter(role => !role.everyone).map(role => [role.id, role.name]) ?? []),
    [settings?.roles],
  );

  function applySettings(loaded: Settings) {
    setSettings(loaded);
    setDestinationId(prev => (prev && loaded.channels.some(c => c.id === prev)) ? prev : (loaded.channels[0]?.id ?? ""));
    setRoleId(prev => (prev && loaded.roles.some(r => r.id === prev)) ? prev : "");
  }

  useEffect(() => () => onBusyChange?.(false), [onBusyChange]);

  useEffect(() => {
    let active = true;
    async function load() {
      setGuildState("loading");
      setLoadError("");
      setLoadErrorCode("");
      setActionError("");
      setEditingId(null);
      setConfirmRemoveId(null);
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
        const response = await fetch(settingsUrl(current.id));
        if (!active) return;
        if (response.status === 401) return location.reload();
        if (!response.ok) {
          const body = await readError(response);
          setSettings(undefined);
          setLoadErrorCode(body.code ?? "");
          setLoadError(errorMessage(response.status, body, "YouTube notification settings could not be loaded. Try again."));
          setGuildState("error");
          return;
        }
        const loaded = await response.json() as Settings;
        if (!active) return;
        applySettings(loaded);
        setGuildState("active");
      } catch {
        if (!active) return;
        setSettings(undefined);
        setLoadErrorCode("");
        setLoadError("YouTube notification settings could not be loaded. Try again.");
        setGuildState("error");
      }
    }
    void load();
    return () => { active = false; };
  }, [revision]);

  async function runAction(action: () => Promise<void>, fallbackError: string) {
    setBusy(true);
    onBusyChange?.(true);
    setActionError("");
    setNotice("");
    try {
      await action();
    } catch {
      setActionError(fallbackError);
    } finally {
      setBusy(false);
      onBusyChange?.(false);
    }
  }

  async function addFollow(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings) return;
    const trimmedSource = sourceInput.trim();
    const trimmedMessage = message.trim();
    if (!trimmedSource) {
      setActionError("Enter a YouTube @handle, username, or channel ID.");
      return;
    }
    if (!destinationId) {
      setActionError("Choose a destination Discord channel.");
      return;
    }
    if (trimmedMessage.length > MAX_MESSAGE_LENGTH) {
      setActionError(`Enter an announcement message up to ${MAX_MESSAGE_LENGTH} characters.`);
      return;
    }

    await runAction(async () => {
      const response = await fetch(settingsUrl(settings.guildId), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-TOKEN": csrf,
        },
        body: JSON.stringify({
          enrollment: settings.enrollment,
          source: trimmedSource,
          destinationId,
          message: trimmedMessage,
          roleId: roleId === "" ? null : roleId,
        }),
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not add followed YouTube channel. Try again."));
        return;
      }
      const updated = await response.json() as Settings;
      const previousIds = new Set(settings.follows.map(follow => follow.channelId));
      const added = updated.follows.find(follow => !previousIds.has(follow.channelId));
      applySettings(updated);
      setSourceInput("");
      setMessage("");
      setRoleId("");
      setNotice(`Now following ${added?.name ?? trimmedSource}.`);
    }, "Could not add followed YouTube channel. Try again.");
  }

  function startEdit(source: Source) {
    setActionError("");
    setNotice("");
    setConfirmRemoveId(null);
    setEditingId(source.channelId);
    setEditDestinationId(source.destinationId);
    setEditRoleId(source.roleId ?? "");
    setEditMessage(source.message);
  }

  async function saveEdit(event: FormEvent<HTMLFormElement>, source: Source) {
    event.preventDefault();
    if (!settings) return;
    const trimmedMessage = editMessage.trim();
    if (!editDestinationId) {
      setActionError("Choose a destination Discord channel.");
      return;
    }
    if (trimmedMessage.length > MAX_MESSAGE_LENGTH) {
      setActionError(`Enter an announcement message up to ${MAX_MESSAGE_LENGTH} characters.`);
      return;
    }

    await runAction(async () => {
      const response = await fetch(
        `${settingsUrl(settings.guildId)}/${encodeURIComponent(source.channelId)}`,
        {
          method: "PUT",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-TOKEN": csrf,
          },
          body: JSON.stringify({
            enrollment: settings.enrollment,
            version: source.version,
            destinationId: editDestinationId,
            message: trimmedMessage,
            roleId: editRoleId === "" ? null : editRoleId,
            clearRole: editRoleId === "",
          }),
        }
      );
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not update followed YouTube channel. Try again."));
        return;
      }
      const updated = await response.json() as Settings;
      applySettings(updated);
      setEditingId(null);
      setNotice(`Updated notifications for ${source.name}.`);
    }, "Could not update followed YouTube channel. Try again.");
  }

  async function removeFollow(source: Source) {
    if (!settings) return;
    await runAction(async () => {
      const response = await fetch(
        `${settingsUrl(settings.guildId)}/${encodeURIComponent(source.channelId)}?enrollment=${encodeURIComponent(settings.enrollment)}`,
        {
          method: "DELETE",
          headers: { "X-CSRF-TOKEN": csrf },
        }
      );
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not remove followed YouTube channel. Try again."));
        return;
      }
      const updated = await response.json() as Settings;
      applySettings(updated);
      setConfirmRemoveId(null);
      if (editingId === source.channelId) setEditingId(null);
      setNotice(`Removed ${source.name}. Announcements for this channel have stopped.`);
    }, "Could not remove followed YouTube channel. Try again.");
  }

  if (guildState === "loading") {
    return <Panel title="YouTube notification sources">
      <p role="status">Loading followed YouTube channels…</p>
    </Panel>;
  }

  if (guildState === "none") {
    return <Panel title="YouTube notification sources"
      description="Enroll a Discord guild to follow YouTube channels for upload and live stream announcements.">
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "leaving") {
    return <Panel title="YouTube notification sources" description={`Managed guild: ${guildName}`}>
      <p role="status">Your managed guild is currently being detached. Return to Guild to finish or enroll another guild.</p>
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "error" || !settings) {
    const showManageGuild = loadErrorCode === "bot_absent" || loadErrorCode === "guild_not_enrolled";
    return <Panel title="YouTube notification sources" description={guildName ? `Managed guild: ${guildName}` : undefined}>
      <p role="alert" className="form-error">{loadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => setRevision(v => v + 1)}>Try again</button>
        {showManageGuild && <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>}
      </div>
    </Panel>;
  }

  const channelById = new Map(settings.channels.map(c => [c.id, c]));
  const roleById = new Map(settings.roles.map(r => [r.id, r]));

  return <Panel title="YouTube notification sources"
    description={`Follow YouTube channels for upload and live stream announcements in ${guildName}.`}>
    {!settings.configured && (
      <p className="muted" role="status">
        YouTube integration is currently disabled by the installation administrator. Existing follows can still be edited or removed.
      </p>
    )}
    {actionError && <p role="alert" className="form-error">{actionError}</p>}
    {notice && <p role="status" className="saved">{notice}</p>}
    <div className="form-actions">
      <button className="secondary" type="button" disabled={busy}
        onClick={() => setRevision(v => v + 1)}>
        Refresh channels
      </button>
    </div>

    {settings.follows.length === 0 ? (
      <p className="muted">No YouTube channels are currently followed in this guild.</p>
    ) : (
      <div className="guild-list">
        {settings.follows.map(source => {
          const badge = syncBadge(source.status);
          const channel = channelById.get(source.destinationId);
          const role = source.roleId ? roleById.get(source.roleId) : undefined;
          const channelMissing = !channel;
          const roleMissing = source.roleId !== null && !role;
          const isEditing = editingId === source.channelId;
          const isConfirmingRemove = confirmRemoveId === source.channelId;

          return <div key={source.channelId} className="guild-block">
            <div className="guild-row">
              <div>
                <strong>{source.name}</strong>
                <small>
                  YouTube ID {source.channelId} ·{" "}
                  {channelMissing
                    ? `Unavailable channel (${source.destinationId})`
                    : formatChannelLabel(channel)}
                  {" · "}
                  {source.roleId === null
                    ? "No role ping"
                    : roleMissing
                      ? `Unavailable role (${source.roleId})`
                      : formatRoleLabel(role!)}
                </small>
              </div>
              <span className={`status ${badge.className}`}>{badge.label}</span>
            </div>

            {channelMissing && (
              <p role="alert" className="form-error">
                Target Discord channel ({source.destinationId}) no longer exists. Edit this follow to select a new channel.
              </p>
            )}
            {roleMissing && source.roleId && (
              <p role="alert" className="form-error">
                Configured ping role ({source.roleId}) no longer exists. Edit this follow to update or clear it.
              </p>
            )}
            {source.problem && (
              <p role="alert" className="form-error">{source.problem}</p>
            )}
            {source.uncertainDelivery && (
              <p role="alert" className="form-error">
                Discord delivery could not be confirmed for one or more announcements.
              </p>
            )}

            {isEditing ? (
              <form onSubmit={event => void saveEdit(event, source)}>
                <label className="field" htmlFor={`youtube-edit-channel-${source.channelId}`}>
                  <span>Destination channel</span>
                  <select id={`youtube-edit-channel-${source.channelId}`} value={editDestinationId} disabled={busy}
                    onChange={event => setEditDestinationId(event.currentTarget.value)}>
                    {channelMissing && (
                      <option value={source.destinationId} disabled>
                        Unavailable channel ({source.destinationId})
                      </option>
                    )}
                    {settings.channels.map(c => (
                      <option key={c.id} value={c.id}>{formatChannelLabel(c)}</option>
                    ))}
                  </select>
                </label>

                <label className="field" htmlFor={`youtube-edit-role-${source.channelId}`}>
                  <span>Optional ping role</span>
                  <select id={`youtube-edit-role-${source.channelId}`} value={editRoleId} disabled={busy}
                    onChange={event => setEditRoleId(event.currentTarget.value)}>
                    <option value="">No role ping</option>
                    {roleMissing && source.roleId && (
                      <option value={source.roleId} disabled>
                        Unavailable role ({source.roleId})
                      </option>
                    )}
                    {settings.roles.map(r => (
                      <option key={r.id} value={r.id}>{formatRoleLabel(r)}</option>
                    ))}
                  </select>
                </label>

                <DiscordComposer
                  key={`youtube-edit-${source.channelId}`}
                  label="Optional announcement message"
                  maxLength={MAX_MESSAGE_LENGTH}
                  disabled={busy}
                  value={editMessage}
                  onChange={setEditMessage}
                  emojis={settings.emojis ?? []}
                  roles={mentionRoles}
                />
                <small className="muted">Type <code>:emoji:</code> or <code>@role</code> for suggestions.</small>

                <div className="form-actions">
                  <button className="primary" type="submit" disabled={busy}>
                    {busy ? "Saving…" : "Save changes"}
                  </button>
                  <button className="secondary" type="button" disabled={busy}
                    onClick={() => setEditingId(null)}>
                    Cancel
                  </button>
                </div>
              </form>
            ) : <>
              {source.message && (
                <p className="discord-message-text muted">
                  <DiscordContent value={source.message.replace(/\\r\\n|\\n/g, "\n")} roles={mentionRoles} />
                </p>
              )}
              <div className="form-actions">
                <button className="secondary" type="button" disabled={busy}
                  aria-label={`Edit ${source.name}`} onClick={() => startEdit(source)}>
                  Edit
                </button>
                {!isConfirmingRemove ? (
                  <button className="secondary" type="button" disabled={busy}
                    aria-label={`Remove ${source.name}`} onClick={() => setConfirmRemoveId(source.channelId)}>
                    Remove
                  </button>
                ) : <>
                  <button className="primary" type="button" disabled={busy}
                    onClick={() => void removeFollow(source)}>
                    Confirm remove
                  </button>
                  <button className="secondary" type="button" disabled={busy}
                    onClick={() => setConfirmRemoveId(null)}>
                    Cancel
                  </button>
                </>}
              </div>
            </>}
          </div>;
        })}
      </div>
    )}

    <hr />
    <h3>Add followed YouTube channel</h3>
    <form onSubmit={event => void addFollow(event)}>
      <label className="field" htmlFor="youtube-follow-source">
        <span>YouTube @handle, username, or channel ID <span className="field-required" aria-hidden="true">(required)</span></span>
        <input id="youtube-follow-source" name="source" type="text" maxLength={100} required
          placeholder="e.g. @channel" disabled={busy || !settings.configured}
          value={sourceInput} onChange={event => setSourceInput(event.currentTarget.value)} />
      </label>

      <div className="field-grid">
        <label className="field" htmlFor="youtube-follow-channel">
          <span>Destination channel <span className="field-required" aria-hidden="true">(required)</span></span>
          <select id="youtube-follow-channel" name="destinationId" required
            disabled={busy || !settings.configured || settings.channels.length === 0}
            value={destinationId} onChange={event => setDestinationId(event.currentTarget.value)}>
            {settings.channels.length === 0 && <option value="">No text, announcement, or thread channels found</option>}
            {settings.channels.map(c => (
              <option key={c.id} value={c.id}>{formatChannelLabel(c)}</option>
            ))}
          </select>
        </label>

        <label className="field" htmlFor="youtube-follow-role">
          <span>Optional ping role</span>
          <select id="youtube-follow-role" name="roleId"
            disabled={busy || !settings.configured}
            value={roleId} onChange={event => setRoleId(event.currentTarget.value)}>
            <option value="">No role ping</option>
            {settings.roles.map(r => (
              <option key={r.id} value={r.id}>{formatRoleLabel(r)}</option>
            ))}
          </select>
        </label>
      </div>

      <DiscordComposer
        label="Optional announcement message"
        maxLength={MAX_MESSAGE_LENGTH}
        placeholder="New video is out! Come watch!"
        disabled={busy || !settings.configured}
        value={message}
        onChange={setMessage}
        emojis={settings.emojis ?? []}
        roles={mentionRoles}
      />
      <small className="muted">Type <code>:emoji:</code> or <code>@role</code> for suggestions.</small>

      <div className="form-actions">
        <button className="primary" type="submit"
          disabled={busy || !settings.configured || settings.channels.length === 0}>
          {busy ? "Adding…" : "Add followed channel"}
        </button>
      </div>
    </form>
  </Panel>;
}
