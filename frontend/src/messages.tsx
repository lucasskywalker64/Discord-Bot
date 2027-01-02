import { useEffect, useRef, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";
import { DiscordComposer, DiscordContent } from "./discordComposer";
import type { GuildEmoji } from "./emojiCatalog";
import { MessageEmojiPicker } from "./messageEmojiPicker";

type Channel = { id: string; name: string; kind: "TEXT" | "ANNOUNCEMENT" | "PUBLIC_THREAD" };
type Settings = {
  enrollment: string;
  channels: Channel[];
  roles: { id: string; name: string }[];
  mentionRoles: Record<string, string>;
  emojis: GuildEmoji[];
};
type GuildSummary = { current: { id: string; state: string } | null; owned: { id: string; name: string }[] };
type ManagedGuild = Settings & { id: string; name: string };
type Format = "text" | "embed" | "both";
type Draft = { format: Format; text: string; description: string; title: string; image: string; notifyRoles: boolean };
type Pair = { key: number; roleId: string; emoji: string };
type Snapshot = {
  editable: boolean;
  absent: boolean;
  content: string;
  embed: { description: string | null; title: string | null; thumbnailUrl: string | null } | null;
};
type Target = Snapshot & { channelId: string; messageId: string };
type View = "new" | "existing" | "edit";

const root = "/dashboard/api/guilds";
const emptyDraft: Draft = { format: "text", text: "", description: "", title: "", image: "", notifyRoles: false };
const textLimit = 2000;
const descriptionLimit = 4096;
const messageLink = /^https:\/\/(?:(?:ptb|canary)\.)?(?:discord\.com|discordapp\.com)\/channels\/(\d{1,20})\/(\d{1,20})\/(\d{1,20})\/?$/i;
const discordId = /^[1-9]\d{0,19}$/;

function settingsPath(guildId: string): string {
  return `${root}/${encodeURIComponent(guildId)}/settings/messages`;
}

function channelLabel(channel: Channel): string {
  if (channel.kind === "PUBLIC_THREAD") return `${channel.name} (public thread)`;
  return channel.kind === "ANNOUNCEMENT" ? `#${channel.name} (announcement)` : `#${channel.name}`;
}

function asDraft(snapshot: Snapshot): Draft {
  return {
    format: snapshot.embed ? snapshot.content ? "both" : "embed" : "text",
    text: snapshot.content,
    description: snapshot.embed?.description ?? "",
    title: snapshot.embed?.title ?? "",
    image: snapshot.embed?.thumbnailUrl ?? "",
    notifyRoles: false,
  };
}

function DraftPreview({ draft, channel, roles, reactions = [], botMessage = true }: {
  draft: Draft;
  channel: string;
  roles: Record<string, string>;
  reactions?: string[];
  botMessage?: boolean;
}) {
  return <div className="message-preview-wrap">
    <span className="discord-composer-label">Preview {channel && `in ${channel}`}</span>
    <section className="message-preview-card" aria-label="Message preview">
      <div className="message-preview-author">
        {botMessage ? <><span aria-hidden="true">✦</span><strong>Discord Bot</strong><small>App</small></>
          : <strong>Another Discord author</strong>}
      </div>
      {draft.format !== "embed" && <div className="message-preview-copy">
        {draft.text ? <DiscordContent value={draft.text.replaceAll("\\n", "\n")} roles={roles} />
          : <small className="muted">Message text appears here.</small>}
      </div>}
      {draft.format !== "text" && <div className="message-preview-copy message-preview-embed">
        {draft.title && <strong>{draft.title}</strong>}
        {draft.description ? <div><DiscordContent value={draft.description.replaceAll("\\n", "\n")} roles={roles} /></div>
          : <small className="muted">Embed description appears here.</small>}
        {draft.image && <small className="muted">Thumbnail attached</small>}
      </div>}
      {reactions.length > 0 && <div className="message-preview-reactions">{reactions.map((emoji, index) =>
        <span key={index}><DiscordContent value={emoji} roles={roles} /></span>)}</div>}
    </section>
  </div>;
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
  const [view, setView] = useState<View>("new");
  const [postChannel, setPostChannel] = useState("");
  const [newDraft, setNewDraft] = useState(emptyDraft);
  const [editDraft, setEditDraft] = useState(emptyDraft);
  const [pairs, setPairs] = useState<Pair[]>([]);
  const nextPair = useRef(0);
  const [link, setLink] = useState("");
  const [lookupChannel, setLookupChannel] = useState("");
  const [lookupMessage, setLookupMessage] = useState("");
  const [target, setTarget] = useState<Target>();
  const [confirming, setConfirming] = useState(false);
  const [showPreview, setShowPreview] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  useEffect(() => {
    const abort = new AbortController();
    async function load() {
      setLoading(true);
      setLoadError("");
      setGuild(undefined);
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

  async function request<T>(method: string, path: string, fallback: string, body?: object): Promise<T | undefined> {
    setBusy(true);
    onBusyChange(true);
    setError("");
    setNotice("");
    try {
      const response = await fetch(path, {
        method,
        headers: method === "GET" ? {} : { "X-CSRF-TOKEN": csrf, ...(body && { "Content-Type": "application/json" }) },
        body: body && JSON.stringify(body),
        cache: "no-store",
      });
      if (response.status === 401) {
        location.reload();
        return;
      }
      if (!response.ok) {
        setError(await responseError(response, fallback));
        return;
      }
      return await response.json() as T;
    } catch {
      setError(fallback);
    } finally {
      setBusy(false);
      onBusyChange(false);
    }
  }

  function targetPath(channelId: string, messageId: string) {
    return `${settingsPath(guild!.id)}/${channelId}/${messageId}`;
  }

  async function loadTarget(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!guild || busy || confirming) return;
    let channelId = lookupChannel.trim();
    let messageId = lookupMessage.trim();
    if (link.trim()) {
      const parsed = messageLink.exec(link.trim());
      if (!parsed || parsed[1] !== guild.id) {
        setError("Paste a Discord message link from this guild.");
        return;
      }
      [, , channelId, messageId] = parsed;
    }
    if (!discordId.test(channelId) || !discordId.test(messageId)) {
      setError("Provide a Discord message link or enter the channel and message IDs.");
      return;
    }
    setTarget(undefined);
    const snapshot = await request<Snapshot>("GET", `${targetPath(channelId, messageId)}?enrollment=${guild.enrollment}`,
      "Could not load the message from Discord.");
    if (snapshot) setTarget({ ...snapshot, channelId, messageId });
  }

  function invalidateTarget() {
    setTarget(undefined);
    setError("");
    setNotice("");
  }

  const editing = view === "edit";
  const draft = editing ? editDraft : newDraft;
  const setDraft = editing ? setEditDraft : setNewDraft;
  const hasText = draft.format !== "embed";
  const hasEmbed = draft.format !== "text";
  const original = target && editing ? asDraft(target) : undefined;
  const removePart = original?.format === "both"
    ? draft.format === "text" ? "EMBEDS" : draft.format === "embed" ? "TEXT" : undefined
    : undefined;

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!guild || busy || (editing ? !target?.editable : !postChannel)) return;
    if (hasText && (!draft.text.trim() || draft.text.length > textLimit)) {
      setError(`Enter message text of up to ${textLimit} characters.`);
      return;
    }
    if (hasEmbed && (draft.description.length > descriptionLimit || (!editing && !draft.description.trim()))) {
      setError(`Enter an embed description of up to ${descriptionLimit} characters.`);
      return;
    }
    if (!editing && pairs.some(pair => !pair.emoji || !pair.roleId)) {
      setError("Choose an emoji and role for each pair, or remove the unfinished row.");
      return;
    }
    const text = hasText && original?.text !== draft.text ? draft.text || undefined : undefined;
    const fields = {
      enrollment: guild.enrollment,
      embed: hasEmbed,
      message: hasEmbed ? (original?.description === draft.description ? undefined : draft.description || undefined) : text,
      text: hasEmbed ? text : undefined,
      title: hasEmbed && original?.title !== draft.title ? draft.title || undefined : undefined,
      image: hasEmbed && original?.image !== draft.image ? draft.image || undefined : undefined,
      notifyRoles: !!text && draft.notifyRoles,
      removePart,
    };
    if (!fields.message && !fields.text && !fields.title && !fields.image && !removePart) {
      setError("Change the message text, embed description, title or thumbnail before saving.");
      return;
    }
    const result = await request<{ messageId: string; message: string }>(
      editing ? "PATCH" : "POST", editing && target ? targetPath(target.channelId, target.messageId) : settingsPath(guild.id),
      editing ? "Could not save the message. Try again."
        : "Message creation did not complete. Check the target channel before trying again.",
      editing ? fields : { ...fields, channelId: postChannel, pairs: pairs.map(({ roleId, emoji }) => ({ roleId, emoji })) });
    if (!result) return;
    setNotice(`${result.message} Message ID ${result.messageId}.`);
    if (editing) {
      setTarget(undefined);
      setView("existing");
    } else {
      setNewDraft(emptyDraft);
      setPairs([]);
    }
  }

  async function remove() {
    if (!target || !guild || !confirming || busy) return;
    const result = await request<{ messageId: string; message: string }>(
      "DELETE", `${targetPath(target.channelId, target.messageId)}?enrollment=${guild.enrollment}`,
      "Could not complete removal. Try again for the same message.");
    if (result) {
      setNotice(`${result.message} Message ID ${result.messageId}.`);
      setTarget(undefined);
      setConfirming(false);
    }
  }

  function patchPair(key: number, patch: Partial<Pick<Pair, "roleId" | "emoji">>) {
    setPairs(rows => rows.map(row => row.key === key ? { ...row, ...patch } : row));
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

  const channelTitle = (id: string) => {
    const channel = guild.channels.find(item => item.id === id);
    return channel ? channelLabel(channel) : id ? `channel ${id}` : "";
  };
  const draftChannel = channelTitle(editing ? target?.channelId ?? "" : postChannel);
  const previewText = hasText ? draft.text : removePart === "TEXT" ? "" : original?.text ?? "";
  const previewHasEmbed = hasEmbed || (removePart !== "EMBEDS" && !!original && original.format !== "text");
  const oldEmbed = editing ? target?.embed : undefined;
  const shown: Draft = {
    ...draft,
    format: previewHasEmbed ? hasText || previewText ? "both" : "embed" : "text",
    text: previewText,
    description: (hasEmbed ? draft.description : "") || oldEmbed?.description || "",
    title: (hasEmbed ? draft.title : "") || oldEmbed?.title || "",
    image: (hasEmbed ? draft.image : "") || oldEmbed?.thumbnailUrl || "",
  };

  return <Panel title={guild.name}>
    <div className="message-task-switch" aria-label="Message task">
      <button type="button" className="secondary" aria-pressed={view === "new"} disabled={busy || confirming}
        onClick={() => { setView("new"); setError(""); setNotice(""); }}>New message</button>
      <button type="button" className="secondary" aria-pressed={view !== "new"} disabled={busy || confirming}
        onClick={() => { setView("existing"); setError(""); setNotice(""); }}>Edit or remove</button>
    </div>
    {view === "existing" ? <div className="existing-message">
      <form onSubmit={event => void loadTarget(event)}>
        <label className="field">
          <span>Discord message link</span>
          <input type="url" disabled={busy || confirming} value={link}
            placeholder="https://discord.com/channels/…" onChange={event => { setLink(event.target.value); invalidateTarget(); }} />
        </label>
        <details>
          <summary>Enter channel and message IDs</summary>
          <div className="field-grid">
            <label className="field"><span>Channel ID</span><input inputMode="numeric" disabled={busy || confirming} value={lookupChannel}
              onChange={event => { setLookupChannel(event.target.value); setLink(""); invalidateTarget(); }} /></label>
            <label className="field"><span>Message ID</span><input inputMode="numeric" disabled={busy || confirming} value={lookupMessage}
              onChange={event => { setLookupMessage(event.target.value); setLink(""); invalidateTarget(); }} /></label>
          </div>
        </details>
        <div className="form-actions"><button type="submit" className="secondary" disabled={busy || confirming}>Load message</button></div>
      </form>
      {target && <section className="existing-message-result" aria-label="Verified message">
        <p><strong>{channelTitle(target.channelId)}</strong> · Message {target.messageId}</p>
        {target.absent ? <p>Discord confirmed the message is absent. You can clear any remaining reaction-role mappings.</p>
          : <DraftPreview draft={asDraft(target)} channel={channelTitle(target.channelId)} roles={guild.mentionRoles}
              botMessage={target.editable} />}
        {!confirming ? <div className="form-actions">
          {target.editable && <button type="button" className="primary" disabled={busy} onClick={() => {
            setEditDraft(asDraft(target)); setView("edit"); setError(""); setNotice("");
          }}>Open in editor</button>}
          <button type="button" className="secondary" disabled={busy} onClick={() => setConfirming(true)}>Review removal</button>
        </div> : <section aria-label="Confirm message removal">
          <p>Remove message <strong>{target.messageId}</strong> in <strong>{channelTitle(target.channelId)}</strong> from <strong>{guild.name}</strong> and clear its reaction-role mappings?</p>
          <div className="form-actions">
            <button type="button" className="primary" disabled={busy} onClick={() => void remove()}>Remove message</button>
            <button type="button" className="secondary" disabled={busy} onClick={() => { setConfirming(false); setError(""); }}>Cancel</button>
          </div>
        </section>}
      </section>}
    </div> : <form onSubmit={event => void submit(event)}>
      {editing && target && <p className="muted">Editing message {target.messageId} in {draftChannel}</p>}
      <div className="field-grid message-header-grid">
        {!editing && <label className="field"><span>Post to</span>
          <select required disabled={busy} value={postChannel} onChange={event => setPostChannel(event.target.value)}>
            <option value="">Select a channel</option>
            {guild.channels.map(channel => <option key={channel.id} value={channel.id}>{channelLabel(channel)}</option>)}
          </select>
        </label>}
        <label className="field"><span>Format</span>
          <select disabled={busy} value={draft.format} onChange={event => {
            const format = event.target.value as Format;
            setDraft(previous => ({ ...previous, format }));
          }}>
            <option value="text">Text</option><option value="embed">Embed</option>
            <option value="both">Text + embed</option>
          </select>
        </label>
      </div>
      {removePart && <p className="muted" role="status">
        {removePart === "TEXT" ? "Saving as Embed removes the message text." : "Saving as Text removes all embeds from this message."}
      </p>}
      <div className="message-composer-layout">
        <div className="message-composer-fields">
          {hasText && <DiscordComposer key={`${view}-text`} value={draft.text} maxLength={textLimit} disabled={busy}
            emojis={guild.emojis} roles={guild.mentionRoles} onChange={text => setDraft(previous => ({ ...previous, text }))} />}
          {hasEmbed && <>
            <label className="field"><span>Embed title</span>
              <input maxLength={256} disabled={busy} value={draft.title}
                onChange={event => setDraft(previous => ({ ...previous, title: event.target.value }))} /></label>
            <DiscordComposer key={`${view}-embed`} label="Embed description" value={draft.description} maxLength={descriptionLimit}
              disabled={busy} emojis={guild.emojis} roles={guild.mentionRoles}
              onChange={description => setDraft(previous => ({ ...previous, description }))} />
            <label className="field"><span>Thumbnail URL</span>
              <input type="url" maxLength={2000} disabled={busy} value={draft.image}
                onChange={event => setDraft(previous => ({ ...previous, image: event.target.value }))} /></label>
          </>}
        </div>
        <div className="message-draft-preview">
          <button type="button" className="secondary message-preview-toggle" aria-expanded={showPreview}
            onClick={() => setShowPreview(open => !open)}>{showPreview ? "Hide preview" : "Show preview"}</button>
          <div className={showPreview ? "message-mobile-preview open" : "message-mobile-preview"}>
            <DraftPreview draft={shown} channel={draftChannel} roles={guild.mentionRoles}
              reactions={editing ? [] : pairs.filter(pair => pair.emoji && pair.roleId).map(pair => pair.emoji)} />
          </div>
        </div>
      </div>
      <small className="muted">Type <code>:emoji:</code> or <code>@role</code> for suggestions.</small>
      {hasText && <label className="toggle"><input type="checkbox" disabled={busy} checked={draft.notifyRoles}
        onChange={event => setDraft(previous => ({ ...previous, notifyRoles: event.target.checked }))} />
        Notify mentioned roles</label>}
      {!editing && guild.roles.length > 0 && <section className="message-pairs" aria-label="Reaction roles">
        <div className="message-pairs-heading"><div><h3>Reaction roles</h3><small className="muted">Choose the role each reaction grants.</small></div>
          <button type="button" className="secondary" disabled={busy || pairs.length >= Math.min(20, guild.roles.length)}
            onClick={() => { const key = nextPair.current++; setPairs(rows => [...rows, { key, roleId: "", emoji: "" }]); }}>+ Add pair</button>
        </div>
        {pairs.map((pair, index) => <div key={pair.key} className="message-pair">
          <MessageEmojiPicker label={`Choose emoji for pair ${index + 1}`} emojis={guild.emojis}
            selected={pair.emoji} compact disabled={busy} onSelect={emoji => patchPair(pair.key, { emoji })} />
          <span aria-hidden="true">→</span>
          <select aria-label={`Role granted by reaction ${index + 1}`} value={pair.roleId} disabled={busy}
            onChange={event => patchPair(pair.key, { roleId: event.target.value })}>
            <option value="">Choose a role</option>
            {guild.roles.map(role => <option key={role.id} value={role.id}
              disabled={pairs.some(other => other.key !== pair.key && other.roleId === role.id)}>@{role.name}</option>)}
          </select>
          <button className="secondary message-pair-remove" type="button" disabled={busy} aria-label={`Remove pair ${index + 1}`}
            onClick={() => setPairs(rows => rows.filter(row => row.key !== pair.key))}>×</button>
        </div>)}
      </section>}
      <div className="form-actions">
        <button className="primary" type="submit" disabled={busy || (!editing && guild.channels.length === 0)}>
          {editing ? "Save changes" : "Post message"}
        </button>
        {editing && <button className="secondary" type="button" disabled={busy}
          onClick={() => { setView("existing"); setError(""); }}>Cancel</button>}
      </div>
    </form>}
    {error && <p className="form-error" role="alert">{error}</p>}
    {notice && <p role="status">{notice}</p>}
  </Panel>;
}
