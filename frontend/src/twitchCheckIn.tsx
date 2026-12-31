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
};

type AvailableReward = {
  rewardId: string;
  title: string;
  cost: number;
  enabled: boolean;
  paused: boolean;
  configured: boolean;
};

type ConfiguredReward = {
  rewardId: string;
  title: string;
  requiredCount: number;
  durationDays: number;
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
      return "Bot is not installed in this guild. Invite it again from Guild to manage Twitch check-in rewards.";
    case "not_guild_owner":
      return "Only the current Discord guild owner can manage Twitch check-in rewards from the dashboard.";
    case "guild_not_enrolled":
    case "guild_not_active":
      return "No active enrolled guild is available. Review your guild enrollment first.";
    case "stale_enrollment":
      return "Guild enrollment changed. Reload check-in rewards before saving again.";
    case "stale_settings":
      return "Check-in reward settings changed since you loaded them. Refresh and try again.";
    case "no_active_streamer":
      return "Connect an active primary Twitch streamer before configuring check-in rewards.";
    case "streamer_transitioning":
      return "Wait for your primary Twitch streamer transition to finish before changing check-in rewards.";
    case "streamer_changed":
      return "Your active primary Twitch streamer changed. Refresh and try again.";
    case "reauthorization_required":
      return body.message || "Reauthorize your primary Twitch streamer with Channel Points redemption permission.";
    case "not_affiliate":
      return body.message || "Channel Points custom rewards are only available to Twitch Affiliates and Partners.";
    case "already_configured":
      return body.message || "That reward is already configured as a check-in reward.";
    case "reward_limit_reached":
      return body.message || "Too many check-in rewards are configured. Remove unused or deleted rewards first.";
    case "guild_ownership_changed":
      return body.message || "Guild ownership changed since enrollment. Detach or release the guild first.";
    case "reward_not_configured":
      return body.message || "That check-in reward is no longer configured.";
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
      if (status === 409) return body.message || "Check-in settings changed. Reload and try again.";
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
  const [requiredCountInput, setRequiredCountInput] = useState("5");
  const [durationDaysInput, setDurationDaysInput] = useState("7");

  const [editingId, setEditingId] = useState<string | null>(null);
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
          setLoadError(errorMessage(response.status, body, "Twitch check-in settings could not be loaded. Try again."));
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
        setLoadError("Twitch check-in settings could not be loaded. Try again.");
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

  async function addReward(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings || !settings.streamer) return;
    if (!selectedRewardId) {
      setActionError("Select a Twitch Channel Points reward.");
      return;
    }
    const requiredCount = parsePositiveInt(requiredCountInput);
    if (requiredCount === null) {
      setActionError("Required redemptions must be a whole number of at least 1.");
      return;
    }
    const durationDays = parsePositiveInt(durationDaysInput);
    if (durationDays === null) {
      setActionError("VIP duration in days must be a whole number of at least 1.");
      return;
    }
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
            requiredCount,
            durationDays,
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
        setActionError(errorMessage(response.status, body, "Could not add check-in reward. Try again."));
        return;
      }
      const updated = await response.json() as CheckInSettings;
      if (!mountedRef.current) return;
      if (generation !== loadGenerationRef.current) {
        setRevision(v => v + 1);
        return;
      }
      applyUpdatedSettings(updated);
      setNotice(`Added check-in reward "${chosenTitle}".`);
    }, "Could not add check-in reward. Try again.");
  }

  function startEdit(reward: ConfiguredReward) {
    setActionError("");
    setNotice("");
    setConfirmRemoveId(null);
    setEditingId(reward.rewardId);
    setEditRequiredInput(String(reward.requiredCount));
    setEditDurationInput(String(reward.durationDays));
  }

  async function saveEdit(event: FormEvent<HTMLFormElement>, reward: ConfiguredReward) {
    event.preventDefault();
    if (!settings || !settings.streamer) return;
    const requiredCount = parsePositiveInt(editRequiredInput);
    if (requiredCount === null) {
      setActionError("Required redemptions must be a whole number of at least 1.");
      return;
    }
    const durationDays = parsePositiveInt(editDurationInput);
    if (durationDays === null) {
      setActionError("VIP duration in days must be a whole number of at least 1.");
      return;
    }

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
            requiredCount,
            durationDays,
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
        setActionError(errorMessage(response.status, body, "Could not update check-in reward. Try again."));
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
      setNotice(`Updated check-in reward "${reward.title}".`);
    }, "Could not update check-in reward. Try again.");
  }

  async function removeReward(reward: ConfiguredReward) {
    if (!settings || !settings.streamer) return;
    const generation = loadGenerationRef.current;
    await runAction(async () => {
      const params = new URLSearchParams({
        enrollment: settings.enrollment,
        streamerBindingId: settings.streamer!.bindingId,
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
        setActionError(errorMessage(response.status, body, "Could not remove check-in reward. Try again."));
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
      setNotice(`Removed check-in reward "${reward.title}". Historical counts are retained.`);
    }, "Could not remove check-in reward. Try again.");
  }

  if (guildState === "loading") {
    return <Panel title="Check-in rewards">
      <p role="status">Loading Twitch check-in rewards…</p>
    </Panel>;
  }

  if (guildState === "none") {
    return <Panel title="Check-in rewards"
      description="Enroll a Discord guild and connect a primary Twitch streamer to track Channel Points check-in redemptions.">
      <div className="form-actions">
        <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>
      </div>
    </Panel>;
  }

  if (guildState === "leaving") {
    return <Panel title="Check-in rewards" description={`Managed guild: ${guildName}`}>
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
    return <Panel title="Check-in rewards" description={guildName ? `Managed guild: ${guildName}` : undefined}>
      <p role="alert" className="form-error">{loadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => setRevision(v => v + 1)}>Try again</button>
        {showManageGuild && <button className="primary" type="button" onClick={onManageGuild}>Manage guild</button>}
      </div>
    </Panel>;
  }

  if (settings.streamerState === "NONE" || !settings.streamer) {
    return <Panel title="Check-in rewards"
      description={`Track cumulative Twitch Channel Points check-in redemptions for ${guildName}.`}>
      <p className="muted">Connect an active primary Twitch streamer above before configuring check-in rewards.</p>
    </Panel>;
  }

  if (settings.streamerState === "TRANSITIONING") {
    return <Panel title="Check-in rewards"
      description={`Track cumulative Twitch Channel Points check-in redemptions for ${guildName}.`}>
      <p role="status" className="muted">
        Wait for your primary Twitch streamer transition to finish before managing check-in rewards.
      </p>
    </Panel>;
  }

  const subBadge = eventSubBadge(settings.eventSubStatus);
  const selectableRewards = settings.availableRewards.filter(r => !r.configured);
  const canAdd = settings.twitchEnabled
    && settings.catalogStatus === "AVAILABLE"
    && selectableRewards.length > 0;

  return <Panel title="Check-in rewards"
    description={`Track cumulative Twitch Channel Points check-in redemptions for ${settings.streamer.login} (${guildName}).`}>
    <div className="guild-row">
      <div>
        <strong>{settings.streamer.login}</strong>
        <small>Twitch ID {settings.streamer.twitchUserId}</small>
      </div>
      <span className={`status ${subBadge.className}`}>{subBadge.label}</span>
    </div>

    {!settings.twitchEnabled && (
      <p className="muted" role="status">
        Twitch integration is currently disabled by the installation administrator. Existing check-in rewards can still be edited or removed.
      </p>
    )}
    {settings.catalogStatus !== "AVAILABLE" && settings.catalogMessage && (
      <p role="alert" className="form-error">{settings.catalogMessage}</p>
    )}
    {settings.eventSubError && settings.eventSubStatus === "FAILED" && (
      <p role="alert" className="form-error">{settings.eventSubError}</p>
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
      <p className="muted">No check-in rewards are configured for this streamer yet.</p>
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
                  Reward ID {reward.rewardId} · Threshold: {reward.requiredCount}{" "}
                  {reward.requiredCount === 1 ? "redemption" : "redemptions"} · VIP duration: {reward.durationDays}{" "}
                  {reward.durationDays === 1 ? "day" : "days"}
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
                <div className="field-grid">
                  <label className="field" htmlFor={`edit-checkin-required-${reward.rewardId}`}>
                    <span>Required redemptions</span>
                    <input
                      id={`edit-checkin-required-${reward.rewardId}`}
                      type="number"
                      min={1}
                      step={1}
                      required
                      disabled={busy}
                      value={editRequiredInput}
                      onChange={event => setEditRequiredInput(event.currentTarget.value)}
                    />
                  </label>
                  <label className="field" htmlFor={`edit-checkin-duration-${reward.rewardId}`}>
                    <span>VIP duration (days)</span>
                    <input
                      id={`edit-checkin-duration-${reward.rewardId}`}
                      type="number"
                      min={1}
                      step={1}
                      required
                      disabled={busy}
                      value={editDurationInput}
                      onChange={event => setEditDurationInput(event.currentTarget.value)}
                    />
                  </label>
                </div>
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
                Removing this check-in reward stops future counting while retaining historical per-user totals.
              </p>
            )}
          </div>;
        })}
      </div>
    )}

    <hr />
    <h3>Add check-in reward</h3>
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

        <div className="field-grid">
          <label className="field" htmlFor="twitch-checkin-required">
            <span>Required redemptions <span className="field-required" aria-hidden="true">(required)</span></span>
            <input
              id="twitch-checkin-required"
              name="requiredCount"
              type="number"
              min={1}
              step={1}
              required
              disabled={busy || !canAdd}
              value={requiredCountInput}
              onChange={event => setRequiredCountInput(event.currentTarget.value)}
            />
          </label>

          <label className="field" htmlFor="twitch-checkin-duration">
            <span>VIP duration (days) <span className="field-required" aria-hidden="true">(required)</span></span>
            <input
              id="twitch-checkin-duration"
              name="durationDays"
              type="number"
              min={1}
              step={1}
              required
              disabled={busy || !canAdd}
              value={durationDaysInput}
              onChange={event => setDurationDaysInput(event.currentTarget.value)}
            />
          </label>
        </div>

        <div className="form-actions">
          <button className="primary" type="submit" disabled={busy || !canAdd}>
            {busy ? "Adding…" : "Add check-in reward"}
          </button>
        </div>
      </form>
    )}
  </Panel>;
}
