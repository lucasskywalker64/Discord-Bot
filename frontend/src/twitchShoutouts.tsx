import { useEffect, useRef, useState } from "react";
import { Panel } from "./dashboard";

type ShoutoutSettings = {
  streamerLinked: boolean;
  chatReadReady: boolean;
  raidShoutoutsReady: boolean;
  chatMode: "STREAMER" | "PRIVATE" | "SHARED" | null;
  chatStatus: "NOT_CONFIGURED" | "PAUSED" | "REAUTHORIZATION_REQUIRED" | "READY";
  names: string[];
};

const chatModes = {
  STREAMER: "Streamer account",
  PRIVATE: "Private chat account",
  SHARED: "Administrator-provided chat account",
};

const chatStatuses = {
  NOT_CONFIGURED: "Choose a chat account above.",
  PAUSED: "Chat sending is paused.",
  REAUTHORIZATION_REQUIRED: "Reauthorize the chat account above.",
  READY: "Chat sending is ready.",
};

export function TwitchShoutoutsPanel({ csrf, revision, onBusyChange }: {
  csrf: string;
  revision: number;
  onBusyChange: (busy: boolean) => void;
}) {
  const [path, setPath] = useState("");
  const [settings, setSettings] = useState<ShoutoutSettings>();
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [names, setNames] = useState("");
  const [confirmClear, setConfirmClear] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const request = useRef<AbortController | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setLoading(true);
    setError("");
    setNotice("");
    setConfirmClear(false);
    setSettings(undefined);
    setPath("");

    async function load() {
      try {
        const guilds = await fetch("/dashboard/api/guilds", { signal });
        if (guilds.status === 401) return location.reload();
        if (!guilds.ok) throw new Error();
        const { current } = await guilds.json() as { current: { id: string; state: string } | null };
        if (current?.state !== "ACTIVE") return;
        const endpoint = `/dashboard/api/guilds/${encodeURIComponent(current.id)}/settings/twitch/shoutouts`;
        const response = await fetch(endpoint, { signal });
        if (response.status === 401) return location.reload();
        if (!response.ok) {
          const body = await response.json() as { message?: string };
          if (!signal.aborted) setError(body.message ?? "Shoutout settings could not be loaded.");
          return;
        }
        const data = await response.json() as ShoutoutSettings;
        if (signal.aborted) return;
        setPath(endpoint);
        setSettings(data);
      } catch {
        if (!signal.aborted) setError("Shoutout settings could not be loaded. Try again.");
      } finally {
        if (!signal.aborted) setLoading(false);
      }
    }
    void load();
    return () => {
      controller.abort();
      request.current?.abort();
      onBusyChange(false);
    };
  }, [revision, onBusyChange]);

  async function change(action: "add" | "remove" | "removeall") {
    if (!path || busy) return;
    const batch = names.split(/[;,\n]/).map(name => name.trim()).filter(Boolean);
    const controller = new AbortController();
    request.current = controller;
    setBusy(true);
    onBusyChange(true);
    setNotice("");
    setError("");
    try {
      const response = await fetch(`${path}/${action}`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-CSRF-TOKEN": csrf },
        body: JSON.stringify(action === "removeall" ? { confirmed: true } : { names: batch }),
        signal: controller.signal,
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await response.json() as { message?: string };
        if (!controller.signal.aborted) setError(body.message ?? "Shoutout names could not be saved.");
        return;
      }
      const updated = await response.json() as ShoutoutSettings;
      if (controller.signal.aborted) return;
      setSettings(updated);
      setNames("");
      setConfirmClear(false);
      setNotice(action === "removeall" ? "Shoutout list cleared." : "Shoutout list updated.");
    } catch {
      if (!controller.signal.aborted) setError("Shoutout names could not be saved. Try again.");
    } finally {
      if (request.current === controller) {
        request.current = null;
        setBusy(false);
        onBusyChange(false);
      }
    }
  }

  return <Panel title="Twitch shoutouts">
    {loading && <p role="status">Loading shoutout settings…</p>}
    {error && <p role="alert" className="form-error">{error}</p>}
    {notice && <p role="status" className="saved">{notice}</p>}
    {!loading && !error && !settings && <p>Enroll a Discord guild to manage shoutouts.</p>}
    {settings && !settings.streamerLinked && <p>Connect a primary Twitch streamer to manage shoutouts.</p>}
    {settings?.streamerLinked && <>
      <p>
        {settings.chatMode ? `${chatModes[settings.chatMode]}. ` : ""}
        {settings.chatMode === "SHARED" && settings.chatStatus === "REAUTHORIZATION_REQUIRED"
          ? "The installation administrator must reauthorize this chat account."
          : chatStatuses[settings.chatStatus]}
      </p>
      {!settings.chatReadReady && <p>Reauthorize the primary streamer to enable chat-triggered shoutouts.</p>}
      {!settings.raidShoutoutsReady && <p>Reauthorize the primary streamer to enable raid shoutouts.</p>}
      {settings.names.length
        ? <ul aria-label="Shoutout names">{settings.names.map(name => <li key={name}>{name}</li>)}</ul>
        : <p>No shoutout names configured.</p>}
      <label className="field">
        Twitch logins
        <textarea value={names} rows={3} disabled={busy || confirmClear} aria-describedby="shoutout-names-help"
          onChange={event => setNames(event.target.value)} />
      </label>
      <p className="muted" id="shoutout-names-help">
        Use one login per line, or separate logins with commas or semicolons.
      </p>
      <div className="form-actions">
        <button className="primary" type="button" disabled={busy || confirmClear || !names.trim()}
          onClick={() => void change("add")}>
          Add names
        </button>
        <button className="secondary" type="button" disabled={busy || confirmClear || !names.trim()} onClick={() => void change("remove")}>
          Remove names
        </button>
        <button className="secondary" type="button" disabled={busy || confirmClear || !settings.names.length}
          onClick={() => setConfirmClear(true)}>Remove all names</button>
      </div>
      {confirmClear && <div>
        <p>Remove all {settings.names.length} names from your shoutout list?</p>
        <div className="form-actions">
          <button className="primary" type="button" disabled={busy} onClick={() => void change("removeall")}>Confirm remove all</button>
          <button className="secondary" type="button" disabled={busy} onClick={() => setConfirmClear(false)}>Cancel</button>
        </div>
      </div>}
    </>}
  </Panel>;
}
