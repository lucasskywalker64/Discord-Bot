import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";

type VoiceChannel = { id: string; name: string };
type GeneralSettings = {
  guildId: string;
  enrollment: string;
  memberCountChannelId: string | null;
  memberCountChannelMissing: boolean;
  voiceChannels: VoiceChannel[];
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
      return "Bot is not installed in this guild. Invite it again from Guild to manage settings.";
    case "not_guild_owner":
      return "Only the current Discord guild owner can read or change general settings.";
    case "guild_not_enrolled":
    case "guild_not_active":
      return "No active enrolled guild is available. Review your guild enrollment first.";
    case "stale_enrollment":
      return "Guild enrollment changed. Reload general settings before saving again.";
    case "invalid_channel":
      return "Choose an existing voice channel in this guild.";
    case "discord_unavailable":
      return "Discord is temporarily unavailable. Try again in a moment.";
    case "storage_unavailable":
      return "Settings storage is temporarily unavailable. Try again.";
    default:
      if (status === 403) return body.message || "Your session or security token changed. Reload the page and try again.";
      if (status === 409) return "Guild state changed. Reload and try again.";
      return body.message || fallback;
  }
}

export function GeneralSettingsPanel({ csrf, onManageGuild, onBusyChange }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const [guildName, setGuildName] = useState("");
  const [guildState, setGuildState] = useState<"loading" | "none" | "leaving" | "active" | "error">("loading");
  const [settings, setSettings] = useState<GeneralSettings>();
  const [selected, setSelected] = useState("");
  const [loadError, setLoadError] = useState("");
  const [loadErrorCode, setLoadErrorCode] = useState("");
  const [saveError, setSaveError] = useState("");
  const [saved, setSaved] = useState("");
  const [saving, setSaving] = useState(false);
  const [revision, setRevision] = useState(0);

  useEffect(() => {
    let active = true;
    async function load() {
      setGuildState("loading");
      setLoadError("");
      setLoadErrorCode("");
      setSaveError("");
      setSaved("");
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
        const settingsResponse = await fetch(`/dashboard/api/guilds/${encodeURIComponent(current.id)}/settings/general`);
        if (!active) return;
        if (settingsResponse.status === 401) return location.reload();
        if (!settingsResponse.ok) {
          const body = await readError(settingsResponse);
          setSettings(undefined);
          setLoadErrorCode(body.code ?? "");
          setLoadError(errorMessage(settingsResponse.status, body, "General settings could not be loaded. Try again."));
          setGuildState("error");
          return;
        }
        const loaded = await settingsResponse.json() as GeneralSettings;
        if (!active) return;
        setSettings(loaded);
        setSelected(loaded.memberCountChannelId ?? "");
        setGuildState("active");
      } catch {
        if (!active) return;
        setSettings(undefined);
        setLoadErrorCode("");
        setLoadError("General settings could not be loaded. Try again.");
        setGuildState("error");
      }
    }
    void load();
    return () => { active = false; };
  }, [revision]);

  useEffect(() => () => onBusyChange?.(false), [onBusyChange]);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings) return;
    setSaving(true);
    onBusyChange?.(true);
    setSaveError("");
    setSaved("");
    try {
      const response = await fetch(`/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/general`, {
        method: "PUT",
        headers: {
          "Content-Type": "application/json",
          "X-CSRF-TOKEN": csrf,
        },
        body: JSON.stringify({
          enrollment: settings.enrollment,
          memberCountChannelId: selected === "" ? null : selected,
        }),
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setSaveError(errorMessage(response.status, body, "General settings could not be saved. Try again."));
        return;
      }
      const updated = await response.json() as GeneralSettings;
      setSettings(updated);
      setSelected(updated.memberCountChannelId ?? "");
      setSaved(updated.memberCountChannelId ? "Member-count voice channel saved." : "Member-count voice channel cleared.");
    } catch {
      setSaveError("General settings could not be saved. Try again.");
    } finally {
      setSaving(false);
      onBusyChange?.(false);
    }
  }

  if (guildState === "loading") {
    return <Panel title="Member-count channel"><p role="status">Loading general settings…</p></Panel>;
  }

  if (guildState === "none") {
    return <Panel title="Member-count channel" description="Enroll a Discord guild before configuring general settings.">
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "leaving") {
    return <Panel title="Member-count channel" description={`Managed guild: ${guildName}`}>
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
    return <Panel title="Member-count channel" description={guildName ? `Managed guild: ${guildName}` : undefined}>
      <p role="alert" className="form-error">{loadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => setRevision(value => value + 1)}>Try again</button>
        {showManageGuild && <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>}
      </div>
    </Panel>;
  }

  const currentStored = settings.memberCountChannelId ?? "";
  const hasChanges = selected !== currentStored;
  const configuredChannel = settings.memberCountChannelId
    ? settings.voiceChannels.find(channel => channel.id === settings.memberCountChannelId)
    : undefined;

  return <Panel title="Member-count channel"
    description={`Configure the voice channel stored for ${guildName}. Leave it unset or choose a voice channel from this guild.`}>
    {settings.memberCountChannelId === null ? (
      <p className="muted" role="status">Current setting: <strong>Not set</strong></p>
    ) : settings.memberCountChannelMissing ? (
      <p role="alert" className="form-error">
        Stored voice channel ({settings.memberCountChannelId}) no longer exists in Discord. Choose a replacement voice channel or select Not set.
      </p>
    ) : (
      <p className="muted" role="status">
        Current setting: <strong>{configuredChannel?.name ?? settings.memberCountChannelId}</strong> ({settings.memberCountChannelId})
      </p>
    )}
    <form onSubmit={save}>
      <label className="field" htmlFor="memberCountChannelId">
        <span>Member-count voice channel</span>
        <select id="memberCountChannelId" name="memberCountChannelId" value={selected}
          disabled={saving} onChange={event => {
            setSelected(event.currentTarget.value);
            setSaved("");
            setSaveError("");
          }}>
          <option value="">Not set</option>
          {settings.memberCountChannelMissing && settings.memberCountChannelId && (
            <option value={settings.memberCountChannelId} disabled>
              Unavailable channel ({settings.memberCountChannelId})
            </option>
          )}
          {settings.voiceChannels.map(channel => (
            <option key={channel.id} value={channel.id}>{channel.name}</option>
          ))}
        </select>
      </label>
      {settings.voiceChannels.length === 0 && (
        <p className="muted">No voice channels were found in this guild.</p>
      )}
      {saveError && <p role="alert" className="form-error">{saveError}</p>}
      <div className="form-actions">
        <button className="primary" type="submit" disabled={saving || !hasChanges}>
          {saving ? "Saving…" : "Save"}
        </button>
        <button className="secondary" type="button" disabled={saving}
          onClick={() => setRevision(value => value + 1)}>Refresh channels</button>
        {saved && <span role="status" className="saved">{saved}</span>}
      </div>
    </form>
  </Panel>;
}
