import { useEffect, useRef, useState } from "react";
import { Panel } from "./dashboard";

type Capability = { id: string; label: string; ready: boolean };
type Identity = { userId: string; login: string };
type Cancellation = { operation: string; reason: string; occurredAt: string };
type Link = {
  bindingId: string;
  userId: string;
  login: string;
  state: "ACTIVE" | "DEACTIVATING" | "PENDING_ACTIVATION" | "ACTIVATING";
  reauthorizationRequired: boolean;
  reauthorizationReason: string | null;
  problem: string | null;
  deadline: string | null;
  capabilities: Capability[];
};
type ChatAssignment = {
  assignmentId: string;
  streamerBindingId: string;
  mode: "STREAMER" | "PRIVATE" | "SHARED";
  userId: string;
  login: string;
  channelUserId: string;
  channelLogin: string;
  disabledByAdministrator: boolean;
  reauthorizationRequired: boolean;
  reauthorizationReason: string | null;
  capabilities: Capability[];
};
type SharedChatOption = {
  configured: boolean;
  enabled: boolean;
  available: boolean;
  userId: string | null;
  login: string | null;
  reauthorizationRequired: boolean;
};
type ChatNotice = { reason: string; occurredAt: string };
type Overview = {
  twitchAvailable: boolean;
  current: Link | null;
  pending: Link | null;
  chat: ChatAssignment | null;
  sharedChat: SharedChatOption;
  chatNotice: ChatNotice | null;
  hasPendingConfirmation: boolean;
  lastCancellation: Cancellation | null;
};
type PendingConfirmation = {
  confirmation: string;
  purpose: "LINK" | "REPLACE" | "CHAT_STREAMER" | "CHAT_PRIVATE";
  chatMode: "STREAMER" | "PRIVATE" | null;
  current: Identity | null;
  channel: Identity | null;
  proposed: Identity;
  capabilities: Capability[];
};
type ErrorBody = { code?: string; message?: string };

const outcomeMessages = new Map<string, string>([
  ["expired", "This Twitch authorization attempt expired or was already used. Start again."],
  ["rejected", "Twitch authorization did not complete. Try again."],
  ["unavailable", "Twitch is currently disabled in this installation."],
  ["missing_scopes", "Twitch did not grant all required streamer permissions. Try authorizing again."],
  ["chat_missing_scopes", "Twitch did not grant all required chat permissions. Try authorizing again."],
  ["mismatched_reauth", "Sign in with the same Twitch account to reauthorize your current connection."],
  ["same_identity", "That Twitch account is already linked. Use Reauthorize to refresh it, or sign in to a different Twitch account to replace it."],
  ["occupied", "That Twitch account is already linked to another dashboard account."],
  ["already_linked", "A Twitch streamer is already linked to this account."],
  ["deactivating", "Your previous Twitch streamer is still disconnecting. Wait for completion before starting a new change."],
  ["not_owner", "Only the current Discord owner of your enrolled guild can change its linked Twitch streamer."],
  ["bot_absent", "Bot is not installed in your enrolled guild. Invite it again or detach the guild before changing its Twitch streamer."],
  ["discord_unavailable", "Discord is temporarily unavailable while verifying guild ownership. Try again."],
  ["no_active_streamer", "Connect an active primary Twitch streamer before configuring a chat account."],
  ["no_chat_assignment", "No Twitch chat account is assigned to this account."],
  ["already_streamer_chat", "Your connected streamer is already assigned for chat. Use Reauthorize to refresh it."],
  ["streamer_changed", "Your active primary Twitch streamer changed. Review your connection and try again."],
  ["chat_streamer_mismatch", "Sign in with your connected primary Twitch streamer to use streamer chat."],
  ["chat_same_as_streamer", "That Twitch account is your connected streamer. Choose Streamer chat to use it for chat."],
  ["chat_same_identity", "That Twitch account is already assigned as your private chat account. Use Reauthorize to refresh it, or sign in to a different Twitch account."],
]);

function reasonText(reason: string | null, roleLabel: string) {
  switch (reason) {
    case "CLIENT_CHANGED":
      return `The administrator updated the Twitch application credentials. Reauthorize to resume ${roleLabel}.`;
    case "IDENTITY_MISMATCH":
      return `Twitch validation did not match the assigned Twitch account. Reauthorize to resume ${roleLabel}.`;
    case "REVOKED":
      return `Twitch access was revoked or expired permanently. Reauthorize to resume ${roleLabel}.`;
    default:
      return `Reauthorization is required to resume ${roleLabel}.`;
  }
}

function problemText(problem: string | null) {
  switch (problem) {
    case "TEARDOWN_FAILED":
      return "Stopping previous streamer work failed temporarily. The bot will retry automatically.";
    case "ACTIVATION_FAILED":
      return "Activating the new streamer failed temporarily. The bot will retry automatically.";
    case "DISCORD_UNAVAILABLE":
      return "Discord is temporarily unavailable while verifying guild ownership. The bot will retry automatically.";
    default:
      return null;
  }
}

function cancellationText(cancellation: Cancellation) {
  const action = cancellation.operation === "REPLACE" ? "Twitch streamer replacement" : "Twitch streamer connection";
  switch (cancellation.reason) {
    case "OWNERSHIP_LOST":
      return `Your ${action} was cancelled because your account no longer owns the enrolled Discord guild.`;
    case "BOT_ABSENT":
      return `Your ${action} was cancelled because the bot is not installed in the enrolled Discord guild.`;
    case "EXPIRED":
      return `Your pending ${action} expired after 24 hours without progress.`;
    default:
      return `Your ${action} was cancelled.`;
  }
}

function stateBadge(link: Link): { label: string; className: string } {
  if (link.state === "DEACTIVATING") return { label: "Disconnecting", className: "configured" };
  if (link.state === "PENDING_ACTIVATION") return { label: "Waiting to activate", className: "configured" };
  if (link.state === "ACTIVATING") return { label: "Activating", className: "configured" };
  if (link.reauthorizationRequired) return { label: "Reauthorization required", className: "unavailable" };
  return { label: "Connected", className: "connected" };
}

function chatModeLabel(mode: "STREAMER" | "PRIVATE" | "SHARED") {
  if (mode === "STREAMER") return "Streamer chat";
  if (mode === "PRIVATE") return "Private chat";
  return "Administrator-provided chat";
}

function chatBadge(chat: ChatAssignment): { label: string; className: string } {
  if (chat.disabledByAdministrator) return { label: "Disabled by administrator", className: "disabled" };
  if (chat.reauthorizationRequired) return { label: "Reauthorization required", className: "unavailable" };
  return { label: "Connected", className: "connected" };
}

function sharedUnavailableMessage(sharedChat: SharedChatOption) {
  if (!sharedChat.configured) {
    return "Administrator-provided chat account is not configured by the administrator.";
  }
  if (!sharedChat.enabled) {
    return "Administrator-provided chat account is currently disabled by the administrator.";
  }
  if (sharedChat.reauthorizationRequired) {
    return "Administrator-provided chat account requires administrator reauthorization.";
  }
  return null;
}

function isChatConfirmation(confirmation: PendingConfirmation) {
  return confirmation.purpose === "CHAT_STREAMER" || confirmation.purpose === "CHAT_PRIVATE";
}

function confirmTitle(confirmation: PendingConfirmation) {
  if (isChatConfirmation(confirmation)) {
    return confirmation.current ? "Confirm Twitch chat switch" : "Confirm Twitch chat account";
  }
  return confirmation.purpose === "REPLACE" ? "Confirm Twitch streamer replacement" : "Confirm Twitch streamer";
}

async function readError(response: Response): Promise<ErrorBody> {
  try {
    return await response.json() as ErrorBody;
  } catch {
    return {};
  }
}

function clearTwitchQuery() {
  if (location.search.includes("twitch=") || location.search.includes("section=twitch")) {
    history.replaceState(null, "", location.pathname);
  }
}

function initialNoticeFor(outcome: string | null) {
  if (outcome === "reauthorized") return "Twitch authorization refreshed.";
  if (outcome === "chat_reauthorized") return "Twitch chat authorization refreshed.";
  return "";
}

function initialErrorFor(outcome: string | null) {
  if (!outcome || outcome === "confirm" || outcome === "reauthorized" || outcome === "chat_reauthorized") {
    return "";
  }
  return outcomeMessages.get(outcome) ?? "";
}

export function TwitchPanel({ csrf, initialOutcome, onClearOutcome, onBusyChange, onStateChange }: {
  csrf: string;
  initialOutcome: string | null;
  onClearOutcome?: () => void;
  onBusyChange?: (busy: boolean) => void;
  onStateChange?: () => void;
}) {
  const [overview, setOverview] = useState<Overview>();
  const [confirmation, setConfirmation] = useState<PendingConfirmation>();
  const [pendingLoadError, setPendingLoadError] = useState("");
  const [confirmingDetach, setConfirmingDetach] = useState(false);
  const [confirmingChatDetach, setConfirmingChatDetach] = useState(false);
  const [confirmingShared, setConfirmingShared] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(() => initialErrorFor(initialOutcome));
  const [notice, setNotice] = useState(() => initialNoticeFor(initialOutcome));
  const [reloadTick, setReloadTick] = useState(0);
  const initialOutcomeRef = useRef(initialOutcome);
  const clearOutcomeRef = useRef(onClearOutcome);
  const onStateChangeRef = useRef(onStateChange);
  const confirmationEpochRef = useRef(0);

  useEffect(() => {
    clearOutcomeRef.current = onClearOutcome;
  }, [onClearOutcome]);

  useEffect(() => {
    onStateChangeRef.current = onStateChange;
  }, [onStateChange]);

  const inTransition = Boolean(
    overview && (overview.current?.state === "DEACTIVATING" || overview.pending !== null)
  );

  useEffect(() => () => onBusyChange?.(false), [onBusyChange]);

  useEffect(() => {
    let active = true;
    async function load() {
      setConfirmingDetach(false);
      setConfirmingChatDetach(false);
      setConfirmingShared(false);
      setPendingLoadError("");
      try {
        const response = await fetch("/dashboard/api/twitch");
        if (!active) return;
        if (response.status === 401) return location.reload();
        if (!response.ok) throw new Error();
        const data = await response.json() as Overview;
        if (!active) return;
        setOverview(data);

        const outcomeOnMount = initialOutcomeRef.current;
        if (outcomeOnMount && outcomeOnMount !== "confirm") {
          initialOutcomeRef.current = null;
          clearTwitchQuery();
          clearOutcomeRef.current?.();
        }

        if (data.hasPendingConfirmation || outcomeOnMount === "confirm") {
          const loadEpoch = confirmationEpochRef.current;
          try {
            const pendingResponse = await fetch("/dashboard/api/twitch/pending-confirmation");
            if (!active || confirmationEpochRef.current !== loadEpoch) return;
            if (pendingResponse.status === 401) return location.reload();
            if (pendingResponse.ok) {
              const staged = await pendingResponse.json() as PendingConfirmation;
              if (!active || confirmationEpochRef.current !== loadEpoch) return;
              initialOutcomeRef.current = null;
              setConfirmation(staged);
            } else if (pendingResponse.status === 410) {
              initialOutcomeRef.current = null;
              setConfirmation(undefined);
              if (outcomeOnMount === "confirm") {
                setError(outcomeMessages.get("expired")!);
                clearTwitchQuery();
                clearOutcomeRef.current?.();
              }
            } else {
              setConfirmation(undefined);
              setPendingLoadError("The staged Twitch confirmation could not be loaded right now. Try again.");
            }
          } catch {
            if (!active || confirmationEpochRef.current !== loadEpoch) return;
            setConfirmation(undefined);
            setPendingLoadError("The staged Twitch confirmation could not be loaded right now. Try again.");
          }
        } else {
          setConfirmation(undefined);
        }
      } catch {
        if (active) setError("Twitch settings could not be loaded. Try again.");
      }
    }
    void load();
    return () => { active = false; };
  }, [reloadTick]);

  useEffect(() => {
    if (!inTransition) return;
    let active = true;
    let timer: number | undefined;
    async function poll() {
      try {
        const response = await fetch("/dashboard/api/twitch");
        if (!active) return;
        if (response.status === 401) return location.reload();
        if (response.ok) {
          const next = await response.json() as Overview;
          if (!active) return;
          setOverview(next);
          if (!(next.current?.state === "DEACTIVATING" || next.pending !== null)) {
            onStateChangeRef.current?.();
            return;
          }
        }
      } catch {
        // Keep polling on transient failures.
      }
      if (active) {
        timer = window.setTimeout(() => void poll(), 1500);
      }
    }
    timer = window.setTimeout(() => void poll(), 1500);
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, [inTransition]);

  async function runAction(action: () => Promise<void>, fallbackError: string) {
    setBusy(true);
    onBusyChange?.(true);
    setError("");
    setNotice("");
    try {
      await action();
    } catch {
      setError(fallbackError);
    } finally {
      setBusy(false);
      onBusyChange?.(false);
    }
  }

  async function confirmStaged() {
    if (!confirmation) return;
    const purpose = confirmation.purpose;
    const hadPreviousChat = confirmation.current !== null;
    await runAction(async () => {
      const response = await fetch("/dashboard/api/twitch/confirm", {
        method: "POST",
        headers: { "X-CSRF-TOKEN": csrf },
        body: new URLSearchParams({ confirmation: confirmation.confirmation }),
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setConfirmation(undefined);
        setConfirmingDetach(false);
        setConfirmingChatDetach(false);
        setConfirmingShared(false);
        clearTwitchQuery();
        onClearOutcome?.();
        setError(body.message ?? "Could not confirm the Twitch change. Try again.");
        setReloadTick(v => v + 1);
        return;
      }
      confirmationEpochRef.current += 1;
      const updated = await response.json() as Overview;
      setOverview(updated);
      setConfirmation(undefined);
      setConfirmingDetach(false);
      setConfirmingChatDetach(false);
      setConfirmingShared(false);
      clearTwitchQuery();
      onClearOutcome?.();
      onStateChange?.();
      if (purpose === "CHAT_STREAMER") {
        setNotice(hadPreviousChat ? "Switched to streamer chat." : "Streamer chat account assigned.");
      } else if (purpose === "CHAT_PRIVATE") {
        setNotice(hadPreviousChat ? "Private Twitch chat account updated." : "Private Twitch chat account assigned.");
      } else if (purpose === "REPLACE") {
        if (updated.current?.state === "ACTIVE" && !updated.pending) {
          setNotice("Primary Twitch streamer replaced.");
        } else if (updated.pending) {
          setNotice("Primary Twitch streamer replacement confirmed. Waiting to finish switching.");
        }
      } else if (updated.current?.state === "ACTIVE") {
        setNotice("Primary Twitch streamer connected.");
      } else if (updated.pending) {
        setNotice("Primary Twitch streamer connection confirmed. Waiting to finish activation.");
      }
    }, "Could not confirm the Twitch change. Try again.");
  }

  async function discardStaged() {
    if (!confirmation) return;
    await runAction(async () => {
      const response = await fetch("/dashboard/api/twitch/discard", {
        method: "POST",
        headers: { "X-CSRF-TOKEN": csrf },
        body: new URLSearchParams({ confirmation: confirmation.confirmation }),
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        setError("Could not discard the staged Twitch change. Try again.");
        return;
      }
      confirmationEpochRef.current += 1;
      setConfirmation(undefined);
      clearTwitchQuery();
      onClearOutcome?.();
      setNotice("Staged Twitch change discarded.");
    }, "Could not discard the staged Twitch change. Try again.");
  }

  async function startOAuth(action: "link" | "reauthorize" | "replace" | "chat/streamer" | "chat/private" | "chat/reauthorize") {
    await runAction(async () => {
      const response = await fetch(`/dashboard/api/twitch/${action}`, {
        method: "POST",
        headers: { "X-CSRF-TOKEN": csrf },
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setError(body.message ?? "Twitch authorization could not be started.");
        setReloadTick(v => v + 1);
        return;
      }
      const body = await response.json() as { authorizeUrl: string };
      location.assign(body.authorizeUrl);
    }, "Twitch authorization could not be started. Try again.");
  }

  async function postOverview(path: string, successNotice: string, params?: Record<string, string>) {
    await runAction(async () => {
      const response = await fetch(`/dashboard/api/twitch/${path}`, {
        method: "POST",
        headers: { "X-CSRF-TOKEN": csrf },
        body: params ? new URLSearchParams(params) : undefined,
      });
      if (response.status === 401) return location.reload();
      if (!response.ok) {
        const body = await readError(response);
        setConfirmingDetach(false);
        setConfirmingChatDetach(false);
        setConfirmingShared(false);
        setError(body.message ?? "The Twitch action could not be completed.");
        setReloadTick(v => v + 1);
        return;
      }
      const updated = await response.json() as Overview;
      setOverview(updated);
      if (!updated.hasPendingConfirmation) {
        confirmationEpochRef.current += 1;
        setConfirmation(undefined);
        clearTwitchQuery();
        onClearOutcome?.();
      }
      setConfirmingDetach(false);
      setConfirmingChatDetach(false);
      setConfirmingShared(false);
      setNotice(successNotice);
      onStateChange?.();
    }, "The Twitch action could not be completed. Try again.");
  }

  if (!overview) {
    return <Panel title="Primary Twitch streamer">
      {error ? <>
        <p role="alert" className="form-error">{error}</p>
        <button className="secondary" type="button" onClick={() => {
          setError("");
          setReloadTick(v => v + 1);
        }}>Try again</button>
      </> : <p role="status">Loading Twitch connection…</p>}
    </Panel>;
  }

  const current = overview.current;
  const pending = overview.pending;
  const chat = overview.chat;
  const canManageCurrent = Boolean(current && current.state === "ACTIVE" && !pending);

  return <>
    {error && <p role="alert" className="form-error">{error}</p>}
    {pendingLoadError && <div role="alert" className="form-error">
      <p>{pendingLoadError}</p>
      <div className="form-actions">
        <button className="secondary" type="button" onClick={() => {
          setPendingLoadError("");
          setReloadTick(v => v + 1);
        }}>Try again</button>
      </div>
    </div>}
    {overview.lastCancellation && !current && !pending && (
      <p role="alert" className="form-error">{cancellationText(overview.lastCancellation)}</p>
    )}
    {notice && <p role="status" className="saved">{notice}</p>}

    {confirmation && <Panel title={confirmTitle(confirmation)}
      description={isChatConfirmation(confirmation)
        ? "Review the verified chat sender, target streamer channel, and permissions before applying this change."
        : "Review the verified Twitch identity and capabilities before applying this change."}>
      {isChatConfirmation(confirmation) ? <>
        {confirmation.chatMode && (
          <p>Chat mode: <strong>{chatModeLabel(confirmation.chatMode)}</strong></p>
        )}
        {confirmation.current && (
          <p>Current chat sender: <strong>{confirmation.current.login}</strong> ({confirmation.current.userId})</p>
        )}
        <p>Verified chat sender: <strong>{confirmation.proposed.login}</strong> ({confirmation.proposed.userId})</p>
        {confirmation.channel && (
          <p>Target channel: <strong>{confirmation.channel.login}</strong> ({confirmation.channel.userId})</p>
        )}
      </> : <>
        {confirmation.current && (
          <p>Current streamer: <strong>{confirmation.current.login}</strong> ({confirmation.current.userId})</p>
        )}
        <p>Verified Twitch account: <strong>{confirmation.proposed.login}</strong> ({confirmation.proposed.userId})</p>
      </>}
      <dl className="integrations">
        {confirmation.capabilities.map(cap => (
          <div key={cap.id}>
            <dt>{cap.label}<span className={`status ${cap.ready ? "connected" : "unavailable"}`}>
              {cap.ready ? "Ready" : "Missing"}
            </span></dt>
          </div>
        ))}
      </dl>
      {confirmation.purpose === "REPLACE" && (
        <p className="muted">
          Confirming stops streamer-specific work for {confirmation.current?.login ?? "your current streamer"} before
          activating {confirmation.proposed.login}, and clears any existing chat assignment. Historical rewards, VIP
          records, and audits stay under the original streamer ID.
        </p>
      )}
      {confirmation.purpose === "CHAT_STREAMER" && (
        <p className="muted">
          Your connected streamer will fill both streamer and chat roles using one shared Twitch grant.
        </p>
      )}
      {confirmation.purpose === "CHAT_PRIVATE" && confirmation.current && (
        <p className="muted">
          Confirming switches your chat sender to {confirmation.proposed.login}. Any Twitch grant still used by your
          primary streamer stays intact.
        </p>
      )}
      <div className="form-actions">
        <button className="primary" type="button" disabled={busy} onClick={() => void confirmStaged()}>
          Confirm
        </button>
        <button className="secondary" type="button" disabled={busy} onClick={() => void discardStaged()}>
          Cancel
        </button>
      </div>
    </Panel>}

    <Panel title="Primary Twitch streamer"
      description="Connect one verified Twitch streamer to your dashboard account. Notification follows and chat roles are managed separately.">
      {!overview.twitchAvailable && (
        <p className="muted" role="status">
          Twitch integration is currently disabled by the installation administrator.
        </p>
      )}

      {current ? <>
        <div className="guild-row">
          <div>
            <strong>{current.login}</strong>
            <small>Twitch ID {current.userId}</small>
          </div>
          <span className={`status ${stateBadge(current).className}`}>{stateBadge(current).label}</span>
        </div>

        {current.state === "ACTIVE" && current.reauthorizationRequired && (
          <p role="alert" className="form-error">{reasonText(current.reauthorizationReason, "streamer features")}</p>
        )}
        {problemText(current.problem) && (
          <p role="alert" className="form-error">{problemText(current.problem)}</p>
        )}

        <dl className="integrations">
          {current.capabilities.map(cap => (
            <div key={cap.id}>
              <dt>{cap.label}<span className={`status ${cap.ready ? "connected" : "unavailable"}`}>
                {cap.ready ? "Ready" : "Reauthorization required"}
              </span></dt>
            </div>
          ))}
        </dl>

        {canManageCurrent && <div className="form-actions">
          {overview.twitchAvailable && <>
            <button className={current.reauthorizationRequired ? "primary" : "secondary"} type="button"
              disabled={busy} onClick={() => void startOAuth("reauthorize")}>Reauthorize</button>
            <button className="secondary" type="button"
              disabled={busy} onClick={() => void startOAuth("replace")}>Replace streamer</button>
          </>}
          {!confirmingDetach ? (
            <button className="secondary" type="button" disabled={busy} onClick={() => setConfirmingDetach(true)}>
              Detach
            </button>
          ) : <>
            <button className="primary" type="button" disabled={busy}
              onClick={() => void postOverview("detach", "Primary Twitch streamer detached locally.",
                { bindingId: current.bindingId })}>
              Confirm detach
            </button>
            <button className="secondary" type="button" disabled={busy} onClick={() => setConfirmingDetach(false)}>
              Cancel
            </button>
          </>}
        </div>}
        {canManageCurrent && confirmingDetach && (
          <p className="muted">
            Local detachment removes this streamer link from the bot without revoking your authorization at Twitch.
            {chat ? " Your current chat assignment will also be cleared." : " Any grant still used by another role stays intact."}
          </p>
        )}

        {current.state === "DEACTIVATING" && <div className="form-actions">
          <button className="secondary" type="button" disabled={busy}
            onClick={() => void postOverview("retry", "Retry started.")}>
            Retry now
          </button>
        </div>}
      </> : !pending && <>
        <p className="muted">No primary Twitch streamer is linked to this account yet.</p>
        {overview.twitchAvailable && (
          <div className="form-actions">
            <button className="primary" type="button" disabled={busy}
              onClick={() => void startOAuth("link")}>Connect Twitch streamer</button>
          </div>
        )}
      </>}

      {pending && <div className="guild-block">
        <div className="guild-row">
          <div>
            <strong>Pending streamer: {pending.login}</strong>
            <small>Twitch ID {pending.userId}</small>
          </div>
          <span className={`status ${stateBadge(pending).className}`}>{stateBadge(pending).label}</span>
        </div>
        {problemText(pending.problem) && (
          <p role="alert" className="form-error">{problemText(pending.problem)}</p>
        )}
        <div className="form-actions">
          <button className="secondary" type="button" disabled={busy}
            onClick={() => void postOverview("retry", "Retry started.")}>
            Retry now
          </button>
          <button className="secondary" type="button" disabled={busy}
            onClick={() => void postOverview("abandon", current
              ? "Pending Twitch replacement abandoned."
              : "Pending Twitch connection cancelled.", { bindingId: pending.bindingId })}>
            {current ? "Abandon replacement" : "Cancel connection"}
          </button>
        </div>
      </div>}
    </Panel>

    <Panel title="Twitch chat account"
      description="Choose whether chat messages are sent from your connected streamer, a separately authorized private account, or the administrator-provided chat account.">
      {!canManageCurrent ? (
        <p className="muted">
          {pending || current?.state === "DEACTIVATING"
            ? "Wait for your primary Twitch streamer transition to finish before configuring a chat account."
            : "Connect an active primary Twitch streamer before configuring a chat account."}
        </p>
      ) : <>
        {!chat && overview.chatNotice && overview.chatNotice.reason === "ADMIN_SHARED_REMOVED" && (
          <p role="alert" className="form-error">
            The administrator removed the administrator-provided chat account. Select a chat mode to resume Twitch chat.
          </p>
        )}

        {confirmingShared && overview.sharedChat.available && overview.sharedChat.userId && overview.sharedChat.login && (
          <div className="guild-block" role="region" aria-label="Confirm administrator-provided chat account">
            <h4>{chat ? "Confirm switch to administrator-provided chat" : "Confirm administrator-provided chat account"}</h4>
            <p>Chat mode: <strong>Administrator-provided chat</strong></p>
            {chat && (
              <p>Current chat sender: <strong>{chat.login}</strong> ({chat.userId})</p>
            )}
            <p>Verified chat sender: <strong>{overview.sharedChat.login}</strong> ({overview.sharedChat.userId})</p>
            <p>Target channel: <strong>{current!.login}</strong> ({current!.userId})</p>
            <p className="muted">
              This chat account is supplied and controlled by the installation administrator. You control only
              whether your streamer uses it.
            </p>
            <div className="form-actions">
              <button className="primary" type="button" disabled={busy}
                onClick={() => void postOverview("chat/shared",
                  "Administrator-provided chat account selected.",
                  {
                    expectedUserId: overview.sharedChat.userId!,
                    expectedStreamerBindingId: current!.bindingId,
                    ...(chat ? { expectedPreviousAssignmentId: chat.assignmentId } : {}),
                  })}>
                Confirm shared chat
              </button>
              <button className="secondary" type="button" disabled={busy}
                onClick={() => setConfirmingShared(false)}>
                Cancel
              </button>
            </div>
          </div>
        )}

        {chat ? <>
          <div className="guild-row">
            <div>
              <strong>{chat.login}</strong>
              <small>{chatModeLabel(chat.mode)} · Twitch ID {chat.userId} · Channel {chat.channelLogin}</small>
            </div>
            <span className={`status ${chatBadge(chat).className}`}>
              {chatBadge(chat).label}
            </span>
          </div>

          {chat.mode === "SHARED" ? <>
            {chat.disabledByAdministrator && (
              <p role="alert" className="form-error">
                The administrator disabled the administrator-provided chat account. Chat sending is paused until the
                administrator re-enables it, or you can switch chat modes or detach.
              </p>
            )}
            {!chat.disabledByAdministrator && chat.reauthorizationRequired && (
              <p role="alert" className="form-error">
                The administrator-provided chat account requires administrator reauthorization. Chat sending is paused
                until the administrator restores it, or you can switch chat modes or detach.
              </p>
            )}
          </> : chat.reauthorizationRequired && (
            <p role="alert" className="form-error">{reasonText(chat.reauthorizationReason, "chat sending")}</p>
          )}

          <dl className="integrations">
            {chat.capabilities.map(cap => (
              <div key={cap.id}>
                <dt>{cap.label}<span className={`status ${cap.ready ? "connected" : chat.disabledByAdministrator ? "disabled" : "unavailable"}`}>
                  {cap.ready ? "Ready" : chat.disabledByAdministrator ? "Disabled" : "Reauthorization required"}
                </span></dt>
              </div>
            ))}
          </dl>

          <div className="form-actions">
            {overview.twitchAvailable && <>
              {chat.mode !== "SHARED" && (
                <button className={chat.reauthorizationRequired ? "primary" : "secondary"} type="button"
                  disabled={busy} onClick={() => void startOAuth("chat/reauthorize")}>Reauthorize</button>
              )}
              {chat.mode === "STREAMER" && (
                <button className="secondary" type="button"
                  disabled={busy} onClick={() => void startOAuth("chat/private")}>
                  Switch to private chat account
                </button>
              )}
              {chat.mode === "PRIVATE" && <>
                <button className="secondary" type="button"
                  disabled={busy} onClick={() => void startOAuth("chat/streamer")}>
                  Use streamer for chat
                </button>
                <button className="secondary" type="button"
                  disabled={busy} onClick={() => void startOAuth("chat/private")}>
                  Replace private chat account
                </button>
              </>}
              {chat.mode === "SHARED" && <>
                <button className="secondary" type="button"
                  disabled={busy} onClick={() => void startOAuth("chat/streamer")}>
                  Use streamer for chat
                </button>
                <button className="secondary" type="button"
                  disabled={busy} onClick={() => void startOAuth("chat/private")}>
                  Authorize private chat account
                </button>
              </>}
              {chat.mode !== "SHARED" && (
                <button className="secondary" type="button"
                  disabled={busy || !overview.sharedChat.available}
                  onClick={() => {
                    setConfirmingChatDetach(false);
                    setConfirmingShared(true);
                  }}>
                  Use administrator-provided chat
                </button>
              )}
            </>}
            {!confirmingChatDetach ? (
              <button className="secondary" type="button" disabled={busy}
                onClick={() => {
                  setConfirmingShared(false);
                  setConfirmingChatDetach(true);
                }}>
                Detach
              </button>
            ) : <>
              <button className="primary" type="button" disabled={busy}
                onClick={() => void postOverview("chat/detach", "Twitch chat account detached locally.",
                  { assignmentId: chat.assignmentId })}>
                Confirm detach
              </button>
              <button className="secondary" type="button" disabled={busy}
                onClick={() => setConfirmingChatDetach(false)}>
                Cancel
              </button>
            </>}
          </div>
          {chat.mode !== "SHARED" && sharedUnavailableMessage(overview.sharedChat) && (
            <p className="muted">{sharedUnavailableMessage(overview.sharedChat)}</p>
          )}
          {confirmingChatDetach && (
            <p className="muted">
              {chat.mode === "SHARED"
                ? "Local detachment removes this chat assignment for your streamer without affecting the administrator-provided chat account or other integrations."
                : "Local detachment removes this chat assignment without revoking your authorization at Twitch. Any grant still used by your primary streamer stays intact."}
            </p>
          )}
        </> : <>
          <p className="muted">No Twitch chat account is assigned to {current!.login} yet.</p>
          {overview.twitchAvailable && (
            <div className="form-actions">
              <button className="primary" type="button" disabled={busy}
                onClick={() => void startOAuth("chat/streamer")}>Use streamer for chat</button>
              <button className="secondary" type="button" disabled={busy}
                onClick={() => void startOAuth("chat/private")}>Authorize private chat account</button>
              <button className="secondary" type="button"
                disabled={busy || !overview.sharedChat.available}
                onClick={() => setConfirmingShared(true)}>
                Use administrator-provided chat
              </button>
            </div>
          )}
          {overview.sharedChat.available && overview.sharedChat.login ? (
            <p className="muted">Administrator-provided chat account available: <strong>{overview.sharedChat.login}</strong>.</p>
          ) : sharedUnavailableMessage(overview.sharedChat) && (
            <p className="muted">{sharedUnavailableMessage(overview.sharedChat)}</p>
          )}
        </>}
      </>}
    </Panel>
  </>;
}
