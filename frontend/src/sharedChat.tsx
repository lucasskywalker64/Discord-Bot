import { useEffect, useRef, useState } from "react";
import { adminRequest, ApiError } from "./api";

type Capability = { id: string; label: string; ready: boolean };

type AdminSharedChatOverview = {
  twitchAvailable: boolean;
  configured: boolean;
  enabled: boolean;
  userId: string | null;
  login: string | null;
  reauthorizationRequired: boolean;
  reauthorizationReason: string | null;
  capabilities: Capability[];
  consumerCount: number;
};

type AdminSharedFlow = {
  status: "IDLE" | "PENDING" | "STAGED" | "SUCCEEDED" | "REJECTED" | "EXPIRED";
  action: "PROVISION" | "REPLACE" | "REAUTHORIZE" | null;
  errorCode: string | null;
  confirmation: string | null;
  proposedUserId: string | null;
  proposedLogin: string | null;
  capabilities: Capability[];
};

type SharedChatResponse = {
  overview: AdminSharedChatOverview;
  flow: AdminSharedFlow;
  launchUrl: string | null;
};

function reasonText(reason: string | null) {
  switch (reason) {
    case "CLIENT_CHANGED":
      return "Twitch application credentials changed. Reauthorize or replace this account to resume shared chat.";
    case "IDENTITY_MISMATCH":
      return "Twitch validation did not match the configured shared chat account. Reauthorize or replace it.";
    case "REVOKED":
      return "Twitch access was revoked or expired permanently. Reauthorize or replace this account to resume shared chat.";
    case "MISSING_SCOPES":
      return "Twitch did not retain the required chat sending permission. Reauthorize to restore shared chat.";
    default:
      return "Reauthorization is required before this account can send chat messages.";
  }
}

function flowErrorText(code: string | null) {
  switch (code) {
    case "CHAT_MISSING_SCOPES":
      return "Twitch did not grant the required chat sending permission. Try authorizing again.";
    case "MISMATCHED_REAUTH":
      return "Sign in with the same Twitch account to reauthorize the administrator-provided chat account.";
    case "SAME_IDENTITY":
      return "That Twitch account is already configured as the administrator-provided chat account. Use Reauthorize instead.";
    case "UNAVAILABLE":
      return "Twitch could not be reached while verifying the authorization. Try again.";
    case "NOT_CONFIGURED":
      return "No administrator-provided chat account is configured.";
    case "CHANGED":
      return "The administrator-provided chat account changed before authorization completed. Reload and try again.";
    default:
      return "Twitch authorization did not complete. Check the saved Twitch settings and try again.";
  }
}

function statusBadge(overview: AdminSharedChatOverview): { label: string; className: string } {
  if (!overview.configured) return { label: "Not configured", className: "disabled" };
  if (overview.reauthorizationRequired) return { label: "Reauthorization required", className: "unavailable" };
  if (!overview.enabled) return { label: "Disabled", className: "disabled" };
  return { label: "Enabled", className: "connected" };
}

export function SharedChatSection({ csrf, revision, twitchEnabled }: {
  csrf: string;
  revision: number;
  twitchEnabled: boolean;
}) {
  const [data, setData] = useState<SharedChatResponse>();
  const [launchUrl, setLaunchUrl] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [confirmingRemove, setConfirmingRemove] = useState(false);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");
  const [pollError, setPollError] = useState("");
  const pendingRef = useRef(false);

  useEffect(() => {
    let active = true;
    let timer: number | undefined;

    async function refresh() {
      try {
        const next = await adminRequest<SharedChatResponse>("twitch/shared-chat");
        if (!active) return;
        setPollError("");
        setData(next);
        const isPending = next.flow.status === "PENDING";
        pendingRef.current = isPending;
        setLaunchUrl(isPending ? (next.launchUrl ?? undefined) : undefined);
        if (isPending) {
          timer = window.setTimeout(() => void refresh(), 1500);
        }
      } catch {
        if (!active) return;
        setPollError("Administrator-provided chat account status could not be loaded.");
        if (pendingRef.current) {
          timer = window.setTimeout(() => void refresh(), 1500);
        }
      }
    }

    if (!busy) void refresh();
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, [busy, revision, twitchEnabled]);

  async function startFlow(action: "provision" | "replace" | "reauthorize") {
    setBusy(true);
    setError("");
    setPollError("");
    setNotice("");
    setConfirmingRemove(false);
    try {
      const next = await adminRequest<SharedChatResponse>(`twitch/shared-chat/${action}`, undefined, csrf);
      setData(next);
      pendingRef.current = next.flow.status === "PENDING";
      setLaunchUrl(next.launchUrl ?? undefined);
    } catch (failure) {
      setError(failure instanceof ApiError && failure.detail
        ? failure.detail
        : "Twitch shared chat authorization could not be started.");
    } finally {
      setBusy(false);
    }
  }

  async function confirmStaged() {
    const confirmation = data?.flow.confirmation;
    if (!confirmation) return;
    const isReplace = data?.flow.action === "REPLACE";
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const next = await adminRequest<SharedChatResponse>(
        "twitch/shared-chat/confirm",
        JSON.stringify({ confirmation }),
        csrf,
      );
      setData(next);
      setLaunchUrl(undefined);
      setNotice(isReplace
        ? "Administrator-provided chat account replaced and active shared consumers updated."
        : "Administrator-provided chat account authorized.");
    } catch (failure) {
      setError(failure instanceof ApiError && failure.detail
        ? failure.detail
        : "The shared chat confirmation could not be completed.");
      const refreshed = await adminRequest<SharedChatResponse>("twitch/shared-chat").catch(() => undefined);
      if (refreshed) setData(refreshed);
    } finally {
      setBusy(false);
    }
  }

  async function discardFlow() {
    setBusy(true);
    setError("");
    try {
      const next = await adminRequest<SharedChatResponse>("twitch/shared-chat/discard", undefined, csrf);
      setData(next);
      setLaunchUrl(undefined);
    } catch {
      setError("The pending shared chat authorization could not be cancelled.");
    } finally {
      setBusy(false);
    }
  }

  async function runAction(path: "disable" | "enable" | "remove", successMessage: string) {
    const expectedUserId = data?.overview.userId;
    if (!expectedUserId) return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const next = await adminRequest<SharedChatResponse>(
        `twitch/shared-chat/${path}`,
        JSON.stringify({ expectedUserId }),
        csrf,
      );
      setData(next);
      setConfirmingRemove(false);
      setNotice(successMessage);
    } catch (failure) {
      setError(failure instanceof ApiError && failure.detail
        ? failure.detail
        : "The shared chat action could not be completed.");
      const refreshed = await adminRequest<SharedChatResponse>("twitch/shared-chat").catch(() => undefined);
      if (refreshed) setData(refreshed);
    } finally {
      setBusy(false);
    }
  }

  if (!data) {
    if (!twitchEnabled) return null;
    return <div className="guild-block">
      <h3>Administrator-provided chat account</h3>
      {pollError ? <p role="alert" className="form-error">{pollError}</p>
        : <p className="muted" role="status">Loading administrator-provided chat account…</p>}
    </div>;
  }

  const { overview, flow } = data;
  if (!overview.twitchAvailable && !overview.configured) {
    return null;
  }
  const badge = statusBadge(overview);
  const staged = flow.status === "STAGED" && flow.confirmation && flow.proposedUserId && flow.proposedLogin;

  return <div className="guild-block">
    <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: "0.75rem", flexWrap: "wrap" }}>
      <h3 style={{ margin: 0 }}>Administrator-provided chat account</h3>
      <span className={`status ${badge.className}`}>{badge.label}</span>
    </div>
    <p className="muted">
      Optional shared Twitch chat identity managed by the administrator. Public users can choose it without
      receiving or controlling its grant.
    </p>

    {error && <p role="alert" className="form-error">{error}</p>}
    {pollError && <p role="alert" className="form-error">{pollError}</p>}
    {notice && <p role="status" className="saved">{notice}</p>}
    {flow.status === "SUCCEEDED" && !notice && (
      <p role="status" className="saved">Administrator-provided chat account authorization refreshed.</p>
    )}
    {flow.status === "REJECTED" && (
      <div role="alert" className="form-error">
        <p>{flowErrorText(flow.errorCode)}</p>
        <div className="form-actions">
          <button className="secondary" type="button" disabled={busy} onClick={() => void discardFlow()}>
            Dismiss
          </button>
        </div>
      </div>
    )}
    {flow.status === "EXPIRED" && (
      <div role="alert" className="form-error">
        <p>The shared chat authorization attempt expired. Start again.</p>
        <div className="form-actions">
          <button className="secondary" type="button" disabled={busy} onClick={() => void discardFlow()}>
            Dismiss
          </button>
        </div>
      </div>
    )}

    {staged && <div className="guild-block" role="region" aria-label="Confirm administrator-provided chat account">
      <h4>{flow.action === "REPLACE"
        ? "Confirm administrator-provided chat replacement"
        : "Confirm administrator-provided chat account"}</h4>
      {flow.action === "REPLACE" && overview.login && overview.userId && (
        <p>Current account: <strong>{overview.login}</strong> ({overview.userId})</p>
      )}
      <p>Verified Twitch account: <strong>{flow.proposedLogin}</strong> ({flow.proposedUserId})</p>
      <dl className="integrations">
        {flow.capabilities.map(cap => (
          <div key={cap.id}>
            <dt>{cap.label}<span className={`status ${cap.ready ? "connected" : "unavailable"}`}>
              {cap.ready ? "Ready" : "Missing"}
            </span></dt>
          </div>
        ))}
      </dl>
      {flow.action === "REPLACE" && (
        <p className="muted">
          {overview.consumerCount > 0
            ? `Replacing this account will switch ${overview.consumerCount} active shared-chat integration(s) to ${flow.proposedLogin}, fence any stale sends from the old account, and delete the replaced local grant without revoking it at Twitch.`
            : "Replacing this account will delete the replaced local grant without revoking it at Twitch."}
        </p>
      )}
      <div className="form-actions">
        <button className="primary" type="button" disabled={busy} onClick={() => void confirmStaged()}>
          {flow.action === "REPLACE" ? "Confirm replacement" : "Confirm shared chat account"}
        </button>
        <button className="secondary" type="button" disabled={busy} onClick={() => void discardFlow()}>
          Cancel
        </button>
      </div>
    </div>}

    {overview.configured ? <>
      <div className="guild-row">
        <div>
          <strong>{overview.login}</strong>
          <small>
            Twitch ID {overview.userId} · Active consumers: {overview.consumerCount}
          </small>
        </div>
      </div>

      {overview.reauthorizationRequired && (
        <p role="alert" className="form-error">{reasonText(overview.reauthorizationReason)}</p>
      )}
      {!overview.enabled && !overview.reauthorizationRequired && (
        <p className="muted">
          Shared chat sending and new selections are paused while disabled. The local installation grant is retained.
        </p>
      )}

      <dl className="integrations">
        {overview.capabilities.map(cap => (
          <div key={cap.id}>
            <dt>{cap.label}<span className={`status ${cap.ready ? "connected" : "unavailable"}`}>
              {cap.ready ? "Ready" : "Reauthorization required"}
            </span></dt>
          </div>
        ))}
      </dl>

      <div className="form-actions">
        <button className={overview.reauthorizationRequired ? "primary" : "secondary"} type="button"
          disabled={busy || Boolean(staged) || !overview.twitchAvailable} onClick={() => void startFlow("reauthorize")}>
          Reauthorize
        </button>
        <button className="secondary" type="button" disabled={busy || Boolean(staged) || !overview.twitchAvailable}
          onClick={() => void startFlow("replace")}>
          Replace account
        </button>
        {overview.enabled ? (
          <button className="secondary" type="button" disabled={busy || Boolean(staged)}
            onClick={() => void runAction("disable", "Administrator-provided chat account disabled.")}>
            Disable
          </button>
        ) : (
          <button className="secondary" type="button"
            disabled={busy || Boolean(staged) || overview.reauthorizationRequired || !overview.twitchAvailable}
            onClick={() => void runAction("enable", "Administrator-provided chat account enabled.")}>
            Enable
          </button>
        )}
        {!confirmingRemove ? (
          <button className="secondary" type="button" disabled={busy || Boolean(staged)}
            onClick={() => setConfirmingRemove(true)}>
            Remove
          </button>
        ) : <>
          <button className="primary" type="button" disabled={busy}
            onClick={() => void runAction("remove", "Administrator-provided chat account removed locally.")}>
            Confirm remove
          </button>
          <button className="secondary" type="button" disabled={busy}
            onClick={() => setConfirmingRemove(false)}>
            Cancel
          </button>
        </>}
      </div>

      {!overview.twitchAvailable && (
        <p className="muted">Enable Twitch settings above to reauthorize, replace, or enable this account.</p>
      )}
      {overview.twitchAvailable && !overview.enabled && overview.reauthorizationRequired && (
        <p className="muted">Reauthorize or replace this account before re-enabling it.</p>
      )}
      {confirmingRemove && (
        <p className="muted">
          Local removal deletes the stored installation grant without revoking authorization at Twitch.
          {overview.consumerCount > 0
            ? ` ${overview.consumerCount} active streamer integration(s) using this account will have their chat assignment cleared.`
            : ""}
        </p>
      )}
    </> : <>
      <p className="muted">No administrator-provided chat account is configured yet.</p>
      <div className="form-actions">
        <button className="primary" type="button" disabled={busy || Boolean(staged)}
          onClick={() => void startFlow("provision")}>
          Authorize shared chat account
        </button>
      </div>
    </>}

    {flow.status === "PENDING" && <>
      <div className="form-actions">
        {launchUrl && <a href={launchUrl} target="_blank" rel="noreferrer"
          onClick={() => setLaunchUrl(undefined)}>Continue to Twitch</a>}
        <button className="secondary" type="button" disabled={busy} onClick={() => void discardFlow()}>
          Cancel authorization
        </button>
      </div>
      <p className="muted" role="status">Waiting for Twitch authorization…</p>
    </>}
  </div>;
}
