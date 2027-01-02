import { useEffect, useRef, useState } from "react";
import type { FormEvent } from "react";
import { Panel } from "./dashboard";

type StreamerSummary = {
  bindingId: string;
  twitchUserId: string;
  login: string;
  reauthorizationRequired: boolean;
  reauthorizationReason: string | null;
  redemptionsCapabilityReady: boolean;
  vipManagementCapabilityReady: boolean;
};

type VipStatus = {
  status: "READY" | "CAPABILITY_MISSING" | "REAUTHORIZATION_REQUIRED" | "RETRYING" | "FAILED" | "TWITCH_DISABLED" | "NO_STREAMER";
  detail: string | null;
  activeManagedVipCount: number;
  pendingGrantRetries: number;
  pendingExpirationRetries: number;
  lastFailureCode: string | null;
  lastFailureMessage: string | null;
  lastFailureAt: string | null;
};

type AvailableReward = {
  rewardId: string;
  title: string;
  cost: number;
  enabled: boolean;
  paused: boolean;
  configured: boolean;
};

type TrackingMode = "FIRST" | "CHECK_IN";

type ConfiguredReward = {
  rewardId: string;
  title: string;
  mode: TrackingMode;
  vipEnabled: boolean;
  requiredCount: number | null;
  durationDays: number | null;
  version: number;
  missingOnTwitch: boolean;
  twitchEnabled: boolean;
  twitchPaused: boolean;
};

type CheckInSettings = {
  guildId: string;
  enrollment: string;
  twitchEnabled: boolean;
  streamerState: "NONE" | "TRANSITIONING" | "ACTIVE";
  streamer: StreamerSummary | null;
  chatStatus: "READY" | "NOT_CONFIGURED" | "DISABLED_BY_ADMIN" | "REAUTHORIZATION_REQUIRED" | "TWITCH_DISABLED";
  chatDetail: string | null;
  eventSubStatus: "ACTIVE" | "PENDING" | "FAILED" | "DISABLED";
  eventSubError: string | null;
  catalogStatus: "AVAILABLE" | "NOT_AFFILIATE" | "REAUTHORIZATION_REQUIRED" | "TWITCH_DISABLED" | "UNAVAILABLE" | "NO_STREAMER";
  catalogMessage: string | null;
  vipStatus: VipStatus;
  availableRewards: AvailableReward[];
  configuredRewards: ConfiguredReward[];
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
      return "Bot is not installed in this guild. Invite it again from Guild to manage Twitch reward tracking.";
    case "not_guild_owner":
      return "Only the current Discord guild owner can manage Twitch reward tracking from the dashboard.";
    case "guild_not_enrolled":
    case "guild_not_active":
      return "No active enrolled guild is available. Review your guild enrollment first.";
    case "stale_enrollment":
      return "Guild enrollment changed. Reload tracked rewards before saving again.";
    case "stale_settings":
      return "Reward tracking settings changed since you loaded them. Refresh and try again.";
    case "no_active_streamer":
      return "Connect an active primary Twitch streamer before configuring tracked rewards.";
    case "streamer_transitioning":
      return "Wait for your primary Twitch streamer transition to finish before changing tracked rewards.";
    case "streamer_changed":
      return "Your active primary Twitch streamer changed. Refresh and try again.";
    case "reauthorization_required":
      return body.message || "Reauthorize your primary Twitch streamer with Channel Points redemption permission.";
    case "not_affiliate":
      return body.message || "Channel Points custom rewards are only available to Twitch Affiliates and Partners.";
    case "already_configured":
      return body.message || "That reward is already configured for tracking.";
    case "reward_limit_reached":
      return body.message || "Too many tracked rewards are configured. Remove unused or deleted rewards first.";
    case "guild_ownership_changed":
      return body.message || "Guild ownership changed since enrollment. Detach or release the guild first.";
    case "reward_not_configured":
      return body.message || "That tracked reward is no longer configured.";
    case "invalid_reward":
      return body.message || "Select a valid Twitch Channel Points reward.";
    case "invalid_required_count":
      return "Required redemptions must be a whole number of at least 1.";
    case "invalid_duration_days":
      return "VIP duration in days must be a whole number of at least 1.";
    case "twitch_disabled":
      return "Twitch integration is currently disabled by the installation administrator.";
    case "twitch_unavailable":
      return body.message || "Twitch is temporarily unavailable. Try again.";
    case "discord_unavailable":
      return "Discord is temporarily unavailable. Try again in a moment.";
    case "storage_unavailable":
      return "Settings storage is temporarily unavailable. Try again.";
    default:
      if (status === 403) return body.message || "Your session or security token changed. Reload the page and try again.";
      if (status === 409) return body.message || "Reward tracking settings changed. Reload and try again.";
      return body.message || fallback;
  }
}

function eventSubBadge(status: CheckInSettings["eventSubStatus"]): { label: string; className: string } {
  switch (status) {
    case "ACTIVE":
      return { label: "EventSub active", className: "connected" };
    case "PENDING":
      return { label: "EventSub syncing", className: "configured" };
    case "FAILED":
      return { label: "EventSub failed", className: "unavailable" };
    case "DISABLED":
      return { label: "EventSub disabled", className: "disabled" };
  }
}

function vipBadge(vipStatus: VipStatus): { label: string; className: string } | null {
  switch (vipStatus.status) {
    case "READY":
      return { label: "VIP ready", className: "connected" };
    case "CAPABILITY_MISSING":
    case "REAUTHORIZATION_REQUIRED":
      return { label: "VIP permission missing", className: "unavailable" };
    case "RETRYING":
      return { label: "VIP retrying", className: "configured" };
    case "FAILED":
      return { label: "VIP action failed", className: "unavailable" };
    case "TWITCH_DISABLED":
      return { label: "VIP paused", className: "disabled" };
    case "NO_STREAMER":
      return null;
  }
}

function rewardBadge(reward: ConfiguredReward): { label: string; className: string } {
  if (reward.missingOnTwitch) return { label: "Deleted on Twitch", className: "unavailable" };
  if (!reward.twitchEnabled) return { label: "Disabled on Twitch", className: "disabled" };
  if (reward.twitchPaused) return { label: "Paused on Twitch", className: "configured" };
  return { label: "Tracking", className: "connected" };
}

function parsePositiveInt(raw: string): number | null {
  const trimmed = raw.trim();
  if (!/^[1-9][0-9]*$/.test(trimmed)) return null;
  const value = Number.parseInt(trimmed, 10);
  return Number.isSafeInteger(value) && value >= 1 && value <= 2_147_483_647 ? value : null;
}

function formatRewardOption(reward: AvailableReward): string {
  const status = reward.paused ? " (paused)" : !reward.enabled ? " (disabled)" : "";
  return `${reward.title} · ${reward.cost} pts${status}`;
}

function TrackingModeField({ mode, onChange, disabled }: {
  mode: TrackingMode;
  onChange: (mode: TrackingMode) => void;
  disabled: boolean;
}) {
  return <label className="field">
    <span>Tracking mode</span>
    <select value={mode} disabled={disabled}
      onChange={event => onChange(event.currentTarget.value as TrackingMode)}>
      <option value="CHECK_IN">Check-in</option>
      <option value="FIRST">FIRST / Leaderboard</option>
    </select>
  </label>;
}

function VipSettingsFields({ vipEnabled, count, days, onVipEnabledChange, onCountChange, onDaysChange, disabled }: {
  vipEnabled: boolean;
  count: string;
  days: string;
  onVipEnabledChange: (enabled: boolean) => void;
  onCountChange: (count: string) => void;
  onDaysChange: (days: string) => void;
  disabled: boolean;
}) {
  return <>
    <label className="toggle">
      <input type="checkbox" disabled={disabled} checked={vipEnabled}
        onChange={event => onVipEnabledChange(event.currentTarget.checked)} />
      Enable VIP rewards
    </label>
    <div className="field-grid">
      <label className="field">
        <span>Required redemptions</span>
        <input type="number" min={1} step={1} required disabled={disabled}
          value={count} onChange={event => onCountChange(event.currentTarget.value)} />
      </label>
      <label className="field">
        <span>VIP duration (days)</span>
        <input type="number" min={1} step={1} required disabled={disabled}
          value={days} onChange={event => onDaysChange(event.currentTarget.value)} />
      </label>
    </div>
    <small className="muted">
      Threshold and duration changes apply to future qualifying redemptions only. Disabling VIP stops new awards while previously earned managed VIPs continue to expire normally.
    </small>
  </>;
}

export function TwitchCheckInPanel({ csrf, onManageGuild, onBusyChange, externalRevision = 0 }: {
  csrf: string;
  onManageGuild: () => void;
  onBusyChange?: (busy: boolean) => void;
  externalRevision?: number;
}) {
  const [guildName, setGuildName] = useState("");
  const [guildState, setGuildState] = useState<"loading" | "none" | "leaving" | "active" | "error">("loading");
  const [settings, setSettings] = useState<CheckInSettings>();
  const [loadError, setLoadError] = useState("");
  const [loadErrorCode, setLoadErrorCode] = useState("");
  const [revision, setRevision] = useState(0);

  const [selectedRewardId, setSelectedRewardId] = useState("");
  const [addMode, setAddMode] = useState<TrackingMode>("CHECK_IN");
  const [addVipEnabled, setAddVipEnabled] = useState(true);
  const [requiredCountInput, setRequiredCountInput] = useState("5");
  const [durationDaysInput, setDurationDaysInput] = useState("7");

  const [editingId, setEditingId] = useState<string | null>(null);
  const [editMode, setEditMode] = useState<TrackingMode>("CHECK_IN");
  const [editVipEnabled, setEditVipEnabled] = useState(true);
  const [editRequiredInput, setEditRequiredInput] = useState("");
  const [editDurationInput, setEditDurationInput] = useState("");
  const [confirmRemoveId, setConfirmRemoveId] = useState<string | null>(null);

  const [busy, setBusy] = useState(false);
  const [actionError, setActionError] = useState("");
  const [notice, setNotice] = useState("");
  const loadGenerationRef = useRef(0);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      onBusyChange?.(false);
    };
  }, [onBusyChange]);

  useEffect(() => {
    let active = true;
    loadGenerationRef.current += 1;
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
          `/dashboard/api/guilds/${encodeURIComponent(current.id)}/settings/twitch/check-in`
        );
        if (!active) return;
        if (response.status === 401) return location.reload();
        if (!response.ok) {
          const body = await readError(response);
          setSettings(undefined);
          setLoadErrorCode(body.code ?? "");
          setLoadError(errorMessage(response.status, body, "Twitch reward tracking settings could not be loaded. Try again."));
          setGuildState("error");
          return;
        }
        const loaded = await response.json() as CheckInSettings;
        if (!active) return;
        setSettings(loaded);
        const selectable = loaded.availableRewards.filter(r => !r.configured);
        setSelectedRewardId(prev => (prev && selectable.some(r => r.rewardId === prev))
          ? prev
          : (selectable[0]?.rewardId ?? ""));
        setGuildState("active");
      } catch {
        if (!active) return;
        setSettings(undefined);
        setLoadErrorCode("");
        setLoadError("Twitch reward tracking settings could not be loaded. Try again.");
        setGuildState("error");
      }
    }
    void load();
    return () => { active = false; };
  }, [revision, externalRevision]);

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

  function applyUpdatedSettings(updated: CheckInSettings) {
    setSettings(updated);
    const selectable = updated.availableRewards.filter(r => !r.configured);
    setSelectedRewardId(prev => (prev && selectable.some(r => r.rewardId === prev))
      ? prev
      : (selectable[0]?.rewardId ?? ""));
  }

  function readVipSettings(mode: TrackingMode, vipEnabled: boolean, countInput: string, daysInput: string) {
    if (mode === "FIRST") return {};
    const requiredCount = parsePositiveInt(countInput);
    if (requiredCount === null) {
      setActionError("Required redemptions must be a whole number of at least 1.");
      return null;
    }
    const durationDays = parsePositiveInt(daysInput);
    if (durationDays === null) {
      setActionError("VIP duration in days must be a whole number of at least 1.");
      return null;
    }
    return { vipEnabled, requiredCount, durationDays };
  }

  async function addReward(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings || !settings.streamer) return;
    if (!selectedRewardId) {
      setActionError("Select a Twitch Channel Points reward.");
      return;
    }
    const vip = readVipSettings(addMode, addVipEnabled, requiredCountInput, durationDaysInput);
    if (!vip) return;
    const chosenTitle = settings.availableRewards.find(r => r.rewardId === selectedRewardId)?.title ?? selectedRewardId;

    const generation = loadGenerationRef.current;
    await runAction(async () => {
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/twitch/check-in`,
        {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-TOKEN": csrf,
          },
          body: JSON.stringify({
            enrollment: settings.enrollment,
            streamerBindingId: settings.streamer!.bindingId,
            rewardId: selectedRewardId,
            mode: addMode,
            ...vip,
          }),
        }
      );
      if (!mountedRef.current) return;
      if (response.status === 401) return location.reload();
      if (generation !== loadGenerationRef.current) {
        setRevision(v => v + 1);
        return;
      }
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not add tracked reward. Try again."));
        return;
      }
      const updated = await response.json() as CheckInSettings;
      if (!mountedRef.current) return;
      if (generation !== loadGenerationRef.current) {
        setRevision(v => v + 1);
        return;
      }
      applyUpdatedSettings(updated);
      setNotice(`Added tracked reward "${chosenTitle}".`);
    }, "Could not add tracked reward. Try again.");
  }

  function startEdit(reward: ConfiguredReward) {
    setActionError("");
    setNotice("");
    setConfirmRemoveId(null);
    setEditingId(reward.rewardId);
    setEditMode(reward.mode);
    setEditVipEnabled(reward.mode === "CHECK_IN" ? reward.vipEnabled : true);
    setEditRequiredInput(String(reward.requiredCount ?? 5));
    setEditDurationInput(String(reward.durationDays ?? 7));
  }

  async function saveEdit(event: FormEvent<HTMLFormElement>, reward: ConfiguredReward) {
    event.preventDefault();
    if (!settings || !settings.streamer) return;
    const vip = readVipSettings(editMode, editVipEnabled, editRequiredInput, editDurationInput);
    if (!vip) return;

    const generation = loadGenerationRef.current;
    await runAction(async () => {
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/twitch/check-in/${encodeURIComponent(reward.rewardId)}`,
        {
          method: "PUT",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-TOKEN": csrf,
          },
          body: JSON.stringify({
            enrollment: settings.enrollment,
            streamerBindingId: settings.streamer!.bindingId,
            version: reward.version,
            mode: editMode,
            ...vip,
          }),
        }
      );
      if (!mountedRef.current) return;
      if (response.status === 401) return location.reload();
      if (generation !== loadGenerationRef.current) {
        setRevision(v => v + 1);
        return;
      }
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not update tracked reward. Try again."));
        return;
      }
      const updated = await response.json() as CheckInSettings;
      if (!mountedRef.current) return;
      if (generation !== loadGenerationRef.current) {
        setRevision(v => v + 1);
        return;
      }
      applyUpdatedSettings(updated);
      setEditingId(null);
      setNotice(`Updated tracked reward "${reward.title}".`);
    }, "Could not update tracked reward. Try again.");
  }

  async function removeReward(reward: ConfiguredReward) {
    if (!settings || !settings.streamer) return;
    const generation = loadGenerationRef.current;
    await runAction(async () => {
      const params = new URLSearchParams({
        enrollment: settings.enrollment,
        streamerBindingId: settings.streamer!.bindingId,
        version: String(reward.version),
      });
      const response = await fetch(
        `/dashboard/api/guilds/${encodeURIComponent(settings.guildId)}/settings/twitch/check-in/${encodeURIComponent(reward.rewardId)}?${params.toString()}`,
        {
          method: "DELETE",
          headers: { "X-CSRF-TOKEN": csrf },
        }
      );
      if (!mountedRef.current) return;
      if (response.status === 401) return location.reload();
      if (generation !== loadGenerationRef.current) {
        setRevision(v => v + 1);
        return;
      }
      if (!response.ok) {
        const body = await readError(response);
        setActionError(errorMessage(response.status, body, "Could not remove tracked reward. Try again."));
        return;
      }
      const updated = await response.json() as CheckInSettings;
      if (!mountedRef.current) return;
      if (generation !== loadGenerationRef.current) {
        setRevision(v => v + 1);
        return;
      }
      applyUpdatedSettings(updated);
      setConfirmRemoveId(null);
      if (editingId === reward.rewardId) setEditingId(null);
      setNotice(`Removed tracked reward "${reward.title}". Historical counts are retained.`);
    }, "Could not remove tracked reward. Try again.");
  }

  if (guildState === "loading") {
    return <Panel title="Reward tracking">
      <p role="status">Loading Twitch reward tracking…</p>
    </Panel>;
  }

  if (guildState === "none") {
    return <Panel title="Reward tracking"
      description="Enroll a Discord guild and connect a primary Twitch streamer to track Channel Points redemptions.">
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "leaving") {
    return <Panel title="Reward tracking" description={`Managed guild: ${guildName}`}>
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
    return <Panel title="Reward tracking" description={guildName ? `Managed guild: ${guildName}` : undefined}>
      <p role="alert" className="form-error">{loadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => setRevision(v => v + 1)}>Try again</button>
        {showManageGuild && <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>}
      </div>
    </Panel>;
  }

  if (settings.streamerState === "NONE" || !settings.streamer) {
    return <Panel title="Reward tracking"
      description={`Track cumulative Twitch Channel Points redemptions for ${guildName}.`}>
      <p className="muted">Connect an active primary Twitch streamer above before configuring tracked rewards.</p>
    </Panel>;
  }

  if (settings.streamerState === "TRANSITIONING") {
    return <Panel title="Reward tracking"
      description={`Track cumulative Twitch Channel Points redemptions for ${guildName}.`}>
      <p role="status" className="muted">
        Wait for your primary Twitch streamer transition to finish before managing tracked rewards.
      </p>
    </Panel>;
  }

  const subBadge = eventSubBadge(settings.eventSubStatus);
  const currentVipBadge = vipBadge(settings.vipStatus);
  const selectableRewards = settings.availableRewards.filter(r => !r.configured);
  const canAdd = settings.twitchEnabled
    && settings.catalogStatus === "AVAILABLE"
    && selectableRewards.length > 0;
  const retryParts: string[] = [];
  if (settings.vipStatus.pendingGrantRetries > 0) {
    retryParts.push(`${settings.vipStatus.pendingGrantRetries} pending VIP ${settings.vipStatus.pendingGrantRetries === 1 ? "grant" : "grants"}`);
  }
  if (settings.vipStatus.pendingExpirationRetries > 0) {
    retryParts.push(`${settings.vipStatus.pendingExpirationRetries} pending VIP ${settings.vipStatus.pendingExpirationRetries === 1 ? "expiration" : "expirations"}`);
  }

  return <Panel title="Reward tracking"
    description={`Track cumulative Twitch Channel Points redemptions for ${settings.streamer.login} (${guildName}).`}>
    <div className="guild-row">
      <div>
        <strong>{settings.streamer.login}</strong>
        <small>
          Twitch ID {settings.streamer.twitchUserId}
          {settings.vipStatus.activeManagedVipCount > 0 && ` · Active managed VIPs: ${settings.vipStatus.activeManagedVipCount}`}
        </small>
      </div>
      <div className="form-actions">
        <span className={`status ${subBadge.className}`}>{subBadge.label}</span>
        {currentVipBadge && <span className={`status ${currentVipBadge.className}`}>{currentVipBadge.label}</span>}
      </div>
    </div>

    {!settings.twitchEnabled && (
      <p className="muted" role="status">
        Twitch integration is currently disabled by the installation administrator. Existing tracked rewards can still be edited or removed.
      </p>
    )}
    {settings.catalogStatus !== "AVAILABLE" && settings.catalogMessage && (
      <p role="alert" className="form-error">{settings.catalogMessage}</p>
    )}
    {settings.eventSubError && settings.eventSubStatus === "FAILED" && (
      <p role="alert" className="form-error">{settings.eventSubError}</p>
    )}
    {(settings.vipStatus.status === "CAPABILITY_MISSING"
      || settings.vipStatus.status === "REAUTHORIZATION_REQUIRED"
      || settings.vipStatus.status === "FAILED")
      && settings.vipStatus.detail && (
      <p role="alert" className="form-error">{settings.vipStatus.detail}</p>
    )}
    {(settings.vipStatus.status === "RETRYING" || retryParts.length > 0) && (
      <p role="status" className="muted">
        {settings.vipStatus.status === "RETRYING" && settings.vipStatus.detail
          ? settings.vipStatus.detail
          : "Pending VIP actions are retrying automatically."}
        {retryParts.length > 0 && ` (${retryParts.join(", ")})`}
      </p>
    )}
    {settings.chatDetail && settings.chatStatus !== "READY" && (
      <p role="status" className="muted">{settings.chatDetail}</p>
    )}
    {actionError && <p role="alert" className="form-error">{actionError}</p>}
    {notice && <p role="status" className="saved">{notice}</p>}

    <div className="form-actions">
      <button className="secondary" type="button" disabled={busy}
        onClick={() => {
          setNotice("");
          setActionError("");
          setRevision(v => v + 1);
        }}>
        Refresh rewards
      </button>
    </div>

    {settings.configuredRewards.length === 0 ? (
      <p className="muted">No tracked rewards are configured for this streamer yet.</p>
    ) : (
      <div className="guild-list">
        {settings.configuredRewards.map(reward => {
          const badge = rewardBadge(reward);
          const isEditing = editingId === reward.rewardId;
          const isConfirmingRemove = confirmRemoveId === reward.rewardId;

          return <div key={reward.rewardId} className="guild-block">
            <div className="guild-row">
              <div>
                <strong>{reward.title}</strong>
                <small>
                  {reward.mode === "FIRST" ? "FIRST / Leaderboard" : <>
                    Check-in · VIP {reward.vipEnabled ? "enabled" : "disabled"} · Threshold: {reward.requiredCount}{" "}
                    {reward.requiredCount === 1 ? "redemption" : "redemptions"} · VIP duration: {reward.durationDays}{" "}
                    {reward.durationDays === 1 ? "day" : "days"}
                  </>}
                </small>
              </div>
              <span className={`status ${badge.className}`}>{badge.label}</span>
            </div>

            {reward.missingOnTwitch && (
              <p role="alert" className="form-error">
                This reward no longer exists on Twitch. Historical redemption counts remain preserved, and you can remove it below.
              </p>
            )}

            {isEditing ? (
              <form onSubmit={event => void saveEdit(event, reward)}>
                <TrackingModeField mode={editMode} onChange={setEditMode} disabled={busy} />
                {editMode === "CHECK_IN" && (
                  <VipSettingsFields vipEnabled={editVipEnabled} count={editRequiredInput} days={editDurationInput}
                    disabled={busy} onVipEnabledChange={setEditVipEnabled}
                    onCountChange={setEditRequiredInput} onDaysChange={setEditDurationInput} />
                )}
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
            ) : (
              <div className="form-actions">
                <button className="secondary" type="button" disabled={busy}
                  onClick={() => startEdit(reward)}>
                  Edit
                </button>
                {!isConfirmingRemove ? (
                  <button className="secondary" type="button" disabled={busy}
                    onClick={() => setConfirmRemoveId(reward.rewardId)}>
                    Remove
                  </button>
                ) : <>
                  <button className="primary" type="button" disabled={busy}
                    onClick={() => void removeReward(reward)}>
                    Confirm remove
                  </button>
                  <button className="secondary" type="button" disabled={busy}
                    onClick={() => setConfirmRemoveId(null)}>
                    Cancel
                  </button>
                </>}
              </div>
            )}
            {isConfirmingRemove && (
              <p className="muted">
                Removing this tracked reward stops future counting while retaining historical per-user totals.
              </p>
            )}
          </div>;
        })}
      </div>
    )}

    <hr />
    <h3>Add reward</h3>
    {settings.catalogStatus === "AVAILABLE" && settings.availableRewards.length === 0 ? (
      <p className="muted">
        No Twitch Channel Points custom rewards were found for {settings.streamer.login}. Create a custom reward in the Twitch Creator Dashboard and refresh.
      </p>
    ) : settings.catalogStatus === "AVAILABLE" && selectableRewards.length === 0 ? (
      <p className="muted">All available Twitch Channel Points custom rewards are already configured.</p>
    ) : (
      <form onSubmit={event => void addReward(event)}>
        <label className="field" htmlFor="twitch-checkin-reward">
          <span>Channel Points reward <span className="field-required" aria-hidden="true">(required)</span></span>
          <select
            id="twitch-checkin-reward"
            name="rewardId"
            required
            disabled={busy || !canAdd}
            value={selectedRewardId}
            onChange={event => setSelectedRewardId(event.currentTarget.value)}
          >
            {selectableRewards.length === 0 && <option value="">No rewards available</option>}
            {selectableRewards.map(reward => (
              <option key={reward.rewardId} value={reward.rewardId}>
                {formatRewardOption(reward)}
              </option>
            ))}
          </select>
        </label>

        <TrackingModeField mode={addMode} onChange={setAddMode} disabled={busy || !canAdd} />
        {addMode === "CHECK_IN" && (
          <VipSettingsFields vipEnabled={addVipEnabled} count={requiredCountInput} days={durationDaysInput}
            disabled={busy || !canAdd} onVipEnabledChange={setAddVipEnabled}
            onCountChange={setRequiredCountInput} onDaysChange={setDurationDaysInput} />
        )}

        <div className="form-actions">
          <button className="primary" type="submit" disabled={busy || !canAdd}>
            {busy ? "Adding…" : "Add reward"}
          </button>
        </div>
      </form>
    )}
  </Panel>;
}
