import { useEffect, useMemo, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";
import { DiscordComposer, DiscordContent } from "./discordComposer";
import type { GuildEmoji } from "./emojiCatalog";

type ChannelItem = { id: string; name: string; announcement: boolean };
type RoleItem = { id: string; name: string; everyone: boolean };
type FollowItem = {
  twitchUserId: string;
  login: string;
  channelId: string;
  channelMissing: boolean;
  message: string;
  roleId: string | null;
  roleMissing: boolean;
  version: number;
  syncStatus: "ACTIVE" | "PENDING" | "FAILED" | "DISABLED";
  syncError: string | null;
};
type NotificationSettings = {
  guildId: string;
  enrollment: string;
  twitchEnabled: boolean;
  follows: FollowItem[];
  channels: ChannelItem[];
  roles: RoleItem[];
  emojis: GuildEmoji[];
};
type GuildSummary = {
  owned: { id: string; name: string }[];
  current: { id: string; enrollment: string; state: string } | null;
};
type ErrorBody = { code?: string; message?: string };

const MAX_FOLLOWS = 25;
const MAX_MESSAGE_LENGTH = 1000;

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
      return "Bot is not installed in this guild. Invite it again from Guild to manage Twitch notifications.";
    case "not_guild_owner":
      return "Only the current Discord guild owner can manage Twitch notifications from the dashboard.";
    case "guild_not_enrolled":
    case "guild_not_active":
      return "No active enrolled guild is available. Review your guild enrollment first.";
    case "stale_enrollment":
      return "Guild enrollment changed. Reload Twitch notifications before saving again.";
    case "stale_settings":
      return "Followed channel settings changed since you loaded them. Refresh and try again.";
    case "already_followed":
      return body.message || "That Twitch channel is already followed in this guild.";
    case "not_followed":
      return body.message || "That Twitch channel is no longer followed in this guild.";
    case "follow_limit_reached":
      return `A guild can follow at most ${MAX_FOLLOWS} Twitch channels.`;
    case "twitch_user_not_found":
      return body.message || "Twitch channel was not found.";
    case "twitch_disabled":
      return "Twitch integration is currently disabled by the installation administrator.";
    case "twitch_unavailable":
      return body.message || "Twitch is temporarily unavailable. Try again.";
    case "invalid_twitch_username":
      return "Enter a valid Twitch username (1 to 25 letters, digits, or underscores).";
    case "invalid_channel":
      return "Choose an existing text or announcement channel in this guild.";
    case "invalid_role":
      return "Choose an existing guild role or @everyone.";
    case "invalid_message":
      return `Enter an announcement message up to ${MAX_MESSAGE_LENGTH} characters.`;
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

function syncBadge(status: FollowItem["syncStatus"]): { label: string; className: string } {
  switch (status) {
    case "ACTIVE":
      return { label: "Active", className: "connected" };
    case "PENDING":
      return { label: "Syncing", className: "configured" };
    case "FAILED":
      return { label: "Sync failed", className: "unavailable" };
    case "DISABLED":
      return { label: "Twitch disabled", className: "disabled" };
  }
}

function formatChannelLabel(channel: ChannelItem): string {
  return channel.announcement ? `#${channel.name} (announcement)` : `#${channel.name}`;
}

export function TwitchNotificationsPanel({ csrf, onManageGuild, onBusyChange }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const [guildName, setGuildName] = useState("");
  const [guildState, setGuildState] = useState<"loading" | "none" | "leaving" | "active" | "error">("loading");
  const [settings, setSettings] = useState<NotificationSettings>();
  const [loadError, setLoadError] = useState("");
  const [loadErrorCode, setLoadErrorCode] = useState("");
  const [revision, setRevision] = useState(0);

  const [username, setUsername] = useState("");
  const [channelId, setChannelId] = useState("");
  const [roleId, setRoleId] = useState("");
  const [message, setMessage] = useState("");

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editChannelId, setEditChannelId] = useState("");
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
        const response = await fetch(
          `/dashboard/api/guilds/${encodeURIComponent(current.id)}/settings/twitch/notifications`
        );
        if (!active) return;
        if (response.status === 401) return location.reload();
        if (!response.ok) {
          const body = await readError(response);
          setSettings(undefined);
          setLoadErrorCode(body.code ?? "");
          setLoadError(errorMessage(response.status, body, "Twitch notification settings could not be loaded. Try again."));
          setGuildState("error");
          return;
        }
        const loaded = await response.json() as NotificationSettings;
        if (!active) return;
        setSettings(loaded);
        setChannelId(prev => (prev && loaded.channels.some(c => c.id === prev)) ? prev : (loaded.channels[0]?.id ?? ""));
        setGuildState("active");
      } catch {
        if (!active) return;
        setSettings(undefined);
        setLoadErrorCode("");
        setLoadError("Twitch notification settings could not be loaded. Try again.");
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
    const trimmedUser = username.trim();
    const trimmedMessage = message.trim();
    if (!trimmedUser) {
      setActionError("Enter a Twitch username.");
      return;
    }
    if (!channelId) {
      setActionError("Choose a destination Discord channel.");
      return;
    }
    if (trimmedMessage.length > MAX_MESSAGE_LENGTH) {
      setActionError(`Enter an announcement message up to ${MAX_MESSAGE_LENGTH} characters.`);
      return;
    }

    await runAction(async () => {
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/twitch/notifications`,
        {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-TOKEN": csrf,
          },
          body: JSON.stringify({
            enrollment: settings.enrollment,
            username: trimmedUser,
            channelId,
            message: trimmedMessage,
            roleId: roleId === "" ? null : roleId,
          }),
        }
      );
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not add followed Twitch channel. Try again."));
        return;
      }
      const updated = await response.json() as NotificationSettings;
      setSettings(updated);
      setUsername("");
      setMessage("");
      setRoleId("");
      setNotice(`Now following ${trimmedUser}.`);
    }, "Could not add followed Twitch channel. Try again.");
  }

  function startEdit(follow: FollowItem) {
    setActionError("");
    setNotice("");
    setConfirmRemoveId(null);
    setEditingId(follow.twitchUserId);
    setEditChannelId(follow.channelId);
    setEditRoleId(follow.roleId ?? "");
    setEditMessage(follow.message);
  }

  async function saveEdit(event: FormEvent<HTMLFormElement>, follow: FollowItem) {
    event.preventDefault();
    if (!settings) return;
    const trimmedMessage = editMessage.trim();
    if (!editChannelId) {
      setActionError("Choose a destination Discord channel.");
      return;
    }
    if (trimmedMessage.length > MAX_MESSAGE_LENGTH) {
      setActionError(`Enter an announcement message up to ${MAX_MESSAGE_LENGTH} characters.`);
      return;
    }

    await runAction(async () => {
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/twitch/notifications/${encodeURIComponent(follow.twitchUserId)}`,
        {
          method: "PUT",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-TOKEN": csrf,
          },
          body: JSON.stringify({
            enrollment: settings.enrollment,
            version: follow.version,
            channelId: editChannelId,
            message: trimmedMessage,
            roleId: editRoleId === "" ? null : editRoleId,
          }),
        }
      );
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not update followed Twitch channel. Try again."));
        return;
      }
      const updated = await response.json() as NotificationSettings;
      setSettings(updated);
      setEditingId(null);
      setNotice(`Updated notifications for ${follow.login}.`);
    }, "Could not update followed Twitch channel. Try again.");
  }

  async function removeFollow(follow: FollowItem) {
    if (!settings) return;
    await runAction(async () => {
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/twitch/notifications/${encodeURIComponent(follow.twitchUserId)}?enrollment=${encodeURIComponent(settings.enrollment)}`,
        {
          method: "DELETE",
          headers: { "X-CSRF-TOKEN": csrf },
        }
      );
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not remove followed Twitch channel. Try again."));
        return;
      }
      const updated = await response.json() as NotificationSettings;
      setSettings(updated);
      setConfirmRemoveId(null);
      if (editingId === follow.twitchUserId) setEditingId(null);
      setNotice(`Removed ${follow.login} from followed channels.`);
    }, "Could not remove followed Twitch channel. Try again.");
  }

  if (guildState === "loading") {
    return <Panel title="Twitch notification sources">
      <p role="status">Loading followed Twitch channels…</p>
    </Panel>;
  }

  if (guildState === "none") {
    return <Panel title="Twitch notification sources"
      description="Enroll a Discord guild to follow Twitch channels for live and offline announcements. No primary streamer link is required.">
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "leaving") {
    return <Panel title="Twitch notification sources" description={`Managed guild: ${guildName}`}>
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
    return <Panel title="Twitch notification sources" description={guildName ? `Managed guild: ${guildName}` : undefined}>
      <p role="alert" className="form-error">{loadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => setRevision(v => v + 1)}>Try again</button>
        {showManageGuild && <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>}
      </div>
    </Panel>;
  }

  const channelById = new Map(settings.channels.map(c => [c.id, c]));
  const roleById = new Map(settings.roles.map(r => [r.id, r]));
  const atLimit = settings.follows.length >= MAX_FOLLOWS;

  return <Panel title="Twitch notification sources"
    description={`Follow Twitch channels for live and offline announcements in ${guildName}. Works independently of your primary Twitch streamer and chat account.`}>
    {!settings.twitchEnabled && (
      <p className="muted" role="status">
        Twitch integration is currently disabled by the installation administrator. Existing follows can still be edited or removed.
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
      <p className="muted">No Twitch channels are currently followed in this guild.</p>
    ) : (
      <div className="guild-list">
        {settings.follows.map(follow => {
          const badge = syncBadge(follow.syncStatus);
          const channel = channelById.get(follow.channelId);
          const role = follow.roleId ? roleById.get(follow.roleId) : undefined;
          const isEditing = editingId === follow.twitchUserId;
          const isConfirmingRemove = confirmRemoveId === follow.twitchUserId;

          return <div key={follow.twitchUserId} className="guild-block">
            <div className="guild-row">
              <div>
                <strong>{follow.login}</strong>
                <small>
                  Twitch ID {follow.twitchUserId} ·{" "}
                  {follow.channelMissing
                    ? `Unavailable channel (${follow.channelId})`
                    : channel ? formatChannelLabel(channel) : `#${follow.channelId}`}
                  {" · "}
                  {follow.roleId === null
                    ? "No role ping"
                    : follow.roleMissing
                      ? `Unavailable role (${follow.roleId})`
                      : role ? (role.everyone ? "@everyone" : `@${role.name}`) : follow.roleId}
                </small>
              </div>
              <span className={`status ${badge.className}`}>{badge.label}</span>
            </div>

            {follow.channelMissing && (
              <p role="alert" className="form-error">
                Target Discord channel ({follow.channelId}) no longer exists. Edit this follow to select a new channel.
              </p>
            )}
            {follow.roleMissing && follow.roleId && (
              <p role="alert" className="form-error">
                Configured ping role ({follow.roleId}) no longer exists. Edit this follow to update or clear it.
              </p>
            )}
            {follow.syncError && follow.syncStatus === "FAILED" && (
              <p role="alert" className="form-error">{follow.syncError}</p>
            )}

            {isEditing ? (
              <form onSubmit={event => void saveEdit(event, follow)}>
                <label className="field" htmlFor={`edit-channel-${follow.twitchUserId}`}>
                  <span>Destination channel</span>
                  <select id={`edit-channel-${follow.twitchUserId}`} value={editChannelId} disabled={busy}
                    onChange={event => setEditChannelId(event.currentTarget.value)}>
                    {follow.channelMissing && (
                      <option value={follow.channelId} disabled>
                        Unavailable channel ({follow.channelId})
                      </option>
                    )}
                    {settings.channels.map(c => (
                      <option key={c.id} value={c.id}>{formatChannelLabel(c)}</option>
                    ))}
                  </select>
                </label>

                <label className="field" htmlFor={`edit-role-${follow.twitchUserId}`}>
                  <span>Optional ping role</span>
                  <select id={`edit-role-${follow.twitchUserId}`} value={editRoleId} disabled={busy}
                    onChange={event => setEditRoleId(event.currentTarget.value)}>
                    <option value="">No role ping</option>
                    {follow.roleMissing && follow.roleId && (
                      <option value={follow.roleId} disabled>
                        Unavailable role ({follow.roleId})
                      </option>
                    )}
                    {settings.roles.map(r => (
                      <option key={r.id} value={r.id}>{r.everyone ? "@everyone" : `@${r.name}`}</option>
                    ))}
                  </select>
                </label>

                <DiscordComposer
                  key={`edit-${follow.twitchUserId}`}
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
              {follow.message && (
                <p className="discord-message-text muted">
                  <DiscordContent value={follow.message} roles={mentionRoles} />
                </p>
              )}
              <div className="form-actions">
                <button className="secondary" type="button" disabled={busy}
                  onClick={() => startEdit(follow)}>
                  Edit
                </button>
                {!isConfirmingRemove ? (
                  <button className="secondary" type="button" disabled={busy}
                    onClick={() => setConfirmRemoveId(follow.twitchUserId)}>
                    Remove
                  </button>
                ) : <>
                  <button className="primary" type="button" disabled={busy}
                    onClick={() => void removeFollow(follow)}>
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
    <h3>Add followed Twitch channel</h3>
    {atLimit ? (
      <p className="muted">This guild has reached the maximum of {MAX_FOLLOWS} followed Twitch channels.</p>
    ) : (
      <form onSubmit={event => void addFollow(event)}>
        <label className="field" htmlFor="twitch-follow-username">
          <span>Twitch username <span className="field-required" aria-hidden="true">(required)</span></span>
          <input id="twitch-follow-username" name="username" type="text" maxLength={25} required
            placeholder="e.g. twitchchannel" disabled={busy || !settings.twitchEnabled}
            value={username} onChange={event => setUsername(event.currentTarget.value)} />
        </label>

        <div className="field-grid">
          <label className="field" htmlFor="twitch-follow-channel">
            <span>Destination channel <span className="field-required" aria-hidden="true">(required)</span></span>
            <select id="twitch-follow-channel" name="channelId" required
              disabled={busy || !settings.twitchEnabled || settings.channels.length === 0}
              value={channelId} onChange={event => setChannelId(event.currentTarget.value)}>
              {settings.channels.length === 0 && <option value="">No text or announcement channels found</option>}
              {settings.channels.map(c => (
                <option key={c.id} value={c.id}>{formatChannelLabel(c)}</option>
              ))}
            </select>
          </label>

          <label className="field" htmlFor="twitch-follow-role">
            <span>Optional ping role</span>
            <select id="twitch-follow-role" name="roleId" disabled={busy || !settings.twitchEnabled}
              value={roleId} onChange={event => setRoleId(event.currentTarget.value)}>
              <option value="">No role ping</option>
              {settings.roles.map(r => (
                <option key={r.id} value={r.id}>{r.everyone ? "@everyone" : `@${r.name}`}</option>
              ))}
            </select>
          </label>
        </div>

        <DiscordComposer
          label="Optional announcement message"
          maxLength={MAX_MESSAGE_LENGTH}
          placeholder="Streamer is live now! Come watch!"
          disabled={busy || !settings.twitchEnabled}
          value={message}
          onChange={setMessage}
          emojis={settings.emojis ?? []}
          roles={mentionRoles}
        />
        <small className="muted">Type <code>:emoji:</code> or <code>@role</code> for suggestions.</small>

        <div className="form-actions">
          <button className="primary" type="submit"
            disabled={busy || !settings.twitchEnabled || settings.channels.length === 0}>
            {busy ? "Adding…" : "Add followed channel"}
          </button>
        </div>
      </form>
    )}
  </Panel>;
}
