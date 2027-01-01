import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";

type Channel = {
  id: string;
  name: string;
  kind: "TEXT" | "ANNOUNCEMENT" | "PUBLIC_THREAD";
};
type Settings = { enrollment: string; channels: Channel[] };
type GuildSummary = {
  current: { id: string; state: string } | null;
  owned: { id: string; name: string }[];
};
type ManagedGuild = Settings & { id: string; name: string };
type Action = "create" | "edit" | "remove";
type Removal = {
  path: string;
  guild: string;
  channel: string;
  message: string;
};

const root = "/dashboard/api/guilds";
const actionLabels = { create: "Create message", edit: "Edit message", remove: "Review removal" };

function settingsPath(guildId: string): string {
  return `${root}/${encodeURIComponent(guildId)}/settings/messages`;
}

function channelLabel(channel: Channel): string {
  if (channel.kind === "PUBLIC_THREAD") return `${channel.name} (public thread)`;
  return channel.kind === "ANNOUNCEMENT" ? `#${channel.name} (announcement)` : `#${channel.name}`;
}

async function responseError(response: Response, fallback: string): Promise<string> {
  const body: { message?: string } | null = await response.json().catch(() => null);
  return body?.message || fallback;
}

export function MessagesPanel({ csrf, onManageGuild, onBusyChange }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange: (busy: boolean) => void;
}) {
  const [guild, setGuild] = useState<ManagedGuild>();
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState("");
  const [reload, setReload] = useState(0);
  const [action, setAction] = useState<Action>("create");
  const [channelId, setChannelId] = useState("");
  const [manualChannelId, setManualChannelId] = useState("");
  const [messageId, setMessageId] = useState("");
  const [embed, setEmbed] = useState(false);
  const [message, setMessage] = useState("");
  const [title, setTitle] = useState("");
  const [image, setImage] = useState("");
  const [roles, setRoles] = useState("");
  const [emojis, setEmojis] = useState("");
  const [removal, setRemoval] = useState<Removal>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  useEffect(() => {
    const abort = new AbortController();
    async function load() {
      setLoading(true);
      setLoadError("");
      try {
        const response = await fetch(root, { signal: abort.signal });
        if (response.status === 401) return location.reload();
        if (!response.ok) throw new Error();
        const { current, owned } = await response.json() as GuildSummary;
        if (!current || current.state !== "ACTIVE") return;
        const settings = await fetch(settingsPath(current.id), { signal: abort.signal });
        if (settings.status === 401) return location.reload();
        if (!settings.ok) {
          const message = await responseError(settings, "Message settings could not be loaded.");
          if (!abort.signal.aborted) setLoadError(message);
          return;
        }
        const data = await settings.json() as Settings;
        if (!abort.signal.aborted) {
          setGuild({ ...data, id: current.id, name: owned.find(g => g.id === current.id)?.name ?? "Managed guild" });
        }
      } catch {
        if (!abort.signal.aborted) setLoadError("Message settings could not be loaded.");
      } finally {
        if (!abort.signal.aborted) setLoading(false);
      }
    }
    void load();
    return () => abort.abort();
  }, [reload]);

  async function mutate(method: string, path: string, body?: object): Promise<boolean> {
    setBusy(true);
    onBusyChange(true);
    setError("");
    setNotice("");
    const fallback = method === "POST"
      ? "Message creation did not complete. Check the target channel before trying again."
      : "The message operation could not be completed. Try again.";
    try {
      const response = await fetch(path, {
        method,
        headers: { "X-CSRF-TOKEN": csrf, ...(body && { "Content-Type": "application/json" }) },
        body: body && JSON.stringify(body),
      });
      if (response.status === 401) {
        location.reload();
        return false;
      }
      if (!response.ok) {
        setError(await responseError(response, fallback));
        return false;
      }
      const result = await response.json() as { message: string; messageId: string };
      setNotice(`${result.message} Message ID ${result.messageId}.`);
      return true;
    } catch {
      setError(fallback);
      return false;
    } finally {
      setBusy(false);
      onBusyChange(false);
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!guild || busy || removal) return;
    const channel = guild.channels.find(item => item.id === channelId);
    const targetChannelId = channel?.id ?? (action === "remove" && channelId === "manual" ? manualChannelId : "");
    if (!targetChannelId) return;
    const base = settingsPath(guild.id);
    const target = `${base}/${encodeURIComponent(targetChannelId)}/${encodeURIComponent(messageId)}`;
    setError("");
    setNotice("");
    if (action === "remove") {
      setRemoval({
        path: `${target}?enrollment=${encodeURIComponent(guild.enrollment)}`,
        guild: `${guild.name} (${guild.id})`,
        channel: channel ? `${channelLabel(channel)} (${channel.id})` : `channel ${targetChannelId}`,
        message: messageId,
      });
      return;
    }
    const fields = {
      enrollment: guild.enrollment,
      embed,
      message: message || undefined,
      title: embed && title ? title : undefined,
      image: embed && image ? image : undefined,
    };
    if (action === "edit") {
      await mutate("PATCH", target, fields);
    } else if (await mutate("POST", base, { ...fields, channelId, roles: roles || undefined, emojis: emojis || undefined })) {
      setMessage("");
      setTitle("");
      setImage("");
      setRoles("");
      setEmojis("");
    }
  }

  async function confirmRemoval() {
    if (!removal || busy) return;
    if (await mutate("DELETE", removal.path)) {
      setRemoval(undefined);
      setMessageId("");
    }
  }

  if (loading) return <p role="status">Loading message settings…</p>;
  if (loadError) return <Panel title="Message settings">
    <p className="form-error" role="alert">{loadError}</p>
    <div className="form-actions">
      <button className="secondary" type="button" onClick={() => setReload(value => value + 1)}>Try again</button>
      <button className="secondary" type="button" onClick={onManageGuild}>Manage guild</button>
    </div>
  </Panel>;
  if (!guild) return <Panel title="Message settings" description="Enroll a Discord guild to manage its messages.">
    <button className="secondary" type="button" onClick={onManageGuild}>Manage guild</button>
  </Panel>;

  return <Panel title={guild.name}>
    {guild.channels.length === 0 && <p role="status">No text channels, announcement channels, or active public threads are available.</p>}
    <form onSubmit={event => void submit(event)}>
      <label className="field">
        <span>Action</span>
        <select value={action} disabled={busy || !!removal} onChange={event => {
          setAction(event.target.value as Action);
          if (channelId === "manual") setChannelId("");
          setManualChannelId("");
          setMessageId("");
          setMessage("");
          setTitle("");
          setImage("");
          setEmbed(false);
          setNotice("");
          setError("");
        }}>
          <option value="create">Create</option>
          <option value="edit">Edit</option>
          <option value="remove">Remove</option>
        </select>
      </label>
      <label className="field">
        <span>Channel</span>
        <select required disabled={busy || !!removal} value={channelId} onChange={event => setChannelId(event.target.value)}>
          <option value="">Select a channel</option>
          {guild.channels.map(channel => <option key={channel.id} value={channel.id}>{channelLabel(channel)}</option>)}
          {action === "remove" && <option value="manual">Enter channel ID</option>}
        </select>
      </label>
      {action === "remove" && channelId === "manual" && <label className="field">
        <span>Channel ID</span>
        <input required inputMode="numeric" pattern="[1-9][0-9]{0,19}" disabled={busy || !!removal}
          value={manualChannelId} onChange={event => setManualChannelId(event.target.value)} />
        <small>Use the exact channel ID when retrying removal in an archived public thread.</small>
      </label>}
      {action !== "create" && <label className="field">
        <span>Message ID</span>
        <input required inputMode="numeric" pattern="[1-9][0-9]{0,19}" disabled={busy || !!removal}
          value={messageId} onChange={event => setMessageId(event.target.value)} />
      </label>}
      {action !== "remove" && <>
        <label className="field">
          <span>Format</span>
          <select disabled={busy} value={embed ? "embed" : "text"} onChange={event => setEmbed(event.target.value === "embed")}>
            <option value="text">Text</option>
            <option value="embed">Embed</option>
          </select>
        </label>
        <label className="field">
          <span>Message text</span>
          <textarea required={action === "create" || !embed} disabled={busy} rows={5}
            maxLength={embed ? 4096 : 2000} value={message} onChange={event => setMessage(event.target.value)} />
          {action === "edit" && embed && <small>Leave fields blank to keep their current values.</small>}
        </label>
        {embed && <>
          <label className="field">
            <span>Embed title</span>
            <input maxLength={256} disabled={busy} value={title} onChange={event => setTitle(event.target.value)} />
          </label>
          <label className="field">
            <span>Thumbnail URL</span>
            <input type="url" maxLength={2000} disabled={busy} value={image} onChange={event => setImage(event.target.value)} />
          </label>
        </>}
        {action === "create" && <>
          <label className="field">
            <span>Role mentions (optional)</span>
            <input disabled={busy} value={roles} onChange={event => setRoles(event.target.value)} />
            <small>Enter role mentions like &lt;@&amp;123&gt; in the same order as the emojis.</small>
          </label>
          <label className="field">
            <span>Reaction emojis (optional)</span>
            <input disabled={busy} value={emojis} onChange={event => setEmojis(event.target.value)} />
            <small>Separate emojis with semicolons.</small>
          </label>
        </>}
      </>}
      {!removal && <div className="form-actions">
        <button className="primary" type="submit" disabled={busy || (action !== "remove" && guild.channels.length === 0)}>{actionLabels[action]}</button>
      </div>}
    </form>
    {removal && <section aria-label="Confirm message removal">
      <p>Remove message <strong>{removal.message}</strong> in <strong>{removal.channel}</strong> from <strong>{removal.guild}</strong>?</p>
      <div className="form-actions">
        <button className="primary" type="button" disabled={busy} onClick={() => void confirmRemoval()}>Remove message</button>
        <button className="secondary" type="button" disabled={busy} onClick={() => {
          setRemoval(undefined);
          setError("");
        }}>Cancel</button>
      </div>
    </section>}
    {error && <p className="form-error" role="alert">{error}</p>}
    {notice && <p role="status">{notice}</p>}
  </Panel>;
}
