import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { Field, Panel } from "./dashboard";

type Source = {
  channelId: string;
  name: string;
  destinationId: string;
  message: string;
  roleId: string;
  version: number;
  status: "ACTIVE" | "PENDING" | "FAILED" | "EXPIRED";
  problem: string | null;
  uncertainDelivery: boolean;
};
type Choice = { id: string; name: string };
type Settings = {
  guildId: string;
  enrollment: string;
  configured: boolean;
  follows: Source[];
  channels: Choice[];
  roles: Choice[];
};
type GuildSummary = { current: { id: string; state: string } | null };

const badges = {
  ACTIVE: { label: "Verified", style: "connected" },
  PENDING: { label: "Pending verification", style: "configured" },
  FAILED: { label: "Verification failed", style: "unavailable" },
  EXPIRED: { label: "Subscription expired", style: "unavailable" },
};

function settingsUrl(guild: string) {
  return `/dashboard/api/guilds/${encodeURIComponent(guild)}/settings/youtube/notifications`;
}

async function getError(response: Response, fallback: string) {
  const body = await response.json().catch(() => undefined);
  return typeof body?.code === "string" && typeof body.message === "string" ? body.message : fallback;
}

export function YouTubeNotificationsPanel({ csrf, onManageGuild, onBusyChange }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange: (busy: boolean) => void;
}) {
  const [settings, setSettings] = useState<Settings>();
  const [loading, setLoading] = useState(true);
  const [revision, setRevision] = useState(0);
  const [busy, setBusy] = useState(false);
  const [loadError, setLoadError] = useState("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [editing, setEditing] = useState<string>();
  const [removing, setRemoving] = useState<string>();

  useEffect(() => {
    const request = new AbortController();
    const { signal } = request;
    async function load() {
      setLoading(true);
      setLoadError("");
      try {
        const response = await fetch("/dashboard/api/guilds", { signal });
        if (signal.aborted) return;
        if (response.status === 401) return location.reload();
        if (!response.ok) throw new Error();
        const summary = await response.json() as GuildSummary;
        if (signal.aborted) return;
        if (summary.current?.state !== "ACTIVE") {
          setSettings(undefined);
          return;
        }
        const result = await fetch(settingsUrl(summary.current.id), { signal });
        if (signal.aborted) return;
        if (result.status === 401) return location.reload();
        if (!result.ok) {
          const detail = await getError(result, "YouTube settings could not be loaded. Try again.");
          if (!signal.aborted) {
            setLoadError(detail);
            setSettings(undefined);
          }
          return;
        }
        const next = await result.json() as Settings;
        if (!signal.aborted) setSettings(next);
      } catch {
        if (!signal.aborted) {
          setSettings(undefined);
          setLoadError("YouTube settings could not be loaded. Try again.");
        }
      } finally {
        if (!signal.aborted) setLoading(false);
      }
    }
    void load();
    return () => request.abort();
  }, [revision]);

  async function change(method: "POST" | "PUT" | "DELETE", source?: Source, form?: HTMLFormElement) {
    if (!settings || loading || busy) return;
    const data = form ? Object.fromEntries(new FormData(form)) : undefined;
    const base = settingsUrl(settings.guildId);
    const target = source ? `${base}/${encodeURIComponent(source.channelId)}` : base;
    setBusy(true);
    onBusyChange(true);
    setError("");
    setNotice("");
    try {
      const response = await fetch(method === "DELETE" ? `${target}?enrollment=${encodeURIComponent(settings.enrollment)}` : target, {
        method,
        headers: { "X-CSRF-TOKEN": csrf, "Content-Type": "application/json" },
        body: method === "DELETE" ? undefined : JSON.stringify({ ...data, enrollment: settings.enrollment, version: source?.version }),
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        setError(await getError(response, "YouTube settings could not be saved. Try again."));
        return;
      }
      setSettings(await response.json() as Settings);
      form?.reset();
      setEditing(undefined);
      setRemoving(undefined);
      setNotice(method === "POST" ? "YouTube source added."
        : method === "PUT" ? "YouTube announcement settings saved." : "YouTube source removed.");
    } catch {
      setError("YouTube settings could not be saved. Try again.");
    } finally {
      setBusy(false);
      onBusyChange(false);
    }
  }

  function submit(event: FormEvent<HTMLFormElement>, source?: Source) {
    event.preventDefault();
    void change(source ? "PUT" : "POST", source, event.currentTarget);
  }

  return <Panel title="YouTube notification sources">
    {loadError && <p role="alert" className="form-error">{loadError}</p>}
    {error && <p role="alert" className="form-error">{error}</p>}
    {notice && <p role="status" className="saved">{notice}</p>}
    {loading && <p role="status" className="muted">Loading YouTube settings…</p>}
    {(!loading && (!settings || loadError)) && <div className="form-actions">
      {!loadError && <p className="muted">Enroll a guild to manage its YouTube announcements.</p>}
      <button type="button" className="secondary" onClick={onManageGuild}>Manage guild</button>
      {loadError && <button type="button" className="secondary" onClick={() => setRevision(value => value + 1)}>Retry</button>}
    </div>}
    {settings && <>
      {!settings.configured && <p className="muted">Ask the installation administrator to configure YouTube before adding sources.</p>}
      <div className="form-actions">
        <button type="button" className="secondary" disabled={busy || loading || !!editing || !!removing}
          onClick={() => setRevision(value => value + 1)}>Refresh sources</button>
      </div>
      {settings.follows.length === 0 && <p className="muted">This guild follows no YouTube channels.</p>}
      {settings.follows.map(source => {
        const badge = badges[source.status];
        const channel = settings.channels.find(item => item.id === source.destinationId)?.name;
        const role = settings.roles.find(item => item.id === source.roleId)?.name;
        return <div key={source.channelId} className="guild-block">
          <div className="guild-row">
            <div>
              <strong>{source.name}</strong>
              <small>{channel ? `#${channel}` : "Destination unavailable"} · {role ?? "Ping role unavailable"}</small>
            </div>
            <span className={`status ${badge.style}`}>{badge.label}</span>
          </div>
          {source.problem && <p className="muted">{source.problem}</p>}
          {source.uncertainDelivery && <p className="muted">Discord delivery could not be confirmed for one or more announcements.</p>}
          {editing === source.channelId ? <form onSubmit={event => submit(event, source)}>
            <AnnouncementFields settings={settings} source={source} disabled={busy || loading} />
            <div className="form-actions">
              <button type="submit" className="primary" disabled={busy || loading}>Save changes</button>
              <button type="button" className="secondary" disabled={busy} onClick={() => setEditing(undefined)}>Cancel</button>
            </div>
          </form> : <>
            <p className="muted discord-message-text">{source.message.replace(/\\r\\n|\\n/g, "\n")}</p>
            <div className="form-actions">
              <button type="button" className="secondary" disabled={busy || loading}
                aria-label={`Edit ${source.name}`} onClick={() => { setEditing(source.channelId); setRemoving(undefined); }}>Edit</button>
              {removing === source.channelId ? <>
                <button type="button" className="primary" disabled={busy || loading}
                  onClick={() => void change("DELETE", source)}>Confirm removal</button>
                <button type="button" className="secondary" disabled={busy} onClick={() => setRemoving(undefined)}>Cancel</button>
              </> : <button type="button" className="secondary" disabled={busy || loading}
                aria-label={`Remove ${source.name}`} onClick={() => { setRemoving(source.channelId); setEditing(undefined); }}>Remove</button>}
            </div>
          </>}
        </div>;
      })}
      <h3>Add a YouTube source</h3>
      <form onSubmit={submit}>
        <Field name="source" label="YouTube @handle, username, or channel ID" maxLength={100}
          placeholder="@channel" required disabled={busy || loading || !settings.configured} />
        <AnnouncementFields settings={settings} disabled={busy || loading || !settings.configured} />
        <div className="form-actions">
          <button type="submit" className="primary" disabled={busy || loading || !settings.configured}>Add source</button>
        </div>
      </form>
    </>}
  </Panel>;
}

function AnnouncementFields({ settings, source, disabled }: { settings: Settings; source?: Source; disabled: boolean }) {
  return <>
    <div className="field-grid">
      <label className="field"><span>Destination channel</span>
        <select name="destinationId" required disabled={disabled}
          defaultValue={settings.channels.some(channel => channel.id === source?.destinationId) ? source?.destinationId : ""}>
          <option value="" disabled>Choose a channel</option>
          {settings.channels.map(channel => <option key={channel.id} value={channel.id}>#{channel.name}</option>)}
        </select>
      </label>
      <label className="field"><span>Ping role</span>
        <select name="roleId" required disabled={disabled}
          defaultValue={settings.roles.some(role => role.id === source?.roleId) ? source?.roleId : ""}>
          <option value="" disabled>Choose a role</option>
          {settings.roles.map(role => <option key={role.id} value={role.id}>{role.name}</option>)}
        </select>
      </label>
    </div>
    <label className="field"><span>Announcement message</span>
      <textarea name="message" rows={3} maxLength={1900} required disabled={disabled} defaultValue={source?.message} />
    </label>
  </>;
}
