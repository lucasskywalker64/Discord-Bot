import { useEffect, useMemo, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";
import { emojiImageUrl, formatEmojiTag } from "./discordMessage";
import type { GuildEmoji } from "./discordMessage";

type ChannelItem = { id: string; name: string; kind: "TEXT" | "ANNOUNCEMENT" | "PUBLIC_THREAD" };
type RoleItem = { id: string; name: string };
type MappingItem = {
  roleId: string;
  roleName: string;
  channelId: string;
  channelName: string | null;
  messageId: string;
  emoji: string;
  channelMissing: boolean;
  roleMissing: boolean;
  roleUnassignable: boolean;
};
type ReactionRoleSettings = {
  guildId: string;
  enrollment: string;
  warning: string | null;
  mappings: MappingItem[];
  channels: ChannelItem[];
  roles: RoleItem[];
  emojis: GuildEmoji[];
};
type GuildSummary = {
  owned: { id: string; name: string }[];
  current: { id: string; enrollment: string; state: string } | null;
};
type ErrorBody = { code?: string; message?: string };

const CUSTOM_EMOJI_EXACT = /^<(a?):([A-Za-z0-9_]{1,64}):(\d{1,20})>$/;
const DISCORD_MESSAGE_LINK = /^https:\/\/(?:(?:ptb|canary)\.)?(?:discord\.com|discordapp\.com)\/channels\/(\d{1,20})\/(\d{1,20})\/(\d{1,20})\/?$/;
const RAW_SNOWFLAKE = /^\d{1,20}$/;

const QUICK_UNICODE_EMOJIS = [
  "👍", "❤️", "🎉", "✅", "🔥", "⭐", "🎮", "🔔", "📣", "🛡️", "💬", "🎨",
];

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
      return "Bot is not installed in this guild. Invite it again from Guild to manage reaction roles.";
    case "not_guild_owner":
      return "Only the current Discord guild owner can manage reaction roles from the dashboard.";
    case "guild_not_enrolled":
    case "guild_not_active":
      return "No active enrolled guild is available. Review your guild enrollment first.";
    case "stale_enrollment":
      return "Guild enrollment changed. Reload reaction roles before saving again.";
    case "cross_guild_message_link":
      return "That Discord message link belongs to a different guild.";
    case "message_link_channel_mismatch":
      return "The pasted message link points to a different channel than the selected channel.";
    case "invalid_message_id":
      return "Enter a valid Discord message ID or Discord message link from this guild.";
    case "message_not_found":
      return "The target message was not found in the selected channel.";
    case "invalid_channel":
      return "Choose an existing text channel, announcement channel, or active public thread in this guild.";
    case "invalid_role":
      return body.message || "Choose an assignable role below the bot's highest role.";
    case "invalid_emoji":
      return body.message || "Choose a standard Unicode emoji or a custom emoji from this guild.";
    case "role_already_mapped":
      return "That role is already configured as a reaction role in this guild.";
    case "emoji_already_mapped":
      return "That emoji is already mapped on the target message.";
    case "mapping_limit_reached":
      return body.message || "This guild or message has reached the reaction-role mapping limit.";
    case "mapping_not_found":
      return "That reaction-role mapping has already been removed.";
    case "discord_permission_denied":
      return body.message || "The bot lacks Discord permissions for that channel.";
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

function formatChannelLabel(channel: ChannelItem): string {
  switch (channel.kind) {
    case "ANNOUNCEMENT":
      return `#${channel.name} (announcement)`;
    case "PUBLIC_THREAD":
      return `${channel.name} (public thread)`;
    default:
      return `#${channel.name}`;
  }
}

function EmojiGlyph({ emoji }: { emoji: string }) {
  const match = CUSTOM_EMOJI_EXACT.exec(emoji.trim());
  if (match) {
    const animated = match[1] === "a";
    const name = match[2];
    const id = match[3];
    return (
      <span className="reaction-emoji-badge" title={`:${name}:`}>
        <img
          className="discord-emoji"
          src={emojiImageUrl(id, animated)}
          alt={`:${name}:`}
          loading="lazy"
        />
        <span>:{name}:</span>
      </span>
    );
  }
  return <span className="reaction-emoji-unicode">{emoji}</span>;
}

export function ReactionRolesPanel({ csrf, onManageGuild, onBusyChange }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const [guildName, setGuildName] = useState("");
  const [guildState, setGuildState] = useState<"loading" | "none" | "leaving" | "active" | "error">("loading");
  const [settings, setSettings] = useState<ReactionRoleSettings>();
  const [loadError, setLoadError] = useState("");
  const [loadErrorCode, setLoadErrorCode] = useState("");
  const [revision, setRevision] = useState(0);

  const [channelId, setChannelId] = useState("");
  const [messageInput, setMessageInput] = useState("");
  const [roleId, setRoleId] = useState("");
  const [emoji, setEmoji] = useState("");
  const [emojiPickerOpen, setEmojiPickerOpen] = useState(false);
  const [emojiSearch, setEmojiSearch] = useState("");
  const [confirmRemoveRoleId, setConfirmRemoveRoleId] = useState<string | null>(null);

  const [busy, setBusy] = useState(false);
  const [actionError, setActionError] = useState("");
  const [notice, setNotice] = useState("");
  const [warningNotice, setWarningNotice] = useState("");

  useEffect(() => () => onBusyChange?.(false), [onBusyChange]);

  useEffect(() => {
    let active = true;
    async function load() {
      setGuildState("loading");
      setLoadError("");
      setLoadErrorCode("");
      setActionError("");
      setNotice("");
      setWarningNotice("");
      setConfirmRemoveRoleId(null);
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
          `/dashboard/api/guilds/${encodeURIComponent(current.id)}/settings/reaction-roles`
        );
        if (!active) return;
        if (response.status === 401) return location.reload();
        if (!response.ok) {
          const body = await readError(response);
          setSettings(undefined);
          setLoadErrorCode(body.code ?? "");
          setLoadError(errorMessage(response.status, body, "Reaction roles could not be loaded. Try again."));
          setGuildState("error");
          return;
        }
        const loaded = await response.json() as ReactionRoleSettings;
        if (!active) return;
        setSettings(loaded);
        setChannelId(prev => (prev && loaded.channels.some(c => c.id === prev)) ? prev : (loaded.channels[0]?.id ?? ""));
        const mappedIds = new Set(loaded.mappings.map(m => m.roleId));
        setRoleId(prev => {
          if (prev && loaded.roles.some(r => r.id === prev && !mappedIds.has(r.id))) return prev;
          return loaded.roles.find(r => !mappedIds.has(r.id))?.id ?? "";
        });
        setGuildState("active");
      } catch {
        if (!active) return;
        setSettings(undefined);
        setLoadErrorCode("");
        setLoadError("Reaction roles could not be loaded. Try again.");
        setGuildState("error");
      }
    }
    void load();
    return () => { active = false; };
  }, [revision]);

  const parsedLink = useMemo(() => {
    const trimmed = messageInput.trim();
    const match = DISCORD_MESSAGE_LINK.exec(trimmed);
    if (!match) return null;
    return { guildId: match[1], channelId: match[2], messageId: match[3] };
  }, [messageInput]);

  const filteredCustomEmojis = useMemo(() => {
    if (!settings) return [];
    const q = emojiSearch.trim().toLowerCase();
    if (!q) return settings.emojis;
    return settings.emojis.filter(e => e.name.toLowerCase().includes(q));
  }, [settings, emojiSearch]);

  function handleMessageInputChange(next: string) {
    setMessageInput(next);
    const match = DISCORD_MESSAGE_LINK.exec(next.trim());
    if (match && settings && match[1] === settings.guildId) {
      const linkChannelId = match[2];
      if (settings.channels.some(c => c.id === linkChannelId)) {
        setChannelId(linkChannelId);
      }
    }
  }

  async function runAction(action: () => Promise<void>, fallbackError: string) {
    setBusy(true);
    onBusyChange?.(true);
    setActionError("");
    setNotice("");
    setWarningNotice("");
    try {
      await action();
    } catch {
      setActionError(fallbackError);
    } finally {
      setBusy(false);
      onBusyChange?.(false);
    }
  }

  async function addMapping(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings) return;
    const trimmedMessage = messageInput.trim();
    const trimmedEmoji = emoji.trim();

    if (!trimmedMessage) {
      setActionError("Enter a Discord message ID or paste a Discord message link.");
      return;
    }
    if (parsedLink) {
      if (parsedLink.guildId !== settings.guildId) {
        setActionError("That Discord message link belongs to a different guild.");
        return;
      }
      if (channelId && parsedLink.channelId !== channelId) {
        setActionError("The pasted message link points to a different channel than the selected channel.");
        return;
      }
    } else if (!RAW_SNOWFLAKE.test(trimmedMessage)) {
      setActionError("Enter a valid Discord message ID or Discord message link from this guild.");
      return;
    }
    if (!channelId) {
      setActionError("Choose a target channel.");
      return;
    }
    if (!roleId) {
      setActionError("Choose an assignable role.");
      return;
    }
    if (!trimmedEmoji) {
      setActionError("Enter or select an emoji.");
      return;
    }

    await runAction(async () => {
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/reaction-roles`,
        {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-TOKEN": csrf,
          },
          body: JSON.stringify({
            enrollment: settings.enrollment,
            channelId,
            messageInput: trimmedMessage,
            roleId,
            emoji: trimmedEmoji,
          }),
        }
      );
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not add reaction-role mapping. Try again."));
        return;
      }
      const updated = await response.json() as ReactionRoleSettings;
      setSettings(updated);
      setMessageInput("");
      setEmoji("");
      setEmojiPickerOpen(false);
      setEmojiSearch("");
      const mappedIds = new Set(updated.mappings.map(m => m.roleId));
      setRoleId(updated.roles.find(r => !mappedIds.has(r.id))?.id ?? "");
      setNotice("Reaction-role mapping added and bot reaction placed on the message.");
    }, "Could not add reaction-role mapping. Try again.");
  }

  async function removeMapping(mapping: MappingItem) {
    if (!settings) return;
    await runAction(async () => {
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/reaction-roles/${encodeURIComponent(mapping.roleId)}?enrollment=${encodeURIComponent(settings.enrollment)}`,
        {
          method: "DELETE",
          headers: { "X-CSRF-TOKEN": csrf },
        }
      );
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not remove reaction-role mapping. Try again."));
        return;
      }
      const updated = await response.json() as ReactionRoleSettings;
      setSettings(updated);
      setConfirmRemoveRoleId(null);
      const mappedIds = new Set(updated.mappings.map(m => m.roleId));
      setRoleId(prev => prev || updated.roles.find(r => !mappedIds.has(r.id))?.id || "");
      if (updated.warning) {
        setWarningNotice(updated.warning);
      } else {
        setNotice(`Removed reaction role for @${mapping.roleName}.`);
      }
    }, "Could not remove reaction-role mapping. Try again.");
  }

  if (guildState === "loading") {
    return <Panel title="Reaction roles">
      <p role="status">Loading reaction-role mappings…</p>
    </Panel>;
  }

  if (guildState === "none") {
    return <Panel title="Reaction roles"
      description="Enroll a Discord guild to configure reaction-role mappings for your server.">
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "leaving") {
    return <Panel title="Reaction roles" description={`Managed guild: ${guildName}`}>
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
    return <Panel title="Reaction roles" description={guildName ? `Managed guild: ${guildName}` : undefined}>
      <p role="alert" className="form-error">{loadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => setRevision(v => v + 1)}>Try again</button>
        {showManageGuild && <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>}
      </div>
    </Panel>;
  }

  const channelById = new Map(settings.channels.map(c => [c.id, c]));
  const mappedRoleIds = new Set(settings.mappings.map(m => m.roleId));
  const availableRoles = settings.roles.filter(r => !mappedRoleIds.has(r.id));

  let linkFeedback: { type: "error" | "hint"; text: string } | null = null;
  if (parsedLink) {
    if (parsedLink.guildId !== settings.guildId) {
      linkFeedback = { type: "error", text: "This message link belongs to a different Discord guild." };
    } else if (!channelById.has(parsedLink.channelId)) {
      linkFeedback = {
        type: "error",
        text: `The channel (${parsedLink.channelId}) in this message link is not an available text channel, announcement channel, or active public thread.`,
      };
    } else if (channelId && parsedLink.channelId !== channelId) {
      linkFeedback = {
        type: "error",
        text: "Selected channel does not match the pasted message link's channel.",
      };
    } else {
      const ch = channelById.get(parsedLink.channelId)!;
      linkFeedback = {
        type: "hint",
        text: `Parsed message ${parsedLink.messageId} in ${formatChannelLabel(ch)}.`,
      };
    }
  }

  return <Panel title="Reaction roles"
    description={`Configure emoji reactions that grant or remove roles in ${guildName}. Each role can have one mapping, and each message-emoji pair maps to one role.`}>
    {actionError && <p role="alert" className="form-error">{actionError}</p>}
    {warningNotice && <p role="status" className="form-error">{warningNotice}</p>}
    {notice && <p role="status" className="saved">{notice}</p>}

    <div className="form-actions">
      <button className="secondary" type="button" disabled={busy}
        onClick={() => setRevision(v => v + 1)}>
        Refresh guild resources
      </button>
    </div>

    {settings.mappings.length === 0 ? (
      <p className="muted">No reaction-role mappings are configured in this guild.</p>
    ) : (
      <div className="guild-list">
        {settings.mappings.map(mapping => {
          const liveChannel = channelById.get(mapping.channelId);
          const isConfirming = confirmRemoveRoleId === mapping.roleId;
          const stale = mapping.channelMissing || mapping.roleMissing || mapping.roleUnassignable;
          return <div key={mapping.roleId} className="guild-block">
            <div className="guild-row">
              <div>
                <strong>
                  <EmojiGlyph emoji={mapping.emoji} />{" "}
                  <span>@{mapping.roleName}</span>
                </strong>
                <small>
                  Role ID {mapping.roleId} ·{" "}
                  {mapping.channelMissing
                    ? `Deleted channel (${mapping.channelId})`
                    : liveChannel
                      ? formatChannelLabel(liveChannel)
                      : `#${mapping.channelName ?? mapping.channelId}`}
                  {" · "}
                  Message {mapping.messageId}
                </small>
              </div>
              {stale ? (
                <span className="status unavailable">
                  {mapping.roleMissing
                    ? "Deleted role"
                    : mapping.channelMissing
                      ? "Deleted channel"
                      : "Unassignable role"}
                </span>
              ) : (
                <span className="status connected">Active</span>
              )}
            </div>

            {mapping.roleMissing && (
              <p role="alert" className="form-error">
                Discord role @{mapping.roleName} ({mapping.roleId}) no longer exists. Remove this orphaned mapping to clean it up.
              </p>
            )}
            {!mapping.roleMissing && mapping.roleUnassignable && (
              <p role="alert" className="form-error">
                Role @{mapping.roleName} cannot currently be granted because the bot lacks Manage Roles or the role is at or above the bot's highest role.
              </p>
            )}
            {mapping.channelMissing && (
              <p role="alert" className="form-error">
                Target channel ({mapping.channelId}) is deleted or archived in Discord.
              </p>
            )}

            <div className="form-actions">
              {!isConfirming ? (
                <button className="secondary" type="button" disabled={busy}
                  onClick={() => setConfirmRemoveRoleId(mapping.roleId)}>
                  Remove
                </button>
              ) : <>
                <button className="primary" type="button" disabled={busy}
                  onClick={() => void removeMapping(mapping)}>
                  Confirm remove
                </button>
                <button className="secondary" type="button" disabled={busy}
                  onClick={() => setConfirmRemoveRoleId(null)}>
                  Cancel
                </button>
              </>}
            </div>
          </div>;
        })}
      </div>
    )}

    <hr />
    <h3>Add reaction-role mapping</h3>
    <form onSubmit={event => void addMapping(event)}>
      <div className="field-grid">
        <label className="field" htmlFor="reaction-role-channel">
          <span>Channel <span className="field-required" aria-hidden="true">(required)</span></span>
          <select id="reaction-role-channel" name="channelId" required
            disabled={busy || settings.channels.length === 0}
            value={channelId} onChange={event => setChannelId(event.currentTarget.value)}>
            {settings.channels.length === 0 && (
              <option value="">No text channels, announcement channels, or active public threads found</option>
            )}
            {settings.channels.map(c => (
              <option key={c.id} value={c.id}>{formatChannelLabel(c)}</option>
            ))}
          </select>
        </label>

        <label className="field" htmlFor="reaction-role-role">
          <span>Assignable role <span className="field-required" aria-hidden="true">(required)</span></span>
          <select id="reaction-role-role" name="roleId" required
            disabled={busy || availableRoles.length === 0}
            value={roleId} onChange={event => setRoleId(event.currentTarget.value)}>
            {availableRoles.length === 0 && (
              <option value="">
                {settings.roles.length === 0
                  ? "No assignable roles below the bot's highest role"
                  : "All assignable roles are already mapped"}
              </option>
            )}
            {settings.roles.map(r => {
              const alreadyMapped = mappedRoleIds.has(r.id);
              return (
                <option key={r.id} value={r.id} disabled={alreadyMapped}>
                  @{r.name}{alreadyMapped ? " (already mapped)" : ""}
                </option>
              );
            })}
          </select>
        </label>
      </div>

      <label className="field" htmlFor="reaction-role-message">
        <span>Target message ID or Discord message link <span className="field-required" aria-hidden="true">(required)</span></span>
        <input id="reaction-role-message" name="messageInput" type="text" required
          placeholder="e.g. 123456789012345678 or https://discord.com/channels/..."
          disabled={busy}
          value={messageInput}
          onChange={event => handleMessageInputChange(event.currentTarget.value)} />
        {linkFeedback && (
          <span className={linkFeedback.type === "error" ? "field-error" : "discord-message-hint"}>
            {linkFeedback.text}
          </span>
        )}
      </label>

      <div className="field">
        <label htmlFor="reaction-role-emoji">
          Emoji <span className="field-required" aria-hidden="true">(required)</span>
        </label>
        <div className="reaction-emoji-input-row">
          <input id="reaction-role-emoji" name="emoji" type="text" required maxLength={128}
            placeholder="Unicode emoji (e.g. 👍) or pick a guild emoji"
            disabled={busy}
            value={emoji}
            onChange={event => setEmoji(event.currentTarget.value)} />
          <button type="button" className="secondary" disabled={busy}
            aria-expanded={emojiPickerOpen}
            onClick={() => setEmojiPickerOpen(open => !open)}>
            {emojiPickerOpen ? "Hide picker" : "Pick emoji"}
          </button>
        </div>

        {emoji.trim() !== "" && (
          <div className="reaction-emoji-preview">
            <span className="discord-message-preview-label">Selected:</span>
            <EmojiGlyph emoji={emoji} />
          </div>
        )}

        {emojiPickerOpen && !busy && (
          <div className="emoji-picker-popover" role="dialog" aria-label="Emoji picker">
            <div>
              <span className="discord-message-preview-label">Common Unicode emojis</span>
              <div className="reaction-unicode-grid">
                {QUICK_UNICODE_EMOJIS.map(unicode => (
                  <button
                    key={unicode}
                    type="button"
                    className="reaction-unicode-btn"
                    aria-label={`Select ${unicode}`}
                    onClick={() => {
                      setEmoji(unicode);
                      setEmojiPickerOpen(false);
                    }}>
                    {unicode}
                  </button>
                ))}
              </div>
            </div>

            {settings.emojis.length > 0 && (
              <div>
                <span className="discord-message-preview-label">Server custom emojis</span>
                <input
                  type="search"
                  className="emoji-picker-search"
                  placeholder="Search server emojis…"
                  aria-label="Search server emojis"
                  value={emojiSearch}
                  onChange={event => setEmojiSearch(event.currentTarget.value)}
                />
                {filteredCustomEmojis.length === 0 ? (
                  <p className="muted emoji-picker-empty">No matching server emojis.</p>
                ) : (
                  <div className="emoji-picker-grid">
                    {filteredCustomEmojis.map(item => (
                      <button
                        key={item.id}
                        type="button"
                        className="emoji-picker-item"
                        title={`:${item.name}:`}
                        aria-label={`Select :${item.name}:`}
                        onClick={() => {
                          setEmoji(formatEmojiTag(item));
                          setEmojiPickerOpen(false);
                          setEmojiSearch("");
                        }}>
                        <img
                          className="discord-emoji"
                          src={emojiImageUrl(item.id, item.animated)}
                          alt={`:${item.name}:`}
                          loading="lazy"
                        />
                        <span>:{item.name}:</span>
                      </button>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>
        )}
      </div>

      <div className="form-actions">
        <button className="primary" type="submit"
          disabled={busy || settings.channels.length === 0 || availableRoles.length === 0}>
          {busy ? "Adding…" : "Add reaction role"}
        </button>
      </div>
    </form>
  </Panel>;
}
